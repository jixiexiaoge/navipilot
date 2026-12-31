package com.jixiexiaoge.drivingassist.navigation

import android.util.Log
import com.jixiexiaoge.drivingassist.CarrotManFields
import com.navipilot.amap2tesla.ProjectionState
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

internal data class NaviDeliverySnapshot(
    val ready: Boolean = false,
    val enqueuedStreams: Set<String> = emptySet(),
    val withdrawnStreams: Set<String> = emptySet(),
)

/**
 * 车端状态栏要显示的本地链路状态（`camera_state` / `composition_state` 两流）。
 *
 * 抽成 data class 是为了让单测能注入固定值；生产路径默认直接读 [ProjectionState]。
 */
data class NaviLocalState(
    /** 8080 镜像投屏是否在跑 */
    val mirroring: Boolean = false,
    /** 虚拟屏 id，-1 = 没有 */
    val displayId: Int = -1,
    /** 地图 WebView 是否已挂到虚拟屏上 */
    val mapActive: Boolean = false,
)

/** Polled by the lifecycle on the main dispatcher; only acknowledged enqueues enter the dedup cache. */
class NaviStreamManager(
    private val client: NaviWebSocketV2Client,
    private val sources: NaviSourceTracker = NaviSourceTracker(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val signalWorld: SignalWorldSource = StoreSignalWorldSource,
    private val suppressHighwayLeftGuidance: () -> Boolean = { true },
    private val localState: () -> NaviLocalState = ::readProjectionState,
    /**
     * 车端车速（km/h），用于派生 `time_sec`。默认 null = 不派生（高德行为完全不变）。
     *
     * 只用 `carState.vEgo`（车端权威）；**不要**拿腾讯 48 的 speed 顶替 ——
     * 两者不同源，静默混用会让车端看到错误的倒计时。
     */
    private val vehicleSpeedKph: () -> Double? = { null },
    /**
     * 额外的**观察**载荷（腾讯源专用），会并进 `route.observations`。
     *
     * 默认 null = 不带，高德行为完全不变。这里只放"车端能收、但不能驱动车辆"的值：
     * 语义没核准到能控车的字段一律走这条路（例如区间测速），不要偷偷填进 CarrotManFields。
     */
    private val extraObservations: () -> JSONObject? = { null },
    private val webRouteClient: TencentWebRouteClient = TencentWebRouteClient(),
) {
    companion object {
        private const val TAG = "NaviStreamMgr"
        const val CHECK_INTERVAL_MS = 200L

        /**
         * `crossroad` 的展示上限。
         *
         * 车端协议本身允许到 100 km，但 `cluster_renderer.py:5578` 是把它当**脚注**用
         * （`JCT 120m`），十公里外就挂个 JCT 只会占地方。2 km 是「下一个路口」的合理视野。
         */
        private const val CROSSROAD_MAX_DISTANCE_M = 2000
    }

    private data class SentState(val present: Boolean, val value: String?, val sentAtMs: Long,
        val sourceTimestampMs: Long, val reason: String? = null)

    /**
     * 一条流最近一次**决策**（不是最近一次成功入队）。
     *
     * `sent` 只记成功入队的帧，所以单看它分不清「从未尝试」「未协商」「发送失败」。
     * 这里在实际决策点留一份，并带上**尝试那一刻**的归属（代次+会话+revision）。
     */
    private data class StreamDecision(
        val outcome: String,
        val reason: String,
        /** 源 receipt（墙钟）。年龄在生成摘要时才算，不在决策时算完长期复用。 */
        val sourceReceiptMs: Long?,
        val binding: NaviBinding,
    )

    /** 派生 time_sec 用的车速低通（3 拍），只在派生路径使用，不改 speed 流 */
    private var smoothedSpeedKph = 0.0

    private val sent = mutableMapOf<String, SentState>()
    private val decisions = mutableMapOf<String, StreamDecision>()
    private val enabled = mutableMapOf<String, Boolean>()
    private val sourceReceipts = mutableMapOf<String, Long>()
    private var running = false
    private var foreground = false
    /** 最近一次被判定为「不可信」的限速值，仅用于把丢弃日志压成每条一次。 */
    private var invalidRoadLimit: Int? = null

    /** 最近一次参与 `traffic_signal` 合成的 7711 世界量，仅用于诊断面板 */
    private var lastSignalWorld: SignalWorld? = null

    /** 最近一次合成的相位来源：car / amap / car_out_of_range / none */
    private var lastSignalChosen: String = "none"

    @Synchronized
    fun start() {
        running = true
        sent.clear()
        decisions.clear()
        sourceReceipts.clear()
    }

    @Synchronized
    fun stop() {
        // 断开前把仍然 present 的流显式撤销：否则 CP 侧会一直保留断线前的限速/引导/车道，
        // 直到它自己的 stale_timeout 兜底（或永远不兜底）。撤销不参与节流。
        if (running && client.isReady()) {
            val now = clock()
            sent.filterValues { it.present }.keys.forEach { name ->
                runCatching {
                    client.sendJsonData(name, false, null, reason = "stream_stopped", sourceTimestampMs = now)
                }
            }
        }
        running = false
        sent.clear()
        sourceReceipts.clear()
    }

    @Synchronized
    fun setStreamEnabled(name: String, enabled: Boolean) {
        this.enabled[name] = enabled
    }

    @Synchronized
    fun sendAppStatus(foreground: Boolean) {
        this.foreground = foreground
        if (running && client.isReady()) publish("app_status", AppStatusData(foreground).toJson())
    }

    @Synchronized
    fun update(
        fields: CarrotManFields,
        selected: Boolean = true,
        /**
         * 备用来源槽（腾讯源）。`null` = 用构造时那一个（高德），也就是原来的行为。
         *
         * 为什么按「每次传入」而不是「换一个 NaviStreamManager」：
         * 去重缓存 `sent`、来源时钟 `sourceReceipts` 都是每个实例一份，两个实例会各自
         * 维护一份「已发过什么」，切换时要清两遍、还容易漏。共用一个实例、只换数据来源，
         * 切换等同于换指针，车端看到的是同一条流的连续更新。
         */
        sourcesOverride: NaviSourceTracker? = null,
        /**
         * 腾讯源专用字段对象：`null` = 用 `fields`（高德，原行为）。
         *
         * 为什么不共用一个 `CarrotManFields`：guidance/route/lane/sdi 全部直接读
         * `fields.*`，共用会让两种来源互相污染，切模式时尤其明显。
         */
        fieldsOverride: CarrotManFields? = null,
        speedOnly: Boolean = false,
        observationsOverride: JSONObject? = null,
        polylineOverride: List<Pair<Double, Double>>? = null,
        laneAheadOverride: org.json.JSONArray? = null,
        publication: NaviSourceTracker.Snapshot? = null,
    ) {
        if (!running || !client.isReady()) return
        val now = clock()
        val tracker = sourcesOverride ?: sources
        // 所有流一律读 f：腾讯传入自己的字段对象，高德保持原行为。
        val f = fieldsOverride ?: fields
        val source = publication ?: tracker.publicationSnapshot(now, selected)
        val offRoute = source.offRoute?.takeIf {
            selected && f.isNavigating && it.routeGeneration == f.noaRouteGeneration &&
                now - it.receivedAtMs in 0..staleTimeout("navigation_status")
        }?.value
        fun fresh(sourceName: String, streamName: String = sourceName): Boolean =
            selected && source.isFresh(sourceName, now, staleTimeout(streamName)) &&
                (source.updatedAt[sourceName] ?: Long.MIN_VALUE) >=
                (source.updatedAt["ui_route_changed"] ?: Long.MIN_VALUE)
        val position = source.position(now, staleTimeout("vehicle"), selected)
        sourceReceipts.clear()
        sourceReceipts.putAll(source.updatedAt)
        position?.let { sourceReceipts["vehicle"] = it.receivedAtMs }
        val extras = source.guideExtras?.takeIf {
            it.routeGeneration == f.noaRouteGeneration &&
                now - it.receivedAtMs in 0..staleTimeout("guidance_current")
        }
        fun segmentTime(stream: String, value: Int?): Int? =
            value?.takeIf { extras?.receivedAtMs == source.updatedAt[stream] }

        /*
         * 腾讯源没有 guideExtras（那是高德广播写的），所以 time_sec 一直是空。
         * 这里用「到动作点距离 / 车端车速」派生一个；只在两个前提都满足时出值：
         *   - 该流本身新鲜（用同一 staleTimeout）；
         *   - 距离在 1..5000m、车速在 1..150km/h（静止/超距一律不给，避免荒谬倒计时）。
         * 高德原生值存在时不派生（不覆盖已验证行为）。
         */
        val derivedSpeedKph = vehicleSpeedKph()
            ?.takeIf { it.isFinite() && it in 1.0..150.0 }
            ?.let { v ->
                smoothedSpeedKph = if (smoothedSpeedKph <= 0.0) v else 0.7 * smoothedSpeedKph + 0.3 * v
                smoothedSpeedKph
            } ?: run { smoothedSpeedKph = 0.0; null }

        fun derivedTimeSec(stream: String, distanceM: Int?): Int? {
            if (extras != null) return null
            val receipt = source.updatedAt[stream] ?: return null
            if (now - receipt !in 0..staleTimeout(stream)) return null
            // 换算与边界在纯函数里（可单测），这里只负责"该不该算"
            return GuidanceTimeDerivation.of(distanceM, derivedSpeedKph)
        }
        publish("vehicle", position?.let {
            VehicleData(it.latitude, it.longitude, it.headingDeg, it.speedKph,
                roadName = it.roadName).toJson()
        })
        val categorySource = source.roadCategory?.takeIf {
            selected && f.isNavigating && it.routeGeneration == f.noaRouteGeneration &&
                fresh("road_category", "lane_current") &&
                now - it.receivedAtMs in 0..staleTimeout("lane_current")
        }
        val filterLeft = suppressHighwayLeftGuidance()
        val suppressCurrent = LeftGuidancePolicy.suppress(f.nTBTTurnType, categorySource, filterLeft)
        val suppressNext = LeftGuidancePolicy.suppress(f.nTBTTurnTypeNext, categorySource, filterLeft)
        val currentSourceValid = offRoute != true && f.isNavigating && fresh("guidance_current") &&
            f.nTBTTurnType >= 0 && f.nTBTDist >= 0
        val currentValid = currentSourceValid && !suppressCurrent
        val nextValid = offRoute != true && !suppressNext && f.isNavigating && fresh("guidance_next") &&
            f.nTBTTurnTypeNext >= 0 && f.nTBTDistNext >= 0
        fun bindCategoryReceipt(stream: String, turnCode: Int) {
            if (LeftGuidancePolicy.suppress(turnCode, null, filterLeft)) {
                categorySource?.let {
                    sourceReceipts[stream] = minOf(sourceReceipts[stream] ?: now, it.receivedAtMs)
                }
            }
        }
        bindCategoryReceipt("guidance_current", f.nTBTTurnType)
        bindCategoryReceipt("guidance_next", f.nTBTTurnTypeNext)
        publish("guidance_current", if (currentValid) GuidanceData(
            distanceM = f.nTBTDist,
            turnType = f.nTBTTurnType,
            mainText = f.szTBTMainText,
            nearDirection = f.szNearDirName,
            farDirection = f.szFarDirName,
            // 2026-11-06 修正：road_name 原来是 szNearDirName（= 下一条路名），
            // 等于同一份数据既当"当前道路"又当"近方向"，车端「当前道路」会显示方向名。
            // 引导点所在的路就是当前行驶的路 → 用 szPosRoadName。
            roadName = f.szPosRoadName,
            timeSec = segmentTime("guidance_current", extras?.currentSegmentSec)
                ?: derivedTimeSec("guidance_current", f.nTBTDist),
            // 引导点坐标（腾讯探针 v52 起提供，已转 WGS-84）；缺失保持 null 不下发
            pointLat = extras?.currentPointLat,
            pointLon = extras?.currentPointLon,
        ).toJson() else null, if (suppressCurrent) LeftGuidancePolicy.WITHDRAWAL_REASON else "source_absent_or_stale")
        publish("guidance_next", if (nextValid) GuidanceData(
            distanceM = f.nTBTDistNext,
            turnType = f.nTBTTurnTypeNext,
            mainText = f.szTBTMainTextNext,
            // 下一段的近方向 = 再下一条路名（szFarDirName），远方向我们没有第三段，留空。
            // 原来这里只填了 road_name、near/far 全空，车端下一段的方向牌一直是空的。
            nearDirection = f.szFarDirName,
            roadName = f.szNearDirName,
            timeSec = segmentTime("guidance_next", extras?.nextSegmentSec)
                ?: derivedTimeSec("guidance_next", f.nTBTDistNext),
            pointLat = extras?.nextPointLat,
            pointLon = extras?.nextPointLon,
        ).toJson() else null, if (suppressNext) LeftGuidancePolicy.WITHDRAWAL_REASON else "source_absent_or_stale")

        val route = source.route?.takeIf {
            offRoute != true && f.isNavigating &&
                it.routeGeneration == f.noaRouteGeneration && fresh("route") &&
                it.remainingDistanceM != null && it.remainingTimeSec != null
        }
        val routeValid = route != null
        val webRouteSnapshot = if (f.isNavigating && offRoute != true && position != null &&
            NaviPositionSample.validCoordinates(f.goalPosY, f.goalPosX)
        ) {
            webRouteClient.getSnapshot(
                egoLatWgs = position.latitude,
                egoLonWgs = position.longitude,
                goalLatWgs = f.goalPosY,
                goalLonWgs = f.goalPosX,
                routeGeneration = f.noaRouteGeneration.toLong(),
                headingDeg = position.headingDeg,
                speedKph = position.speedKph,
                expectedRemainingDistanceM = route?.remainingDistanceM,
            )
        } else {
            if (!f.isNavigating) webRouteClient.clear()
            null
        }
        publish("route", route?.let {
            val remaining = requireNotNull(it.remainingDistanceM)
            val total = it.totalDistanceM?.takeIf { distance -> distance >= remaining }
            RouteData(
                remainDistanceM = remaining,
                remainTimeSec = requireNotNull(it.remainingTimeSec),
                totalDistanceM = total,
                movedDistanceM = total?.minus(remaining),
                polyline = polylineOverride ?: (webRouteSnapshot?.polyline ?: emptyList()),
                /*
                 * 观察数据：只在 route 本来就有效时附加（不为观察数据伪造 route.present）。
                 * 车端能收到、能记录，但**不参与控制** —— 语义没核准到能驱动车辆的字段都在这里。
                 */
                observations = buildObservations(
                    extras,
                    observationsOverride ?: extraObservations(),
                    webRouteSnapshot?.toObservationJson(),
                ),
            ).toJson()
        })
        val guiding = f.isNavigating && (currentSourceValid || routeValid) &&
            fresh("navigation_status")
        publish("navigation_status", NavigationStatusData(
            mode = if (guiding) "guiding" else "idle",
            guidanceActive = guiding,
            routePresent = routeValid,
            offRoute = offRoute,
        ).toJson())

        val rawLimit = source.roadSpeedLimit?.takeIf {
            selected && f.isNavigating && it.routeGeneration == f.noaRouteGeneration &&
                now - it.receivedAtMs in 0..staleTimeout("speed")
        }
        // The raw snapshot remains a map observation; only an explicitly source-bound
        // navigation policy may replace the wire value. Local/UI fields are not authority.
        val policyLimit = rawLimit?.policyLimitKph?.takeIf {
            rawLimit.policyReceivedAtMs?.let { receipt ->
                now - receipt in 0..staleTimeout("speed")
            } == true
        }
        val roadLimit = policyLimit ?: rawLimit?.limitKph
        // 判定口径统一在 `isPlausibleRoadLimitKph()`（10 的倍数 + 10..200）。
        // 不合法时撤销该字段而不是发给车端：55/25 这类值来自解析错位，
        // 发过去会让仪表显示一个不存在的限速牌。日志只记一次，避免每秒刷屏。
        val compatibleLimit = roadLimit?.takeIf { it.isPlausibleRoadLimitKph() }
        if (roadLimit != null && compatibleLimit == null && invalidRoadLimit != roadLimit) {
            Log.w(TAG, "道路限速 $roadLimit 不是 10 的倍数或超出 10..200，撤销该字段而不下发")
            invalidRoadLimit = roadLimit
        } else if (compatibleLimit != null) {
            invalidRoadLimit = null
        }
        // ── SDI：7706 是唯一权威，7714 只做「同值镜像」 ──────────────────────
        // carrot 侧 carrot_serv.update()（7706）与 _apply_carrot_navi_speed()（7714）
        // 写的是同一组 self.nSdi* 字段，两条链路频率都在 1Hz 上下，谁后到谁生效。
        // 之前 7714 的 primarySdi 取 source.sdi（另一套来源，且没有 section_type），
        // 与 7706 的 CAMERA_TYPE 解析值不同 → 车端 nSdiType 在 2/3/4 之间来回跳，
        // 区间测速的开始播报会丢、结束播报会重复、xSpdDist 在起点距离与剩余距离间摆动。
        // 现在两边都取 f.nSdi*，值相同 → 覆盖顺序不再重要。
        /*
         * 2026-11-15：值仍然取 fields，但「还能不能发」改由来源快照判定。
         *
         * fields 是共享结构，导航结束/断流时**没有任何人一定会去清它**：高德只在 NaviEnd
         * 广播里清（`stoppedFields`），断流没有广播，于是最后一条测速点会被一直发下去。
         * 这里按主/副各自的 tracker 快照校验「仍在导航 + 同一条路线 + receipt 还在 TTL 内」，
         * 任一不成立就撤掉。
         *
         * 只撤 SDI 字段，不撤整条 `speed` 流：`currentKph` / `roadLimitKph` 与测速点是两件事，
         * 导航结束后车速仍应继续上发。
         *
         * 老路径（该源从没往 tracker 写过 SDI）返回 true，维持原行为——不凭猜测去改高德。
         */
        fun sdiUsable(src: AmapSdiSource?): Boolean = when {
            !f.isNavigating -> false
            src == null -> true
            // 代次必须与 fields 一致：重规划后 generation +1，旧测速点立刻失效，
            // 不能靠 10 秒 TTL 等它自然过期（那 10 秒里车端按旧路线播报测速）。
            src.routeGeneration != f.noaRouteGeneration -> false
            else -> now - src.receivedAtMs in 0..staleTimeout("speed")
        }
        /*
         * 区间测速（11.0.5）：走 `SpeedData.section{}` 独立分支，不再塞进 SDI。
         *
         * 车端 `_update_sdi()` 只认主测速点的 type/limit，SDI 里的 block 字段又和主点共用
         * 同一个对象 —— 于是「区间 100 / 剩余 300」会被拼成「主点 80 / 剩余 300」。
         * 现在区间由 [com.jixiexiaoge.drivingassist.navigation.AmapSectionSource] 单独承载，
         * 车端有独立的 `section_active` 分支，两套事实互不覆盖。
         *
         * 校验与其它控制数据一致：来源代次、来源有效期。
         */
        val sectionSource = source.section?.takeIf {
            // 只认「真实区间进行中」的权威来源：高德的 1/3 阶段仍走 SDI block，
            // 否则车端 section_active 分支会把阶段硬写成 2，冲掉「开始/结束」。
            it.authoritative &&
                f.isNavigating && it.routeGeneration == f.noaRouteGeneration &&
                now - it.receivedAtMs in 0..staleTimeout("speed") &&
                (it.expiresAtMs?.let { deadline -> now <= deadline } != false) &&
                it.speedLimitKph in 1..300 && it.remainingM >= 1.0
        }
        val sdiJson = if (sdiUsable(source.sdi)) sdiPayload(f, plus = false) else null
        val secondarySdiJson = if (sdiUsable(source.secondarySdi)) sdiPayload(f, plus = true) else null
        listOfNotNull(
            position?.receivedAtMs,
            rawLimit?.let {
                if (policyLimit != null) minOf(it.receivedAtMs, it.policyReceivedAtMs!!) else it.receivedAtMs
            }?.takeIf { compatibleLimit != null },
            // SDI 的值虽然改成取 7706 的 fields，但这两个 trackers 与 7706 是同一个高德广播
            // （KEY_TYPE:12110 / 10001）解析出来的，用它们的 receipt 当时间戳仍然准确；
            // 拿不到才退回 now，避免把 speed 变成每秒都"变化"的假心跳。
            source.sdi?.receivedAtMs?.takeIf { sdiJson != null },
            source.section?.receivedAtMs?.takeIf {
                sectionSource != null || (sdiJson != null && !source.section.authoritative)
            },
        ).minOrNull()?.let { sourceReceipts["speed"] = it }
        val speed = SpeedData(
            currentKph = position?.speedKph,
            roadLimitKph = compatibleLimit,
            sectionActive = sectionSource != null,
            sectionSpeedLimitKph = sectionSource?.speedLimitKph ?: 0,
            sectionAverageKph = sectionSource?.averageKph,
            sectionRemainingDistanceM = sectionSource?.remainingM,
            sectionProgress = sectionSource?.progress,
            primarySdi = sdiJson,
            secondarySdi = secondarySdiJson,
        )
        // 只有区间、没有附近测速点时必须照常发布 —— 否则「区间测速中」这类纯区间场景整条报文消失
        publish("speed", if (compatibleLimit != null || sdiJson != null ||
            secondarySdiJson != null || sectionSource != null ||
            (speedOnly && speed.currentKph != null)
        ) {
            speed.toJson()
        } else null)

        val signalSource = source.navigationSignal?.takeIf {
            selected && f.isNavigating && it.routeGeneration == f.noaRouteGeneration &&
                now - it.receivedAtMs in 0..staleTimeout("traffic_signal")
        }
        // 腾讯源直接给整帧相位（探针已转好灯色码表）；高德源没有这一项，恒为 null。
        val signalFrame = source.signalFrame?.takeIf {
            selected && f.isNavigating && it.routeGeneration == f.noaRouteGeneration &&
                now - it.receivedAtMs in 0..staleTimeout("traffic_signal")
        }
        signalSource?.let { sourceReceipts["traffic_signal"] = it.receivedAtMs }
        signalFrame?.let { sourceReceipts["traffic_signal"] = it.receivedAtMs }
        // 腾讯源是整帧透传，帧不会自己走时：发出去前按「收到至今」扣减倒计时，
        // 否则车端在两次推送之间看到的永远是同一个剩余秒数。
        val amapSignal = signalFrame?.let { frame ->
            frame.data.aged(now - frame.receivedAtMs)
        } ?: signalSource?.toSignal(now)
        // 125m 只是源范围校验，不证明 CAN 与高德是同一灯组。
        val carSignal = signalWorld.latest()?.takeIf {
            it.receivedAtMs?.let { receipt -> now - receipt in 0..SignalWorld.MAX_AGE_MS } != false
        }
        lastSignalWorld = carSignal
        lastSignalChosen = TrafficSignalComposer.chosenSource(amapSignal, carSignal)
        val composedSignal = TrafficSignalComposer.compose(amapSignal, carSignal)
        if (lastSignalChosen == "car") {
            sourceReceipts["traffic_signal"] = requireNotNull(carSignal).receivedAtMs ?: (now - carSignal.ageMs)
        }
        publish("traffic_signal", composedSignal?.toJson(), when {
            composedSignal != null -> "source_absent_or_stale"
            lastSignalChosen == "car_yellow_unsupported" -> "car_yellow_not_representable"
            carSignal?.hasLamp == true && !carSignal.distanceValid -> "car_signal_distance_out_of_range"
            else -> "signal_source_missing_unverified_or_expired"
        })

        val laneSource = source.laneCurrent?.takeIf {
            f.isNavigating && it.routeGeneration == f.noaRouteGeneration &&
                fresh("lane_current") && now - it.receivedAtMs in 0..staleTimeout("lane_current")
        }
        val orderedLanes = laneSource?.lanes?.takeIf { lanes ->
            lanes.map { it.driveWayNumber }.sorted() == lanes.indices.toList()
        }?.sortedBy { it.driveWayNumber }.orEmpty()
        val lanes = orderedLanes.mapIndexed { index, lane ->
            LaneItem(index = index, direction = lane.id, isRecommended = lane.isRecommended,
                isAvailable = lane.isAvailable,
                driveWayNumber = lane.driveWayNumber, driveWayLaneExtended = lane.driveWayLaneExtended,
                trafficLaneExtendedNew = lane.trafficLaneExtendedNew, trafficLaneType = lane.trafficLaneType,
                // 高德源里没有 ETC 标记/导流线颜色时这里是空，整键不下发（不是补 0）
                etcInfo = lane.etcInfo, guideLineColor = lane.guideLineColor)
        }
        /*
         * 腾讯源车道：AIDL LineInfoModel（事件）+ 日志 dumpLaneSummary（数量/自车位置）。
         *
         * 它**不走** tracker 的 laneCurrent（那是高德广播通道），所以单独判一条。
         * 这也是"车道流在腾讯源下永远为空"的根因：没有这段时 laneValid 恒 false，
         * 而发布条件又卡在 roadCategory != null 上，两条都不成立。
         */
        val tencentLaneUsable = fieldsOverride != null && f.tencentLaneVisible && f.tencentLaneCount > 0
        val laneValid = (f.isNavigating && fresh("lane_current") &&
            !f.laneInfoFromCache && lanes.isNotEmpty()) || tencentLaneUsable
        val roadCategory = categorySource?.carrotCategory()
        /*
         * 道路类别**不伪造**（2026-11-24 修正）。
         *
         * 腾讯 code4 的 `roadClass` 与 Carrot `roadcate` 不是同一码域（实测 6/0/8，6 占 1264 帧），
         * 所以没有映射。之前这里退到 `f.roadcate` 的载荷默认 8（地方路）——
         * 那是"没有值时写 8"，不是"腾讯说这是地方路"：车端会把它当作已核准类别
         * 参与道路相关策略（含高速分叉过滤），而实际可能是快速路。
         *
         * 也不能简单删键：车端当前把**缺失**当 0，同样不是"未知"。
         * 所以在"类别已标定 + 车端能识别未知"这两件事完成前，整条混合帧不发；
         * 车道数据仍通过 8088 的 laneDiag / 车道卡片可见（诊断不受影响）。
         */
        val lanePayloadReady = roadCategory != null
        val effectiveCategory = roadCategory
        listOfNotNull(
            laneSource?.receivedAtMs?.takeIf { laneValid },
            categorySource?.receivedAtMs?.takeIf { roadCategory != null },
            source.updatedAt["guidance_current"]?.takeIf { laneValid && currentValid },
        ).minOrNull()?.let { sourceReceipts["lane_current"] = it }
        /*
         * 腾讯源没有高德那种逐车道结构：用最小车道图占位（count 正确、方向未知）。
         * `direction = ""` 会让 turn_info 整键省略（腾讯箭头字符尚未标定，不能猜 CP 码）。
         * `isAvailable = null` 表示该车道 flag 为 `1`（特殊车道）或未核准字符（`d` 等）
         * → available 位置不写 true/false，不冒充"明确可走/明确禁行"。
         * flag 已核准口径：`a`/`b` → true、`0` → false（见 TencentLaneParser）。
         */
        /*
         * 兜底占位：腾讯源走自己的字段对象（tencentLane*），不经过 tracker 的 lanes，
         * 所以这里只需要在"有 AIDL 结构"时用最小车道图占位。
         */
        val effectiveLanes = if (tencentLaneUsable && lanes.isEmpty()) {
            (0 until f.tencentLaneCount).map { i ->
                LaneItem(
                    index = i,
                    direction = "",
                    isRecommended = f.tencentLaneRecommended.getOrNull(i) ?: false,
                    isAvailable = f.tencentLaneAvailable.getOrNull(i),
                    driveWayNumber = i,
                    driveWayLaneExtended = "0",
                    trafficLaneExtendedNew = 0,
                    trafficLaneType = 0,
                )
            }
        } else {
            lanes
        }
        val knownLanes = if (laneValid) effectiveLanes else emptyList()
        val turnInfo = if (laneValid) LaneTurnCode.all(knownLanes.map { it.direction }) else null
        // etc_info 是逐车道的，必须每条都有值才发（少一条会让 ETC 标记错位到相邻车道）
        val etcInfo = knownLanes.map { it.etcInfo }
            .takeIf { list -> list.isNotEmpty() && list.all { it != null } }
            ?.map { requireNotNull(it) }
        // guide_line_color 是整条车道图一个值；源里出现分歧就不发，别赌哪条对
        val guideLineColor = knownLanes.mapNotNull { it.guideLineColor }.distinct().singleOrNull()
        /*
         * 当前车道（11.0.4）：**没有自车在第几根车道的直接证据时，保持 -1（未知）**。
         *
         * 之前用 `indexOfFirst { it.isRecommended }` 把「第一条推荐车道」当自车所在车道。
         * 语义是错的：推荐 ≠ 自车位置 —— 自车可能在第三根、也可能不在引导范围内，
         * 多条推荐时更不知道取哪条。车端 `cluster_renderer.py` 用 `current_lane - 1`
         * 去索引车道条高亮，这个错误值会把「推荐车道」画成「当前车道」，
         * 属于**用推断冒充设备观测**。
         *
         * 现有链路（`AmapLaneDisplaySnapshot` / `LaneInfo`）没有自车车道字段，
         * 所以这里恒为 -1。等数据源提供自车索引（例如腾讯 `hd.egoIndex` 经标定后，
         * 且 `TencentLaneGate` 的 `egoInGuideRange` 为 true）再填 —— 那时才叫证据。
         */
        /*
         * 腾讯源：日志 dumpLaneSummary 的 laneNum（1-based，已按 ≤ 数量校验）。
         * 高德源仍恒 -1 —— 推荐位不能当自车位置（历史上这里错过一次）。
         */
        val currentLane1Based = if (tencentLaneUsable) {
            f.tencentLaneCurrent.takeIf { it in 1..f.tencentLaneCount } ?: -1
        } else {
            -1
        }
        // The current receiver control parser ignores roadCategoryValid and treats omission as 0.
        // Withhold the mixed lane item instead of manufacturing a motorway or a non-motorway.
        // 注意：只要类别有效就必须发（control 只读 road_category），车道图缺失时发 count=0、
        // visible=false 的「空车道图 + 类别」，模型有数时 count/current_lane 才被填上。
        publish("lane_current", if (lanePayloadReady) LaneData(
            laneCount = knownLanes.size, lanes = knownLanes,
            distanceM = f.nTBTDist.takeIf { laneValid && currentValid },
            visible = laneValid,
            lanePlay = laneValid,
            currentLane = currentLane1Based,
            turnCode = if (laneValid && currentValid) f.nTBTTurnType else -1,
            roadCategory = effectiveCategory,
            turnInfo = turnInfo,
            etcInfo = etcInfo,
            guideLineColor = guideLineColor,
        ).toJson() else null,
            when {
                // 高德源既有的兼容门：车道新鲜但类别未知 → 不发混合帧（诊断口径保持不变）
                fieldsOverride == null && laneValid && roadCategory == null ->
                    "unknown_road_category_receiver_compat"
                // 腾讯源：类别未标定 → 同样不发（不伪造 8，见上面的注释）
                fieldsOverride != null && laneValid && roadCategory == null ->
                    "road_category_uncalibrated"
                !lanePayloadReady -> "source_absent_or_stale"
                tencentLaneUsable -> "lane_from_aidl"
                laneValid -> "source_ok"
                else -> "source_absent_or_stale"
            })
        // 下一路口车道组：当外部提供有效 laneAheadOverride（如比亚迪高德 SOME/IP 0030）时发布，否则撤销。
        if (laneAheadOverride != null && laneAheadOverride.length() > 0 && f.isNavigating &&
            offRoute != true && fresh("lane_ahead")) {
            publish("lane_ahead", laneAheadOverride)
        } else {
            publish("lane_ahead", null, "next_junction_lane_map_absent")
        }
        // 路口：只有距离是真实数据（高德没给路口放大图）。
        // 车端 cluster_renderer.py:5578 拿 visible 决定要不要在脚注打 "JCT <距离>"，
        // 之前整条流撤回，等于把「还有多远到路口」这个本来就有的事实一起藏了。
        /*
         * 11.0.8：路口距离不再依赖 laneValid。
         *
         * 旧条件 `currentValid && laneValid && 距离`：腾讯源的车道图尚未接通（laneValid 恒 false），
         * 于是「还有多远到路口」这个**本来就有的事实**也被一起藏了。
         * 车道图与路口距离是两件事，前者缺失不该连坐后者。
         * 保留导航态、当前引导有效、2km 量程三条件。
         */
        val crossroadVisible = f.isNavigating && currentValid &&
            f.nTBTDist in 0..CROSSROAD_MAX_DISTANCE_M
        /*
         * receipt 用**引导数据的来源时间**，不是发布时刻。
         *
         * 否则每一轮 200ms 推送都会把同一条旧距离"续新"，车端看到的 JCT 距离永远是
         * 上一帧的值却带着新鲜时间戳 —— 过期判断彻底失效。
         */
        if (crossroadVisible) {
            source.updatedAt["guidance_current"]?.let { sourceReceipts["crossroad"] = it }
        }
        publish("crossroad",
            if (crossroadVisible) CrossroadData(visible = true, distanceM = f.nTBTDist).toJson() else null,
            if (currentValid) "crossroad_image_absent" else "source_absent_or_stale")

        // ── 本地链路状态（纯 app 侧，无外部数据源） ──────────────────────────
        // 车端 navi dashboard 会把这两条渲染成状态行，用来判断"手机端还在不在推"。
        val local = localState()
        publish("camera_state", CameraStateData(
            // 如实写投屏模式：我们不做相机推帧，写 app_sync 会让车上误以为有帧在来
            cameraMode = if (local.mirroring) "mirror" else "idle",
            viewLevel = if (local.displayId >= 0) 1 else 0,
            bearing = ((position?.headingDeg ?: 0.0).roundToInt() % 360 + 360) % 360,
        ).toJson())
        publish("composition_state", CompositionStateData(
            mapActive = local.mapActive,
            naviActive = guiding,
            overlayActive = laneValid,
            generation = f.noaRouteGeneration,
        ).toJson())
        publish("app_status", AppStatusData(foreground).toJson())
    }

    /**
     * 把 7706 的 `nSdi*` 原样翻译成 7714 的 `sdi` 对象。
     *
     * 字段一一对应（`carrot_navi_cereal.py` 的 `type`/`distance_m`/`speed_limit_kph`/
     * `section_type`/`block_type`/`block_speed_kph`/`block_distance_m` ↔
     * `nSdiType`/`nSdiDist`/`nSdiSpeedLimit`/`nSdiSection`/`nSdiBlockType`/
     * `nSdiBlockSpeed`/`nSdiBlockDist`），所以两条链路写进 carrot 的值完全一致。
     *
     * **故意不发 `section` 对象**：carrot 的 `if speed.section_active:` 优先于
     * `elif speed.sdi_present:`，命中时会把 nSdiType/nSdiSection/nSdiBlockType
     * 硬写成 4/1/2，丢掉 7706 才有的「区间开始(2) / 结束(3)」阶段。
     */
    /**
     * 组装**观察数据**（11.0.8）。
     *
     * 只放「事实清楚、但控制资格未核准」的字段：
     * - `road_class_raw`：腾讯 RCLS 原始码（与 Carrot 道路类别不是同一码表，禁止直接套用）；
     * - `road_limit_candidate`：路口限速候选（`intersection_list[0].limit_speed`，
     *   是**路口**的限速而不是当前路段法定限速，所以不能进 `speed.road_limit_kph`）。
     *
     * 每一项自带来源与年龄；全部为空时返回 null（不产出空对象）。
     */
    private fun buildObservations(
        extras: AmapGuideExtras?,
        extra: JSONObject?,
        webRoute: JSONObject? = null,
    ): JSONObject? {
        val obs = JSONObject()
        var hasAny = false
        /*
         * 腾讯源的观察项：整键并入（每个键都由提供方自己定名，这里不解释语义）。
         * 仍然只有"确实有值"时才加 hasAny —— 空对象不该让 observations 出现。
         */
        if (extra != null && extra.length() > 0) {
            for (key in extra.keys()) {
                obs.put(key, extra.get(key))
                hasAny = true
            }
        }
        if (webRoute != null && webRoute.length() > 0) {
            obs.put("web_route", webRoute)
            hasAny = true
        }
        if (extras != null) {
            appendAmapObservations(extras, obs)
            hasAny = hasAny || obs.length() > 0
        }
        if (!hasAny) return null
        return obs.apply {
            put("schema", 1)
            put("source", "tencent_probe")
            // 车端据此判断「这些值只能看、不能用」
            put("usage", "observation_only")
        }
    }

    /** 高德广播那几路候选（原有逻辑，顺序与键名一律不变）。 */
    private fun appendAmapObservations(extras: AmapGuideExtras, obs: JSONObject) {
        extras.roadClassRaw?.let {
            obs.put("road_class_raw", it)
        }
        extras.routeTotalCandidateM?.let { m ->
            obs.put("route_total_candidate", JSONObject().apply {
                put("m", m)
                // 摘要自带 id 就一并带上：这是「无法绑定到当前路线」的那一份，来源可追溯
                extras.routeTotalCandidateId?.let { put("route_id", it) }
            })
        }
        extras.limitCandidateKph?.let { kph ->
            obs.put("road_limit_candidate", JSONObject().apply {
                put("kph", kph)
                // 来源写清楚：这是「最近路口」下发的限速，不是路段静态限速
                put("source", "intersection")
                put("age_ms", extras.limitCandidateAgeMs ?: -1L)
            })
        }
    }

    private fun sdiPayload(fields: CarrotManFields, plus: Boolean): JSONObject? {
        val type = if (plus) fields.nSdiPlusType else fields.nSdiType
        val blockType = if (plus) fields.nSdiPlusBlockType else fields.nSdiBlockType
        val speedLimit = if (plus) fields.nSdiPlusSpeedLimit else fields.nSdiSpeedLimit
        val distance = if (plus) fields.nSdiPlusDist else fields.nSdiDist
        val blockSpeed = if (plus) fields.nSdiPlusBlockSpeed else fields.nSdiBlockSpeed
        val blockDistance = if (plus) fields.nSdiPlusBlockDist else fields.nSdiBlockDist
        // 没有类型也没有限速 = 当前没有测速点，整键省略。
        // 只有 block_type 而没有速度是无意义组合（carrot 的 `_update_sdi` 也要求
        // nSdiType 合法且 nSdiSpeedLimit > 0 才激活），不要凭它发一条空 SDI。
        if (type < 0 && speedLimit <= 0) return null
        return JSONObject().apply {
            put("type", type)
            put("distance_m", distance.coerceAtLeast(0))
            put("speed_limit_kph", speedLimit.coerceIn(0, 300))
            // 副 SDI 没有独立 section 概念，-1 让车端按"未知"处理而不是误判成第 1 段
            put("section_type", if (plus) -1 else fields.nSdiSection.coerceAtLeast(-1))
            put("block_type", blockType)
            put("block_speed_kph", blockSpeed.coerceIn(0, 300))
            put("block_distance_m", blockDistance.coerceAtLeast(0))
        }
    }

    private fun config(name: String): StreamConfig? = client.getSession()?.streams?.get("json:$name")

    private fun staleTimeout(name: String): Long =
        (config(name)?.params?.get("stale_timeout_ms") as? Number)?.toLong()?.coerceAtLeast(1)
            ?: if (name == "traffic_signal") NaviV2Constants.SIGNAL_STALE_TIMEOUT_MS
            else NaviV2Constants.STALE_TIMEOUT_MS

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount")
    private fun publish(name: String, value: Any?, reason: String = "source_absent_or_stale") {
        // 归属必须在**尝试之前**取：发送过程中重连会把「现在的会话」换掉。
        // 读不到就按「未知归属」处理——诊断不能反过来打断发送路径。
        val binding = runCatching { client.currentBinding() }.getOrElse { NaviBinding() }
        val sessionConfig = config(name)
        if (sessionConfig == null) {
            decide(name, "not_negotiated", "stream_not_in_session", null, binding)
            return
        }
        if (!sessionConfig.enabled || enabled[name] == false) {
            decide(name, "not_enabled",
                if (!sessionConfig.enabled) "disabled_by_session" else "disabled_locally", null, binding)
            return
        }
        val now = clock()
        val present = value != null
        val text = value?.toString()
        val sourceTimestampMs = if (present && name != "app_status") sourceReceipts[name] ?: now else now
        val receipt = sourceReceipts[name].takeIf { present && name != "app_status" }
        val previous = sent[name]
        // A shrinking composite must withdraw expired fields even inside the live-data throttle.
        val removesFields = previous?.value?.let {
            value is JSONObject && previous.present && fieldsWithdrawn(JSONObject(it), value)
        } == true
        if (removesFields) {
            if (!client.sendJsonData(name, false, null, reason = "source_fields_withdrawn",
                    sourceTimestampMs = now)) {
                decide(name, "send_failed", "source_fields_withdrawn", receipt, binding)
                return
            }
            sent[name] = SentState(false, null, now, now, "source_fields_withdrawn")
            decide(name, "withdrawn", "source_fields_withdrawn", receipt, binding)
        }
        val effectivePrevious = sent[name]
        val changed = previous == null || previous.present != present || previous.value != text ||
            (present && name != "app_status" && previous.sourceTimestampMs != sourceTimestampMs) ||
            (!present && previous.reason != reason)
        val interval = (sessionConfig.params["interval_ms"] as? Number)?.toLong()?.coerceAtLeast(0) ?: 1000L
        val mode = sessionConfig.params["delivery_mode"] as? String ?: "on_change"
        val timed = name != "lane_current" && mode in setOf("periodic", "on_change_with_heartbeat") &&
            (previous == null || now - previous.sentAtMs >= interval)
        if (!changed && !timed) {
            // unchanged 只覆盖「最后候选决策」，不动 sent（最后成功入队另有记录）
            decide(name, "unchanged", "no_change_since_last_decision", receipt, binding)
            return
        }
        /*
         * 偏航开始/结束是**紧急撤销**：实测"偏航开始 → 664ms 后重算成功"，
         * 若被 1 秒 live_throttle 挡住，off_route 就永远赶不上那 660ms 窗口，
         * 车端会继续追旧路线。所以 off_route 翻转必须绕过节流。
         */
        val offRouteFlip = name == "navigation_status" && present && previous?.value?.let { prev ->
            runCatching { JSONObject(prev).optBoolean("off_route", false) }
                .getOrDefault(false) != (value as? JSONObject)?.optBoolean("off_route", false)
        } == true
        // Withdrawals must not wait behind a live-data throttle.
        if (present && !offRouteFlip && effectivePrevious?.present == true &&
            now - effectivePrevious.sentAtMs < interval
        ) {
            decide(name, "throttled", "live_throttle", receipt, binding)
            return
        }
        if (client.sendJsonData(name, present, value, reason = if (present) null else reason,
                sourceTimestampMs = sourceTimestampMs)) {
            sent[name] = SentState(present, text, now, sourceTimestampMs, reason.takeIf { !present })
            decide(name, "queued", if (present) "accepted" else reason, receipt, binding)
        } else {
            decide(name, "send_failed", reason, receipt, binding)
        }
    }

    /** 记录一次决策；只在真正做了判断的位置调用。 */
    private fun decide(
        name: String,
        outcome: String,
        reason: String,
        sourceReceiptMs: Long?,
        binding: NaviBinding,
    ) {
        decisions[name] = StreamDecision(outcome, reason, sourceReceiptMs, binding)
    }

    @Synchronized
    internal fun deliverySnapshot(): NaviDeliverySnapshot {
        if (!running || !client.isReady()) return NaviDeliverySnapshot()
        val tracked = setOf("route", "guidance_current", "guidance_next", "lane_current")
        return NaviDeliverySnapshot(true,
            sent.filter { (name, state) -> name in tracked && state.present }.keys.toSet(),
            sent.filter { (name, state) -> name in tracked && !state.present }.keys.toSet())
    }

    /**
     * 7714 映射页用的**轻量**发布摘要（不序列化每条流的完整载荷）。
     *
     * 与 [debugSnapshot] 的区别：
     * - 不构建 `signalMerge`、不带 `decisions` 的完整 binding（只留 outcome/reason）；
     * - `value` 截断到 300 字符，页面只做"本机入队的是什么"的对照；
     * - 明确区分 `present`（最近一次成功入队）与 `outcome`（最近一次决策），
     *   因为 queued 只能说明"本机已入队"，不能说明车端已接收。
     *
     * 只读：不触发任何发送、不改 `sent`/`decisions`。
     */
    @Synchronized
    fun mappingSummary(): JSONObject = JSONObject().apply {
        val now = clock()
        put("connected", running && runCatching { client.isReady() }.getOrDefault(false))
        /*
         * 协商结果（2026-11-29，模块八）：交集降级时"车端给的我们没实现"与
         * "我们想发车端没给"这两张清单，以前只进 Log.w，8088 页面上完全看不到。
         * 映射页据此在健康区提示缺口 —— 这是"为什么某条流一直是空"的第一手答案。
         */
        put("negotiation", runCatching { client.getSession() }.getOrNull()?.let { s ->
            JSONObject().apply {
                put("sessionId", s.sessionId)
                put("revision", s.revision)
                put("skipped", JSONArray(s.skipped))
                put("missing", JSONArray(s.missing))
            }
        } ?: JSONObject.NULL)
        put("localState", JSONObject().apply {
            val local = localState()
            put("mirroring", local.mirroring)
            put("displayId", local.displayId)
            put("mapActive", local.mapActive)
        })
        put("streams", JSONObject().apply {
            NaviV2Constants.JSON_NAMES.forEach { name ->
                val state = sent[name]
                val decision = decisions[name]
                put(name, JSONObject().apply {
                    put("present", state?.present ?: false)
                    put("ageMs", state?.let { (now - it.sentAtMs).coerceAtLeast(0) } ?: -1)
                    put("outcome", decision?.outcome ?: if (state != null) "queued" else "unknown")
                    put("reason", decision?.reason ?: JSONObject.NULL)
                    // 只留一眼能看懂的片段，避免把整包车道/路线塞进 1Hz 快照
                    put("value", state?.value?.take(300) ?: JSONObject.NULL)
                    // 决策时的归属：页面据此判断"这条入队记录是不是当前会话的"
                    put("binding", decision?.binding?.let { b ->
                        "${b.generation}/${b.sessionId ?: "-"}/${b.revision ?: "-"}"
                    } ?: JSONObject.NULL)
                })
            }
        })
        /*
         * 字段级存在表：**从完整载荷**取顶层键，不解析上面那段被截断的展示串。
         *
         * 这是"最后入队真的包含这个字段"的唯一依据：
         * 单看流级 present，speed 只发了导航速度也会让道路限速、SDI 一起算"已发布"。
         */
        put("streamFields", JSONObject().apply {
            NaviV2Constants.JSON_NAMES.forEach { name ->
                put(name, JSONArray(topLevelKeys(sent[name]?.value)))
            }
        })
    }

    /**
     * 取 JSON 载荷的**顶层键**。
     *
     * 解析失败返回空表（不是"全部都有"）：拿不到证据时宁可显示"未提供"，
     * 也不能让页面误判成"已发布"。
     */
    private fun topLevelKeys(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val obj = JSONObject(json)
            obj.keys().asSequence().toList().sorted()
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun debugSnapshot(): JSONObject = JSONObject().apply {
        val now = clock()
        put("streamCount", sent.size)
        put("presentCount", sent.values.count { it.present })
        // camera_state / composition_state 的输入侧：能直接看出车上一行 "CAM IDLE" 是我们没投屏，
        // 而不是这两条流没接通
        put("localState", JSONObject().apply {
            val local = localState()
            put("mirroring", local.mirroring)
            put("displayId", local.displayId)
            put("mapActive", local.mapActive)
        })
        // 7711 → 7714 的合成诊断：车端给到哪一步、最终采用哪一侧
        put("signalMerge", JSONObject().apply {
            val world = lastSignalWorld
            put("carLamp", world?.lightColor ?: 0)
            put("carDistance", world?.stopLineDistM?.toDouble() ?: JSONObject.NULL)
            put("carAgeMs", world?.ageMs ?: -1)
            put("carDistanceValid", world?.distanceValid ?: false)
            put("maxDistanceM", SignalWorld.MAX_VALID_DISTANCE_M.toDouble())
            put("chosen", lastSignalChosen)
        })
        /*
         * 逐流的最新决策。`sent` 只记成功入队的帧，单看它分不清「未协商 / 未启用 /
         * 源过期 / 发送失败」，这里把决策节点原样留下（不进入局域网契约）。
         */
        put("decisions", JSONObject().apply {
            val current = runCatching { client.currentBinding() }.getOrNull()
            decisions.forEach { (name, decision) ->
                put(name, JSONObject().apply {
                    put("outcome", decision.outcome)
                    put("reason", decision.reason)
                    put("sameSession", decision.binding.sameAs(current))
                })
            }
        })
        NaviV2Constants.JSON_NAMES.forEach { name ->
            val state = sent[name]
            put(name, JSONObject().apply {
                put("present", state?.present ?: false)
                put("ageMs", state?.let { now - it.sentAtMs } ?: -1)
                put("value", state?.value ?: JSONObject.NULL)
                put("reason", state?.reason ?: JSONObject.NULL)
            })
        }
    }
}

/**
 * 生产路径的本地链路状态读取：直接看投屏服务是否在跑。
 *
 * 用顶层函数而不是在类里 `import`，是为了让 [NaviStreamManager] 的单测不依赖
 * `ProjectionState` 这个进程级单例——测试里传自己的 lambda 即可。
 */
private fun readProjectionState(): NaviLocalState = NaviLocalState(
    mirroring = ProjectionState.running,
    displayId = ProjectionState.displayId ?: -1,
    mapActive = ProjectionState.running && ProjectionState.serverPort != null,
)

private fun fieldsWithdrawn(previous: JSONObject, value: JSONObject?): Boolean {
    if (value == null) return true
    return previous.keys().asSequence().any { key ->
        val old = previous.opt(key)
        val current = value.opt(key)
        when {
            !value.has(key) -> true
            key in setOf("visible", "lane_play", "active", "guidance_active", "route_present") &&
                old == true && current == false -> true
            old is org.json.JSONArray && current is org.json.JSONArray ->
                old.length() > 0 && current.length() == 0
            old is JSONObject && current is JSONObject -> fieldsWithdrawn(old, current)
            else -> false
        }
    }
}
