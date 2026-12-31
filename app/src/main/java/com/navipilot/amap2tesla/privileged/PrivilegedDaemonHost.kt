package com.navipilot.amap2tesla.privileged

import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/**
 * 自有常驻 shell 特权守护进程入口（UID 2000）。
 *
 * 由内置无线调试 ADB（或 su）通过 `nohup setsid env CLASSPATH=... app_process ... PrivilegedDaemonHost <pkg> [apkPath]`
 * 拉起，脱离 CP搭子 App 进程生命周期。
 *
 * 职责：
 * 1. 托管 [PrivilegedDisplayService] 与 [PrivilegedLogcatService] 两个既有 AIDL 实例；
 * 2. 在 `127.0.0.1:<port>` 监听轻量门铃（PING / BIND / SHUTDOWN，规避 Android SELinux 对 `untrusted_app -> shell LocalSocket` 的拦截）；
 * 3. 通过 `IActivityManager.getContentProviderExternal` + `IContentProvider.call()` 把两个 live `IBinder` 安全回传给 [PrivilegedBridgeProvider]；
 * 4. 启动时顺手 `pm grant <pkg> android.permission.WRITE_SECURE_SETTINGS`。
 */
object PrivilegedDaemonHost {

    private const val TAG = "PrivilegedDaemonHost"
    private val lastBindPushMs = AtomicLong(0L)

    @JvmStatic
    fun main(args: Array<String>) {
        val targetPackage = args.getOrNull(0)?.takeIf { it in HOST_PACKAGES }
            ?: HOST_PACKAGES.first()
        val launchedApkPath = args.getOrNull(1)?.takeIf { it.isNotBlank() }

        runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }

        // 必须在主线程初始化 ActivityThread.systemMain()，后台线程无 Looper 会抛 InvocationTargetException
        val sysCtx = shellSystemContext()

        Log.i(TAG, "Starting daemon pid=${Process.myPid()} uid=${Process.myUid()} pkg=$targetPackage iface=${PrivilegedContract.INTERFACE_VERSION}")

        val displayService = PrivilegedDisplayService()
        val logcatService = PrivilegedLogcatService()

        val workerPool = Executors.newCachedThreadPool { task ->
            Thread(task, "PrivilegedDaemonWorker").apply { isDaemon = true }
        }

        val tcpPort = PrivilegedContract.daemonTcpPort(targetPackage)
        val serverSocket = bindDoorbellSocket(tcpPort) ?: exitProcess(1)

        // 后台授权 WRITE_SECURE_SETTINGS，避免阻塞门铃与 Binder 回传
        workerPool.execute {
            runCatching {
                val res = ShellRunner.run("pm grant $targetPackage android.permission.WRITE_SECURE_SETTINGS", 5)
                Log.i(TAG, "pm grant WRITE_SECURE_SETTINGS exit=${res.exitCode} out=${res.output}")
            }
        }

        // 启动后主动推送 Binder 给 App（短暂重试以应对 Provider 初始化时差）
        workerPool.execute {
            repeat(5) { attempt ->
                val err = pushBinders(sysCtx, targetPackage, displayService, logcatService)
                if (err == null) {
                    Log.i(TAG, "Initial pushBinders succeeded on attempt=$attempt")
                    return@execute
                }
                Log.w(TAG, "Initial pushBinders attempt=$attempt failed: $err")
                runCatching { Thread.sleep(400) }
            }
        }

        // 监听来自 App 的 PING / BIND / SHUTDOWN 门铃请求
        Thread({
            while (true) {
                val client = try {
                    serverSocket.accept()
                } catch (t: Throwable) {
                    Log.w(TAG, "Doorbell accept ended: ${t.message}")
                    break
                }
                workerPool.execute {
                    handleClient(client, sysCtx, targetPackage, launchedApkPath, displayService, logcatService, serverSocket)
                }
            }
        }, "PrivilegedDaemonAccept").apply {
            isDaemon = true
            start()
        }

        Looper.loop()
    }

    private fun bindDoorbellSocket(port: Int): ServerSocket? {
        val loopback = InetAddress.getByName("127.0.0.1")
        repeat(2) { attempt ->
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(loopback, port), 16)
                }
            } catch (t: Throwable) {
                if (attempt == 0) {
                    Log.w(TAG, "Port $port busy, requesting previous daemon SHUTDOWN: ${t.message}")
                    runCatching {
                        Socket().use { s ->
                            s.connect(InetSocketAddress(loopback, port), 400)
                            s.soTimeout = 400
                            OutputStreamWriter(s.outputStream, Charsets.UTF_8).apply {
                                write("SHUTDOWN\n")
                                flush()
                            }
                            BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8)).readLine()
                        }
                    }
                    runCatching { Thread.sleep(250) }
                } else {
                    Log.e(TAG, "Failed to bind 127.0.0.1:$port: ${t.message}", t)
                }
            }
        }
        return null
    }

    private fun handleClient(
        client: Socket,
        sysCtx: android.content.Context,
        targetPackage: String,
        launchedApkPath: String?,
        displayService: PrivilegedDisplayService,
        logcatService: PrivilegedLogcatService,
        serverSocket: ServerSocket,
    ) {
        client.use { sock ->
            runCatching {
                sock.soTimeout = 3_000
                val line = BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8))
                    .readLine()
                    ?.trim()
                    .orEmpty()
                when (line) {
                    "PING" -> {
                        val apkMissing = launchedApkPath != null && !File(launchedApkPath).exists()
                        if (apkMissing) {
                            writeLine(sock, "STALE iface=${PrivilegedContract.INTERFACE_VERSION} reason=apk_replaced")
                        } else {
                            writeLine(sock, "OK iface=${PrivilegedContract.INTERFACE_VERSION} uid=${Process.myUid()} pid=${Process.myPid()}")
                        }
                    }
                    "BIND" -> {
                        val now = System.currentTimeMillis()
                        val prev = lastBindPushMs.get()
                        if (now - prev >= 300L) {
                            lastBindPushMs.set(now)
                            val err = pushBinders(sysCtx, targetPackage, displayService, logcatService)
                            if (err == null) {
                                writeLine(sock, "OK iface=${PrivilegedContract.INTERFACE_VERSION} uid=${Process.myUid()} pid=${Process.myPid()}")
                            } else {
                                writeLine(sock, "ERR $err")
                            }
                        } else {
                            writeLine(sock, "OK iface=${PrivilegedContract.INTERFACE_VERSION} uid=${Process.myUid()} pid=${Process.myPid()}")
                        }
                    }
                    "SHUTDOWN" -> {
                        writeLine(sock, "OK")
                        runCatching { serverSocket.close() }
                        Log.i(TAG, "Shutdown requested; exiting")
                        exitProcess(0)
                    }
                    else -> writeLine(sock, "ERR unknown_command")
                }
            }.onFailure {
                Log.w(TAG, "Client handler error: ${it.message}")
            }
        }
    }

    private fun pushBinders(
        sysCtx: android.content.Context,
        targetPackage: String,
        displayService: PrivilegedDisplayService,
        logcatService: PrivilegedLogcatService,
    ): String? {
        val authority = "$targetPackage.privileged"
        val extras = Bundle().apply {
            putBinder(PrivilegedContract.EXTRA_DISPLAY_BINDER, displayService.asBinder())
            putBinder(PrivilegedContract.EXTRA_LOGCAT_BINDER, logcatService.asBinder())
            putInt(PrivilegedContract.EXTRA_INTERFACE_VERSION, PrivilegedContract.INTERFACE_VERSION)
            putInt(PrivilegedContract.EXTRA_DAEMON_UID, Process.myUid())
            putInt(PrivilegedContract.EXTRA_DAEMON_PID, Process.myPid())
        }
        return try {
            val reply = callProviderExternal(sysCtx, authority, PrivilegedContract.METHOD_REGISTER_DAEMON, extras)
                ?: sysCtx.contentResolver.call(Uri.parse("content://$authority"), PrivilegedContract.METHOD_REGISTER_DAEMON, null, extras)
            if (reply?.getBoolean(PrivilegedContract.EXTRA_ACCEPTED, false) == true) {
                null
            } else {
                "provider_rejected"
            }
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            "${cause.javaClass.simpleName}:${cause.message}"
        }
    }

    private fun callProviderExternal(
        sysCtx: android.content.Context,
        authority: String,
        method: String,
        extras: Bundle,
    ): Bundle? {
        val amClass = Class.forName("android.app.ActivityManager")
        val am = amClass.getMethod("getService").invoke(null) ?: return null
        val iamClass = Class.forName("android.app.IActivityManager")
        val token = android.os.Binder()
        val getExternal = iamClass.getMethod(
            "getContentProviderExternal",
            String::class.java,
            Int::class.javaPrimitiveType,
            android.os.IBinder::class.java,
            String::class.java,
        )
        val holder = getExternal.invoke(am, authority, 0, token, "*cp_priv*") ?: return null
        return try {
            val provider = holder.javaClass.getField("provider").get(holder) ?: return null
            val icpClass = Class.forName("android.content.IContentProvider")
            val callMethod = icpClass.getMethod(
                "call",
                android.content.AttributionSource::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                Bundle::class.java,
            )
            callMethod.invoke(provider, sysCtx.attributionSource, authority, method, null, extras) as? Bundle
        } finally {
            runCatching {
                val removeExternal = iamClass.getMethod(
                    "removeContentProviderExternalAsUser",
                    String::class.java,
                    android.os.IBinder::class.java,
                    Int::class.javaPrimitiveType,
                )
                removeExternal.invoke(am, authority, token, 0)
            }
        }
    }

    private fun writeLine(sock: Socket, msg: String) {
        OutputStreamWriter(sock.outputStream, Charsets.UTF_8).apply {
            write(msg)
            write("\n")
            flush()
        }
    }
}
