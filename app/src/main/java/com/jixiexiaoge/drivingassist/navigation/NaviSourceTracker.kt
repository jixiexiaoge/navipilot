package com.jixiexiaoge.drivingassist.navigation

import com.jixiexiaoge.drivingassist.LaneInfo

data class AmapLaneDisplaySnapshot(
    val lanes: List<LaneInfo>,
    val routeGeneration: Long,
    val receivedAtMs: Long,
)

data class AmapGuideExtras(
    val receivedAtMs: Long,
    val routeGeneration: Long,
    val roadName: String?,
    val destinationName: String?,
    val remainingDistanceM: Int?,
    val remainingTimeSec: Int?,
    val currentIcon: Int?,
    val nextIcon: Int?,
    val exitName: String?,
    val exitDirection: String?,
    val serviceName: String?,
    val serviceDistanceM: Int?,
    val currentSegmentSec: Int? = null,
    val nextSegmentSec: Int? = null,
    val totalTimeSec: Int? = null,
    val reportedRoadType: Int? = null,
    val totalTrafficLights: Int? = null,
    val remainingTrafficLights: Int? = null,
    val rawEta: String? = null,
    val serviceDistanceText: String? = null,
    val serviceType: Int? = null,
    val nextServiceName: String? = null,
    val nextServiceDistanceText: String? = null,
    val nextServiceType: Int? = null,
    /*
     * 引导点坐标（11.0.8）：7714 的 `guidance_current/next.point_lat/point_lon`。
     *
     * 腾讯探针 v52 起在 `guidance.intersections[]` 里给每个路口带 `inter_pos.pos` 坐标，
     * 按 idx 匹配到当前/下一动作后填入。坐标系已转成 WGS-84（与车辆位置同源），
     * 车端直接可用；null = 该动作没有坐标（不补 0,0）。
     */
    /**
     * 腾讯 RCLS 原始码（观察用）。
     *
     * **不能**直接当 Carrot 的道路类别用：两套码表语义不同（3 甚至是「快速路/主干道」混合）。
     * 只放在 observations 里给车端记录，控制走 `roadCategory`（已按核准表映射）。
     */
    val roadClassRaw: Int? = null,
    /**
     * 无法绑定到当前路线的总长候选（观察用）。
     *
     * 摘要没带 route_id、或与当前路线不一致时，它**不能**用于计算总长/已行驶距离
     * （可能是备选路线，也可能是上一次规划的残留），但丢掉又浪费 —— 放观察数据里。
     */
    val routeTotalCandidateM: Int? = null,
    val routeTotalCandidateId: String? = null,
    /** 路口限速候选（km/h）与年龄（观察用）。**不**进入道路限速控制字段。 */
    val limitCandidateKph: Int? = null,
    val limitCandidateAgeMs: Long? = null,
    val currentPointLat: Double? = null,
    val currentPointLon: Double? = null,
    val nextPointLat: Double? = null,
    val nextPointLon: Double? = null,
    val nextServiceDistanceM: Int? = null,
    val currentSegmentIndex: Int? = null,
)

enum class AmapRoadNoticeKind { Traffic, Situation }
data class AmapRoadSpeedLimit(
    val limitKph: Int,
    val routeGeneration: Long,
    val receivedAtMs: Long,
    val policyLimitKph: Int? = null,
    val policyReceivedAtMs: Long? = null,
)

data class AmapRoadNotice(
    val kind: AmapRoadNoticeKind,
    val text: String,
    val distanceM: Int?,
    val routeGeneration: Long,
    val receivedAtMs: Long,
)

/**
 * 已经组装好的相位（不是从高德广播字段推出来的）。
 *
 * 存在的理由：腾讯源的红绿灯语义与高德不同——高德 `AmapNavigationSignalSource.toSignal()`
 * 只认「红灯」和「绿灯+左转」两种已验证组合，普通绿灯直行会被保守撤销。
 * 腾讯源在探针里已经把灯色码表（3红/5绿/7黄）转成 App 语义，这里直接把整帧相位交进来，
 * 不再走高德那套 `status/direction` 组合判定。
 */
data class AmapSignalFrame(
    val data: TrafficSignalData,
    val routeGeneration: Long,
    val receivedAtMs: Long,
)

data class NaviPositionSample(
    val latitude: Double,
    val longitude: Double,
    val speedKph: Double?,
    val headingDeg: Double?,
    val receivedAtMs: Long,
    val roadName: String = "",
) {
    fun isFresh(nowMs: Long, timeoutMs: Long): Boolean =
        nowMs - receivedAtMs in 0..timeoutMs && validCoordinates(latitude, longitude)

    companion object {
        fun validCoordinates(latitude: Double, longitude: Double): Boolean =
            latitude.isFinite() && longitude.isFinite() &&
                latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
                (latitude != 0.0 || longitude != 0.0)
    }
}

/** Source clocks live outside CarrotManFields so unrelated copy/telemetry updates cannot refresh them. */
class NaviSourceTracker {
    private companion object {
        const val MIN_POLICY_LIMIT_KPH = 10
        const val MAX_POLICY_LIMIT_KPH = 200
        const val POLICY_LIMIT_STEP_KPH = 10
        const val MAX_RAW_LIMIT_KPH = 249
    }
    private val updatedAt = mutableMapOf<String, Long>()
    private var mapPosition: NaviPositionSample? = null
    private var phonePosition: NaviPositionSample? = null
    private var totalDistanceM: Int? = null
    private var sectionRemainingM: Double? = null
    private var sectionAverageKph: Double? = null
    private var sectionProgress: Double? = null
    private var guideExtras: AmapGuideExtras? = null
    private val roadNotices = mutableMapOf<AmapRoadNoticeKind, AmapRoadNotice>()
    private var trafficSegments: AmapTrafficSegments? = null
    private var roadSpeedLimit: AmapRoadSpeedLimit? = null
    private var cruiseLights: AmapCruiseSnapshot? = null
    private var cruiseRoad: AmapCruiseRoad? = null
    private var sectionDisplay: AmapSectionDisplay? = null
    private var lastReadOnlySampleMs: Long? = null
    private var laneDisplay: AmapLaneDisplaySnapshot? = null
    private var lastLaneDisplayReceiptMs: Long? = null
    private var roadCategory: AmapRoadCategorySource? = null
    private var navigationSignal: AmapNavigationSignalSource? = null
    private var displayNavigationSignal: AmapNavigationSignalSource? = null
    /** 整帧相位（腾讯源）。与 [navigationSignal] 互斥使用，谁有值听谁的（见 `NaviStreamManager`）。 */
    private var signalFrame: AmapSignalFrame? = null
    private var laneCurrent: AmapLaneDisplaySnapshot? = null
    private val controlSourceReceipts = mutableMapOf<String, Long>()
    private var lastPublicationMs: Long? = null
    private var lastAmapSelected: Boolean? = null
    private var route: AmapRouteSource? = null
    private var sdi: AmapSdiSource? = null
    private var secondarySdi: AmapSdiSource? = null
    private var section: AmapSectionSource? = null
    private var offRoute: OffRouteSource? = null

    data class OffRouteSource(val value: Boolean, val routeGeneration: Long, val receivedAtMs: Long)

    @Synchronized
    fun updateOffRoute(value: Boolean?, routeGeneration: Long, receivedAtMs: Long) {
        offRoute = value?.let { OffRouteSource(it, routeGeneration, receivedAtMs) }
    }

    @Synchronized
    fun updateRoute(value: AmapRouteSource) {
        if (!acceptControlReceipt("route", value.routeGeneration, value.receivedAtMs)) return
        route = value
        update("route", nowMs = value.receivedAtMs)
    }

    @Synchronized
    fun updateSdi(value: AmapSdiSource?, routeGeneration: Long, receivedAtMs: Long, secondary: Boolean = false) {
        val name = if (secondary) "sdi_secondary" else "sdi"
        if (!acceptControlReceipt(name, routeGeneration, receivedAtMs)) return
        if (secondary) secondarySdi = value else sdi = value
        if (value == null) invalidate(name) else update(name, nowMs = receivedAtMs)
    }

    private fun acceptControlReceipt(name: String, routeGeneration: Long, receivedAtMs: Long): Boolean {
        val boundary = updatedAt["ui_route_changed"]
        val equalAllowed = name != "lane_current" && receivedAtMs == boundary
        val afterBoundary = boundary == null || receivedAtMs > boundary || equalAllowed
        val advancing = controlSourceReceipts[name]?.let { receivedAtMs > it } ?: true
        val sameRoute = guideExtras?.let { it.routeGeneration == routeGeneration } ?: true
        if (!afterBoundary || !advancing || !sameRoute) return false
        controlSourceReceipts[name] = receivedAtMs
        return true
    }

    @Synchronized
    fun updateRoadCategory(roadType: Int?, routeGeneration: Long, receivedAtMs: Long) {
        if (!acceptControlReceipt("road_category", routeGeneration, receivedAtMs)) return
        roadCategory = roadType?.takeIf { it in 0..10 }?.let {
            AmapRoadCategorySource(it, routeGeneration, receivedAtMs)
        }
        if (roadCategory != null) update("road_category", nowMs = receivedAtMs)
        else invalidate("road_category")
    }

    @Synchronized
    fun updateNavigationSignal(
        status: Int?, direction: Int?, countdownSec: Int?, routeGeneration: Long, receivedAtMs: Long,
    ) {
        if (!acceptControlReceipt("traffic_signal", routeGeneration, receivedAtMs)) return
        val received = if (status != null && direction != null && countdownSec != null) {
            AmapNavigationSignalSource(status, direction, countdownSec, routeGeneration, receivedAtMs)
        } else null
        displayNavigationSignal = received?.takeIf { it.toDisplaySignal(receivedAtMs) != null }
        navigationSignal = received?.takeIf { it.toSignal(receivedAtMs) != null }
    }

    /**
     * 直接注入一帧已组装好的相位（腾讯源专用；高德路径继续走 [updateNavigationSignal]）。
     *
     * 收到的 receipt 语义与高德那条完全一致：同一路线、时间前进、在 `ui_route_changed` 之后。
     * `null` = 这一帧没有可用相位（黄灯、无灯、过期），整条流应撤销。
     */
    @Synchronized
    fun updateSignalFrame(value: TrafficSignalData?, routeGeneration: Long, receivedAtMs: Long) {
        if (value == null) {
            /*
             * 撤销**不受「receipt 必须前进」约束**。
             *
             * 灯车帧的 receipt 是回拨过的「事件发生时刻」（`receivedAtMs - light.ageMs`）。
             * 灯事件停更时 ageMs 越来越大，回拨后的 receipt 反而比上一帧**更小** ——
             * 如果撤销也走 advancing 检查，这条「这一帧没有相位」会被静默丢弃，
             * 车端继续显示上一帧的相位直到发布 TTL 到期。撤销只是「现在没有事实」，
             * 与时间戳先后无关；路线与 boundary 两道闸仍然照查。
             */
            val boundary = updatedAt["ui_route_changed"]
            val sameRoute = guideExtras?.let { it.routeGeneration == routeGeneration } ?: true
            if (!sameRoute) return
            if (boundary != null && receivedAtMs < boundary) return
            signalFrame = null
            return
        }
        if (!acceptControlReceipt("traffic_signal", routeGeneration, receivedAtMs)) return
        signalFrame = AmapSignalFrame(value, routeGeneration, receivedAtMs)
    }

    /**
     * @return true = 这一帧被接受（receipt 前进、同路线、在 ui_route_changed 之后）；
     *         false = 被拒（此时**不应**刷新 `lane_current` 的源时钟，否则会出现
     *         「旧车道图配新时钟」，旧图被当成当前路口图继续上发）。
     */
    @Synchronized
    fun updateLaneCurrent(lanes: List<LaneInfo>?, routeGeneration: Long, receivedAtMs: Long): Boolean {
        if (!acceptControlReceipt("lane_current", routeGeneration, receivedAtMs)) return false
        laneCurrent = lanes?.takeIf { it.size in 1..16 }?.let {
            AmapLaneDisplaySnapshot(it.toList(), routeGeneration, receivedAtMs)
        }
        return true
    }

    @Synchronized
    fun publicationSnapshot(nowMs: Long, amapSelected: Boolean): Snapshot {
        if ((!amapSelected && lastAmapSelected != false) || lastPublicationMs?.let { nowMs < it } == true) {
            stopNavigation(nowMs)
            update("ui_route_changed", nowMs = nowMs)
        }
        lastAmapSelected = amapSelected
        lastPublicationMs = nowMs
        return snapshot()
    }

    @Synchronized
    fun updateLaneDisplay(lanes: List<LaneInfo>?, routeGeneration: Long, nowMs: Long) {
        val boundary = updatedAt["ui_route_changed"]
        laneDisplay = lanes?.takeIf {
            it.size in 1..16 && (boundary == null || nowMs > boundary) &&
                (lastLaneDisplayReceiptMs == null || nowMs > lastLaneDisplayReceiptMs!!)
        }?.let { AmapLaneDisplaySnapshot(it.toList(), routeGeneration, nowMs) }
        lastLaneDisplayReceiptMs = maxOf(lastLaneDisplayReceiptMs ?: Long.MIN_VALUE, nowMs)
    }

    @Synchronized
    fun updateCruiseRoad(value: AmapCruiseRoad?) {
        cruiseRoad = value
    }

    @Synchronized
    fun updateSectionDisplay(value: AmapSectionDisplay?) {
        sectionDisplay = value
    }

    @Synchronized
    fun clearCruise() {
        cruiseRoad = null
        cruiseLights = null
    }

    /** Reuses the foreground sampler; rollback/source changes permanently withdraw display-only caches. */
    @Synchronized
    fun sampleReadOnly(nowMs: Long, amapSelected: Boolean): Snapshot {
        if (!amapSelected || lastReadOnlySampleMs?.let { nowMs < it } == true) {
            clearCruise()
            sectionDisplay = null
            laneDisplay = null
            displayNavigationSignal = null
        }
        if (guideExtras?.let { nowMs - it.receivedAtMs in 0..NaviV2Constants.STALE_TIMEOUT_MS } != true) {
            laneDisplay = null
        }
        lastReadOnlySampleMs = nowMs
        return snapshot()
    }

    @Synchronized
    fun updateCruiseLights(lamps: List<AmapCruiseLamp>?, nowMs: Long = System.currentTimeMillis()) {
        cruiseLights = lamps?.takeIf { it.isNotEmpty() }?.let { AmapCruiseSnapshot(it.toList(), nowMs) }
    }

    @Synchronized
    fun updateRoadSpeedLimit(
        limitKph: Int,
        routeGeneration: Long,
        nowMs: Long = System.currentTimeMillis(),
        policyLimitKph: Int? = null,
        policyReceivedAtMs: Long = nowMs,
    ) {
        roadSpeedLimit = limitKph.takeIf { it in 1..249 }?.let {
            AmapRoadSpeedLimit(it, routeGeneration, nowMs,
                policyLimitKph?.takeIf { policy ->
                    policy in MIN_POLICY_LIMIT_KPH..MAX_POLICY_LIMIT_KPH && policy % POLICY_LIMIT_STEP_KPH == 0
                },
                policyReceivedAtMs.takeIf { policyLimitKph != null })
        }
    }

    @Synchronized
    fun updateTrafficSegments(value: AmapTrafficSegments?) {
        trafficSegments = value
    }

    @Synchronized
    fun updateRoadNotice(
        kind: AmapRoadNoticeKind,
        text: String,
        distanceM: Int?,
        routeGeneration: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (text.isBlank()) roadNotices.remove(kind)
        else roadNotices[kind] = AmapRoadNotice(kind, text.trim(), distanceM?.takeIf { it > 0 }, routeGeneration, nowMs)
    }

    @Synchronized
    fun updateGuideExtras(extras: AmapGuideExtras) {
        if (guideExtras?.let {
                extras.routeGeneration != it.routeGeneration ||
                    extras.receivedAtMs - it.receivedAtMs !in 0..NaviV2Constants.STALE_TIMEOUT_MS
            } == true) {
            laneDisplay = null
        }
        guideExtras = extras
    }

    @Synchronized
    fun resetGuideDisplay(nowMs: Long = System.currentTimeMillis()) {
        invalidate("guidance_current", "guidance_next", "route", "lane_current", "lane_ahead", "road_category", "traffic_signal",
            "road_limit", "sdi", "sdi_secondary", "section")
        sectionRemainingM = null
        sectionAverageKph = null
        sectionProgress = null
        sectionDisplay = null
        guideExtras = null
        roadNotices.clear()
        trafficSegments = null
        roadSpeedLimit = null
        lastLaneDisplayReceiptMs = null
        controlSourceReceipts.clear()
        update("ui_route_changed", nowMs = nowMs)
    }

    @Synchronized
    fun update(vararg names: String, nowMs: Long = System.currentTimeMillis()) {
        names.forEach { updatedAt[it] = nowMs }
    }

    @Synchronized
    fun invalidate(vararg names: String) {
        names.forEach { updatedAt.remove(it) }
        if ("lane_current" in names) laneDisplay = null
        if ("lane_current" in names) laneCurrent = null
        if ("road_category" in names) roadCategory = null
        if ("route" in names) route = null
        if ("road_limit" in names) roadSpeedLimit = null
        if ("sdi" in names) sdi = null
        if ("sdi_secondary" in names) secondarySdi = null
        if ("section" in names) section = null
        if ("traffic_signal" in names) {
            navigationSignal = null
            displayNavigationSignal = null
            signalFrame = null
        }
    }

    @Synchronized
    fun updatePosition(sample: NaviPositionSample, mapMatched: Boolean) {
        if (mapMatched) mapPosition = sample else phonePosition = sample
    }

    /**
     * 显式撤销位置（不改任何已有调用方的行为，纯新增）。
     *
     * 为什么需要：`updatePosition` 只能写不能撤，位置样本又自带 receipt，
     * 所以「这个源已经没有可信位置了」只能靠**停止刷新 + 等 TTL 自然过期**表达，
     * 中间最长会有 10 秒仍在发旧坐标。腾讯源被切走/断流时就属于这种情况：
     * 它明明已经不知道车在哪，却还在把上一次的坐标当成当前事实发出去。
     */
    @Synchronized
    fun clearPosition() {
        mapPosition = null
        phonePosition = null
    }

    @Synchronized
    fun updateRouteTotal(distanceM: Int) {
        totalDistanceM = distanceM.takeIf { it > 0 }
    }

    @Synchronized
    fun updateSection(remainingM: Double?, averageKph: Double?, progress: Double?,
        nowMs: Long = System.currentTimeMillis(), speedLimitKph: Int? = null, routeGeneration: Long = 0,
        /** 见 [AmapSectionSource.authoritative]：只有腾讯真实区间事件才为 true。 */
        authoritative: Boolean = false,
        expiresAtMs: Long? = null) {
        val validRemaining = remainingM?.takeIf { it.isFinite() && it >= 1 }
        val validLimit = speedLimitKph?.takeIf { it in 1..MAX_RAW_LIMIT_KPH }
        if ((validRemaining != null && validLimit != null) || !authoritative) {
            if (!acceptControlReceipt("section", routeGeneration, nowMs)) return
        } else {
            // Withdrawals must work even when the previous source receipt is equal or later.
            val sameRoute = guideExtras?.let { it.routeGeneration == routeGeneration } != false
            val afterBoundary = updatedAt["ui_route_changed"]?.let { nowMs >= it } != false
            if (!sameRoute || !afterBoundary) return
        }
        sectionRemainingM = remainingM
        sectionAverageKph = averageKph
        sectionProgress = progress
        section = validRemaining?.let { remaining ->
            validLimit?.let { limit ->
                AmapSectionSource(
                    limit, remaining, averageKph, progress, routeGeneration, nowMs,
                    authoritative = authoritative,
                    expiresAtMs = expiresAtMs,
                )
            }
        }
        update("section", nowMs = nowMs)
    }

    @Synchronized
    fun stopNavigation(nowMs: Long = System.currentTimeMillis()) {
        offRoute = null
        invalidate("guidance_current", "guidance_next", "route", "road_limit", "sdi", "sdi_secondary", "lane_ahead",
            "section", "traffic_signal", "lane_current", "road_category")
        totalDistanceM = null
        sectionRemainingM = null
        sectionAverageKph = null
        sectionProgress = null
        guideExtras = null
        roadNotices.clear()
        trafficSegments = null
        roadSpeedLimit = null
        sectionDisplay = null
        clearCruise()
        lastLaneDisplayReceiptMs = null
        controlSourceReceipts.clear()
        invalidate("ui_route_changed")
        update("navigation_status", nowMs = nowMs)
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(
        updatedAt.toMap(), mapPosition, phonePosition, totalDistanceM,
        sectionRemainingM, sectionAverageKph, sectionProgress,
        guideExtras,
        roadNotices.values.toList(),
        trafficSegments,
        roadSpeedLimit,
        cruiseLights,
        cruiseRoad,
        sectionDisplay,
        laneDisplay,
        roadCategory,
        navigationSignal,
        laneCurrent,
        displayNavigationSignal,
        route, sdi, secondarySdi, section,
        signalFrame,
        offRoute,
    )

    data class Snapshot(
        val updatedAt: Map<String, Long>,
        val mapPosition: NaviPositionSample?,
        val phonePosition: NaviPositionSample?,
        val totalDistanceM: Int?,
        val sectionRemainingM: Double?,
        val sectionAverageKph: Double?,
        val sectionProgress: Double?,
        val guideExtras: AmapGuideExtras? = null,
        val roadNotices: List<AmapRoadNotice> = emptyList(),
        val trafficSegments: AmapTrafficSegments? = null,
        val roadSpeedLimit: AmapRoadSpeedLimit? = null,
        val cruiseLights: AmapCruiseSnapshot? = null,
        val cruiseRoad: AmapCruiseRoad? = null,
        val sectionDisplay: AmapSectionDisplay? = null,
        val laneDisplay: AmapLaneDisplaySnapshot? = null,
        val roadCategory: AmapRoadCategorySource? = null,
        val navigationSignal: AmapNavigationSignalSource? = null,
        val laneCurrent: AmapLaneDisplaySnapshot? = null,
        val displayNavigationSignal: AmapNavigationSignalSource? = null,
        val route: AmapRouteSource? = null,
        val sdi: AmapSdiSource? = null,
        val secondarySdi: AmapSdiSource? = null,
        val section: AmapSectionSource? = null,
        /** 整帧相位（腾讯源）；高德源恒为 null，此时走 [navigationSignal]。 */
        val signalFrame: AmapSignalFrame? = null,
        val offRoute: OffRouteSource? = null,
    ) {
        fun isFresh(name: String, nowMs: Long, timeoutMs: Long): Boolean =
            updatedAt[name]?.let { nowMs - it in 0..timeoutMs } == true

        fun position(nowMs: Long, timeoutMs: Long, amapSelected: Boolean = true): NaviPositionSample? =
            mapPosition?.takeIf { amapSelected && it.isFresh(nowMs, timeoutMs) }
                ?: phonePosition?.takeIf { it.isFresh(nowMs, timeoutMs) }
    }
}
