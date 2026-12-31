@file:Suppress("MagicNumber")

package com.jixiexiaoge.drivingassist.data

import com.jixiexiaoge.drivingassist.navigation.AmapCruiseSnapshot
import com.jixiexiaoge.drivingassist.navigation.AmapDisplayState
import com.jixiexiaoge.drivingassist.navigation.AmapNavigationDisplay
import com.jixiexiaoge.drivingassist.navigation.AmapRoadNoticeKind
import com.jixiexiaoge.drivingassist.tencentcar.TencentCarDiagnostics
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DashboardMetric(val id: String, val label: String, val value: String, val unit: String = "")
internal data class DashboardPanel(
    val id: String,
    val title: String,
    val source: String,
    val status: String,
    val remainingMs: Long,
    val metrics: List<DashboardMetric>,
    val note: String,
    val tone: String = "blue",
    val receiptKey: String = "",
)
/**
 * 车端 7000 `deviceState` 的设备状态，供驾驶卡右上角两枚 pill 显示。
 *
 * 之前这条服务一直被订阅、解码、入库，但没有任何消费方（见
 * `CompactStateDecoder` 的 service id 3）。这里只做纯展示，不参与任何控制决策。
 *
 * @param cpuTempC 多个温度传感器里的**最高值**（`cpuTempC` 是 float 数组）
 * @param memoryUsagePercent 内存占用百分比整数
 * @param freeSpacePercent 磁盘剩余空间百分比（暂不展示，留作诊断）
 */
internal data class DeviceVitals(
    val cpuTempC: Float? = null,
    val memoryUsagePercent: Int? = null,
    val freeSpacePercent: Float? = null,
) {
    /** 严格大于阈值才告警：正好 80°C / 85% 仍算正常 */
    val cpuHot: Boolean get() = cpuTempC?.let { it > CPU_ALERT_C } == true
    val memoryHot: Boolean get() = memoryUsagePercent?.let { it > MEM_ALERT_PERCENT } == true

    companion object {
        const val CPU_ALERT_C = 80f
        const val MEM_ALERT_PERCENT = 85
    }
}

/** 从解码后的 deviceState 帧提取指标；字段缺失/越界一律当作「未知」。 */
internal fun deviceVitalsOf(values: Map<String, Any?>?): DeviceVitals {
    if (values == null) return DeviceVitals()
    val temps = (values["cpuTempC"] as? List<*>)?.mapNotNull {
        (it as? Number)?.toFloat()?.takeIf { v -> v.isFinite() && v > 0f }
    }
    val memory = (values["memoryUsagePercent"] as? Number)?.toInt()?.takeIf { it in 0..100 }
    val free = (values["freeSpacePercent"] as? Number)?.toFloat()
        ?.takeIf { it.isFinite() && it in 0f..100f }
    return DeviceVitals(temps?.maxOrNull(), memory, free)
}

internal data class DashboardSnapshot(
    val panels: List<DashboardPanel>,
    val schemaVersion: Int = 1,
    val road: DashboardRoad = DashboardRoad(),
    val driving: DrivingDisplay = DrivingDisplay(),
    val device: DeviceVitals = DeviceVitals(),
)

internal class DashboardSnapshotPublisher(
    scope: CoroutineScope,
    private val capture: () -> DashboardInputs = { DashboardStore.capture() },
    private val computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val build: suspend (DashboardInputs) -> DashboardSnapshot = {
        android.os.Trace.beginSection("Navipilot.dashboard.snapshot")
        try {
            it.snapshot(System.nanoTime() / 1_000_000)
        } finally {
            android.os.Trace.endSection()
        }
    },
    private val publish: (DashboardSnapshot) -> Unit,
) {
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val worker = scope.launch {
        var pending = false
        while (true) {
            if (!pending) requests.receive()
            val input = capture()
            val result = withContext(computationDispatcher) { build(input) }
            pending = requests.tryReceive().isSuccess
            if (!pending) publish(result)
        }
    }

    fun refresh() {
        if (worker.isActive) requests.trySend(Unit)
    }
}

/**
 * 一个面板和它必须同时满足的两个截止点。
 *
 * 为什么要拆：
 * - [sourceDeadlineMs] 是**广播/源自己的有效期**（0 = 从未收到过）；
 * - [samplerDeadlineMs] 是**采样租约**，等于发布周期 + 调度余量（见 [SAMPLER_LEASE_MS]）。
 *
 * 以前只有一个 `min(源 TTL, 750ms)` 的合并值：源还活着，但只要这次 1 Hz 发布
 * 晚到 250 ms，页面就会闪成「已过期」。修法不是延长源 TTL（那会把旧数据当新数据），
 * 而是取两者较早值作为**展示**截止点，并且让采样租约明确覆盖一个发布周期。
 */
internal data class DashboardSlot(
    val panel: DashboardPanel,
    val sourceDeadlineMs: Long,
    val samplerDeadlineMs: Long,
) {
    /** 展示截止点：两者较早值。源从未到达时只剩采样租约。 */
    val displayDeadlineMs: Long
        get() = if (sourceDeadlineMs <= 0L) samplerDeadlineMs
        else minOf(sourceDeadlineMs, samplerDeadlineMs)

    companion object {
        /**
         * 采样租约：1 Hz 发布周期 + 500 ms 调度余量。
         *
         * 这是「采样器还在跑」的证明，不是「广播还新鲜」的证明；两者不能互相替代。
         */
        const val SAMPLER_LEASE_MS = 1_500L
    }
}

/**
 * 腾讯 AIDL 主源的只读摘要。
 *
 * 刻意不含坐标、原始 JSON，只放判断用的量。
 * 时间用单调时钟，面板自己判断新鲜度。
 */
internal data class AidlDashboard(
    val connected: Boolean,
    val state: Int,
    val latencyMs: Long,
    val guideTurn: Int,
    val guideDistanceM: Int,
    val remainDistanceM: Int,
    val remainTimeSec: Int,
    val roadLimitKph: Int,
    val lightsText: String?,
    val laneCount: Int,
    val laneCandidates: Int,
    /** 原始状态值（-1/0/1/3）；`state` 的 Bool 化会丢掉"未知" */
    val rawState: Int = -1,
    /** 车道组 / 灯态的年龄（ms，-1 = 从未收到） */
    val laneAgeMs: Long = -1,
    val lightsAgeMs: Long = -1,
    val guideFromPush: Boolean,
    val source: String,
    val monoMs: Long,
) {
    fun panel(monoMs: Long): DashboardPanel {
        val age = (monoMs - this.monoMs).coerceAtLeast(0)
        val fresh = age <= AIDL_LEASE_MS
        val stateText = when (state) {
            1 -> "导航中"
            0 -> "规划中"
            3 -> "巡航"
            -1 -> "未导航"
            else -> "状态$state"
        }
        return DashboardPanel(
            id = "aidl",
            title = "腾讯 AIDL",
            source = if (fresh) "AIDL" else "AIDL(旧)",
            status = if (!connected) "missing" else if (fresh) "fresh" else "expired",
            remainingMs = (AIDL_LEASE_MS - age).coerceAtLeast(0),
            note = "主源，广播仅备用；${if (guideFromPush) "实时推送" else "轮询补充"}",
            tone = if (fresh) "blue" else "slate",
            metrics = listOf(
                DashboardMetric("aidl_state", "状态", "$stateText($rawState)", ""),
                DashboardMetric("aidl_turn", "转向", if (guideTurn > 0) guideTurn.toString() else "—", ""),
                DashboardMetric("aidl_dist", "路口距离", if (guideDistanceM >= 0) guideDistanceM.toString() else "—", "m"),
                DashboardMetric("aidl_remain", "剩余", if (remainDistanceM > 0) remainDistanceM.toString() else "—", "m"),
                DashboardMetric(
                    "aidl_eta",
                    "预计",
                    if (remainTimeSec >= 0) (remainTimeSec / 60).toString() else "—",
                    "min",
                ),
                DashboardMetric("aidl_limit", "限速", if (roadLimitKph > 0) roadLimitKph.toString() else "—", "km/h"),
                DashboardMetric(
                    "aidl_light",
                    "灯态",
                    if (lightsText == null) "—" else if (lightsAgeMs >= 0) "$lightsText ${lightsAgeMs / 1000}s前" else lightsText,
                    "",
                ),
                DashboardMetric(
                    "aidl_lane",
                    "车道",
                    if (laneCount > 0) "$laneCount/${laneCandidates}候" + (if (laneAgeMs >= 0) " ${laneAgeMs / 1000}s" else "") else "—",
                    "",
                ),
                DashboardMetric("aidl_latency", "延迟", latencyMs.toString(), "ms"),
            ),
        )
    }

    private companion object {
        /** 面板租约：AIDL 1 Hz 发布 + 1 秒余量 */
        const val AIDL_LEASE_MS = 2_500L
    }
}

internal data class DashboardInputs(
    val telemetry: CompactTelemetry?,
    val navigation: List<DashboardSlot>,
    val world: XiaogeBridgeClient.World?,
    val tencent: TencentCarDiagnostics? = null,
    val aidl: AidlDashboard? = null,
) {
    fun snapshot(monoMs: Long): DashboardSnapshot {
        val base = buildDashboardSnapshot(telemetry, monoMs)
        val map = navigation.map { slot ->
            val ttl = (slot.displayDeadlineMs - monoMs).coerceAtLeast(0)
            /*
             * 三档状态，不再把「从未收到」写成 expired：
             * - sourceDeadline == 0            → missing（等待，首启不应显示「已过期」）
             * - 展示截止点已过                    → expired（曾经新鲜，现在到期）
             * - 其余                            → 面板自述状态（fresh / missing）
             */
            val status = when {
                slot.sourceDeadlineMs <= 0L -> "missing"
                ttl <= 0L -> "expired"
                else -> slot.panel.status
            }
            slot.panel.copy(
                remainingMs = ttl,
                status = status,
                metrics = if (ttl > 0 && slot.panel.status == "fresh") slot.panel.metrics
                else slot.panel.metrics.map { it.copy(value = "未知") },
            )
        }
        val tencentPanel = tencent?.panel(monoMs)
        val aidlPanel = aidl?.takeIf { it.connected }?.panel(monoMs)
        val live = world?.takeIf { monoMs - it.receivedAtMs in 0..XiaogeBridgeClient.DATA_TIMEOUT_MS }
        return base.copy(
            panels = base.panels + map + listOfNotNull(tencentPanel, aidlPanel),
            road = base.road.copy(
                trafficLightState = live?.trafficLightColor?.takeIf { it in 1..3 } ?: 0,
                stopLineM = live?.stopLineDistM?.takeIf {
                    it in 0.01f..XiaogeBridgeClient.MAX_VALID_DISTANCE_M
                },
            ),
        )
    }
}

/** Immutable inputs only: HTTP threads never read Compose state or retain an Activity. */
internal object DashboardStore {
    @Volatile var telemetry: CompactTelemetry? = null
    @Volatile private var navigation: List<DashboardSlot> = emptyList()

    /** 7711 广播来的世界量（Tesla 红绿灯 / 停止线），带本地单调时间戳用于独立过期 */
    @Volatile private var world: XiaogeBridgeClient.World? = null

    /** 腾讯源只读诊断快照（独立于高德与 7000，带单调过期时间） */
    @Volatile private var tencent: TencentCarDiagnostics? = null

    /** 腾讯 AIDL 主源摘要 */
    @Volatile private var aidl: AidlDashboard? = null

    fun clear() {
        telemetry = null
        navigation = emptyList()
        world = null
        tencent = null
        aidl = null
    }

    fun publishTencent(diagnostics: TencentCarDiagnostics) {
        tencent = diagnostics
    }

    fun clearTencent() {
        tencent = null
    }

    fun publishAidl(summary: AidlDashboard) {
        aidl = summary
    }

    fun clearAidl() {
        aidl = null
    }

    /**
     * 显式撤掉高德诊断快照。
     *
     * 停止导航、离开采样生命周期或切源时调用；**不靠等租约到期**来撤旧，
     * 否则页面上会多留最多一个租约窗口的旧数值。
     */
    fun clearNavigation() {
        navigation = emptyList()
    }

    /**
     * 车端 7711 的 `carState.stopLineDist / trafficLightColor`。
     * 只存原始值，不在写入侧做任何推断；过期判定在 [snapshot] 里按本地单调时钟做。
     */
    fun publishWorld(sample: XiaogeBridgeClient.World?) {
        world = sample
    }

    /** 与车端 1 s 的 `DAS_road` 超时保持一致，再留半秒给 20 Hz 广播抖动 */
    private const val WORLD_TTL_MS = XiaogeBridgeClient.DATA_TIMEOUT_MS

    /**
     * 7714 `traffic_signal` 合成用的最近一帧世界量。
     *
     * 时钟基准是单调时钟（`System.nanoTime`），与 7711 客户端写帧时用的是同一个来源，
     * 因此这里不能用墙钟比较。
     */
    fun latestWorld(monoMs: Long = System.nanoTime() / 1_000_000): XiaogeBridgeClient.World? =
        world?.takeIf { monoMs - it.receivedAtMs in 0..WORLD_TTL_MS }

    /** 世界量帧龄（单调毫秒），给诊断面板与 7714 合成用 */
    fun worldAgeMs(sample: XiaogeBridgeClient.World,
                   monoMs: Long = System.nanoTime() / 1_000_000): Long = monoMs - sample.receivedAtMs

    fun capture(): DashboardInputs = DashboardInputs(telemetry, navigation, world, tencent, aidl)

    fun snapshot(monoMs: Long): DashboardSnapshot = capture().snapshot(monoMs)

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    fun publishNavigation(
        map: AmapNavigationDisplay,
        ready: Boolean,
        clocks: Map<String, Long>,
        wallMs: Long,
        monoMs: Long,
    ) {
        val samplerDeadline = monoMs + DashboardSlot.SAMPLER_LEASE_MS
        fun slot(panel: DashboardPanel, sourceDeadlineMs: Long) =
            DashboardSlot(panel, sourceDeadlineMs, samplerDeadline)

        /**
         * 一个**已收到**的时刻 → 单调时钟上的源截止点；缺时刻返回 0（= 从未收到）。
         *
         * 收到时刻晚于当前墙钟（用户改时间 / NTP 回跳）时**不给它续期**：
         * 以前这里会 coerce 成满 TTL，等于让一条来源不可信的样本多活 10 秒。
         * 现在直接判为已到期——宁可不显示，也不把时钟回退变成数据保鲜。
         */
        fun deadlineOf(receivedAtMs: Long?, ttlMs: Long): Long {
            if (receivedAtMs == null || receivedAtMs <= 0L) return 0L
            val age = wallMs - receivedAtMs
            if (age < 0L) return monoMs
            return monoMs + (ttlMs - age).coerceIn(0L, ttlMs)
        }

        /** 已经算好的绝对到期时刻（墙钟）→ 单调时钟上的源截止点。 */
        fun deadlineOfAbsolute(expiresAtMs: Long?, capMs: Long = CLOCK_TTL_MS): Long {
            if (expiresAtMs == null || expiresAtMs <= 0L) return 0L
            return monoMs + (expiresAtMs - wallMs).coerceIn(0L, capMs)
        }

        fun clockPanel(
            id: String,
            title: String,
            clock: String,
            metrics: List<DashboardMetric>,
            note: String,
        ): DashboardSlot {
            val source = deadlineOf(clocks[clock], CLOCK_TTL_MS)
            val status = if (source > monoMs && map.state == AmapDisplayState.Fresh) "fresh" else "missing"
            return slot(DashboardPanel(id, title, "AMAP/$clock", status, 0, metrics, note, "cyan",
                clocks[clock]?.toString().orEmpty()), source)
        }

        /** 不走 `updatedAt` 时钟、只带自己接收证据的卡片（灯组 / 路况 / 提示 / 出口 / 设施）。 */
        fun receivedPanel(
            id: String,
            title: String,
            sourceName: String,
            receivedAtMs: Long?,
            ttlMs: Long,
            metrics: List<DashboardMetric>,
            note: String,
            /** false = 有接收时刻但没有有效载荷（例如空灯组），此时不能贴「实时」 */
            payloadValid: Boolean = true,
        ): DashboardSlot {
            val source = deadlineOf(receivedAtMs, ttlMs)
            return slot(DashboardPanel(id, title, "AMAP/$sourceName",
                if (payloadValid && source > monoMs) "fresh" else "missing", 0, metrics, note, "cyan",
                receivedAtMs?.toString().orEmpty()), source)
        }

        val eventClocks = listOf("sdi", "sdi_secondary").mapNotNull { clocks[it] }
            .filter { wallMs - it in 0..CLOCK_TTL_MS }
        val eventClock = eventClocks.minOrNull()

        /*
         * 灯组与路线**分开生成**（12.0.0-rc.8）。
         *
         * 以前两个灯组写在 `else`（= 正在导航）分支里，导致「没在导航但有巡航灯」
         * 这种情况永远只看到等待骨架。灯组有自己的源时效，本来就不该被路线的总门管。
         *
         * 但「切源/退出导航就撤掉」这条不能丢：`Inactive`（没选高德）时整组不输出，
         * 且源截止点仍由各自的 receipt / 倒计时 / 采样租约三者取最早。
         */
        val signalSlots = if (map.state == AmapDisplayState.Inactive) emptyList() else buildList {
            val signal = map.trafficSignal
            val signalMetrics = if (signal == null) {
                listOf(DashboardMetric("map-signal-phase", "导航灯相位", "无有效灯组"))
            } else {
                listOf(
                    DashboardMetric("map-signal-phase", "导航灯相位", when (signal.state) {
                        1 -> "红灯（已核实组合）"
                        2 -> "绿灯（仅左转组合已核实）"
                        else -> "未核实原码 ${signal.state}"
                    }),
                    DashboardMetric("map-signal-direction", "方向原码", signal.direction.toString()),
                    DashboardMetric("map-signal-countdown", "倒计时",
                        signal.remainingSec?.toString() ?: "未知", "s"),
                )
            }
            // 源截止点 = 收到 + min(通用时效, 真实倒计时)，再与采样租约取最早（见 DashboardSlot）
            add(slot(DashboardPanel("map-signal-nav", "高德导航灯组", "AMAP/traffic_signal",
                if (signal != null) "fresh" else "missing", 0, signalMetrics,
                "导航灯组来源时效 · 倒计时到零撤下，不猜下一相位 · 不是 7711 CAN 灯色", "cyan",
                map.signalExpiresAtMs?.toString().orEmpty()), deadlineOfAbsolute(map.signalExpiresAtMs)))

            // 巡航灯组：只认自己的 receipt；没有有效灯组就不贴「实时」
            val cruiseLamps = map.cruiseCardLamps
            val cruiseMetrics = if (cruiseLamps.isEmpty()) {
                listOf(DashboardMetric("map-cruise-state", "巡航灯组", "无有效灯组"))
            } else {
                cruiseLamps.take(6).mapIndexed { index, lamp ->
                    DashboardMetric(
                        "map-cruise-$index", "巡航灯 ${index + 1} 原值",
                        "状态码 ${lamp.status} · 方向码 ${lamp.direction} · ${lamp.remainingSec}s",
                    )
                }
            }
            add(receivedPanel("map-signal-cruise", "高德巡航灯组", "cruise_lights",
                map.cruiseReceivedAtMs, AmapCruiseSnapshot.TTL_MS, cruiseMetrics,
                "巡航只展示广播原值 · 码义未核实 · 不借用 7711 CAN 灯色或距离",
                payloadValid = cruiseLamps.isNotEmpty()))
        }

        /*
         * 10.5.1：高德分组**始终输出**，没有广播时给"等待"骨架。
         *
         * 原来是 `emptyList()`：没在高德导航时看板里连"高德道路/行程/区间"这几项都不出现，
         * 用户分不清是「没数据」还是「这个 App 没做这块」。现在占位项会说明等的是什么，
         * 拿到广播后自动替换成真实数值（下方 buildList 那条分支）。
         */
        val routeSlots = if (map.state != AmapDisplayState.Fresh) listOf(
            clockPanel("map-road", "高德道路", "dashboard_road_limit", listOf(
                DashboardMetric("road-limit", "原始道路限速", "等待高德广播", "km/h"),
            ), "尚未收到高德广播 · 收到后自动出现数值"),
            clockPanel("map-trip", "高德行程", "dashboard_guide", listOf(
                DashboardMetric("map-destination", "目的地", "等待高德广播"),
                DashboardMetric("map-remaining", "剩余距离", "等待高德广播", "m"),
                DashboardMetric("map-remaining-time", "预计剩余", "等待高德广播", "s"),
            ), "高德广播行程 · 本机展示，不是车辆执行结果"),
            clockPanel("map-section", "高德区间", "dashboard_section", listOf(
                DashboardMetric("map-section-limit", "区间限速", "等待高德广播", "km/h"),
            ), "尚未进入区间测速路段"),
            // 新增卡片的等待骨架：明确「这个 App 具备这项能力，只是还没有广播」
            receivedPanel("map-road-category", "高德道路类别", "reported_road_type", null, CLOCK_TTL_MS, listOf(
                DashboardMetric("map-road-category", "道路类别", "等待高德广播"),
            ), "使用实际 reportedRoadType · 不做推断升级"),
            receivedPanel("map-traffic", "高德路况分段", "traffic_segments", null, CLOCK_TTL_MS, listOf(
                DashboardMetric("map-traffic-total", "路况总长", "等待高德广播", "m"),
            ), "只显示解析结果 · 无有效进度时不画假进度"),
            receivedPanel("map-notices-traffic", "高德路况提示", "road_notices_traffic", null, CLOCK_TTL_MS, listOf(
                DashboardMetric("map-notice-traffic-empty", "路况提示", "等待高德广播"),
            ), "10070 路况提示 · 只用它自己的接收时刻判断时效"),
            receivedPanel("map-notices-situation", "高德态势提示", "road_notices_situation", null, CLOCK_TTL_MS,
                listOf(
                    DashboardMetric("map-notice-situation-empty", "态势提示", "等待高德广播"),
                ), "13003 态势提示 · 与路况提示各自计时，互不续期"),
            receivedPanel("map-exit", "高德出口", "exit", null, CLOCK_TTL_MS, listOf(
                DashboardMetric("map-exit-text", "出口原文", "等待高德广播"),
            ), "出口/设施距离不是转向距离"),
            receivedPanel("map-facilities", "高德服务设施", "service", null, CLOCK_TTL_MS, listOf(
                DashboardMetric("map-facility-name", "服务设施", "等待高德广播"),
            ), "原始距离文本与数值分别展示"),
        ) else buildList {
            add(clockPanel("map-road", "高德道路", "dashboard_road_limit", listOf(
                DashboardMetric("road-limit", "原始道路限速", map.roadLimitKph?.toString() ?: "未知", "km/h"),
            ), "原始道路限速 · 不使用车端处理速度回填"))
            add(clockPanel("map-trip", "高德行程", "dashboard_guide", listOf(
                DashboardMetric("map-destination", "目的地", map.destination ?: "未知"),
                DashboardMetric("map-remaining", "剩余距离", map.remainingM?.toString() ?: "未知", "m"),
                DashboardMetric("map-remaining-time", "预计剩余", map.remainingSec?.toString() ?: "未知", "s"),
            ), "高德广播行程 · 本机展示，不是车辆执行结果"))

            add(receivedPanel("map-road-category", "高德道路类别", "reported_road_type",
                map.guideDetails?.receivedAtMs, CLOCK_TTL_MS, listOf(
                    DashboardMetric("map-road-category", "道路类别", map.roadScope ?: "未报告"),
                    DashboardMetric("map-road-category-code", "reportedRoadType 原码",
                        map.reportedRoadType?.toString() ?: "未知"),
                ), "使用实际 reportedRoadType · 不做推断升级"))

            val traffic = map.trafficSegments
            val trafficMetrics = if (traffic == null) {
                listOf(DashboardMetric("map-traffic-total", "路况总长", "无有效分段"))
            } else {
                listOf(
                    DashboardMetric("map-traffic-total", "路况总长", traffic.totalM.toString(), "m"),
                    DashboardMetric("map-traffic-finished", "已行驶原值",
                        traffic.finishedM?.toString() ?: "未报告", "m"),
                    DashboardMetric("map-traffic-count", "分段数", traffic.segments.size.toString()),
                ) + traffic.segments.take(6).mapIndexed { index, segment ->
                    DashboardMetric(
                        "map-traffic-$index", "第 ${index + 1} 段",
                        "状态码 ${segment.status} · ${segment.distanceM}m",
                    )
                }
            }
            add(receivedPanel("map-traffic", "高德路况分段", "traffic_segments",
                traffic?.receivedAtMs, CLOCK_TTL_MS, trafficMetrics,
                "13011 路况原码 · 无有效进度时不画假进度 · 网页不实现第二套报码映射"))

            /*
             * 道路提示按来源拆两张卡（12.0.0-rc.8）。
             *
             * 原来是单卡 + `notices.maxOfOrNull { receivedAtMs }`：一条新到的路况提示
             * 会把同卡的旧态势提示一起续命。现在各自只认自己那一条的 receipt，
             * 谁到期谁撤，互不牵连；也不再把两条内容混在同一张卡里重复展示。
             */
            fun noticeSlot(
                kind: AmapRoadNoticeKind,
                id: String,
                title: String,
                sourceName: String,
                emptyLabel: String,
                emptyNote: String,
            ): DashboardSlot {
                val own = map.roadNotices.filter { it.kind == kind }
                val metrics = own.take(3).mapIndexed { index, notice ->
                    DashboardMetric(
                        "map-notice-${kind.name.lowercase()}-$index",
                        "$emptyLabel ${index + 1}",
                        notice.text + (notice.distanceM?.let { " · ${it}m" } ?: ""),
                    )
                }.ifEmpty { listOf(DashboardMetric("map-notice-${kind.name.lowercase()}-empty", emptyLabel, "当前无有效提示")) }
                return receivedPanel(id, title, sourceName,
                    own.maxOfOrNull { it.receivedAtMs }, CLOCK_TTL_MS, metrics, emptyNote,
                    payloadValid = own.isNotEmpty())
            }
            add(noticeSlot(
                AmapRoadNoticeKind.Traffic, "map-notices-traffic", "高德路况提示", "road_notices_traffic",
                "路况提示", "10070 路况提示 · 只用它自己的接收时刻判断时效",
            ))
            add(noticeSlot(
                AmapRoadNoticeKind.Situation, "map-notices-situation", "高德态势提示", "road_notices_situation",
                "态势提示", "13003 态势提示 · 与路况提示各自计时，互不续期",
            ))

            add(receivedPanel("map-exit", "高德出口", "exit", map.guideDetails?.receivedAtMs,
                CLOCK_TTL_MS, listOf(
                    DashboardMetric("map-exit-text", "出口原文", map.exit ?: "未报告"),
                ), "出口距离不是转向距离 · 不参与动作距离"))

            add(receivedPanel("map-facilities", "高德服务设施", "service", map.guideDetails?.receivedAtMs,
                CLOCK_TTL_MS, listOf(
                    DashboardMetric("map-facility-name", "服务设施", map.service?.name ?: "未报告"),
                    DashboardMetric("map-facility-distance", "设施距离",
                        map.service?.distanceM?.toString() ?: "未知", "m"),
                ), "原始距离文本与数值分别展示 · 设施距离不是转向距离"))

            val events = buildList {
                map.events.forEachIndexed { index, event ->
                    add(DashboardMetric("map-event-$index-type", "事件 ${index + 1} 原码", event.type.toString()))
                    add(DashboardMetric("map-event-$index-limit", "事件 ${index + 1} 限速",
                        event.limitKph?.toString() ?: "未知", "km/h"))
                    add(DashboardMetric("map-event-$index-distance", "事件 ${index + 1} 距离",
                        event.distanceM.toString(), "m"))
                }
            }.ifEmpty { listOf(DashboardMetric("map-event-empty", "测速事件", "当前无有效事件")) }
            val eventPanel = DashboardPanel("map-events", "高德测速事件", "AMAP/sdi+sdi_secondary",
                if (eventClock != null) "fresh" else "missing", 0, events,
                "测速提醒不是下一道路限速 · 合并展示使用最旧包含来源时效", "cyan", eventClock?.toString().orEmpty())
            add(slot(eventPanel, deadlineOf(eventClock, CLOCK_TTL_MS)))

            add(clockPanel("map-section", "高德区间", "dashboard_section", listOf(
                DashboardMetric("map-section-limit", "区间限速",
                    (map.sectionDetails?.limitKph ?: map.section?.limitKph)?.toString() ?: "未知", "km/h"),
                DashboardMetric("map-section-average", "区间平均速度",
                    (map.sectionDetails?.averageKph ?: map.section?.averageKph)?.let {
                        String.format(Locale.ROOT, "%.1f", it.toDouble())
                    } ?: "未知", "km/h"),
                DashboardMetric("map-section-remaining", "区间剩余距离",
                    (map.sectionDetails?.remainingM ?: map.section?.remainingM)?.toString() ?: "未知", "m"),
                DashboardMetric("map-section-start-text", "起点距离原文", map.sectionDetails?.startDistanceText ?: "未知"),
                DashboardMetric("map-section-end-text", "终点距离原文", map.sectionDetails?.endDistanceText ?: "未知"),
            ), "区间均速只与区间限速对照 · 原始文本不转换成米值"))

            if (ready) {
                add(clockPanel("map-current", "当前导航", "guidance_current", listOf(
                    DashboardMetric("current-action", "当前动作", map.current?.label ?: "未知"),
                    DashboardMetric("current-road", "道路", map.current?.roadName ?: map.roadName ?: "未知"),
                    DashboardMetric("current-distance", "动作距离", map.current?.distanceM?.toString() ?: "未知", "m"),
                    DashboardMetric("current-time", "当前航段剩余", map.current?.remainingSec?.toString() ?: "未知", "s"),
                ), "地图引导 · 非车端接收或执行确认"))
                add(clockPanel("map-next", "随后航段", "guidance_next", listOf(
                    DashboardMetric("next-action", "随后动作", map.next?.label ?: "未知"),
                    DashboardMetric("next-distance", "随后航段距离", map.next?.distanceM?.toString() ?: "未知", "m"),
                    DashboardMetric("next-time", "随后航段用时", map.next?.remainingSec?.toString() ?: "未知", "s"),
                ), "随后航段距离与用时不是从当前位置累计值"))
                val ordered = map.junction?.leftToRightKnown == true
                add(clockPanel("map-lanes", "高德路口标记", "lane_current", listOf(
                    DashboardMetric("map-lane-count", "广播条目数", map.lanes?.count?.toString() ?: "未知"),
                    DashboardMetric("map-lane-order", "左右顺序", if (ordered) "已报告" else "未确认"),
                    DashboardMetric("map-lane-flags", "从左到右推荐标记",
                        if (ordered) map.lanes?.recommendedIndices?.joinToString("、") { "${it + 1}" }
                            ?.ifBlank { "无推荐标记" } ?: "未知" else "顺序未确认，不编号"),
                ), "地图推荐不是本车车道定位、合法性或变道许可"))
            }
        }
        // 路线卡只回答「这条路线」，灯组只回答「这个路口」——两组各自带自己的截止点
        navigation = routeSlots + signalSlots
    }

    /** 高德诊断面板的共用时钟时效（与 `AmapDisplayState` 的 10 s 判据一致） */
    private const val CLOCK_TTL_MS = 10_000L
}

@Suppress("LongMethod", "CyclomaticComplexMethod")
internal fun buildDashboardSnapshot(
    input: CompactTelemetry?,
    monoMs: Long,
): DashboardSnapshot {
    val telemetry = input?.copy(observedAtMs = monoMs, services = input.services.filterValues {
        monoMs >= it.receivedAtMs
    })
    val display = telemetry.toDisplaySnapshot()
    val observation = telemetry.toVehicleObservation()
    fun values(service: String) = telemetry?.fresh(service)?.frame?.values
    fun number(value: Any?, min: Float = -Float.MAX_VALUE, max: Float = Float.MAX_VALUE): Float? =
        (value as? Number)?.toFloat()?.takeIf { it.isFinite() && it in min..max }
    fun decimal(value: Number?): String = value?.let { String.format(Locale.ROOT, "%.1f", it.toDouble()) } ?: "未知"
    fun bool(value: Any?): String = when (value) { true -> "是"; false -> "否"; else -> "未知" }
    fun metric(id: String, label: String, value: String?, unit: String = "") =
        DashboardMetric(id, label, value?.takeIf { it.isNotBlank() } ?: "未知", unit)
    fun panel(id: String, title: String, service: String, metrics: List<DashboardMetric>, note: String,
              tone: String = "blue"): DashboardPanel {
        val sample = telemetry?.services?.get(service)
        val ttl = sample?.let { (it.expiresAtMs - monoMs).coerceAtLeast(0) } ?: 0
        return DashboardPanel(id, title, "7000/$service",
            if (ttl > 0) "fresh" else if (sample == null) "missing" else "expired", ttl, metrics, note, tone,
            sample?.receivedAtMs?.toString().orEmpty())
    }
    val car = values("carState")
    val control = values("carControl")
    val controls = values("controlsState")
    val lane = values("lateralPlan")
    // 车端横向规划的自述文本，里面带着三个真实车道宽（见 LateralDebug）
    val debugLane = LateralDebugText.parse(lane?.get("latDebugText") as? String)
    val result = values("carrotMan")
    val normalizedEvents = display.events.takeIf {
        telemetry?.carrotNavi?.let { it.connected == true && it.schemaVersion == 1 } == true
    }.orEmpty()
    val gear = mapOf("park" to "P", "drive" to "D", "neutral" to "N", "reverse" to "R",
        "sport" to "S", "low" to "L", "brake" to "B", "eco" to "E", "manumatic" to "M")
    fun selected(name: String) = values("radarState")?.objectValue(name)?.get("status") as? Boolean
    fun leadState(name: String) = when (selected(name)) {
        true -> "已选择（非车道身份确认）"
        false -> "未选择（非无车确认）"
        null -> "未知"
    }
    val panels = buildList {
        add(panel("vehicle", "车辆实况", "carState", listOf(
            metric("speed", "实际车速", decimal(number(car?.get("vEgo"), 0f, 100f)?.times(3.6f)), "km/h"),
            metric("cruise", "巡航设定", decimal(number(car?.get("vCruiseCluster"), 0.1f, 249f)), "km/h"),
            metric("gear", "挡位", gear[car?.get("gearShifter")]),
            metric("accel", "实际加速度", decimal(observation.vehicleAccelerationMps2), "m/s²"),
            metric("blinker-left", "左转向灯", bool(car?.get("leftBlinker"))),
            metric("blinker-right", "右转向灯", bool(car?.get("rightBlinker"))),
            metric("hold", "制动保持", bool(observation.brakeHoldActive)),
            metric("soft-hold", "Soft hold", bool(observation.softHoldActive)),
            metric("steer-angle", "实际转向角", decimal(number(car?.get("steeringAngleDeg"))), "°"),
            metric("brake-lights", "制动灯", bool(car?.get("brakeLights"))),
            metric("cluster-speed", "仪表车速", decimal(number(car?.get("vEgoCluster"), 0f, 100f)?.times(3.6f)), "km/h"),
            metric("gear-step", "挡位级别原值", (car?.get("gearStep") as? Number)?.toInt()?.toString()),
            metric("carrot-cruise", "Carrot巡航原码", (car?.get("carrotCruise") as? Number)?.toInt()?.toString()),
        ), "实际运动与保持状态 · 不推断停车原因", "cyan"))
        add(panel("alert", "车端告警", "selfdriveState", listOf(
            metric("alert-title", "告警标题",
                display.alert?.first ?: if (values("selfdriveState") != null) "车端未提供告警" else null),
            metric("alert-detail", "告警详情", display.alert?.second),
            metric("assistance-enabled", "车端辅助启用", bool(values("selfdriveState")?.get("enabled"))),
            metric("driver-personality", "跟车风格原值", values("selfdriveState")?.get("personality") as? String),
        ), "未提供告警不等于安全确认", display.alert?.status ?: "blue"))
        add(panel("control", "车端控制状态", "carControl", listOf(
            metric("lat-active", "横向激活", bool(control?.get("latActive"))),
            metric("long-active", "纵向激活", bool(control?.get("longActive"))),
            metric("requested-accel", "请求加速度", decimal(display.actuation?.accelerationMps2), "m/s²"),
            metric("requested-angle", "请求转向角", decimal(display.actuation?.steeringAngleDeg), "°"),
            metric("requested-curvature", "请求曲率",
                number(control?.objectValue("actuators")?.get("curvature"))?.toString(), "1/m"),
        ), "车端报告与请求 · 非实际执行，不授予 App 控制权限"))
        add(panel("lateral", "横向反馈", "controlsState", listOf(
            metric("active-lines", "车道线采用反馈", bool(controls?.get("activeLaneLine"))),
            metric("steer-output", "横向输出原值", decimal(number(controls?.get("lateralOutput")))),
            metric("curvature", "实际曲率", number(controls?.get("curvature"))?.toString(), "1/m"),
            metric("desired-curvature", "目标曲率", number(controls?.get("desiredCurvature"))?.toString(), "1/m"),
            metric("lateral-accel", "实际横向加速度", decimal(number(controls?.get("actualLateralAccel"))), "m/s²"),
            metric("desired-lateral-accel", "目标横向加速度",
                decimal(number(controls?.get("desiredLateralAccel"))), "m/s²"),
        ), "controlsState 独立时效 · 不等于方向盘实际执行"))
        add(panel("lane", "变道与车道线规划", "lateralPlan", listOf(
            metric("lane-phase", "变道阶段", when (lane?.get("laneChangeState")) {
                "off" -> "未变道"; "preLaneChange" -> "准备"; "laneChangeStarting" -> "开始"
                "laneChangeFinishing" -> "收尾（非完成确认）"; else -> null
            }),
            metric("lane-direction", "方向", when (lane?.get("laneChangeDirection")) {
                "none" -> "无"; "left" -> "左"; "right" -> "右"; else -> null
            }),
            metric("planned-lines", "规划采用车道线", bool(lane?.get("useLaneLines"))),
            // 车端 `latDebugText` 里的三个宽度：左相邻 / 本车道 / 右相邻。
            // 这是 7000 上唯一带**真实**车道宽的通道（compact 不转发 modelV2.meta），
            // 超车判据里的「目标车道宽 ≥ 2.8m」就是拿这里的前两个值比的。
            metric("lane-width-left", "左侧相邻车道宽", decimal(debugLane?.leftWidthM), "m"),
            metric("lane-width-ego", "本车道宽", decimal(debugLane?.egoWidthM), "m"),
            metric("lane-width-right", "右侧相邻车道宽", decimal(debugLane?.rightWidthM), "m"),
            metric("lane-width-mode", "车端横向模式", when (debugLane?.laneMode) {
                true -> "车道线模式"; false -> "无车道线模式"; null -> null
            }),
            metric("lateral-debug", "横向规划原文", lane?.get("latDebugText") as? String),
        ), "规划状态 · 不是变道许可"))
        add(panel("plan", "纵向规划", "longitudinalPlan", listOf(
            metric("plan-speed", "规划首点速度", decimal(observation.plannedSpeedKph), "km/h"),
            metric("plan-accel", "规划首点加速度", decimal(observation.plannedAccelerationMps2), "m/s²"),
            metric("follow-time", "目标跟车时距", decimal(display.following?.timeSec), "s"),
            metric("follow-distance", "目标跟车间距", decimal(display.following?.distanceM), "m"),
            metric("vehicle-mode", "车端驾驶风格", when (display.behavior?.style) {
                1 -> "节能"; 2 -> "安全"; 3 -> "普通"; 4 -> "高速"; else -> null
            }),
            metric("traffic-state", "规划交通状态原码", display.behavior?.traffic?.toString()),
            metric("plan-stage", "纵向规划阶段原码", display.behavior?.stage?.toString()),
            metric("plan-target", "规划巡航目标", decimal(display.behavior?.cruiseTargetKph), "km/h"),
            metric("plan-jerk", "规划首点加加速度", decimal(display.behavior?.jerk), "m/s³"),
            metric("plan-source", "纵向规划来源", display.following?.source),
        ), "规划不是实际运动 · 车端风格不是 App 路线辅助模式"))
        add(panel("radar", "目标观察", "radarState", listOf(
            metric("lead-status", "前车选择", leadState("leadOne")),
            metric("lead-distance", "前车距离", decimal(display.lead?.distanceM), "m"),
            metric("lead-relative", "前车相对速度", decimal(display.lead?.relativeKph), "km/h"),
            metric("left-status", "左侧前方选择", leadState("leadLeft")),
            metric("left-distance", "左侧前方距离", decimal(display.leftLead?.distanceM), "m"),
            metric("left-relative", "左侧前方相对速度", decimal(display.leftLead?.relativeKph), "km/h"),
            metric("right-status", "右侧前方选择", leadState("leadRight")),
            metric("right-distance", "右侧前方距离", decimal(display.rightLead?.distanceM), "m"),
            metric("right-relative", "右侧前方相对速度", decimal(display.rightLead?.relativeKph), "km/h"),
            metric("second-status", "第二前车选择", leadState("leadTwo")),
            metric("second-distance", "第二前车距离", decimal(display.secondLead?.distanceM), "m"),
            metric("second-relative", "第二前车相对速度", decimal(display.secondLead?.relativeKph), "km/h"),
        ), "负相对速度表示接近 · 选中目标不证明位于相邻车道"))
        add(panel("sides", "车辆侧向观测", "carState", listOf(
            metric("blind-left", "左盲区", when (display.leftBlindspot) {
                true -> "触发"; false -> "未触发（非安全确认）"; null -> null
            }),
            metric("blind-right", "右盲区", when (display.rightBlindspot) {
                true -> "触发"; false -> "未触发（非安全确认）"; null -> null
            }),
            metric("line-left", "左车道线原码",
                (car?.get("leftLaneLine") as? Number)?.toInt()?.takeIf { it >= 0 }?.toString()),
            metric("line-right", "右车道线原码",
                (car?.get("rightLaneLine") as? Number)?.toInt()?.takeIf { it >= 0 }?.toString()),
        ), "原始观测 · 不推断车道身份、合法性或可通行"))
        add(panel("model", "模型质量与边界", "modelV2", listOf(1, 0, 2, 3).mapIndexed { index, probability ->
            metric("prob-$probability", listOf("左内边界", "左外侧", "右内边界", "右外侧")[index],
                decimal(display.quality?.lineProbabilities?.getOrNull(probability)?.times(100)), "%")
        } + listOf(
            metric("model-age", "模型帧龄", display.quality?.age?.toString()),
            metric("model-drop", "模型丢帧比例", decimal(display.quality?.dropPercent), "%"),
            metric("model-execution", "模型推理耗时", decimal(display.quality?.executionMs), "ms"),
            metric("edge-left-std", "左路缘标准差", decimal(display.quality?.edgeStds?.getOrNull(0)), "m"),
            metric("edge-right-std", "右路缘标准差", decimal(display.quality?.edgeStds?.getOrNull(1)), "m"),
        ), "模型概率不是线型、定位或变道授权 · 推理耗时不是传输延迟"))
        add(panel("result", "车端速度处理", "carrotMan", listOf(
            metric("desired-speed", "车端建议速度", display.desiredSpeedKph?.toString(), "km/h"),
            metric("adopted-limit", "车端采用限速", display.adoptedLimitKph?.toString(), "km/h"),
            metric("speed-source", "速度约束来源", display.desiredSource),
            metric("vehicle-navi-speed", "车辆自带导航限速",
                display.vehicleNavigation?.speedKph?.toString(), "km/h"),
            metric("vehicle-navi-active", "车辆自带导航激活", bool(result?.get("vehicleNaviActive"))),
            metric("vehicle-navi-available", "车辆自带导航可用", bool(display.vehicleNavigation?.available)),
            metric("vehicle-navi-section", "车辆自带区间状态", bool(display.vehicleNavigation?.sectionActive)),
        ) + buildList {
            if (telemetry?.carrotNavi?.let { it.connected == true && it.schemaVersion == 1 } != true) {
                display.events.forEachIndexed { index, event ->
                    add(metric("legacy-event-$index-type", "旧版测速事件 ${index + 1} 原码", event.type.toString()))
                    add(metric("legacy-event-$index-limit", "旧版事件限速", event.limitKph?.toString(), "km/h"))
                    add(metric("legacy-event-$index-distance", "旧版事件距离", event.distanceM.toString(), "m"))
                    event.description?.let { add(metric("legacy-event-$index-text", "旧版事件原文", it)) }
                }
            }
        }, "非高德原始道路限速 · 非导航接收或执行 ACK", "orange"))
        add(panel("navigation", "7000 导航结果", "carrotNavi", listOf(
            metric("navi-status", "接收状态", when (display.navigation) {
                NavigationReception.Guiding -> "引导中"; NavigationReception.OffRoute -> "偏航"
                NavigationReception.Disconnected -> "未连接"; NavigationReception.Idle -> "未引导"
                NavigationReception.Unsupported -> "不支持的版本"; else -> null
            }),
            metric("navi-current", "车端当前引导", display.currentGuidance?.text),
            metric("navi-current-road", "车端当前道路", display.currentGuidance?.roadName),
            metric("navi-current-distance", "车端当前动作距离", display.currentGuidance?.distanceM?.toString(), "m"),
            metric("navi-next", "车端随后引导", display.nextGuidance?.text),
            metric("navi-next-distance", "车端随后航段距离", display.nextGuidance?.distanceM?.toString(), "m"),
            metric("navi-lane-count", "车端路口条目数", display.navigationLanes?.count?.toString()),
            metric("navi-lane-flags", "车端推荐标记",
                display.navigationLanes?.recommendedIndices?.joinToString("、") { "${it + 1}" }
                    ?.ifEmpty { "无推荐标记" }),
            metric("journey-distance", "剩余距离", display.journey?.distanceM?.toString(), "m"),
            metric("journey-time", "剩余时间", display.journey?.timeSec?.toString(), "s"),
            metric("journey-progress", "行程进度", decimal(display.journey?.progress?.times(100)), "%"),
        ), "车端归一化接收结果 · 不是采用或执行确认"))
        add(panel("navi-events", "7000 测速与区间", "carrotNavi", buildList {
            normalizedEvents.forEachIndexed { index, event ->
                add(metric("event-$index-type", "测速事件 ${index + 1} 原码", event.type.toString()))
                add(metric("event-$index-limit", "事件 ${index + 1} 限速", event.limitKph?.toString(), "km/h"))
                add(metric("event-$index-distance", "事件 ${index + 1} 距离", event.distanceM.toString(), "m"))
            }
            add(metric("section-limit", "有效区间限速", display.section?.limitKph?.toString(), "km/h"))
            add(metric("section-average", "区间平均速度", decimal(display.section?.averageKph), "km/h"))
            add(metric("section-distance", "区间剩余距离", decimal(display.section?.remainingM), "m"))
            add(metric("section-progress", "区间进度", decimal(display.section?.progress?.times(100)), "%"))
        }, "新鲜、有效、未偏航的车端导航事件 · 不混用道路限速"))
        add(panel("navi-signal", "7000 导航灯组", "carrotNavi", buildList {
            add(metric("navi-signal-distance", "导航灯组距离", display.navigationSignal?.distanceM?.toString(), "m"))
            display.navigationSignal?.lamps?.forEach { lamp ->
                val name = mapOf("red" to "红灯", "left" to "左转", "green" to "直行", "right" to "右转",
                    "uturn" to "掉头")[lamp.direction] ?: lamp.direction
                add(metric("lamp-${lamp.direction}", name,
                    "${if (lamp.on) "亮" else "灭"} · ${lamp.remainingSec?.let { "$it s" } ?: "倒计时未知"}"))
            }
        }, "导航灯组不是 Tesla CAN 灯色或规划交通状态 · 不本机合成倒计时"))
    }
    return DashboardSnapshot(
        panels,
        road = telemetry.dashboardRoad(),
        driving = telemetry.drivingDisplay(display),
        // 7000 deviceState：只在帧新鲜时有值（values() 走 fresh()），过期显示 "--"
        device = deviceVitalsOf(values("deviceState")),
    )
}
