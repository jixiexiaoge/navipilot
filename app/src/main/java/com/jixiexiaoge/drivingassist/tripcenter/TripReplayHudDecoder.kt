@file:Suppress("MagicNumber")

package com.jixiexiaoge.drivingassist.tripcenter

import android.util.Log
import com.github.luben.zstd.ZstdInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * 车端日志（qlog/rlog）→ 回放 HUD 时间轴（2026-11-29）。
 *
 * ## 为什么手写 Cap'n Proto
 *
 * 车端 `replay-source/{seg}/qlog` 是 cereal 序列化的**裸 Cap'n Proto 帧流**（每帧自带段表），
 * 本仓库既没有 `.capnp` 也没有代码生成插件；为几十个字段引一套 codegen 不划算。
 * 这里只实现"读段表 + 解 Struct/List 指针 + 按偏移取标量"三件事，够用且无外部依赖。
 *
 * ## 读不懂就直接不显示（本轮最重要的设计）
 *
 * cereal 的 Event union 判别码与各结构体字段**随 openpilot 版本漂移**。实测：
 * - 车端/Carrot 系（设计稿口径）：`controlsState=6, carState=21, carControl=22, selfdriveState=128`
 * - openpilot master（2026-11 抓的 `cereal/log.capnp`）：`controlsState=7, carState=22, carControl=23, selfdriveState=130`，
 *   且 `lateralPlan` 已标 DEPRECATED、`qRoadEncodeIdx` 不在 cereal 里（应是车端自定义事件）。
 *
 * 所以**不能**把一套数字当真理：这里同时尝试多张表，用"解出来的样本像不像车"打分
 * （车速字段覆盖率/范围、挡位覆盖率），选得分最高的一张；都不过阈值就返回空轨道，
 * 让 HUD 保持关闭并在日志里写明尝试过哪几张表 —— 显示错的比不显示更糟。
 *
 * ## 边界
 *
 * - 解压上限 32MiB，段表最多 512 段；任何越界一律返回 null，绝不抛到调用方；
 * - 正在录制的最后一段可能被截断：保留已完整解析的前缀，不整段丢弃；
 * - 本文件**只读**：不写业务状态、不发 Binder。
 */
internal object TripReplayHudDecoder {

    private const val TAG = "TripHudDecoder"

    /** 解压后上限：qlog 实测 1.5~4MiB，32MiB 足够兜住异常数据 */
    private const val MAX_DECOMPRESSED_BYTES = 32 * 1024 * 1024
    private const val MAX_SEGMENT_COUNT = 512
    private const val MAX_POINTER_DEPTH = 8

    /** 输出采样步长：100ms（10Hz）。60s ≈ 600 点，足够 80ms 刷新 */
    private const val BUCKET_STEP_MS = 100L

    /** 视频默认 20fps，仅用于 `qRoadEncodeIdx` 帧号兜底换算 */
    private const val ROAD_FPS = 20.0

    /**
     * 一张"schema 世代"表：只记我们需要的 4 个 union 判别码。
     *
     * 名字会进日志 —— 现场拿到 qlog 时，"hud schema=xxx score=0.0" 这一行直接告诉
     * 我们该往哪一代对齐。
     */
    internal data class SchemaTable(
        val name: String,
        val controlsState: Int,
        val carState: Int,
        val carControl: Int,
        val selfdriveState: Int,
        /**
         * 视频硬件帧锚点事件。
         *
         * 2026-11-29 更正：Carrot 的 `cereal/log.capnp:2694` 是 **@90**（首版写的 88 是错的）；
         * 而 openpilot 的 cereal 里根本没有这个事件（属车端自定义），所以 master 表给 null，
         * 明确表示"这张表不试图读锚点" —— 没有锚点就走首帧兜底，不会去误读 @90 之外的别的结构。
         */
        val qRoadEncodeIdx: Int? = null,
        /** 变道状态。Carrot `log.capnp:2818` 是 **@64**（首版写的 63 会读到别的 union 分支）。 */
        val lateralPlan: Int? = null,
    )

    /** 候选表：车端 Carrot 优先，其次 openpilot master。 */
    private val SCHEMA_CANDIDATES = listOf(
        SchemaTable(
            "carrot",
            controlsState = 6, carState = 21, carControl = 22, selfdriveState = 128,
            qRoadEncodeIdx = 90, lateralPlan = 64,
        ),
        SchemaTable(
            "openpilot-master",
            controlsState = 7, carState = 22, carControl = 23, selfdriveState = 130,
            // master 的 lateralPlan 已标 DEPRECATED（@64 仍在原位），anchor 事件不存在
            qRoadEncodeIdx = null, lateralPlan = 64,
        ),
    )

    /** 只给单测：断言各世代的判别码，防止"改了表却没人发现"（2026-11-29）。 */
    internal fun schemas(): List<SchemaTable> = SCHEMA_CANDIDATES

    /** 打分阈值：低于它就当"这份日志我们读不懂"，返回空轨道 */
    private const val MIN_PLAUSIBLE_SCORE = 0.5

    private val GEAR_SHIFTER_NAMES = arrayOf(
        "unknown", "park", "drive", "neutral", "reverse",
        "sport", "low", "brake", "eco", "manumatic",
    )
    private val SELFDRIVE_STATES = arrayOf(
        "disabled", "preEnabled", "enabled", "softDisabling", "overriding",
    )
    private val LANE_CHANGE_STATES = arrayOf(
        "off", "preLaneChange", "laneChangeStarting", "laneChangeFinishing",
    )
    private val LANE_CHANGE_DIRS = arrayOf("none", "left", "right")

    // ---------------- 入口 ----------------

    fun decode(
        compressedOrRaw: ByteArray,
        segmentId: String,
        expectedSegmentIndex: Int? = null,
    ): TripHudTrack {
        if (compressedOrRaw.isEmpty()) return TripHudTrack(segmentId, emptyList())
        val raw = runCatching { decompressBestEffort(compressedOrRaw) }
            .getOrElse {
                Log.w(TAG, "解压失败，放弃本段 HUD：${it.message}")
                return TripHudTrack(segmentId, emptyList())
            }
        return decodeRaw(raw, segmentId, expectedSegmentIndex)
    }

    /**
     * 流式入口（2026-11-29）：`rlog` 兜底时省掉"整包读进内存再解压"的那一份。
     *
     * 以前是 `readBoundedBytes(24MB) → decompress(ByteArrayOutputStream 倍增到 32~64MB) → toByteArray(32MB)`，
     * 一次解码瞬时峰值接近 90~120MB；连续切段很容易 OOM。现在直接从响应流嗅探魔数并解压，
     * 堆上只留"解压结果"一份（外加分块缓冲），峰值降到 ~2×解压后大小。
     */
    fun decode(
        input: InputStream,
        segmentId: String,
        expectedSegmentIndex: Int? = null,
        maxBytes: Int = MAX_DECOMPRESSED_BYTES,
    ): TripHudTrack {
        val raw = runCatching { readAndDecompress(input, maxBytes) }
            .getOrElse {
                Log.w(TAG, "读取/解压日志失败：${it.message}")
                return TripHudTrack(segmentId, emptyList())
            }
        return decodeRaw(raw, segmentId, expectedSegmentIndex)
    }

    private fun decodeRaw(
        raw: ByteArray,
        segmentId: String,
        expectedSegmentIndex: Int?,
    ): TripHudTrack {
        if (raw.size < 16) return TripHudTrack(segmentId, emptyList())

        var best: TripHudTrack? = null
        var bestScore = 0.0
        var bestName = ""
        val tried = StringBuilder()
        for (table in SCHEMA_CANDIDATES) {
            val track = runCatching { parseCapnpEventStream(raw, segmentId, table, expectedSegmentIndex) }
                .getOrElse {
                    Log.w(TAG, "解析异常（schema=${table.name}）：${it.javaClass.simpleName}")
                    TripHudTrack(segmentId, emptyList())
                }
            val score = plausibility(track)
            tried.append(table.name).append('=').append(String.format(java.util.Locale.US, "%.2f", score)).append(' ')
            if (score > bestScore) {
                bestScore = score
                best = track
                bestName = table.name
            }
        }
        if (best == null || bestScore < MIN_PLAUSIBLE_SCORE) {
            Log.w(TAG, "HUD 日志不可识别（$tried），本段不显示四角状态")
            return TripHudTrack(segmentId, emptyList())
        }
        Log.i(
            TAG,
            "HUD 轨道就绪：schema=$bestName score=${String.format(java.util.Locale.US, "%.2f", bestScore)} " +
                "samples=${best.samples.size} 首帧=" + best.samples.firstOrNull()?.let {
                    "t=${it.timeMs}ms v=${it.speedKph} gear=${it.gear} steer=${it.steeringAngleDeg}"
                },
        )
        return best
    }

    /**
     * "像不像车"打分 —— 这是唯一能挡出"schema 对不上却硬解出一堆垃圾"的闸。
     *
     * 判据刻意用**互相独立**的几个事实：车速字段覆盖率高（说明 carState 被正确识别）、
     * 速度在物理范围内（说明偏移没错位）、挡位能解出来（说明同一结构体的其它字段也对）。
     */
    internal fun plausibility(track: TripHudTrack): Double {
        val samples = track.samples
        if (samples.size < 10) return 0.0
        val withSpeed = samples.count { it.speedKph != null }
        val speedRatio = withSpeed.toDouble() / samples.size
        val speeds = samples.mapNotNull { it.speedKph }
        val inRange = speeds.all { it in 0f..250f }
        if (!inRange) return 0.0
        val gearRatio = samples.count { it.gear != null }.toDouble() / samples.size
        return speedRatio * 0.6 + gearRatio * 0.4
    }

    // ---------------- 解压 ----------------

    /**
     * 从响应流直接读：嗅探 4 字节魔数 → 需要时包一层解压流 → 分块读到上限。
     *
     * 分块而不是 `ByteArrayOutputStream`：后者扩容是倍增，32MB 数据会先长到 64MB
     * 再拷一份 32MB；分块列表只多一次"精确大小"的拼接，峰值可控。
     * 解压尾部截断（正在录制的那段）会在 `read` 抛出，这里吞掉并保留已读前缀。
     */
    private fun readAndDecompress(input: InputStream, maxBytes: Int): ByteArray {
        val buffered = java.io.BufferedInputStream(input, 64 * 1024)
        buffered.mark(4)
        val head = ByteArray(4)
        var headLen = 0
        while (headLen < 4) {
            val n = buffered.read(head, headLen, 4 - headLen)
            if (n <= 0) break
            headLen += n
        }
        buffered.reset()

        val isZstd = headLen == 4 && (head[0].toInt() and 0xFF) == 0x28 &&
            (head[1].toInt() and 0xFF) == 0xB5 && (head[2].toInt() and 0xFF) == 0x2F &&
            (head[3].toInt() and 0xFF) == 0xFD
        val isBzip2 = headLen >= 3 && (head[0].toInt() and 0xFF) == 0x42 &&
            (head[1].toInt() and 0xFF) == 0x5A && (head[2].toInt() and 0xFF) == 0x68
        val stream: InputStream = when {
            isZstd -> ZstdInputStream(buffered).apply { setContinuous(true) }
            isBzip2 -> BZip2CompressorInputStream(buffered, true)
            else -> buffered
        }
        stream.use { return readChunked(it, maxBytes) }
    }

    private fun readChunked(stream: InputStream, maxBytes: Int): ByteArray {
        val chunks = ArrayList<ByteArray>(8)
        var total = 0
        val buf = ByteArray(64 * 1024)
        try {
            while (total < maxBytes) {
                val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                chunks.add(buf.copyOf(n))
                total += n
            }
        } catch (_: Throwable) {
            // 截断/损坏：保留已解出的完整前缀
        }
        if (chunks.isEmpty()) return ByteArray(0)
        if (chunks.size == 1) return chunks[0]
        val out = ByteArray(total)
        var offset = 0
        for (chunk in chunks) {
            System.arraycopy(chunk, 0, out, offset, chunk.size)
            offset += chunk.size
        }
        return out
    }

    /**
     * 内存内解压（单测与"已经有整包字节"的场景用）。
     *
     * 生产路径走 [decode] 的流式重载，不再经过这里 —— 但保留它，是因为
     * "解压截断前缀"这类行为最适合用字节数组直接断言。
     */
    internal fun decompressBestEffort(input: ByteArray): ByteArray {
        val b0 = input[0].toInt() and 0xFF
        val b1 = input.getOrNull(1)?.toInt()?.and(0xFF) ?: -1
        val b2 = input.getOrNull(2)?.toInt()?.and(0xFF) ?: -1
        val b3 = input.getOrNull(3)?.toInt()?.and(0xFF) ?: -1

        val isZstd = b0 == 0x28 && b1 == 0xB5 && b2 == 0x2F && b3 == 0xFD
        val isBzip2 = b0 == 0x42 && b1 == 0x5A && b2 == 0x68
        if (!isZstd && !isBzip2) {
            return if (input.size <= MAX_DECOMPRESSED_BYTES) input else input.copyOf(MAX_DECOMPRESSED_BYTES)
        }
        val stream: InputStream = if (isZstd) {
            ZstdInputStream(ByteArrayInputStream(input)).apply { setContinuous(true) }
        } else {
            BZip2CompressorInputStream(ByteArrayInputStream(input), true)
        }
        stream.use { return readChunked(it, MAX_DECOMPRESSED_BYTES) }
    }

    // ---------------- Cap'n Proto 扫描 ----------------

    private data class EncodeAnchor(
        val logMonoNs: Long,
        val videoTimeMs: Long,
    )

    private class RunningHudState {
        var hasAnyState = false
        var speedKph: Float? = null
        var carCruiseKph: Float? = null
        var ctrlCruiseKph: Float? = null
        var gear: String? = null
        var gearStep: Int? = null
        var aEgo: Float? = null
        var gas: Float? = null
        var gasPressed: Boolean = false
        var brake: Float? = null
        var brakePressed: Boolean = false
        var brakeLights: Boolean = false
        var brakeHold: Boolean = false
        var leftBlinker: Boolean = false
        var rightBlinker: Boolean = false
        var leftBlindspot: Boolean = false
        var rightBlindspot: Boolean = false
        var steeringAngleDeg: Float? = null
        var steeringPressed: Boolean = false

        var hasSelfdriveState = false
        var pilotState: String = "disabled"
        var sdEnabled: Boolean = false
        var sdActive: Boolean = false
        var ctrlEnabled: Boolean = false
        var latActive: Boolean = false
        var longActive: Boolean = false
        var experimentalMode: Boolean = false
        var laneChangeText: String? = null
        var alertText: String? = null

        fun snapshot(logMonoNs: Long): RawTimedSample? {
            if (!hasAnyState) return null
            val enabled = if (hasSelfdriveState) sdEnabled else ctrlEnabled
            val active = if (hasSelfdriveState) sdActive else (ctrlEnabled && (latActive || longActive))
            val stateLabel = if (hasSelfdriveState) {
                pilotState
            } else if (enabled) {
                "enabled"
            } else {
                "disabled"
            }
            return RawTimedSample(
                logMonoNs = logMonoNs,
                sample = TripHudSample(
                    timeMs = 0L,
                    speedKph = speedKph,
                    cruiseKph = carCruiseKph ?: ctrlCruiseKph,
                    gear = gear,
                    gearStep = if (gear == "D") gearStep else null,
                    aEgo = aEgo,
                    gas = gas,
                    gasPressed = gasPressed,
                    brake = brake,
                    brakePressed = brakePressed,
                    brakeLights = brakeLights,
                    brakeHold = brakeHold,
                    leftBlinker = leftBlinker,
                    rightBlinker = rightBlinker,
                    leftBlindspot = leftBlindspot,
                    rightBlindspot = rightBlindspot,
                    steeringAngleDeg = steeringAngleDeg,
                    steeringPressed = steeringPressed,
                    pilotState = stateLabel,
                    enabled = enabled,
                    active = active,
                    latActive = latActive,
                    longActive = longActive,
                    experimentalMode = experimentalMode,
                    laneChangeText = laneChangeText,
                    alertText = alertText,
                ),
            )
        }
    }

    private data class RawTimedSample(val logMonoNs: Long, val sample: TripHudSample)

    private fun parseCapnpEventStream(
        bytes: ByteArray,
        segmentId: String,
        table: SchemaTable,
        expectedSegmentIndex: Int?,
    ): TripHudTrack {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val limit = bytes.size
        var cursor = 0

        var firstEventMonoNs: Long? = null
        var lastEventMonoNs = 0L
        var totalEvents = 0
        var brokeEarly = false
        val anchors = ArrayList<EncodeAnchor>(1300)
        val timedSamples = ArrayList<RawTimedSample>(700)
        var lastSampledMonoNs = Long.MIN_VALUE
        val state = RunningHudState()
        var localFrameOrdinal = 0

        while (cursor + 8 <= limit) {
            val frameLen = framedMessageByteLength(buf, cursor, limit)
            if (frameLen == null || frameLen <= 0 || cursor + frameLen > limit) {
                brokeEarly = true
                break
            }
            totalEvents++

            parseSingleEvent(
                buf = buf,
                frameStart = cursor,
                frameLen = frameLen,
                table = table,
                expectedSegmentIndex = expectedSegmentIndex,
                state = state,
                onEventMono = { monoNs ->
                    if (firstEventMonoNs == null && monoNs > 0L) firstEventMonoNs = monoNs
                    if (monoNs > lastEventMonoNs) lastEventMonoNs = monoNs
                },
                onEncodeAnchor = { monoNs, segmentFrameId ->
                    val frameIdx = if (segmentFrameId in 0..20_000) segmentFrameId else localFrameOrdinal
                    localFrameOrdinal++
                    anchors.add(EncodeAnchor(monoNs, ((frameIdx.toDouble() / ROAD_FPS) * 1000.0).toLong()))
                },
                onStateUpdated = { monoNs ->
                    // 仅按正向前进 >= 100ms 节流；若日志乱序出现更早时间戳，不让异常大时间戳锁死后续采样
                    val delta = monoNs - lastSampledMonoNs
                    if (lastSampledMonoNs == Long.MIN_VALUE || delta >= BUCKET_STEP_MS * 1_000_000L || delta < -1_000_000_000L) {
                        state.snapshot(monoNs)?.let {
                            timedSamples.add(it)
                            if (lastSampledMonoNs == Long.MIN_VALUE || monoNs > lastSampledMonoNs) {
                                lastSampledMonoNs = monoNs
                            }
                        }
                    }
                },
            )
            cursor += frameLen
        }

        if (timedSamples.isEmpty()) return TripHudTrack(segmentId, emptyList())
        val sortedSamples = timedSamples.sortedBy { it.logMonoNs }
        val sampleOriginNs = sortedSamples.first().logMonoNs
        val mapped = mapSamplesToVideoTimeline(
            sortedSamples,
            anchors,
            sampleOriginNs,
        )
        Log.w(
            "TripHudDiag",
            "schema=${table.name} seg=$segmentId raw=${bytes.size}B cursor=$cursor/$limit broke=$brokeEarly " +
                "events=$totalEvents anchors=${anchors.size} rawSamples=${timedSamples.size} " +
                "mapped=${mapped.size} range=${mapped.firstOrNull()?.timeMs}..${mapped.lastOrNull()?.timeMs}ms",
        )
        return TripHudTrack(segmentId = segmentId, samples = mapped)
    }

    /**
     * 单调时间 → 视频毫秒。
     *
     * 有 `qRoadEncodeIdx` 锚点就按锚点插值（能吃掉相机启动偏移与掉帧漂移）；
     * 没有就退回"首个 Event 为 0ms"—— 后者对不上绝对进度，但至少顺序与间距是对的。
     */
    private fun mapSamplesToVideoTimeline(
        raw: List<RawTimedSample>,
        anchors: List<EncodeAnchor>,
        fallbackOriginNs: Long,
    ): List<TripHudSample> {
        val sorted = anchors.sortedBy { it.logMonoNs }
        val sampleSpanMs = if (raw.size >= 2) {
            (raw.last().logMonoNs - raw.first().logMonoNs) / 1_000_000L
        } else {
            0L
        }
        val anchorSpanMs = if (sorted.size >= 2) {
            sorted.last().videoTimeMs - sorted.first().videoTimeMs
        } else {
            0L
        }
        // 锚点跨度必须与真实物理时间跨度匹配（防止残缺/错位锚点把 60s 压扁成几秒）
        val useAnchors = sorted.size >= 2 &&
            anchorSpanMs >= 5_000L &&
            (sampleSpanMs <= 0L || anchorSpanMs * 2 >= sampleSpanMs)
        val bucketed = LinkedHashMap<Long, TripHudSample>(raw.size)
        for (entry in raw) {
            val videoMs = if (useAnchors) {
                interpolateVideoMs(entry.logMonoNs, sorted)
            } else {
                (entry.logMonoNs - fallbackOriginNs) / 1_000_000L
            }
            if (videoMs < -500L || videoMs > 180_000L) continue
            val clamped = videoMs.coerceAtLeast(0L)
            bucketed[(clamped / BUCKET_STEP_MS) * BUCKET_STEP_MS] = entry.sample.copy(timeMs = clamped)
        }
        return bucketed.values.sortedBy { it.timeMs }
    }

    private fun interpolateVideoMs(monoNs: Long, anchors: List<EncodeAnchor>): Long {
        val first = anchors.first()
        if (monoNs <= first.logMonoNs) return first.videoTimeMs - (first.logMonoNs - monoNs) / 1_000_000L
        val last = anchors.last()
        if (monoNs >= last.logMonoNs) return last.videoTimeMs + (monoNs - last.logMonoNs) / 1_000_000L

        var low = 0
        var high = anchors.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            val midNs = anchors[mid].logMonoNs
            when {
                midNs == monoNs -> return anchors[mid].videoTimeMs
                midNs < monoNs -> low = mid + 1
                else -> high = mid - 1
            }
        }
        val left = anchors[high.coerceAtLeast(0)]
        val right = anchors[low.coerceAtMost(anchors.lastIndex)]
        val span = (right.logMonoNs - left.logMonoNs).coerceAtLeast(1L)
        val ratio = (monoNs - left.logMonoNs).toDouble() / span.toDouble()
        return left.videoTimeMs + ((right.videoTimeMs - left.videoTimeMs) * ratio).toLong()
    }

    // ---------------- 单条 Event ----------------

    private inline fun parseSingleEvent(
        buf: ByteBuffer,
        frameStart: Int,
        frameLen: Int,
        table: SchemaTable,
        expectedSegmentIndex: Int?,
        state: RunningHudState,
        onEventMono: (Long) -> Unit,
        onEncodeAnchor: (monoNs: Long, segmentFrameId: Int) -> Unit,
        onStateUpdated: (Long) -> Unit,
    ) {
        val message = buildSegments(buf, frameStart, frameLen) ?: return
        val eventRef = readStructPointer(message, segmentIndex = 0, wordOffset = 0, depth = 0) ?: return
        if (eventRef.dataWords < 2) return

        val logMonoNs = readInt64(message, eventRef, slotIndex = 0)
        if (logMonoNs <= 0L) return
        onEventMono(logMonoNs)

        val discriminant = readUInt16(message, eventRef, slotIndex = 4)
        val isState = discriminant == table.carState || discriminant == table.selfdriveState ||
            discriminant == table.carControl || discriminant == table.controlsState
        val isAnchor = table.qRoadEncodeIdx != null && discriminant == table.qRoadEncodeIdx
        val isLateral = table.lateralPlan != null && discriminant == table.lateralPlan
        if (!isState && !isAnchor && !isLateral) {
            // 绝大多数帧与我们无关：直接返回，零对象分配
            return
        }

        val payload = readStructSlot(message, eventRef, slotIndex = 0) ?: return
        when (discriminant) {
            table.qRoadEncodeIdx -> {
                val segNum = readInt32(message, payload, slotIndex = 3)
                if (expectedSegmentIndex != null && segNum >= 0 && segNum != expectedSegmentIndex) return
                onEncodeAnchor(logMonoNs, readUInt32(message, payload, slotIndex = 4).toInt())
            }
            table.carState -> {
                decodeCarState(message, payload, state)
                onStateUpdated(logMonoNs)
            }
            table.selfdriveState -> {
                decodeSelfdriveState(message, payload, state)
                onStateUpdated(logMonoNs)
            }
            table.carControl -> {
                state.hasAnyState = true
                state.latActive = readBool(message, payload, bitOffset = 2)
                state.longActive = readBool(message, payload, bitOffset = 3)
                onStateUpdated(logMonoNs)
            }
            table.controlsState -> {
                state.hasAnyState = true
                state.ctrlEnabled = readBool(message, payload, bitOffset = 704)
                state.ctrlCruiseKph = readFloat32(message, payload, slotIndex = 46)
                    .takeIf { it.isFinite() && it in 0.1f..249f }
                onStateUpdated(logMonoNs)
            }
            table.lateralPlan -> {
                val lcState = LANE_CHANGE_STATES.getOrElse(readUInt16(message, payload, slotIndex = 16)) { "off" }
                val lcDir = LANE_CHANGE_DIRS.getOrElse(readUInt16(message, payload, slotIndex = 17)) { "none" }
                state.laneChangeText = formatLaneChange(lcState, lcDir)
                onStateUpdated(logMonoNs)
            }
        }
    }

    private fun decodeCarState(msg: CapnpMessage, ref: StructRef, state: RunningHudState) {
        state.hasAnyState = true
        val vEgo = readFloat32(msg, ref, slotIndex = 0)
        val vEgoCluster = readFloat32(msg, ref, slotIndex = 14)
        // 仪表车速优先：部分车型不填 vEgoCluster（恒 0），此时回退物理车速
        val chosenMs = when {
            vEgoCluster.isFinite() && vEgoCluster in 0.05f..100f -> vEgoCluster
            vEgo.isFinite() && vEgo in -10f..100f -> abs(vEgo).let { if (it < 0.03f) 0f else it }
            else -> null
        }
        state.speedKph = chosenMs?.times(3.6f)

        state.carCruiseKph = readFloat32(msg, ref, slotIndex = 19).takeIf { it.isFinite() && it in 0.1f..249f }

        state.gear = when (GEAR_SHIFTER_NAMES.getOrElse(readUInt16(msg, ref, slotIndex = 5)) { "unknown" }) {
            "park" -> "P"
            "reverse" -> "R"
            "neutral" -> "N"
            "drive" -> "D"
            "sport" -> "S"
            "low" -> "L"
            "brake" -> "B"
            "eco" -> "E"
            "manumatic" -> "M"
            else -> null
        }
        state.gearStep = readInt16(msg, ref, slotIndex = 45).toInt().takeIf { it in 1..12 }

        state.aEgo = readFloat32(msg, ref, slotIndex = 7).takeIf { it.isFinite() && it in -20f..20f }

        state.gas = readFloat32(msg, ref, slotIndex = 1)
            .takeIf { it.isFinite() && it > 0.005f && it <= 1.5f }?.coerceIn(0f, 1f)
        state.gasPressed = readBool(msg, ref, bitOffset = 64)

        state.brake = readFloat32(msg, ref, slotIndex = 3)
            .takeIf { it.isFinite() && it > 0.005f && it <= 1.5f }?.coerceIn(0f, 1f)
        state.brakePressed = readBool(msg, ref, bitOffset = 65)
        state.steeringPressed = readBool(msg, ref, bitOffset = 66)
        state.brakeLights = readBool(msg, ref, bitOffset = 68)
        state.leftBlinker = readBool(msg, ref, bitOffset = 69)
        state.rightBlinker = readBool(msg, ref, bitOffset = 70)
        state.leftBlindspot = readBool(msg, ref, bitOffset = 352)
        state.rightBlindspot = readBool(msg, ref, bitOffset = 353)

        val brakeHoldActive = readBool(msg, ref, bitOffset = 356)
        val softHoldActive = readInt16(msg, ref, slotIndex = 42).toInt()
        state.brakeHold = brakeHoldActive || softHoldActive > 0

        state.steeringAngleDeg = readFloat32(msg, ref, slotIndex = 4)
            .takeIf { it.isFinite() && it in -1080f..1080f }
    }

    private fun decodeSelfdriveState(msg: CapnpMessage, ref: StructRef, state: RunningHudState) {
        state.hasAnyState = true
        state.hasSelfdriveState = true
        state.pilotState = SELFDRIVE_STATES.getOrElse(readUInt16(msg, ref, slotIndex = 0)) { "disabled" }
        state.sdEnabled = readBool(msg, ref, bitOffset = 16)
        state.sdActive = readBool(msg, ref, bitOffset = 17)
        state.experimentalMode = readBool(msg, ref, bitOffset = 19)
        val first = readTextSlot(msg, ref, slotIndex = 0)?.trim().orEmpty()
        val second = readTextSlot(msg, ref, slotIndex = 1)?.trim().orEmpty()
        state.alertText = listOf(first, second).filter { it.isNotEmpty() }
            .joinToString(" · ").takeIf { it.isNotEmpty() }?.take(64)
    }

    private fun formatLaneChange(lcState: String, lcDir: String): String? {
        if (lcState == "off") return null
        val dir = when (lcDir) {
            "left" -> "向左"
            "right" -> "向右"
            else -> ""
        }
        return when (lcState) {
            "preLaneChange" -> "${dir}准备变道"
            "laneChangeStarting" -> "${dir}变道中"
            "laneChangeFinishing" -> "${dir}变道收尾"
            else -> null
        }
    }

    // ---------------- 指针原语 ----------------

    private class SegmentSlice(val startByte: Int, val byteLen: Int) {
        val wordCount: Int get() = byteLen ushr 3
    }

    private class CapnpMessage(val buf: ByteBuffer, val segments: Array<SegmentSlice>)

    private class StructRef(
        val segmentIndex: Int,
        val dataByteOffset: Int,
        val dataWords: Int,
        val pointerCount: Int,
    )

    /**
     * 一帧 = `[segCount-1 : u32] [segWords...] [pad?] [seg0][seg1]...`
     * 偶数段时表尾补 4 字节，保证段数据从 8 字节边界开始。
     */
    internal fun framedMessageByteLength(buf: ByteBuffer, offset: Int, limit: Int): Int? {
        if (offset + 8 > limit) return null
        val segCount = ((buf.getInt(offset).toLong() and 0xFFFF_FFFFL) + 1L)
        if (segCount !in 1L..MAX_SEGMENT_COUNT.toLong()) return null
        val count = segCount.toInt()
        val padding = if (count % 2 == 0) 4 else 0
        val tableBytes = 4 + count * 4 + padding
        if (offset + tableBytes > limit) return null

        var totalWords = 0L
        for (i in 0 until count) {
            totalWords += buf.getInt(offset + 4 + i * 4).toLong() and 0xFFFF_FFFFL
            if (totalWords > MAX_DECOMPRESSED_BYTES / 8) return null
        }
        val totalBytes = tableBytes.toLong() + totalWords * 8L
        if (totalBytes > Int.MAX_VALUE) return null
        /*
         * 帧头声称的长度必须**真的可读**：调用方传进来的 [limit] 就是可读上界。
         * 少了这一步，"最后半帧"会被当成完整帧交给 buildSegments，越界读整段日志。
         */
        if (offset + totalBytes > limit) return null
        return totalBytes.toInt()
    }

    private fun buildSegments(buf: ByteBuffer, frameStart: Int, frameLen: Int): CapnpMessage? {
        val frameEnd = frameStart + frameLen
        if (frameStart + 8 > frameEnd) return null
        val count = ((buf.getInt(frameStart).toLong() and 0xFFFF_FFFFL) + 1L).toInt()
        if (count !in 1..MAX_SEGMENT_COUNT) return null
        val padding = if (count % 2 == 0) 4 else 0
        var bodyCursor = frameStart + 4 + count * 4 + padding
        if (bodyCursor > frameEnd) return null

        val slices = Array(count) { idx ->
            // 声明值本身是 u32：先按 Long 算，再和剩余可读字节比 —— 用 Int 乘 8 会溢出成负数绕过检查
            val words = buf.getInt(frameStart + 4 + idx * 4).toLong() and 0xFFFF_FFFFL
            val byteLen = words * 8L
            if (bodyCursor.toLong() + byteLen > frameEnd.toLong()) return null
            val slice = SegmentSlice(bodyCursor, byteLen.toInt())
            bodyCursor += byteLen.toInt()
            slice
        }
        return CapnpMessage(buf, slices)
    }

    private fun readStructSlot(msg: CapnpMessage, parent: StructRef, slotIndex: Int): StructRef? {
        if (slotIndex !in 0 until parent.pointerCount) return null
        val pointerWord = (parent.dataByteOffset ushr 3) + parent.dataWords + slotIndex
        return readStructPointer(msg, parent.segmentIndex, pointerWord, depth = 0)
    }

    private fun readStructPointer(
        msg: CapnpMessage,
        segmentIndex: Int,
        wordOffset: Int,
        depth: Int,
    ): StructRef? {
        if (depth > MAX_POINTER_DEPTH) return null
        val seg = msg.segments.getOrNull(segmentIndex) ?: return null
        if (wordOffset !in 0 until seg.wordCount) return null
        val absPos = seg.startByte + wordOffset * 8
        val lo = msg.buf.getInt(absPos)
        val hi = msg.buf.getInt(absPos + 4)
        if (lo == 0 && hi == 0) return null

        return when (lo and 0x3) {
            0 -> {
                val relWords = lo shr 2   // 算术右移：保留 30 位有符号偏移
                val dataWords = hi and 0xFFFF
                val ptrCount = hi ushr 16
                val targetWord = wordOffset + 1 + relWords
                if (targetWord < 0 || targetWord + dataWords + ptrCount > seg.wordCount) {
                    null
                } else {
                    StructRef(segmentIndex, targetWord * 8, dataWords, ptrCount)
                }
            }
            2 -> {
                // Far pointer：pad 指向真正的目标；double-far 时 pad 里放的是 far + tag 两词
                val isDoubleFar = ((lo ushr 2) and 0x1) != 0
                val padWord = lo ushr 3
                val padSeg = hi
                if (!isDoubleFar) {
                    readStructPointer(msg, padSeg, padWord, depth + 1)
                } else {
                    val pad = msg.segments.getOrNull(padSeg) ?: return null
                    if (padWord < 0 || padWord + 1 >= pad.wordCount) return null
                    val padPos = pad.startByte + padWord * 8
                    val farLo = msg.buf.getInt(padPos)
                    val farHi = msg.buf.getInt(padPos + 4)
                    val tagLo = msg.buf.getInt(padPos + 8)
                    val tagHi = msg.buf.getInt(padPos + 12)
                    if ((farLo and 0x3) != 2 || (tagLo and 0x3) != 0) return null
                    val contentSeg = msg.segments.getOrNull(farHi) ?: return null
                    val contentWord = farLo ushr 3
                    val dataWords = tagHi and 0xFFFF
                    val ptrCount = tagHi ushr 16
                    if (contentWord < 0 || contentWord + dataWords + ptrCount > contentSeg.wordCount) {
                        null
                    } else {
                        StructRef(farHi, contentWord * 8, dataWords, ptrCount)
                    }
                }
            }
            else -> null
        }
    }

    private fun readTextSlot(msg: CapnpMessage, parent: StructRef, slotIndex: Int): String? {
        if (slotIndex !in 0 until parent.pointerCount) return null
        val pointerWord = (parent.dataByteOffset ushr 3) + parent.dataWords + slotIndex
        return readTextPointer(msg, parent.segmentIndex, pointerWord, depth = 0)
    }

    private fun readTextPointer(
        msg: CapnpMessage,
        segmentIndex: Int,
        wordOffset: Int,
        depth: Int,
    ): String? {
        if (depth > MAX_POINTER_DEPTH) return null
        val seg = msg.segments.getOrNull(segmentIndex) ?: return null
        if (wordOffset !in 0 until seg.wordCount) return null
        val absPos = seg.startByte + wordOffset * 8
        val lo = msg.buf.getInt(absPos)
        val hi = msg.buf.getInt(absPos + 4)
        if (lo == 0 && hi == 0) return null

        return when (lo and 0x3) {
            1 -> {
                // Text = List(UInt8)：elementSize 码 2、尾部以 NUL 结尾（不计入长度）
                if ((hi and 0x7) != 2) return null
                val count = hi ushr 3
                // 同一类溢出：`(wordOffset+1+rel) * 8` 在极端指针下会溢出成负数
                val relativeBytes = (wordOffset.toLong() + 1L + (lo shr 2).toLong()) * 8L
                if (count <= 0 || relativeBytes < 0L || relativeBytes + count > seg.byteLen.toLong()) return null
                val targetByte = relativeBytes.toInt()
                val last = msg.buf.get(seg.startByte + targetByte + count - 1)
                val len = if (last == 0.toByte()) count - 1 else count
                if (len <= 0) return ""
                val bytes = ByteArray(len)
                val dup = msg.buf.duplicate()
                dup.position(seg.startByte + targetByte)
                dup.get(bytes, 0, len)
                String(bytes, Charsets.UTF_8)
            }
            2 -> {
                if (((lo ushr 2) and 0x1) != 0) return null
                readTextPointer(msg, hi, lo ushr 3, depth + 1)
            }
            else -> null
        }
    }

    private fun readBool(msg: CapnpMessage, ref: StructRef, bitOffset: Int): Boolean {
        val byteIndex = bitOffset ushr 3
        if (byteIndex < 0 || byteIndex >= ref.dataWords * 8) return false
        val seg = msg.segments[ref.segmentIndex]
        val absByte = seg.startByte + ref.dataByteOffset + byteIndex
        if (absByte >= seg.startByte + seg.byteLen) return false
        val v = msg.buf.get(absByte).toInt() and 0xFF
        return ((v ushr (bitOffset and 7)) and 1) != 0
    }

    private fun readInt16(msg: CapnpMessage, ref: StructRef, slotIndex: Int): Short {
        val local = slotIndex * 2
        if (local < 0 || local + 2 > ref.dataWords * 8) return 0
        val seg = msg.segments[ref.segmentIndex]
        return msg.buf.getShort(seg.startByte + ref.dataByteOffset + local)
    }

    private fun readUInt16(msg: CapnpMessage, ref: StructRef, slotIndex: Int): Int =
        readInt16(msg, ref, slotIndex).toInt() and 0xFFFF

    private fun readInt32(msg: CapnpMessage, ref: StructRef, slotIndex: Int): Int {
        val local = slotIndex * 4
        if (local < 0 || local + 4 > ref.dataWords * 8) return 0
        val seg = msg.segments[ref.segmentIndex]
        return msg.buf.getInt(seg.startByte + ref.dataByteOffset + local)
    }

    private fun readUInt32(msg: CapnpMessage, ref: StructRef, slotIndex: Int): Long =
        readInt32(msg, ref, slotIndex).toLong() and 0xFFFF_FFFFL

    private fun readInt64(msg: CapnpMessage, ref: StructRef, slotIndex: Int): Long {
        val local = slotIndex * 8
        if (local < 0 || local + 8 > ref.dataWords * 8) return 0L
        val seg = msg.segments[ref.segmentIndex]
        return msg.buf.getLong(seg.startByte + ref.dataByteOffset + local)
    }

    private fun readFloat32(msg: CapnpMessage, ref: StructRef, slotIndex: Int): Float {
        val local = slotIndex * 4
        if (local < 0 || local + 4 > ref.dataWords * 8) return 0f
        val seg = msg.segments[ref.segmentIndex]
        return msg.buf.getFloat(seg.startByte + ref.dataByteOffset + local)
    }
}
