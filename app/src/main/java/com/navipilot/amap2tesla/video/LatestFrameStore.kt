package com.navipilot.amap2tesla.video

/**
 * 最新一帧的单一位置 + 序列号。
 *
 * [clock] 可注入是为了让 `awaitAfter` 的超时语义能在 JVM 单测里被确定性地验证：
 * JVM 单测里 `android.os.SystemClock` 被桩成常量 0，超时分支永远走不到，
 * "超时不能回旧帧"这条最关键的回归就测不出来。默认值即生产行为，不受影响。
 */
class LatestFrameStore(
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private var frame: ByteArray? = null
    private var sequence = 0L
    private var latestFrameAt = 0L
    private var fpsWindowStartedAt = clock()
    private var fpsWindowFrames = 0
    private var encodedFps = 0f

    @Synchronized
    fun publish(bytes: ByteArray) {
        val now = clock()
        frame = bytes
        sequence++
        latestFrameAt = now
        fpsWindowFrames++
        val windowMillis = now - fpsWindowStartedAt
        if (windowMillis >= 1_000L) {
            encodedFps = fpsWindowFrames * 1_000f / windowMillis
            fpsWindowStartedAt = now
            fpsWindowFrames = 0
        }
        (this as java.lang.Object).notifyAll()
    }

    @Synchronized
    fun clear() {
        frame = null
        latestFrameAt = 0L
        fpsWindowStartedAt = clock()
        fpsWindowFrames = 0
        encodedFps = 0f
    }

    @Synchronized
    fun snapshot(): Snapshot? = frame?.let { Snapshot(sequence, it) }

    /**
     * 等待「比 previousSequence 更新」的一帧；**超时就返回 null**。
     *
     * 注意：这里必须用循环 + 实际等待时长累计，不能只 wait 一次：
     *  - `frame == null`（服务刚起 / installDisplay 里 clear 之后）时必须也进入等待，
     *    否则调用方 `?: continue` 会变成无退避的紧循环，打满一个 CPU 核；
     *  - `wait` 会被 publish 的 notifyAll 提前唤醒（虚假唤醒），需要重新判条件。
     *
     * `clear()` 刻意**不**重置 sequence：一旦重置，已连接的 MJPEG 客户端持有的
     * previousSequence 会永远大于新 sequence，从此再也取不到新帧。
     *
     * ## 为什么循环退出后还要再判一次条件
     *
     * 10.2.6：原来循环退出直接 `return Snapshot(sequence, frame)`，**超时分支没有复核条件**，
     * 于是「编码器已停止出帧」时调用方每 5 秒拿到一次**旧帧**，并原样重新打包推送 ——
     * 车机端表现是画面冻结但连接状态"正常"，比黑屏更难判断。
     * 这里返回 null 让调用方退避重试；同文件 [LatestPcmStore] 一直是这个语义，此处对齐。
     */
    @Synchronized
    fun awaitAfter(previousSequence: Long, timeoutMillis: Long): Snapshot? {
        /*
         * 用**绝对截止时刻**而不是「剩余毫秒累加」：伪唤醒会提前返回，累加法在
         * 一次虚假唤醒后就可能把 slice 算成 0 而立刻退出（表现成"刚进来就超时"）。
         */
        val deadlineAt = clock() + timeoutMillis
        while (frame == null || sequence <= previousSequence) {
            val slice = deadlineAt - clock()
            if (slice <= 0L) break
            (this as java.lang.Object).wait(slice)
        }
        val current = frame
        // 退出循环只可能是「等到新帧」或「超时/被中断」——后者一律返回 null，绝不回旧帧
        if (current == null || sequence <= previousSequence) return null
        return Snapshot(sequence, current)
    }

    @Synchronized
    fun metrics(): Metrics {
        val now = clock()
        val age = if (frame == null) -1L else now - latestFrameAt
        return Metrics(
            sequence = sequence,
            encodedFps = if (age in 0L..1_000L) encodedFps else 0f,
            frameAgeMillis = age
        )
    }

    data class Snapshot(val sequence: Long, val bytes: ByteArray)

    data class Metrics(
        val sequence: Long,
        val encodedFps: Float,
        val frameAgeMillis: Long
    )
}
