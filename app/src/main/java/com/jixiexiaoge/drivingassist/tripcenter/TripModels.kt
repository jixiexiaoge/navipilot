package com.jixiexiaoge.drivingassist.tripcenter

/**
 * 行程中心的纯数据模型（2026-11-27）。
 *
 * ## 为什么全部字段都可空
 *
 * 车端 `/api/dashcam/…` 的字段**没有一份本地可核对的 schema**（carrot 源码不在本机）。
 * 这里按"能取到就取，取不到留 null"的宽松策略建模：
 * - UI 遇到 null 显示 `--`，**绝不补 0**（0 会被读成"确实是 0"，比不知道更糟）；
 * - 字段名与单位在 [com.jixiexiaoge.drivingassist.tripcenter.ReportAdapter] 里收口，
 *   真机第一次验证后只改那一处。
 *
 * ## 为什么保留"原文"字段
 *
 * `atText` / `startAtLabel` / `manualGasText` 这类是**车端原样字符串**（时钟、日期、
 * MM:SS）。解析成时间戳只是"顺手做的"，原文必须留着 —— 报告明确要求不硬转时间轴，
 * 一旦解析口径错了，至少还能把原文摆给用户看。
 */

/** 一条行程（车端叫 route）。 */
internal data class TripRoute(
    val routeId: String,
    /** 车端原始日期/时刻字符串，原样展示 */
    val startAtLabel: String?,
    /** 解析出来的时刻；解析不出来就是 null，UI 退回展示 [startAtLabel] */
    val startAtMs: Long?,
    /** 行程结束时刻（毫秒）；车端 `routeEndEpoch`。null = 车端没给 */
    val endAtMs: Long? = null,
    val durationMs: Long?,
    val distanceM: Double?,
    val segmentCount: Int?,
    /** 列表里代表这条行程的分段（有就用来取缩略图/试播） */
    val coverSegmentId: String?,
)

/** 一条分段（车端叫 segment）：一行视频 + 一份日志。 */
internal data class TripSegment(
    val segmentId: String,
    val routeId: String?,
    /** 段起始时刻（毫秒）；来自车端 `segmentTimes[id].startEpoch` */
    val startAtMs: Long?,
    /** 段结束时刻（毫秒）；车端用视频文件 `st_mtime` 当 endEpoch */
    val endAtMs: Long? = null,
    val durationMs: Long?,
    val sizeBytes: Long?,
    val hasVideo: Boolean,
    val hasLog: Boolean,
    /**
     * 段序号（0 起）。车端目录名是 `<route>--<n>`，从后缀解析；
     * 解析不出来就是 null —— UI 显示「第 N 段」只在它非空时。
     */
    val index: Int? = null,
)

/**
 * 一条事件（报告里的 events / replay 的 eventIndex 共用）。
 *
 * **只做候选定位**：车端的 `syncMode=log-time` 不保证能精准跳到视频某一秒，
 * 所以这里只保留原文（`sourceTitle` / `sourceDetail`），不做时间轴换算。
 */
internal data class TripEvent(
    val category: String?,
    val type: String?,
    /** 车端原始时刻字符串（多为"时钟"格式，不是毫秒） */
    val atText: String?,
    val title: String?,
    val detail: String?,
)

internal const val EVENT_PAGE_SIZE = 20

internal data class EventScan(
    val segments: List<TripSegment> = emptyList(),
    val events: List<TripEvent> = emptyList(),
    val failures: Int = 0,
    val hasMore: Boolean = true,
) {
    fun complete(expected: Int?) = !hasMore && failures == 0 && segments.isNotEmpty() &&
        (expected == null || segments.size >= expected)

    suspend fun append(
        page: List<TripSegment>,
        more: Boolean,
        replay: suspend (String) -> Result<List<TripEvent>>,
    ): EventScan? {
        val batch = page.take(EVENT_PAGE_SIZE)
        val ids = segments.mapTo(mutableSetOf()) { it.segmentId }
        // 旧固件可能忽略 offset，不能把重复页当作已扫完整趟行程。
        if (batch.any { !ids.add(it.segmentId) } || (batch.isEmpty() && more)) return null
        var failed = failures
        val found = events.toMutableList()
        for (segment in batch) {
            replay(segment.segmentId).fold(onSuccess = { found += it }, onFailure = { failed++ })
        }
        return EventScan(segments + batch, found, failed, more || page.size > batch.size)
    }
}

/**
 * 一份行程报告。
 *
 * 三个刻意的设计：
 * 1. **没有"完整度百分比"字段** —— `ok:true` 不保证日志完整，凭空算一个百分比是造假；
 * 2. **辅助时间占比与辅助里程分开** —— 前者是时间口径、后者按 `enabled` 累计，
 *    合成"系统控制占比"会把两个不可比的量强行相加；
 * 3. [partial] 表示"读到了，但可读日志不全"，UI 固定显示"按可读取日志统计"。
 */
internal data class TripReport(
    val routeId: String,
    /**
     * 车端 `hasData`：false = 这条行程没有可解析的 rlog/qlog（`report.py` 仍返回 ok:true）。
     * UI 必须据此提示"无法生成统计"，而不是把一串 0 当成"确实跑了 0 米"。
     */
    val hasData: Boolean = true,
    val distanceM: Double?,
    val durationMs: Long?,
    /** 人工接管时长（秒）；由 `manualGasSec` 或 `manualGasMs`(MM:SS) 归一而来 */
    val manualGasSec: Long?,
    /** 接管时长原文（车端可能给 MM:SS 字符串），解析失败时用于原样展示 */
    val manualGasText: String?,
    /** 辅助驾驶**时间**占比（0..1）；null = 车端没给 */
    val assistTimeRatio: Double?,
    /** 辅助驾驶**里程**（米） */
    val assistDistanceM: Double?,
    val events: List<TripEvent>,
    val extras: List<Pair<String, String>>,
    /** `rlog` / `qlog` —— 报告来源，展示层要标出来 */
    val source: String?,
    val partial: Boolean,
)

/**
 * 行程中心的四类错误（报告 §3.1 要求必须分开）。
 *
 * 为什么不能一律当"设备不支持"：404 有两种完全不同的含义 ——
 * 接口不存在（固件旧）vs 这条行程的视频/日志缺失（数据问题）。
 * 混淆的后果是：用户以为"我的车不支持这个功能"，实际只是这一条没录上。
 */
internal sealed class TripError(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** 接口整体不存在 → 设备固件太旧，入口应灰显 */
    class EndpointMissing(val path: String) :
        TripError("设备固件不支持该接口（$path）")

    /** 接口在，但这条例子的数据没有 → 只影响这一条 */
    class DataMissing(val what: String) :
        TripError("数据缺失：$what")

    /** 200 但 JSON 不是预期形状 → 版本差异，需要适配 */
    class ParseFailed(val what: String, val detail: String) :
        TripError("返回格式不符预期（$what）：$detail")

    class Network(cause: Throwable) :
        TripError("网络失败：${cause.message ?: cause.javaClass.simpleName}", cause)
}

/**
 * 视频回放单帧车辆状态（2026-11-29）。
 *
 * 只服务四角 HUD，**纯展示**：任何字段都不回写业务、不参与控车。
 * 全部可空/带默认值 —— 车端不同固件给的字段并不一样，缺就是缺，UI 显示 `--`。
 */
internal data class TripHudSample(
    /** 相对本段视频起点的毫秒偏移（0 .. 段长） */
    val timeMs: Long,
    /** 仪表车速 km/h（优先），回退物理车速 */
    val speedKph: Float? = null,
    /** 巡航设定 km/h（已过滤 255 未设定哨兵） */
    val cruiseKph: Float? = null,
    /** 挡位简写：P / R / N / D / S / L / B / E / M */
    val gear: String? = null,
    /** 序列挡位里的阶数（D3 的 3）；只有 D 挡才展示 */
    val gearStep: Int? = null,
    /** 纵向加速度 m/s² */
    val aEgo: Float? = null,
    /** 用户电门开度 0..1（只有开关量的车型为 null） */
    val gas: Float? = null,
    val gasPressed: Boolean = false,
    /** 用户刹车深度 0..1（只有开关量的车型为 null） */
    val brake: Float? = null,
    /** 驾驶员物理踩下刹车 */
    val brakePressed: Boolean = false,
    /** 刹车灯亮（含 CP/AEB 主动减速点亮） */
    val brakeLights: Boolean = false,
    /** 自动驻车保持 */
    val brakeHold: Boolean = false,
    val leftBlinker: Boolean = false,
    val rightBlinker: Boolean = false,
    val leftBlindspot: Boolean = false,
    val rightBlindspot: Boolean = false,
    /** 方向盘转角（度，正 = 左） */
    val steeringAngleDeg: Float? = null,
    /** 驾驶员手扶/扭力干预 */
    val steeringPressed: Boolean = false,
    /** disabled / preEnabled / enabled / softDisabling / overriding */
    val pilotState: String = "disabled",
    val enabled: Boolean = false,
    val active: Boolean = false,
    val latActive: Boolean = false,
    val longActive: Boolean = false,
    val experimentalMode: Boolean = false,
    /** 变道状态文案；无变道为 null */
    val laneChangeText: String? = null,
    /** 车端告警（首行 · 次行） */
    val alertText: String? = null,
)

/**
 * 一个分段（60s）的车辆状态时间轴。
 *
 * 为什么不是"跟着视频帧走"：视频是 20fps，日志是 100Hz，一一对应既浪费又不可靠
 * （车端掉帧时对不齐）。这里统一成"按视频毫秒查最近样本"，UI 按 80ms 节拍取。
 */
internal data class TripHudTrack(
    val segmentId: String,
    /** 按 [TripHudSample.timeMs] 严格升序 */
    val samples: List<TripHudSample>,
) {
    /**
     * 取不晚于 [positionMs] 的最近样本；距今超过 [maxStaleMs] 返回 null。
     *
     * 断档必须"撤下"而不是"继续显示上一个值"：日志停在 3 秒前还画着 120km/h，
     * 是把旧帧冒充当前帧 —— 回放场景下这比没有 HUD 更糟。
     */
    fun sampleAt(positionMs: Long, maxStaleMs: Long = DEFAULT_MAX_STALE_MS): TripHudSample? {
        if (samples.isEmpty()) return null
        val target = positionMs.coerceAtLeast(0L)
        var low = 0
        var high = samples.lastIndex
        var best = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (samples[mid].timeMs <= target) {
                best = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (best < 0) {
            // 视频刚起步（样本第一条可能晚几十毫秒）：允许吸附首帧，避免闪一下空白
            val first = samples.first()
            return if (first.timeMs - target <= FIRST_SAMPLE_SNAP_MS) first else null
        }
        val candidate = samples[best]
        return if (target - candidate.timeMs <= maxStaleMs) candidate else null
    }

    companion object {
        /** 超过 1.5s 没有新样本 = 日志断档，撤下 HUD */
        const val DEFAULT_MAX_STALE_MS = 1_500L
        private const val FIRST_SAMPLE_SNAP_MS = 1_500L
    }
}
