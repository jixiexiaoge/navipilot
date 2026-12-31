package com.navipilot.amap2tesla.privileged

import android.content.Context
import android.os.IBinder
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * App 侧统一特权连接网关。
 *
 * 对上层（[ProjectionService]、[EngineLogcatCapture]、[AutoProjectionStarter]、UI）屏蔽底层来源：
 * 1. **优先连接自有常驻 shell 守护进程**（[PrivilegedDaemonHost]，退出 App 重进毫秒级重连）；
 * 2. 若守护进程未启动但设备已 Root，可尝试 `su` 静默拉起。
 */
object PrivilegedBridge {

    private const val TAG = "PrivilegedBridge"
    private const val SOCKET_TIMEOUT_MS = 600
    private const val BIND_WAIT_MS = 2_500L

    enum class Backend {
        NONE,
        DAEMON,
    }

    data class Status(
        val ready: Boolean,
        val authorized: Boolean,
        val backend: Backend,
        val uid: Int = -1,
        val ifaceVersion: Int = 0,
        val detail: String = "",
    )

    data class DaemonBinders(
        val display: IPrivilegedDisplayService,
        val logcat: IPrivilegedLogcatService,
        val ifaceVersion: Int,
        val uid: Int,
        val pid: Int,
    )

    private val lock = Any()
    @Volatile private var cachedDisplay: IBinder? = null
    @Volatile private var cachedLogcat: IBinder? = null
    @Volatile private var cachedIface: Int = 0
    @Volatile private var cachedUid: Int = -1
    @Volatile private var cachedPid: Int = -1
    @Volatile private var pendingLatch: CountDownLatch? = null

    private val deathRecipient = IBinder.DeathRecipient {
        Log.w(TAG, "Privileged daemon binder died; clearing cached binders")
        clearCachedBinders()
    }

    fun clearCachedBinders() {
        synchronized(lock) {
            runCatching { cachedDisplay?.unlinkToDeath(deathRecipient, 0) }
            cachedDisplay = null
            cachedLogcat = null
            cachedIface = 0
            cachedUid = -1
            cachedPid = -1
        }
    }

    fun onDaemonBindersReceived(
        displayBinder: IBinder?,
        logcatBinder: IBinder?,
        ifaceVersion: Int,
        daemonUid: Int,
        daemonPid: Int,
    ) {
        if (displayBinder == null || logcatBinder == null) return
        synchronized(lock) {
            runCatching { cachedDisplay?.unlinkToDeath(deathRecipient, 0) }
            cachedDisplay = displayBinder
            cachedLogcat = logcatBinder
            cachedIface = ifaceVersion
            cachedUid = daemonUid
            cachedPid = daemonPid
            runCatching { displayBinder.linkToDeath(deathRecipient, 0) }
            pendingLatch?.countDown()
        }
        Log.i(TAG, "Received daemon binders: uid=$daemonUid pid=$daemonPid iface=$ifaceVersion")
    }

    fun cachedBindersIfAlive(): DaemonBinders? {
        synchronized(lock) {
            val d = cachedDisplay ?: return null
            val l = cachedLogcat ?: return null
            if (!d.isBinderAlive || !l.isBinderAlive || cachedIface < PrivilegedContract.INTERFACE_VERSION) {
                return null
            }
            return DaemonBinders(
                display = IPrivilegedDisplayService.Stub.asInterface(d),
                logcat = IPrivilegedLogcatService.Stub.asInterface(l),
                ifaceVersion = cachedIface,
                uid = cachedUid,
                pid = cachedPid,
            )
        }
    }

    /** 探测当前可用的特权后端（自有常驻守护进程）。 */
    fun probe(context: Context): Status {
        val pkg = context.applicationContext.packageName
        cachedBindersIfAlive()?.let { live ->
            return Status(
                ready = true,
                authorized = true,
                backend = Backend.DAEMON,
                uid = live.uid,
                ifaceVersion = live.ifaceVersion,
                detail = "内置特权守护进程已就绪 (pid=${live.pid})",
            )
        }

        val pingReply = sendSocketCommand(pkg, "PING")
        if (pingReply != null) {
            val parsed = parseDaemonReply(pingReply)
            if (parsed.stale || parsed.ifaceVersion < PrivilegedContract.INTERFACE_VERSION) {
                Log.w(TAG, "Found stale daemon ($pingReply); requesting shutdown")
                sendSocketCommand(pkg, "SHUTDOWN")
            } else if (parsed.ok) {
                return Status(
                    ready = true,
                    authorized = true,
                    backend = Backend.DAEMON,
                    uid = parsed.uid,
                    ifaceVersion = parsed.ifaceVersion,
                    detail = "内置特权守护进程已常驻 (pid=${parsed.pid})",
                )
            }
        }

        return Status(
            ready = false,
            authorized = false,
            backend = Backend.NONE,
            detail = "未激活（可一键开启无线调试激活）",
        )
    }

    /** 从自有守护进程获取 Binder（若未缓存则通过 `BIND` 指令唤醒推回）。 */
    fun acquireDaemonBinders(context: Context, timeoutMs: Long = BIND_WAIT_MS): DaemonBinders? {
        cachedBindersIfAlive()?.let { return it }
        val pkg = context.applicationContext.packageName
        val latch = CountDownLatch(1)
        synchronized(lock) { pendingLatch = latch }
        val reply = sendSocketCommand(pkg, "BIND")
        if (reply == null || !reply.startsWith("OK")) {
            if (reply?.startsWith("STALE") == true) sendSocketCommand(pkg, "SHUTDOWN")
            synchronized(lock) { if (pendingLatch === latch) pendingLatch = null }
            return null
        }
        cachedBindersIfAlive()?.let {
            synchronized(lock) { if (pendingLatch === latch) pendingLatch = null }
            return it
        }
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        synchronized(lock) { if (pendingLatch === latch) pendingLatch = null }
        return cachedBindersIfAlive()
    }

    fun shutdownDaemon(context: Context): Boolean {
        clearCachedBinders()
        val reply = sendSocketCommand(context.applicationContext.packageName, "SHUTDOWN")
        return reply?.startsWith("OK") == true
    }

    fun tryLaunchViaRoot(context: Context): Boolean {
        val app = context.applicationContext
        val cmd = buildDaemonLaunchCommand(app.packageName, app.applicationInfo.sourceDir)
        val latch = CountDownLatch(1)
        synchronized(lock) { pendingLatch = latch }
        val launched = runCatching {
            val process = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val exited = process.waitFor(3, TimeUnit.SECONDS)
            if (!exited) process.destroyForcibly()
            exited && process.exitValue() == 0
        }.getOrDefault(false)
        if (!launched) {
            synchronized(lock) { if (pendingLatch === latch) pendingLatch = null }
            return false
        }
        runCatching { latch.await(BIND_WAIT_MS, TimeUnit.MILLISECONDS) }
        synchronized(lock) { if (pendingLatch === latch) pendingLatch = null }
        return probe(app).let { it.ready && it.backend == Backend.DAEMON }
    }

    fun awaitDaemonReady(timeoutMs: Long = BIND_WAIT_MS): Boolean {
        if (cachedBindersIfAlive() != null) return true
        val latch = CountDownLatch(1)
        synchronized(lock) { pendingLatch = latch }
        if (cachedBindersIfAlive() != null) {
            synchronized(lock) { if (pendingLatch === latch) pendingLatch = null }
            return true
        }
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        synchronized(lock) { if (pendingLatch === latch) pendingLatch = null }
        return cachedBindersIfAlive() != null
    }

    internal fun buildDaemonLaunchCommand(packageName: String, apkPath: String): String {
        val safePkg = packageName.trim()
        val safeApk = apkPath.trim()
        val hostClass = PrivilegedDaemonHost::class.java.name
        return "pm grant $safePkg android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1; " +
            "nohup setsid env CLASSPATH=\"$safeApk\" app_process /system/bin $hostClass \"$safePkg\" \"$safeApk\" " +
            "</dev/null >/dev/null 2>&1 & sleep 0.5"
    }

    internal data class DaemonPingReply(
        val ok: Boolean,
        val stale: Boolean,
        val ifaceVersion: Int,
        val uid: Int,
        val pid: Int,
    )

    internal fun parseDaemonReply(reply: String): DaemonPingReply {
        val trimmed = reply.trim()
        val ok = trimmed.startsWith("OK")
        val stale = trimmed.startsWith("STALE")
        val iface = Regex("""iface=(\d+)""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val uid = Regex("""uid=(\d+)""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        val pid = Regex("""pid=(\d+)""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        return DaemonPingReply(ok = ok, stale = stale, ifaceVersion = iface, uid = uid, pid = pid)
    }

    private fun sendSocketCommand(packageName: String, command: String): String? {
        val port = PrivilegedContract.daemonTcpPort(packageName)
        return runCatching {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), SOCKET_TIMEOUT_MS)
                sock.soTimeout = SOCKET_TIMEOUT_MS
                OutputStreamWriter(sock.outputStream, Charsets.UTF_8).apply {
                    write(command)
                    write("\n")
                    flush()
                }
                BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8)).readLine()
            }
        }.getOrNull()
    }
}
