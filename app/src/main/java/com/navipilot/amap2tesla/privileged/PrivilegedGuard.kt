package com.navipilot.amap2tesla.privileged

import android.content.AttributionSource
import android.content.Context
import android.os.Process
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * 特权 UserService 的公共安全件（2026-11-28，R-4）。
 *
 * [PrivilegedDisplayService] 与 [PrivilegedLogcatService] 都以 **shell 身份**常驻，
 * 本文件抽出两者都要用的两块逻辑，且都写成不依赖 Android 运行时的纯 Kotlin，
 * 便于单测：
 *
 * - [HostUidGate]：调用方 UID 判定（缓存 + 未命中实时重查）；
 * - [ShellRunner]：边读边等的有界 shell 执行，杜绝"输出超过管道缓冲必现超时"。
 */

internal enum class CallerDecision { ALLOW, UNVERIFIED, DENY }

/**
 * 调用方 UID 闸门。
 *
 * 判定顺序：
 * 1. 本进程 / system / root → 放行；
 * 2. 命中缓存的宿主 uid → 放行（热路径，零开销）；
 * 3. **未命中就实时重查一次**并整体刷新缓存。这是上一版 `by lazy` 的缺陷所在：
 *    卸载重装后 Android 会给宿主分配新 uid，永久缓存的旧集合会让宿主被永远拒绝
 *    （或首次查询异常缓存了空集而永远不校验）。
 * 4. 重查后仍不在集合里：
 *    - 能解析出宿主 → 拒绝（DENY）；
 *    - 一个都解析不出 → 记为 UNVERIFIED。调用方自行决定放行与否；因为每次都会重查，
 *      这种状态不再"永久"。
 *
 * @param resolveHostUids 解析宿主 App 的 uid 集合，允许抛异常（按空集处理）。
 */
internal class HostUidGate(private val resolveHostUids: () -> Set<Int>) {

    @Volatile
    private var cachedHostUids: Set<Int> = emptySet()

    fun decide(callerUid: Int, selfUid: Int): CallerDecision {
        if (callerUid == selfUid || callerUid == SYSTEM_UID || callerUid == ROOT_UID) {
            return CallerDecision.ALLOW
        }
        if (matches(cachedHostUids, callerUid)) return CallerDecision.ALLOW

        val fresh = runCatching(resolveHostUids).getOrDefault(emptySet())
        cachedHostUids = fresh
        if (matches(fresh, callerUid)) return CallerDecision.ALLOW
        return if (fresh.isEmpty()) CallerDecision.UNVERIFIED else CallerDecision.DENY
    }

    /** 既比完整 uid，也比 appId（多用户下 uid = appId + userId × 100000）。触摸注入是热路径，不做分配。 */
    private fun matches(hostUids: Set<Int>, callerUid: Int): Boolean {
        if (callerUid in hostUids) return true
        val callerAppId = callerUid % PER_USER_RANGE
        for (hostUid in hostUids) {
            if (hostUid % PER_USER_RANGE == callerAppId) return true
        }
        return false
    }

    private companion object {
        const val SYSTEM_UID = 1000
        const val ROOT_UID = 0
        const val PER_USER_RANGE = 100000
    }
}

/**
 * 有界、带超时的 `sh -c` 执行。
 *
 * 关键点是**先起读线程再 waitFor**。上一版先 `waitFor(8s)` 再 `readText()`：
 * 子进程输出一旦超过 OS 管道缓冲（Linux 默认 64KB），它会卡在 write 上，
 * 我们又卡在 waitFor 上 —— 互等，必现超时并丢掉全部输出。
 * `am stack list` 在任务多的大屏车机上是有可能超过这个量的。
 *
 * @param maxOutputChars 输出上限（字符）。超出部分丢弃，不影响退出码。
 */
internal object ShellRunner {

    class Result(val exitCode: Int, val output: String, val truncated: Boolean = false)

    fun run(command: String, timeoutSeconds: Long, maxOutputChars: Int = MAX_OUTPUT_CHARS): Result {
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()

            val buffer = StringBuilder()
            val truncated = AtomicBoolean(false)
            val readerDone = AtomicBoolean(false)
            val reader = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream, CHARSETS_UTF8)).use { br ->
                        val chunk = CharArray(8192)
                        while (true) {
                            val read = br.read(chunk)
                            if (read < 0) break
                            synchronized(buffer) {
                                val room = maxOutputChars - buffer.length
                                if (room < read) truncated.set(true)
                                buffer.append(chunk, 0, min(room.coerceAtLeast(0), read))
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // 进程被强杀时流会断，属预期；已读到的内容仍然可用
                } finally {
                    readerDone.set(true)
                }
            }.apply {
                isDaemon = true
                name = "PrivilegedShellReader"
                start()
            }

            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(1, TimeUnit.SECONDS)
                return Result(-1, "命令超时：$command")
            }
            // 进程已退出，读线程通常随即收到 EOF；但孙进程可能还占着管道，所以只有限等待
            var waitedMs = 0
            while (!readerDone.get() && waitedMs < READER_DRAIN_TIMEOUT_MS) {
                Thread.sleep(25)
                waitedMs += 25
            }
            val output = synchronized(buffer) { buffer.toString().trim() }
            Result(process.exitValue(), output, truncated.get())
        } catch (error: Throwable) {
            Result(-1, error.rootMessage())
        }
    }

    private const val CHARSETS_UTF8 = "UTF-8"
    private const val MAX_OUTPUT_CHARS = 400_000
    private const val READER_DRAIN_TIMEOUT_MS = 1_000
}

/**
 * 以 `com.android.shell` 身份取系统 Context。两个服务都用它查 PackageManager。
 * 任何一步失败都会抛出，由调用方决定降级方式。
 */
internal fun shellSystemContext(): Context {
    val activityThread = Class.forName("android.app.ActivityThread")
    val thread = activityThread.getMethod("currentActivityThread").invoke(null)
        ?: activityThread.getMethod("systemMain").invoke(null)
    val base = activityThread.getMethod("getSystemContext").invoke(thread) as Context
    val attributionSource = AttributionSource.Builder(Process.myUid())
        .setPackageName(SHELL_PACKAGE)
        .build()
    return ShellContext(base, attributionSource)
}

/** 宿主包名（release / debug 两个 applicationId）——两个服务的白名单来源。 */
internal val HOST_PACKAGES = listOf(
    "com.jixiexiaoge.drivingassist",
    "com.jixiexiaoge.drivingassist.debug",
)
internal const val SHELL_PACKAGE = "com.android.shell"

/**
 * 向 PackageManager 解析宿主 uid。包不可见 / 未安装时返回空集而不是抛出，
 * 由 [HostUidGate] 归入 UNVERIFIED。
 */
@Suppress("DEPRECATION") // getPackageUid(String, int)：shell 身份无需 PackageInfoFlags 的可见性语义
internal fun resolveHostUidsFromPackageManager(pm: android.content.pm.PackageManager): Set<Int> =
    HOST_PACKAGES.mapNotNull { pkg -> runCatching { pm.getPackageUid(pkg, 0) }.getOrNull() }.toSet()

/** 让系统 Context 以 `com.android.shell` 的身份去调系统服务（与 `adb shell` 同一视角）。 */
internal class ShellContext(
    base: Context,
    private val shellAttributionSource: AttributionSource
) : android.content.ContextWrapper(base) {
    override fun getPackageName(): String = SHELL_PACKAGE

    override fun getOpPackageName(): String = SHELL_PACKAGE

    override fun getAttributionTag(): String? = null

    override fun getAttributionSource(): AttributionSource = shellAttributionSource
}

/**
 * 取最内层异常的消息。
 *
 * 与 `projection/ProjectionExtras.kt` 里同名函数逻辑相同，但**刻意不 import**：
 * privileged 包不该反向依赖 projection（后者本来就依赖前者）。
 */
internal fun Throwable.rootMessage(): String {
    var current: Throwable = this
    while (current.cause != null) current = current.cause!!
    return current.message ?: current.javaClass.simpleName
}
