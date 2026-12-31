package com.navipilot.amap2tesla.privileged

import android.os.Binder
import android.os.Process
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * 以 shell 权限运行的只读 logcat 服务（8877 数据源）。
 *
 * 由 Shizuku/Stellar 的 `bindUserService` 拉起，进程 uid=shell（实测 log 组 1007），
 * 因此 `Runtime.exec("logcat ...")` 能读到全局日志——这正是电脑 `adb logcat` 走的同一份缓冲。
 *
 * 设计约束（全部为只读、有界）：
 * - 只读 logcat 的 `-d`（dump 后立即退出）+ `-t N`（有界行数），不长驻 tail；
 * - tag 白名单由 app 侧传入，这里只做参数拼装；
 * - 每次读取有超时，进程句柄用完必关，避免 shell 进程泄漏。
 *
 * 与投屏的 [PrivilegedDisplayService] 是**两个独立 UserService**：
 * 本类用单独的 tag/进程后缀绑定，互不干扰。
 */
class PrivilegedLogcatService : IPrivilegedLogcatService.Stub() {

    /**
     * 调用方校验（R-4）。本服务以 shell 身份运行，`tagFilter=""` 即可读整机全量 logcat，
     * 之前却没有任何调用方检查。与 [PrivilegedDisplayService] 共用同一个闸门。
     * 放在 `try` 之外：SecurityException 必须原样抛给调用方，不能被包装成 `ERROR:` 文本。
     */
    private fun ensureCaller() {
        when (callerGate.decide(Binder.getCallingUid(), Process.myUid())) {
            CallerDecision.ALLOW -> Unit
            CallerDecision.UNVERIFIED -> Log.w(
                TAG,
                "无法解析宿主 App uid，调用方校验暂不生效（caller uid=${Binder.getCallingUid()}）"
            )
            CallerDecision.DENY -> {
                Log.w(TAG, "拒绝非宿主调用：uid=${Binder.getCallingUid()}")
                throw SecurityException("caller uid=${Binder.getCallingUid()} 不是宿主 App，拒绝访问 logcat 服务")
            }
        }
    }

    private val callerGate = HostUidGate {
        resolveHostUidsFromPackageManager(shellSystemContext().packageManager)
    }

    override fun probe(): String {
        ensureCaller()
        return try {
            "ok:uid=${Process.myUid()},pid=${Process.myPid()},iface=$INTERFACE_VERSION"
        } catch (t: Throwable) {
            "error:${t.javaClass.simpleName}:${t.message}"
        }
    }

    override fun readLogcat(maxLines: Int, tagFilter: String): String {
        ensureCaller()
        val lines = maxLines.coerceIn(1, MAX_LINES)
        return try {
            val cmd = buildList {
                add("logcat")
                add("-d")
                add("-t")
                add(lines.toString())
                add("-v")
                add("threadtime")
                val tags = tagFilter.trim()
                if (tags.isNotEmpty()) {
                    add("-s")
                    // 过滤串由 app 侧白名单拼好（格式 tag1 tag2），仅允许安全字符
                    addAll(tags.split(Regex("\\s+")).filter { it.matches(SAFE_TAG) })
                }
            }
            if (DEBUG) Log.d(TAG, "exec: ${cmd.joinToString(" ")}")
            val process = Runtime.getRuntime().exec(cmd.toTypedArray())
            /*
             * 读取整体受一个截止时间约束：以前先阻塞读完 stdout，再 waitFor(10s)，
             * 只要 readLine 卡住，超时永远不生效。现在读线程 + join(deadline)，
             * 超时直接 destroyForcibly，句柄在 finally 里关。
             */
            val holder = arrayOfNulls<String>(1)
            val truncated = booleanArrayOf(false)
            val reader = Thread {
                try {
                    /*
                     * 有界**尾部**缓冲：超出预算时丢最旧的**整行**，保留最新尾部。
                     * 之前是"累计到上限就 break"，结果是窗口前段的旧日志留下、最新的丢掉。
                     * 单行超长也要截断，避免一行就把预算吃光/无限增长。
                     */
                    val lines = ArrayDeque<String>()
                    var chars = 0
                    BufferedReader(InputStreamReader(process.inputStream, "UTF-8")).use { br ->
                        var line: String? = br.readLine()
                        while (line != null) {
                            var l = line
                            if (l.length > MAX_LINE_CHARS) {
                                l = l.substring(0, MAX_LINE_CHARS)
                                truncated[0] = true
                            }
                            lines.addLast(l)
                            chars += l.length + 1
                            while (chars > MAX_RETURN_CHARS && lines.size > 1) {
                                val removed = lines.removeFirst()
                                chars -= removed.length + 1
                                truncated[0] = true
                            }
                            line = br.readLine()
                        }
                    }
                    holder[0] = lines.joinToString("\n")
                } catch (t: Throwable) {
                    holder[0] = "ERROR: reader ${t.javaClass.simpleName}: ${t.message}"
                }
            }.apply { isDaemon = true; start() }
            /*
             * 总截止时间覆盖 stdout 读取；stderr 用有界读并在 finally 清句柄。
             * 超时/异常都走同一条退出路径：destroyForcibly + 关闭三条流。
             */
            var timedOut = false
            try {
                reader.join(WAIT_MILLIS)
                if (reader.isAlive) {
                    timedOut = true
                    process.destroyForcibly()
                    reader.join(500)
                }
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            } finally {
                runCatching { process.inputStream.close() }
                runCatching { process.outputStream.close() }
            }
            if (timedOut) return "ERROR: logcat timeout after ${WAIT_MILLIS}ms (read blocked)"
            val exit = runCatching { process.exitValue() }.getOrDefault(-1)
            val err = readBounded(process.errorStream, MAX_STDERR_CHARS)
            runCatching { process.errorStream.close() }
            var body = holder[0].orEmpty()
            if (body.startsWith("ERROR:")) return body

            if (truncated[0]) body += TRUNCATED_MARK + "\n"
            if (body.isBlank() && exit != 0) {
                // 空结果 + 非 0 退出：这是失败，不是"没有日志"
                return "ERROR: exit=$exit stderr=${err.take(200)}"
            }
            body
        } catch (t: Throwable) {
            Log.e(TAG, "readLogcat failed", t)
            "ERROR: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    /** 有界读取 stderr，绝不让它把线程挂住 */
    private fun readBounded(stream: java.io.InputStream, maxChars: Int): String =
        runCatching {
            val buf = CharArray(maxChars)
            InputStreamReader(stream, "UTF-8").use { r ->
                var n = 0
                while (n < maxChars) {
                    val c = r.read()
                    if (c < 0) break
                    buf[n++] = c.toChar()
                }
                String(buf, 0, n)
            }
        }.getOrDefault("")

    private companion object {
        const val TAG = "PrivilegedLogcatSvc"
        /** 2：新增调用方 UID 校验（R-4） */
        const val INTERFACE_VERSION = 2
        const val DEBUG = false
        /** 全量模式单次最多读 2000 行（导航态 ~418 行/秒，2 秒一轮需 >=1200）。 */
        const val MAX_LINES = 2_000
        /** 单次回传字符上限：400k 字符 ≈ 800KB，留出 Binder 1MB 余量 */
        const val MAX_RETURN_CHARS = 400_000
        /** 单行上限：异常超长行不能吃掉整个预算 */
        const val MAX_LINE_CHARS = 8_192
        /** 截断标记：app 侧据此标记"本轮不完整"，与"日志为空"区分开 */
        const val TRUNCATED_MARK = "___CP_TRUNCATED___"
        const val MAX_STDERR_CHARS = 4_096
        const val WAIT_SECONDS = 10L
        const val WAIT_MILLIS = WAIT_SECONDS * 1000
        /** tag 只允许字母数字下划线点中划线，杜绝注入 */
        val SAFE_TAG = Regex("[A-Za-z0-9_.:-]+")
    }
}
