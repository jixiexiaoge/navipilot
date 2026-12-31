package com.jixiexiaoge.drivingassist.bydprobe

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.jixiexiaoge.drivingassist.AmapBroadcastHandlers
import com.jixiexiaoge.drivingassist.AmapIconSource
import com.jixiexiaoge.drivingassist.AmapManeuver
import com.jixiexiaoge.drivingassist.CarrotManFields
import com.jixiexiaoge.drivingassist.LaneInfo
import com.jixiexiaoge.drivingassist.SmartSpeedInput
import com.jixiexiaoge.drivingassist.SmartSpeedLimiter
import com.jixiexiaoge.drivingassist.navigation.AmapGuideExtras
import com.jixiexiaoge.drivingassist.navigation.AmapRouteSource
import com.jixiexiaoge.drivingassist.navigation.AmapSdiSource
import com.jixiexiaoge.drivingassist.navigation.CoordinateConverter
import com.jixiexiaoge.drivingassist.navigation.GuidanceTimeDerivation
import com.jixiexiaoge.drivingassist.navigation.LaneData
import com.jixiexiaoge.drivingassist.navigation.NaviPositionSample
import com.jixiexiaoge.drivingassist.navigation.NaviSourceTracker
import com.jixiexiaoge.drivingassist.navigation.NaviStreamManager
import com.jixiexiaoge.drivingassist.navigation.TrafficSignalData
import com.jixiexiaoge.drivingassist.navigation.isPlausibleRoadLimitKph
import com.jixiexiaoge.drivingassist.ui.components.LanePreview
import com.jixiexiaoge.drivingassist.ui.components.LanePreviewBuilder
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 比亚迪高德（io.dushu.car）→ 7714 JSON 协议桥接器。
 *
 * 设计约束（参考 TencentNaviBridge）：
 * 1. 完全独立持有 [NaviSourceTracker] 与 [CarrotManFields]，绝不污染标准高德或腾讯版状态；
 * 2. 7714 只输出 JSON 流，不发送任何图片流；
 * 3. 所有语义已核准的字段进入标准 7714 流；未核准字段保留在 8888 看板与诊断快照中，不误入控车字段。
 */
internal object BydNaviBridge {
    private const val TAG = "BydNaviBridge"

    private val lock = Any()
    private val sources = NaviSourceTracker()
    private val fields = CarrotManFields()
    private val observationsMap = LinkedHashMap<String, Any>()
    @Volatile private var rawRoutePointsWgs: List<Pair<Double, Double>> = emptyList()
    @Volatile private var bydPolyline: List<Pair<Double, Double>> = emptyList()
    @Volatile private var has10001: Boolean = false
    @Volatile private var lastIntervalSpeedLimitKph: Int = 0
    @Volatile private var lastTotalDistM: Int = 0
    @Volatile private var routeSegments: List<BydSegment> = emptyList()
    @Volatile private var routeLinks: List<BydLink> = emptyList()
    @Volatile private var curSegIdx: Int = -1
    @Volatile private var curLinkIdx: Int = -1
    @Volatile private var lastDynamicRoadLimitMs: Long = 0L
    // 广播优先时间戳门控（10 秒内收到过广播字段时，不被 SOME/IP 或静态兜底覆盖）
    @Volatile private var lastBroadcastGuidanceMs: Long = 0L
    @Volatile private var lastBroadcastRoadLimitMs: Long = 0L
    @Volatile private var lastBroadcastSdiMs: Long = 0L
    @Volatile private var lastBroadcastRoadCatMs: Long = 0L
    @Volatile private var lastBroadcastRoadNameMs: Long = 0L
    @Volatile private var lastBroadcastStopMs: Long = 0L
    @Volatile private var bydLaneAheadJson: JSONArray? = null
    private var aheadGroups = emptyList<List<String>>()
    private var horizon: BydHorizon? = null
    private var matchedAt: Long? = null
    private var matchedPosition: Pair<Double, Double>? = null
    private var pathId: Long? = null
    private var confirming = false
    private var firstGuideAt: Long? = null
    private var lastEventAt: Long? = null
    private const val TTL = 10_000L
    private val rampForms = setOf(3, 6, 8, 15)
    @Volatile private var lastSignalLamp: String = ""
    @Volatile private var lastSignalRemainSec: Int = 0
    @Volatile private var lastSignalVisible: Boolean = false
    @Volatile private var lastCameraMonoMs: Long = -1L
    private val lanePreviewState = BydLanePreviewState()
    private val fieldSources = LinkedHashMap<String, String>()

    private data class BydSegment(
        val length: Int,
        val linkBegIdx: Int,
        val linkCount: Int,
        val mainAction: Int,
    )

    private data class BydLink(
        val length: Int,
        val roadClass: Int,
        val formway: Int,
        val speedLimit: Int,
        val laneNum: Int,
        val pntBegIdx: Int,
        val pntCount: Int,
        val roadName: String,
        val hasMixFork: Boolean,
        val hasParallel: Boolean,
        val isOverHead: Boolean,
    )

    @Volatile private var started = false
    @Volatile private var routeGen = 1L
    @Volatile private var publishCount = 0L
    @Volatile private var lastPublishMs = 0L
    @Volatile private var lastPreciseIconMs = 0L
    @Volatile private var lastRawAmapIcon: Int = -1
    @Volatile private var lastRawAmapNextIcon: Int = -1
    @Volatile private var smartSpeedLimiter: SmartSpeedLimiter? = null

    private fun nextWallMs(): Long = System.currentTimeMillis()

    // 高德标准转向 ICON 映射（用于保证 guidance_current.turn_type >= 0）
    private const val ICON_TURN_LEFT = 2
    private const val ICON_TURN_RIGHT = 3
    private const val ICON_SLIGHT_LEFT = 4
    private const val ICON_SLIGHT_RIGHT = 5
    private const val ICON_TURN_LEFT_BACK = 6
    private const val ICON_TURN_HARD_RIGHT = 7
    private const val ICON_UTURN = 8
    private const val ICON_STRAIGHT = 9
    private const val ICON_ARRIVE_WAYPOINT = 10
    private const val ICON_ENTER_ROUNDABOUT = 11
    private const val ICON_EXIT_ROUNDABOUT = 12
    private const val ICON_ARRIVE_DEST = 15

    fun ensureStarted(context: Context) {
        var shouldStartProbe = false
        if (!started) {
            synchronized(lock) {
                if (!started) {
                    started = true
                    if (smartSpeedLimiter == null) {
                        smartSpeedLimiter = SmartSpeedLimiter(context.applicationContext)
                    }
                    shouldStartProbe = true
                }
            }
        }
        if (shouldStartProbe) {
            BydProbeManager.start(context.applicationContext)
            Log.i(TAG, "✅ BydNaviBridge 已启动")
        }
    }

    fun stop() {
        var shouldStopProbe = false
        synchronized(lock) {
            if (!started) {
                resetNavigationLocked("bridge_already_stopped")
                lanePreviewState.clearAll()
                return
            }
            started = false
            resetNavigationLocked("bridge_stopped")
            lanePreviewState.clearAll()
            shouldStopProbe = true
        }
        if (shouldStopProbe) {
            BydProbeManager.stop()
            Log.i(TAG, "🛑 BydNaviBridge 已停止")
        }
    }

    fun isNavigating(): Boolean = synchronized(lock) { fields.isNavigating }

    fun preview(now: Long): BydRoadPreview = synchronized(lock) {
        val base = BydRoadPreview(routeGen, fields.isNavigating, fields.isOffRoute, confirming)
        if (!fields.isNavigating || fields.isOffRoute || confirming) return@synchronized base
        val source = sources.snapshot()
        fun fresh(key: String) = source.isFresh(key, now, TTL)
        val road = source.roadCategory?.takeIf {
            it.routeGeneration == routeGen && it.receivedAtMs == lastBroadcastRoadCatMs &&
                it.roadType in 0..9 && fresh("road_category")
        }
        fun action(icon: Int, meters: Int, stream: String): String? {
            if (!fresh(stream) || meters < 0) return null
            val label = AmapManeuver.info(icon, AmapIconSource.AUTO_BROADCAST)?.labelZh ?: return null
            return "$meters 米 · $label"
        }
        val lanes = source.laneCurrent?.takeIf { it.routeGeneration == routeGen && fresh("lane_current") }
        val groups = if (lanes == null) emptyList() else buildList {
            add(lanes.lanes.map { laneLabel(it.trafficLaneType, it.isRecommended) })
            if (fresh("lane_ahead") && source.updatedAt["lane_ahead"] == lanes.receivedAtMs &&
                fieldSources["lane_current"] == "SOME/IP 0030") addAll(aheadGroups)
        }
        base.copy(
            roadType = road?.roadType,
            roadReceipt = road?.receivedAtMs,
            current = action(lastRawAmapIcon, fields.nTBTDist, "guidance_current"),
            next = action(lastRawAmapNextIcon, fields.nTBTDistNext, "guidance_next"),
            limitKph = source.roadSpeedLimit?.takeIf { it.routeGeneration == routeGen && fresh("road_limit") }?.limitKph,
            junctions = groups,
            horizon = horizon?.takeIf { now - it.receipt in 0..TTL },
        )
    }

    private fun laneLabel(code: Int, recommended: Boolean): String =
        (if (recommended) "★" else "") + laneActionLabel(code)

    private fun clearAheadLocked() {
        bydLaneAheadJson = null
        aheadGroups = emptyList()
        sources.invalidate("lane_ahead")
        fieldSources.remove("lane_ahead")
        observationsMap.remove("byd_next_junction_lanes")
    }

    /** 供首页九宫格 5 号格 [LanePreviewCard] 在比亚迪高德模式下实时拉取车道快照。 */
    fun lanePreview(monoNow: Long = SystemClock.elapsedRealtime()): LanePreview = synchronized(lock) {
        val camAge = if (lastCameraMonoMs >= 0L) monoNow - lastCameraMonoMs else -1L
        val nearbyCam = if (
            fields.isNavigating &&
            camAge in 0..BydLanePreviewState.STALE_MS &&
            fields.nSdiType >= 0 &&
            fields.nSdiDist in 1..LanePreviewBuilder.CAMERA_BADGE_MAX_M
        ) {
            fields.nSdiDist
        } else {
            null
        }
        lanePreviewState.build(monoNow = monoNow, nearbyCameraDistM = nearbyCam)
    }

    internal fun onDataEventForTest(
        source: String,
        topic: String,
        title: String,
        detail: String,
        monoMs: Long,
        wallMs: Long,
    ) {
        synchronized(lock) {
            dispatchEventLocked(source, topic, title, detail, monoMs, wallMs)
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            started = false
            resetNavigationLocked("test_reset")
            lanePreviewState.clearAll()
        }
    }

    /** 供 main 2Hz 循环调用，将当前比亚迪高德状态发布到 7714 */
    fun publish(manager: NaviStreamManager) {
        val (snapshotFields, active, obs, poly, ahead, publication) = synchronized(lock) {
            val now = nextWallMs()
            val activeNow = fields.isNavigating
            if (activeNow) {
                publishCount++
                lastPublishMs = System.currentTimeMillis()
            }
            val snapshot = sources.publicationSnapshot(now, activeNow)
            val matched = matchedAt?.let { now - it in 0..TTL } == true
            if (!snapshot.isFresh("lane_ahead", now, TTL) ||
                snapshot.laneCurrent?.receivedAtMs != snapshot.updatedAt["lane_ahead"] ||
                fieldSources["lane_current"] != "SOME/IP 0030") clearAheadLocked()
            if (!matched) observationsMap.remove("byd_adas_horizon")
            val blocked = fields.isOffRoute || confirming
            val obsJson = if (blocked || observationsMap.isEmpty()) null else JSONObject().apply {
                observationsMap.forEach { (k, v) -> put(k, v) }
            }
            Publication(fields.copy(), activeNow && (!blocked || fields.isOffRoute), obsJson,
                if (matched && !blocked) bydPolyline else emptyList(), bydLaneAheadJson, snapshot)
        }
        manager.update(
            fields = snapshotFields,
            selected = active,
            sourcesOverride = sources,
            fieldsOverride = snapshotFields,
            speedOnly = true,
            observationsOverride = obs,
            polylineOverride = poly,
            laneAheadOverride = ahead,
            publication = publication,
        )
    }

    private data class Publication(
        val fields: CarrotManFields,
        val active: Boolean,
        val obs: JSONObject?,
        val poly: List<Pair<Double, Double>>,
        val ahead: JSONArray?,
        val snapshot: NaviSourceTracker.Snapshot,
    )

    /** 供 8888 / 8088 看板实时展示当前 7714 映射输出状态 */
    fun statusSnapshot(): JSONObject = synchronized(lock) {
        JSONObject().apply {
            put("started", started)
            put("navigating", fields.isNavigating)
            put("routeGen", routeGen)
            put("publishCount", publishCount)
            put("lastPublishMs", lastPublishMs)
            put("lat", fields.vpPosPointLat)
            put("lon", fields.vpPosPointLon)
            put("heading", fields.nPosAngle)
            put("speedKph", fields.nPosSpeed)
            put("roadName", fields.szPosRoadName)
            put("distanceM", fields.nTBTDist)
            put("turnType", fields.nTBTTurnType)
            put("nextRoad", fields.szNearDirName)
            put("mainText", fields.szTBTMainText)
            put("nextTurnType", fields.nTBTTurnTypeNext)
            put("nextDistM", fields.nTBTDistNext)
            put("remainDistM", fields.nGoPosDist)
            put("remainTimeSec", fields.nGoPosTime)
            put("laneCount", fields.laneCount)
            put("laneAheadCount", bydLaneAheadJson?.length() ?: 0)
            put("roadLimitKph", fields.nRoadLimitSpeed)
            put("sdiType", fields.nSdiType)
            put("sdiSpeed", fields.nSdiSpeedLimit)
            put("sdiDist", fields.nSdiDist)
            put("sectionActive", fields.nSdiBlockDist > 0 && fields.nSdiBlockSpeed > 0)
            put("signalVisible", lastSignalVisible)
            put("signalLamp", lastSignalLamp)
            put("signalRemainSec", lastSignalRemainSec)
            put("roadType", fields.roadType)
            put("goalName", fields.szGoalName)
            put("polylinePoints", bydPolyline.size)
            put("has10001", has10001)
            put("fieldSources", JSONObject(fieldSources))
            (observationsMap["byd_digital_track"] as? JSONObject)?.let { put("digitalTrack", it) }
            (observationsMap["byd_adas_horizon"] as? JSONObject)?.let { put("adasHorizon", it) }
        }
    }

    /** 由 BydDataHub.add 实时投喂各通道事件 */
    fun onDataEvent(source: String, topic: String, title: String, detail: String) {
        if (!started) return
        val mono = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!started) return
            dispatchEventLocked(source, topic, title, detail, mono, nextWallMs())
        }
    }

    private fun dispatchEventLocked(
        source: String,
        topic: String,
        title: String,
        detail: String,
        mono: Long,
        wall: Long,
    ) {
        if (fields.isNavigating && lastEventAt?.let { wall < it } == true) {
            val wasOffRoute = fields.isOffRoute
            restartRouteLocked(wall)
            fields.isOffRoute = wasOffRoute
        }
        lastEventAt = wall
        if (fields.isOffRoute && topic != "1125929972105219" &&
            !title.startsWith("10019") && title != "onNavState" && source != "Protocol") return
        when (source) {
            "SOME/IP" -> handleSomeIpLocked(topic, detail, mono, wall)
            "AIDL" -> handleAidlLocked(title, detail, mono, wall)
            "Provider" -> handleProviderLocked(title, detail, mono, wall)
            "Protocol" -> handleProtocolLocked(title, detail, wall)
            "Broadcast" -> handleBroadcastLocked(title, detail, mono, wall)
        }
        if (confirming && !fields.isOffRoute &&
            sources.snapshot().updatedAt["guidance_current"] == wall) {
            val first = firstGuideAt
            if (first == null || wall - first !in 0..TTL) firstGuideAt = wall
            else if (wall > first) confirming = false
        }
    }

    private fun isSourceFreshLocked(kind: BydLanePreviewState.SourceKind, mono: Long): Boolean {
        val last = lanePreviewState.lastActiveMonoMs(kind)
        return last >= 0L && mono - last in 0..BydLanePreviewState.PRIORITY_GUARD_MS
    }

    private fun validLaneArray(front: JSONArray): Boolean {
        var count = 0
        for (i in 0 until front.length()) {
            val code = front.optString(i).toIntOrNull() ?: return false
            if (code == 255) continue
            if (code !in 0..254 || i != count || ++count > 16) return false
        }
        return count > 0
    }

    private fun clearControlLaneIfSourceLocked(sourceTag: String) {
        if (fieldSources["lane_current"] == sourceTag) {
            fields.laneCount = 0
            fields.nLaneCount = 0
            fields.laneInfoList = emptyList()
            fieldSources.remove("lane_current")
            sources.invalidate("lane_current")
        }
    }

    private fun refreshSdRouteLaneCountLocked(mono: Long) {
        if (!fields.isNavigating || curSegIdx !in routeSegments.indices || curLinkIdx < 0) return
        val seg = routeSegments[curSegIdx]
        if (curLinkIdx >= seg.linkCount || seg.linkBegIdx < 0) return
        val link = routeLinks.getOrNull(seg.linkBegIdx + curLinkIdx) ?: return
        if (link.laneNum > 0) {
            lanePreviewState.updateSdRouteLinkCount(link.laneNum, mono)
        }
    }

    private fun handleSomeIpLocked(topic: String, detail: String, mono: Long, wall: Long) {
        when (topic) {
            // 1125929972105217: NavigationStatus_LinkInfoNotifyStruct (4=NAVIGATIONSTATUS, 6=REMAINDISTANCE)
            "1125929972105217" -> {
                val root = runCatching { JSONObject(detail) }.getOrNull() ?: return
                val inner = root.optJSONObject("1") ?: root
                val navStatus = inner.optInt("4", -1)
                if (navStatus > 0 && wall - lastBroadcastStopMs > 5000L) {
                    markNavigatingLocked(true, wall)
                }
                val remDist = inner.optInt("6", -1)
                if (remDist > 0 && fields.nGoPosDist == 0) {
                    fields.nGoPosDist = remDist
                }
            }
            // 1268847189590024: sdVehicleLocation (1/2=lat/lon, 3/4=assoc, 5=vehicleSpeed, 6=gpsSpeed)
            "1268847189590024" -> {
                val obj = runCatching { JSONObject(detail).optJSONObject("1") }.getOrNull() ?: return
                val assocLat = readDoubleField(obj, "3")
                val assocLon = readDoubleField(obj, "4")
                val associated = assocLat != null && assocLon != null
                val lat = if (associated) assocLat else readDoubleField(obj, "1")
                val lon = if (associated) assocLon else readDoubleField(obj, "2")
                val speed = (readDoubleField(obj, "5") ?: readDoubleField(obj, "6"))
                    ?.takeIf { it >= 0.0 && it < 300.0 }
                if (speed != null) {
                    fields.nPosSpeed = speed
                    fields.gps_speed = speed / 3.6
                    fieldSources["vehicle"] = "SOME/IP 0024"
                }
                curSegIdx = obj.optInt("9", -1)
                curLinkIdx = obj.optInt("10", -1)
                matchedAt = null
                matchedPosition = null
                horizon = null
                observationsMap.remove("byd_adas_horizon")
                refreshSdRouteLaneCountLocked(mono)
                if (lat != null && lon != null && NaviPositionSample.validCoordinates(lat, lon)) {
                    val (wgsLat, wgsLon) = CoordinateConverter.gcj02ToWgs84(lat, lon)
                    if (associated && curSegIdx >= 0 && curLinkIdx >= 0 && fields.isNavigating) {
                        matchedAt = wall
                        matchedPosition = wgsLat to wgsLon
                    }
                    val heading = obj.optDouble("8", fields.nPosAngle).takeIf { it.isFinite() && it in 0.0..360.0 }
                        ?: fields.nPosAngle
                    fields.vpPosPointLat = wgsLat
                    fields.vpPosPointLon = wgsLon
                    fields.nPosAngle = heading
                    fields.latitude = wgsLat
                    fields.longitude = wgsLon
                    fields.heading = heading
                    sources.updatePosition(
                        NaviPositionSample(
                            latitude = wgsLat,
                            longitude = wgsLon,
                            speedKph = fields.nPosSpeed.takeIf { it > 0.0 },
                            headingDeg = heading,
                            receivedAtMs = wall,
                            roadName = fields.szPosRoadName,
                        ),
                        mapMatched = true,
                    )
                    updateAdasHorizonLocked(wall)
                }
            }
            // 1268847189590027: naviActionAndCamera (1=ICONTYPE, 4=DISTANCE, 5=CAMERATYPE, 6=CAMERADISTANCE)
            "1268847189590027" -> {
                val root = runCatching { JSONObject(detail) }.getOrNull() ?: return
                observationsMap["byd_someip_0027"] = root
                val inner = root.optJSONObject("1") ?: root
                val icon = inner.optInt("1", -1)
                val dist = inner.optInt("4", -1)
                val camType = inner.optInt("5", -1)
                val camDist = inner.optInt("6", -1)
                if (icon > 0 && dist >= 0 && wall - lastBroadcastGuidanceMs > TTL) {
                    val mapped = AmapManeuver.toCarrotTurnType(icon, AmapIconSource.AUTO_BROADCAST)
                    if (mapped >= 0) {
                        lastRawAmapIcon = icon
                        fields.nTBTTurnType = mapped
                        lastPreciseIconMs = wall
                        if (dist >= 0) fields.nTBTDist = dist
                        fieldSources["guidance_current"] = "SOME/IP 0027"
                        sources.update("guidance_current", nowMs = wall)
                    }
                }
                if (camType >= 0 && camDist > 0 && wall - lastBroadcastSdiMs > 10_000L) {
                    fields.nSdiType = AmapBroadcastHandlers.mapAmapCameraTypeToSdi(camType)
                    fields.nSdiDist = camDist
                    lastCameraMonoMs = mono
                    fieldSources["speed"] = "SOME/IP 0027"
                    sources.updateSdi(
                        AmapSdiSource(
                            type = fields.nSdiType,
                            distanceM = camDist,
                            speedLimitKph = fields.nSdiSpeedLimit.takeIf { it.isPlausibleRoadLimitKph() },
                            routeGeneration = routeGen,
                            receivedAtMs = wall,
                        ),
                        routeGen,
                        wall,
                    )
                }
            }
            // 1268847189590030: aheadIntersectionsLanesInfo
            "1268847189590030" -> {
                clearAheadLocked()
                lanePreviewState.clearSource(BydLanePreviewState.SourceKind.SOMEIP_0030)
                clearControlLaneIfSourceLocked("SOME/IP 0030")
                val rawArr = runCatching { JSONObject(detail).optString("1") }.getOrNull() ?: return
                val arr = runCatching { JSONArray(rawArr) }.getOrNull() ?: return
                val next = arr.optJSONObject(0) ?: return
                val front = next.optJSONArray("frontLane") ?: return
                if (!validLaneArray(front)) return
                val rec = next.optJSONArray("recommendLane")
                val rawLanes = ArrayList<BydLanePreviewState.RawBydLane>()
                val items = ArrayList<LaneInfo>()
                for (i in 0 until front.length()) {
                    val code = front.optInt(i, 255)
                    if (code < 0 || code == 255) continue
                    val recommended = rec != null && i < rec.length() && rec.optInt(i, -1) == 0
                    rawLanes.add(BydLanePreviewState.RawBydLane(actionCode = code, recommended = recommended))
                    items.add(
                        LaneInfo(
                            id = canonicalLaneTurnCode(code),
                            isRecommended = recommended,
                            driveWayNumber = items.size,
                            driveWayLaneExtended = laneActionLabel(code),
                            trafficLaneType = code,
                            isAvailable = null,
                        ),
                    )
                }
                if (items.isNotEmpty()) {
                    lanePreviewState.updateSource(BydLanePreviewState.SourceKind.SOMEIP_0030, rawLanes, mono)
                    fields.laneCount = items.size
                    fields.nLaneCount = items.size
                    fields.laneInfoList = items
                    fields.laneInfoLastUpdateTime = wall
                    fieldSources["lane_current"] = "SOME/IP 0030"
                    if (!fields.isNavigating || !sources.updateLaneCurrent(items, routeGen, wall)) return
                    sources.updateLaneDisplay(items, routeGen, wall)
                    sources.update("lane_current", nowMs = wall)
                } else {
                    lanePreviewState.clearSource(BydLanePreviewState.SourceKind.SOMEIP_0030)
                    clearControlLaneIfSourceLocked("SOME/IP 0030")
                }
                if (fields.isNavigating && arr.length() > 1 && items.isNotEmpty()) {
                    val second = arr.optJSONObject(1)
                    if (second != null) {
                        observationsMap["byd_next_junction_lanes"] = JSONObject().apply {
                            put("segmentIndex", second.optInt("segmentIndex", -1))
                            put("linkIndex", second.optInt("linkIndex", -1))
                            put("frontLane", second.optJSONArray("frontLane") ?: JSONArray())
                            put("recommendLane", second.optJSONArray("recommendLane") ?: JSONArray())
                        }
                    }
                    val aheadJson = JSONArray()
                    val previews = mutableListOf<List<String>>()
                    for (j in 1 until minOf(4, arr.length())) {
                        val jObj = arr.optJSONObject(j) ?: break
                        val jFront = jObj.optJSONArray("frontLane") ?: break
                        if (!validLaneArray(jFront)) break
                        val jRec = jObj.optJSONArray("recommendLane")
                        val jLanes = ArrayList<com.jixiexiaoge.drivingassist.navigation.LaneItem>()
                        val dirCodes = ArrayList<String>()
                        for (k in 0 until jFront.length()) {
                            val code = jFront.optInt(k, 255)
                            if (code == 255) continue
                            val recFlag = jRec != null && k < jRec.length() && jRec.optInt(k, -1) == 0
                            val dirStr = canonicalLaneTurnCode(code)
                            dirCodes.add(dirStr)
                            jLanes.add(
                                com.jixiexiaoge.drivingassist.navigation.LaneItem(
                                    index = jLanes.size,
                                    direction = dirStr,
                                    isRecommended = recFlag,
                                    isAvailable = null,
                                    driveWayNumber = jLanes.size,
                                    driveWayLaneExtended = laneActionLabel(code),
                                    trafficLaneType = code,
                                ),
                            )
                        }
                        if (jLanes.isNotEmpty()) {
                            previews.add(jLanes.map { laneLabel(it.trafficLaneType, it.isRecommended) })
                            aheadJson.put(
                                LaneData(
                                    laneCount = jLanes.size,
                                    lanes = jLanes,
                                    distanceM = null,
                                    visible = true,
                                    lanePlay = true,
                                    currentLane = -1,
                                    turnCode = -1,
                                    roadCategory = null,
                                    turnInfo = com.jixiexiaoge.drivingassist.navigation.LaneTurnCode.all(dirCodes),
                                ).toJson(),
                            )
                        }
                    }
                    bydLaneAheadJson = if (aheadJson.length() > 0) aheadJson else null
                    if (bydLaneAheadJson != null) {
                        aheadGroups = previews
                        sources.update("lane_ahead", nowMs = wall)
                        fieldSources["lane_ahead"] = "SOME/IP 0030"
                    } else clearAheadLocked()
                } else {
                    observationsMap.remove("byd_next_junction_lanes")
                    bydLaneAheadJson = null
                }
            }
            // 1268847189590017: sdTrafficLight (1=EXIST, 4=LIGHTSTATETYPE, 5=STARTTIME, 6=ENDTIME, 7=LIGHTDIR, 10=DIST)
            "1268847189590017" -> {
                val root = runCatching { JSONObject(detail) }.getOrNull() ?: return
                observationsMap["byd_someip_0017"] = root
                val inner = root.optJSONObject("1") ?: root
                val lightType = inner.optInt("4", 0)
                val etime = inner.optLong("6", 0L)
                val dir = inner.optInt("7", 0)
                val distM = inner.optInt("10", -1).takeIf { it in 0..2000 }
                val nowSec = wall / 1000L
                val leftSec = if (etime > nowSec && etime - nowSec < 600L) (etime - nowSec).toInt() else 0
                val isRed = lightType == 2
                val isGreen = lightType == 3
                if (isRed || isGreen) {
                    lastSignalVisible = true
                    lastSignalLamp = if (isRed) "red" else "green"
                    lastSignalRemainSec = leftSec
                    fieldSources["traffic_signal"] = "SOME/IP 0017"
                    val sig = TrafficSignalData(
                        visible = true,
                        distanceM = distM,
                        redValid = isRed,
                        redOn = isRed,
                        redRemainSec = if (isRed) leftSec else 0,
                        greenValid = isGreen,
                        greenOn = isGreen,
                        greenRemainSec = if (isGreen) leftSec else 0,
                        leftValid = dir == 1,
                        leftOn = dir == 1 && isRed,
                        leftRemainSec = if (dir == 1) leftSec else 0,
                        rightValid = dir == 2,
                        rightOn = dir == 2 && isRed,
                        rightRemainSec = if (dir == 2) leftSec else 0,
                        uturnValid = dir == 7,
                        uturnOn = dir == 7 && isRed,
                        uturnRemainSec = if (dir == 7) leftSec else 0,
                    )
                    sources.updateSignalFrame(sig, routeGen, wall)
                } else {
                    lastSignalVisible = false
                    lastSignalLamp = ""
                    lastSignalRemainSec = 0
                    sources.updateSignalFrame(null, routeGen, wall)
                }
            }
            // 1125929972105219: TrafficInfo (8=SPDLMTSPEEDVALUE, 9=ELEEYESPEED, 10=ELEEYEDIST, 16=OFFCOURSE, 17=DISTTODSTTN, 18=TIMETODSTTN, 19=ROADCLASS)
            "1125929972105219" -> {
                val root = runCatching { JSONObject(detail) }.getOrNull() ?: return
                val inner = root.optJSONObject("1") ?: return
                val off = inner.optString("16").toIntOrNull()?.takeIf { it in 0..1 }
                if (off != null && fields.isNavigating) {
                    if (off == 1 && !fields.isOffRoute) restartRouteLocked(wall)
                    fields.isOffRoute = off == 1
                    sources.updateOffRoute(fields.isOffRoute, routeGen, wall)
                    sources.update("navigation_status", nowMs = wall)
                }
                if (fields.isOffRoute) return
                observationsMap["byd_someip_traffic"] = root
                val roadLimit = inner.optInt("8", 0)
                if (roadLimit.isPlausibleRoadLimitKph() && wall - lastBroadcastRoadLimitMs > 10_000L) {
                    lastDynamicRoadLimitMs = wall
                    applyRoadLimitLocked(roadLimit, "SOME/IP 5219", wall)
                }
                val eyeLimit = inner.optInt("9", 0)
                val eyeDist = inner.optInt("10", -1)
                if (eyeLimit.isPlausibleRoadLimitKph() && eyeDist > 0 && wall - lastBroadcastSdiMs > 10_000L) {
                    if (fields.nSdiType < 0) fields.nSdiType = 0
                    fields.nSdiSpeedLimit = eyeLimit
                    fields.nSdiDist = eyeDist
                    lastCameraMonoMs = mono
                    sources.updateSdi(
                        AmapSdiSource(
                            type = fields.nSdiType.takeIf { it >= 0 } ?: 0,
                            distanceM = eyeDist,
                            speedLimitKph = eyeLimit,
                            routeGeneration = routeGen,
                            receivedAtMs = wall,
                        ),
                        routeGen,
                        wall,
                    )
                }
                val remDist = inner.optInt("17", -1).takeIf { it > 0 }
                val remTime = inner.optInt("18", -1).takeIf { it > 0 }
                if (remDist != null) fields.nGoPosDist = remDist
                if (remTime != null) fields.nGoPosTime = remTime
                if (remDist != null && remTime != null) {
                    sources.updateRoute(
                        AmapRouteSource(
                            remainingDistanceM = fields.nGoPosDist,
                            remainingTimeSec = fields.nGoPosTime,
                            totalDistanceM = lastTotalDistM.takeIf { it > 0 },
                            routeGeneration = routeGen,
                            receivedAtMs = wall,
                        ),
                    )
                }
                val rc = inner.optInt("19", -1)
                if (rc in 0..9 && (lastBroadcastRoadCatMs == 0L || wall - lastBroadcastRoadCatMs > TTL)) {
                    val mapped = if (rc == 0 || rc == 6) 0 else 1
                    fields.roadType = mapped
                    fields.roadcate = if (mapped == 0) 0 else 8
                    sources.updateRoadCategory(mapped, routeGen, wall)
                }
                val intervalLimit = inner.optInt("15", 0)
                if (intervalLimit.isPlausibleRoadLimitKph()) {
                    lastIntervalSpeedLimitKph = intervalLimit
                    fields.nSdiBlockSpeed = intervalLimit
                } else if (inner.has("15") && intervalLimit <= 0) {
                    lastIntervalSpeedLimitKph = 0
                }
            }
            // 1125929972105222: genernalNavigation (1=INTERVALCAMERASPEEDDISTTOSTART, 2=DISTTOEND)
            "1125929972105222" -> {
                val root = runCatching { JSONObject(detail) }.getOrNull() ?: return
                observationsMap["byd_someip_section"] = root
                val inner = root.optJSONObject("1") ?: root
                val distStart = inner.optInt("1", -1)
                val distEnd = inner.optInt("2", -1)
                val limit = lastIntervalSpeedLimitKph
                if (distStart <= 0 && distEnd > 0 && limit.isPlausibleRoadLimitKph()) {
                    fields.nSdiBlockDist = distEnd
                    sources.updateSection(
                        remainingM = distEnd.toDouble(),
                        averageKph = null,
                        progress = null,
                        nowMs = wall,
                        speedLimitKph = limit,
                        routeGeneration = routeGen,
                        authoritative = true,
                        expiresAtMs = wall + 5000L,
                    )
                } else {
                    sources.updateSection(
                        remainingM = null,
                        averageKph = null,
                        progress = null,
                        nowMs = wall,
                        speedLimitKph = null,
                        routeGeneration = routeGen,
                        authoritative = true,
                    )
                }
            }
            // 1268847189590028: nextIntersectionLanesInfo (十六进制字节串: 2=FRONTLANE, 4=RECOMENDLANE)
            "1268847189590028" -> {
                val root = runCatching { JSONObject(detail) }.getOrNull() ?: return
                observationsMap["byd_someip_0028"] = root
                val inner = root.optJSONObject("1") ?: return
                val frontHex = inner.optString("2", "").trim()
                val recHex = inner.optString("4", "").trim()
                val frontBytes = parseHexBytes(frontHex)
                val recBytes = parseHexBytes(recHex)
                val rawLanes = ArrayList<BydLanePreviewState.RawBydLane>()
                val items = ArrayList<LaneInfo>()
                for (i in frontBytes.indices) {
                    val code = frontBytes[i]
                    if (code < 0 || code == 255) continue
                    val recommended = i < recBytes.size && recBytes[i] == 0
                    rawLanes.add(BydLanePreviewState.RawBydLane(actionCode = code, recommended = recommended))
                    items.add(
                        LaneInfo(
                            id = canonicalLaneTurnCode(code),
                            isRecommended = recommended,
                            driveWayNumber = items.size,
                            driveWayLaneExtended = laneActionLabel(code),
                            trafficLaneType = code,
                            isAvailable = null,
                        ),
                    )
                }
                if (items.isEmpty()) {
                    lanePreviewState.clearSource(BydLanePreviewState.SourceKind.SOMEIP_0028)
                    clearControlLaneIfSourceLocked("SOME/IP 0028")
                    return
                }
                lanePreviewState.updateSource(BydLanePreviewState.SourceKind.SOMEIP_0028, rawLanes, mono)
                val highPriorityFresh =
                    isSourceFreshLocked(BydLanePreviewState.SourceKind.SOMEIP_0030, mono) ||
                        isSourceFreshLocked(BydLanePreviewState.SourceKind.BROADCAST_13012, mono)
                if (!highPriorityFresh) {
                    fields.laneCount = items.size
                    fields.nLaneCount = items.size
                    fields.laneInfoList = items
                    fields.laneInfoLastUpdateTime = wall
                    fieldSources["lane_current"] = "SOME/IP 0028"
                    if (sources.updateLaneCurrent(items, routeGen, wall)) {
                        sources.updateLaneDisplay(items, routeGen, wall)
                        sources.update("lane_current", nowMs = wall)
                    }
                }
            }
            // 1126084593287170: NAVI_SD_ROUTE (1 -> 4: {"payload":"{\"data\":[{\"points\":[...]}]}"} 或直出 JSON)
            "1126084593287170" -> {
                val root = runCatching { JSONObject(detail) }.getOrNull() ?: return
                val inner = root.optJSONObject("1") ?: root
                val rawJson = inner.optString("4", "").trim()
                if (rawJson.startsWith("{")) {
                    val outer = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
                    val payloadStr = outer.optString("payload", "").trim()
                    val msg = if (payloadStr.startsWith("{")) {
                        runCatching { JSONObject(payloadStr) }.getOrNull() ?: return
                    } else {
                        outer
                    }
                    val dataArr = msg.optJSONArray("data") ?: return
                    val selected = outer.optInt("currentIndex", msg.optInt("currentIndex", if (dataArr.length() == 1) 0 else -1))
                    val r0 = dataArr.optJSONObject(selected) ?: return
                    val newId = r0.optLong("pathID", 0L).takeIf { it > 0 }
                    if (fields.isNavigating && pathId != null && newId != pathId) restartRouteLocked(wall)
                    val pts = r0.optJSONArray("points") ?: return
                    val wgsList = ArrayList<Pair<Double, Double>>(pts.length())
                    for (i in 0 until pts.length()) {
                        val p = pts.optJSONObject(i) ?: return
                        val lon = p.optDouble("x", Double.NaN)
                        val lat = p.optDouble("y", Double.NaN)
                        if (NaviPositionSample.validCoordinates(lat, lon)) {
                            wgsList.add(CoordinateConverter.gcj02ToWgs84(lat, lon))
                        } else return
                    }
                    if (wgsList.isNotEmpty()) {
                        val segs = r0.optJSONArray("SegmentsInfo")
                        var totalDistM = 0
                        val parsedSegs = ArrayList<BydSegment>(segs?.length() ?: 0)
                        if (segs != null) {
                            for (si in 0 until segs.length()) {
                                val s = segs.optJSONObject(si) ?: return
                                val len = s.optInt("length", 0).coerceAtLeast(0)
                                totalDistM += len
                                parsedSegs.add(
                                    BydSegment(
                                        length = len,
                                        linkBegIdx = s.optInt("linkBegIdx", -1),
                                        linkCount = s.optInt("linkCount", 0),
                                        mainAction = s.optInt("mainAction", -1),
                                    ),
                                )
                            }
                        }
                        val linksArr = r0.optJSONArray("linkInfos")
                        val parsedLinks = ArrayList<BydLink>(linksArr?.length() ?: 0)
                        if (linksArr != null) {
                            for (li in 0 until linksArr.length()) {
                                val l = linksArr.optJSONObject(li) ?: return
                                parsedLinks.add(
                                    BydLink(
                                        length = l.optInt("length", 0).coerceAtLeast(0),
                                        roadClass = l.optInt("roadClass", -1),
                                        formway = l.optInt("formway", -1),
                                        speedLimit = l.optInt("speedLimit", 0),
                                        laneNum = l.optInt("laneNum", 0),
                                        pntBegIdx = l.optInt("pntBegIdx", -1),
                                        pntCount = l.optInt("pntCount", 0),
                                        roadName = l.optString("roadName", "").trim(),
                                        hasMixFork = l.optBoolean("hasMixFork", false),
                                        hasParallel = l.optBoolean("hasParallel", false),
                                        isOverHead = l.optBoolean("isOverHead", false),
                                    ),
                                )
                            }
                        }
                        if (fields.isNavigating && rawRoutePointsWgs.isNotEmpty() &&
                            (rawRoutePointsWgs != wgsList || routeSegments != parsedSegs)) restartRouteLocked(wall)
                        pathId = newId
                        routeSegments = parsedSegs
                        routeLinks = parsedLinks
                        rawRoutePointsWgs = wgsList
                        if (totalDistM > 0) {
                            lastTotalDistM = totalDistM
                            sources.updateRouteTotal(totalDistM)
                        }
                        updateAdasHorizonLocked(wall)
                        refreshSdRouteLaneCountLocked(mono)
                        observationsMap["byd_sd_route"] = JSONObject().apply {
                            put("pathID", r0.optLong("pathID", 0L))
                            put("linkCount", r0.optInt("linkCount", 0))
                            put("totalDistM", totalDistM)
                            put("rawPointCount", pts.length())
                            put("sentPointCount", bydPolyline.size)
                        }
                    }
                }
            }
            // 隧道 / 路口 / 潮汐 / 测速路口 → 全量进 observations
            "1268847189590020" -> runCatching { observationsMap["byd_someip_0020"] = JSONObject(detail) }
            "1268847189590022" -> runCatching { observationsMap["byd_someip_0022"] = JSONObject(detail) }
            "1268847189590023" -> runCatching { observationsMap["byd_someip_0023"] = JSONObject(detail) }
            "1268847189590026" -> runCatching { observationsMap["byd_someip_0026"] = JSONObject(detail) }
        }
    }

    private fun handleAidlLocked(title: String, detail: String, mono: Long, wall: Long) {
        when (title) {
            "onNavState" -> {
                val state = detail.removePrefix("state=").trim().toIntOrNull() ?: return
                if (state >= 0) {
                    markNavigatingLocked(true, wall)
                } else {
                    resetNavigationLocked("onNavState=$state")
                }
            }
            "onSdTBTInfo" -> {
                if (lastBroadcastGuidanceMs > 0 && wall - lastBroadcastGuidanceMs in 0..TTL) return
                if (lastPreciseIconMs > 0 && wall - lastPreciseIconMs in 0..3000L) return
                if (detail == "null" || !detail.startsWith("{")) return
                val obj = runCatching { JSONObject(detail) }.getOrNull() ?: return
                markNavigatingLocked(true, wall)
                val dist = obj.optInt("distance", -1)
                val nextRoute = obj.optString("nextRoute", "").trim()
                val nextRoad = obj.optString("nextRoad", "").trim()
                val exitName = obj.optString("exitName", "").trim()
                val exitDir = obj.optString("exitDir", "").trim()
                if (dist >= 0) fields.nTBTDist = dist
                fields.szTBTMainText = nextRoute
                fields.szNearDirName = nextRoad.ifEmpty { nextRoute }
                fields.szFarDirName = exitDir.ifEmpty { exitName }
                sources.invalidate("guidance_current")
                if (dist >= 0) {
                    lastRawAmapIcon = -1
                    fields.nTBTTurnType = -1
                    val rawIcon = inferTurnType(nextRoute, exitDir)
                    val mapped = if (rawIcon >= 0) AmapManeuver.toCarrotTurnType(rawIcon, AmapIconSource.AUTO_BROADCAST) else -1
                    if (mapped >= 0) {
                        lastRawAmapIcon = rawIcon
                        fields.nTBTTurnType = mapped
                    }
                }

                // 解析剩余距离与 ETA
                val distJson = runCatching { JSONObject(obj.optString("dist", "")) }.getOrNull()
                val remainM = distJson?.let { parseRemainMeters(it.optString("distNum"), it.optString("distUnit")) }
                if (remainM != null && remainM >= 0) fields.nGoPosDist = remainM
                val etaJson = runCatching { JSONObject(obj.optString("etaTime", "")) }.getOrNull()
                val etaSec = etaJson?.optInt("remainTimeInt", -1)?.takeIf { it >= 0 }
                    ?: obj.optInt("etaArrival", -1).takeIf { it >= 0 }
                if (etaSec != null) fields.nGoPosTime = etaSec

                if (dist >= 0 && fields.nTBTTurnType >= 0) {
                    sources.update("guidance_current", nowMs = wall)
                }
                if (remainM != null && remainM > 0 && etaSec != null && etaSec > 0) {
                    sources.updateRoute(
                        AmapRouteSource(
                            remainingDistanceM = fields.nGoPosDist,
                            remainingTimeSec = fields.nGoPosTime,
                            totalDistanceM = lastTotalDistM.takeIf { it > 0 },
                            routeGeneration = routeGen,
                            receivedAtMs = wall,
                        ),
                    )
                }
                updateAdasHorizonLocked(wall)
            }
            "onLimitSpeed" -> {
                val limit = detail.removePrefix("limit=").trim().toIntOrNull() ?: return
                if (limit.isPlausibleRoadLimitKph() && wall - lastBroadcastRoadLimitMs > 10_000L) {
                    applyRoadLimitLocked(limit, "AIDL onLimitSpeed", wall)
                }
            }
            "巡航内容" -> {
                val obj = runCatching { JSONObject(detail) }.getOrNull() ?: return
                val limit = obj.optInt("speedLimit", 0)
                if (limit.isPlausibleRoadLimitKph() && wall - lastBroadcastRoadLimitMs > 10_000L) {
                    applyRoadLimitLocked(limit, "AIDL 巡航", wall)
                }
            }
            "红绿灯倒计时" -> {
                val obj = runCatching { JSONObject(detail) }.getOrNull() ?: return
                val li = obj.optJSONObject("lightInfo") ?: return
                val dir = li.optInt("dir", 0)
                val first = li.optJSONArray("lightStates")?.optJSONObject(0) ?: return
                val lightType = first.optInt("lightType", 0)
                val leftSec = first.optInt("leftSec", 0)
                val isRed = lightType == 2
                val isGreen = lightType == 3
                if (isRed || isGreen) {
                    lastSignalVisible = true
                    lastSignalLamp = if (isRed) "red" else "green"
                    lastSignalRemainSec = leftSec
                    fieldSources["traffic_signal"] = "AIDL 18"
                    val sig = TrafficSignalData(
                        visible = true,
                        redValid = isRed,
                        redOn = isRed,
                        redRemainSec = if (isRed) leftSec else 0,
                        greenValid = isGreen,
                        greenOn = isGreen,
                        greenRemainSec = if (isGreen) leftSec else 0,
                        leftValid = dir == 1,
                        leftOn = dir == 1 && isRed,
                        leftRemainSec = if (dir == 1) leftSec else 0,
                        rightValid = dir == 2,
                        rightOn = dir == 2 && isRed,
                        rightRemainSec = if (dir == 2) leftSec else 0,
                        uturnValid = dir == 7,
                        uturnOn = dir == 7 && isRed,
                        uturnRemainSec = if (dir == 7) leftSec else 0,
                    )
                    sources.updateSignalFrame(sig, routeGen, wall)
                } else {
                    lastSignalVisible = false
                    lastSignalLamp = ""
                    lastSignalRemainSec = 0
                    sources.updateSignalFrame(null, routeGen, wall)
                }
            }
            "onCruiseRoadName" -> {
                val road = detail.trim()
                if (road.isNotEmpty()) {
                    fields.szPosRoadName = road
                    refreshPositionRoadNameLocked(wall)
                }
            }
            "巡航车道" -> {
                val lanes = BydLanePreviewBuilder.parseCruiseLaneJson(detail)
                lanePreviewState.updateSource(BydLanePreviewState.SourceKind.AIDL_CRUISE, lanes, mono)
            }
            "onSdLaneArray" -> {
                val lanes = BydLanePreviewBuilder.parseSdLaneArray(detail)
                lanePreviewState.updateSource(BydLanePreviewState.SourceKind.AIDL_SD_ARRAY, lanes, mono)
            }
            "onHideLaneInfo" -> {
                lanePreviewState.clearNavigationLanes()
                clearAheadLocked()
                fieldSources["lane_current"]?.let { clearControlLaneIfSourceLocked(it) }
            }
            "onCruiseHideLaneInfo" -> {
                lanePreviewState.clearSource(BydLanePreviewState.SourceKind.AIDL_CRUISE)
            }
        }
    }

    private fun handleProviderLocked(title: String, detail: String, mono: Long, wall: Long) {
        val arr = runCatching { JSONArray(detail) }.getOrNull() ?: return
        if (arr.length() == 0) return
        val row = arr.optJSONObject(0) ?: return
        when (title) {
            "导航结果" -> {
                val state = row.optString("state", "").toIntOrNull()
                if (state != null && state > 0) markNavigatingLocked(true, wall)
                val remDist = row.optString("remainingdistance", "").toIntOrNull()
                val remTime = row.optString("remainingtime", "").toIntOrNull()
                if (remDist != null && remDist >= 0) fields.nGoPosDist = remDist
                if (remTime != null && remTime >= 0) fields.nGoPosTime = remTime
                val nextName = row.optString("nextpointname", "").trim()
                if (nextName.isNotEmpty() && fields.szNearDirName.isEmpty()) {
                    fields.szNearDirName = nextName
                }
                if (fields.isNavigating && remDist != null && remDist > 0 && remTime != null && remTime > 0) {
                    sources.updateRoute(
                        AmapRouteSource(
                            remainingDistanceM = fields.nGoPosDist,
                            remainingTimeSec = fields.nGoPosTime,
                            totalDistanceM = lastTotalDistM.takeIf { it > 0 },
                            routeGeneration = routeGen,
                            receivedAtMs = wall,
                        ),
                    )
                }
            }
            "起终点 POI" -> {
                val endName = row.optString("endPoiName", "").trim()
                val endLat = row.optString("endPointLat", "").toDoubleOrNull()
                val endLon = row.optString("endPointLon", "").toDoubleOrNull()
                val totalDist = row.optString("remainDist", "").toIntOrNull()
                if (fields.isNavigating && endName.isNotEmpty() && fields.szGoalName.isNotEmpty() &&
                    endName != fields.szGoalName) restartRouteLocked(wall)
                if (endName.isNotEmpty()) fields.szGoalName = endName
                if (endLat != null && endLon != null && NaviPositionSample.validCoordinates(endLat, endLon)) {
                    val dest = CoordinateConverter.gcj02ToWgs84(endLat, endLon)
                    fields.goalPosY = dest.first
                    fields.goalPosX = dest.second
                }
                if (totalDist != null && totalDist > 0) {
                    sources.updateRouteTotal(totalDist)
                }
            }
            "道路特征" -> {
                val hw = row.optString("highwaystate", "").toIntOrNull()
                if (hw in 0..1 && (lastBroadcastRoadCatMs == 0L || wall - lastBroadcastRoadCatMs > TTL)) {
                    val mappedRoadType = if (hw == 1) 0 else 1
                    fields.roadType = mappedRoadType
                    fields.roadcate = if (hw == 1) 0 else 8
                    sources.updateRoadCategory(mappedRoadType, routeGen, wall)
                }
            }
        }
    }

    private fun handleProtocolLocked(title: String, detail: String, wall: Long) {
        when {
            title == "导航状态" -> {
                val on = detail.trim().equals("true", ignoreCase = true)
                if (on) markNavigatingLocked(true, wall)
                else if (fields.isNavigating) resetNavigationLocked("protocol_poll_nav=false")
            }
            title.startsWith("主动查询 导航状态") -> {
                val on = detail.contains("navigating=true")
                if (on) markNavigatingLocked(true, wall)
                else if (fields.isNavigating) resetNavigationLocked("protocol_navigating=false")
            }
        }
    }

    private fun handleBroadcastLocked(title: String, detail: String, mono: Long, wall: Long) {
        when {
            title.startsWith("10003") -> {
                if (fields.isNavigating) restartRouteLocked(wall)
            }
            title.startsWith("10001") -> {
                val obj = runCatching { JSONObject(detail) }.getOrNull() ?: return
                val endName = obj.optString("endPOIName", "").trim()
                val endLat = obj.optDouble("endPOILatitude", Double.NaN)
                val endLon = obj.optDouble("endPOILongitude", Double.NaN)
                val destWgs = if (NaviPositionSample.validCoordinates(endLat, endLon)) {
                    CoordinateConverter.gcj02ToWgs84(endLat, endLon)
                } else null
                val changed = (endName.isNotEmpty() && fields.szGoalName.isNotEmpty() && endName != fields.szGoalName) ||
                    (destWgs != null && fields.goalPosX != 0.0 && (destWgs.second != fields.goalPosX || destWgs.first != fields.goalPosY))
                if (changed && fields.isNavigating) restartRouteLocked(wall)
                has10001 = true
                lastBroadcastGuidanceMs = wall
                markNavigatingLocked(true, wall)
                sources.invalidate("guidance_current", "guidance_next", "route")
                fields.nTBTTurnType = -1
                fields.nTBTTurnTypeNext = -1
                fields.nTBTDist = -1
                fields.nTBTDistNext = -1
                fields.nGoPosDist = 0
                fields.nGoPosTime = 0
                fields.szNearDirName = ""
                fields.szFarDirName = ""
                fields.szTBTMainText = ""
                fields.szTBTMainTextNext = ""
                lastRawAmapIcon = -1
                lastRawAmapNextIcon = -1
                fieldSources.remove("guidance_next")
                val newIcon = obj.optString("NEW_ICON", "").toIntOrNull() ?: obj.optInt("NEW_ICON", -1)
                val stdIcon = obj.optString("ICON", "").toIntOrNull() ?: obj.optInt("ICON", -1)
                val chosenIcon = if (newIcon > 0 || stdIcon < 0) newIcon else stdIcon
                if (chosenIcon >= 0) {
                    val mappedIcon = AmapManeuver.toCarrotTurnType(chosenIcon, AmapIconSource.AUTO_BROADCAST)
                    if (mappedIcon >= 0) {
                        lastRawAmapIcon = chosenIcon
                        fields.nTBTTurnType = mappedIcon
                        lastPreciseIconMs = wall
                    }
                }
                (obj.optString("SEG_REMAIN_DIS", "").toIntOrNull() ?: obj.optInt("SEG_REMAIN_DIS", -1))
                    .takeIf { it >= 0 }?.let { fields.nTBTDist = it }
                (obj.optString("ROUTE_REMAIN_DIS", "").toIntOrNull() ?: obj.optInt("ROUTE_REMAIN_DIS", -1))
                    .takeIf { it >= 0 }?.let { fields.nGoPosDist = it }
                (obj.optString("ROUTE_REMAIN_TIME", "").toIntOrNull() ?: obj.optInt("ROUTE_REMAIN_TIME", -1))
                    .takeIf { it >= 0 }?.let { fields.nGoPosTime = it }
                obj.optString("CUR_ROAD_NAME", "").trim().takeIf { it.isNotEmpty() }?.let {
                    fields.szPosRoadName = it
                    lastBroadcastRoadNameMs = wall
                }
                obj.optString("CUR_SPEED", "").toDoubleOrNull()?.takeIf { it in 0.0..300.0 }?.let {
                    fields.nPosSpeed = it
                    fields.gps_speed = it / 3.6
                }
                // 广播道路吸附坐标与航向（GCJ-02 → WGS-84）
                val carLat = obj.optString("CAR_LATITUDE", "").toDoubleOrNull() ?: obj.optDouble("CAR_LATITUDE", 0.0)
                val carLon = obj.optString("CAR_LONGITUDE", "").toDoubleOrNull() ?: obj.optDouble("CAR_LONGITUDE", 0.0)
                val carDir = (obj.optString("CAR_DIRECTION", "").toDoubleOrNull() ?: obj.optDouble("CAR_DIRECTION", Double.NaN))
                    .takeIf { it.isFinite() && it in 0.0..<360.0 }
                if (carDir != null) fields.nPosAngle = carDir
                if (NaviPositionSample.validCoordinates(carLat, carLon)) {
                    val (wgsLat, wgsLon) = CoordinateConverter.gcj02ToWgs84(carLat, carLon)
                    fields.vpPosPointLat = wgsLat
                    fields.vpPosPointLon = wgsLon
                    fields.latitude = wgsLat
                    fields.longitude = wgsLon
                    if (carDir != null) fields.heading = carDir
                    if (!fieldSources.containsKey("vehicle")) fieldSources["vehicle"] = "Broadcast 10001"
                    sources.updatePosition(
                        NaviPositionSample(
                            latitude = wgsLat,
                            longitude = wgsLon,
                            speedKph = fields.nPosSpeed.takeIf { it >= 0.0 },
                            headingDeg = carDir ?: fields.nPosAngle,
                            receivedAtMs = wall,
                            roadName = fields.szPosRoadName,
                        ),
                        mapMatched = true,
                    )
                } else if (fields.szPosRoadName.isNotEmpty()) {
                    refreshPositionRoadNameLocked(wall)
                }
                if (endName.isNotEmpty()) fields.szGoalName = endName
                if (destWgs != null) {
                    fields.goalPosY = destWgs.first
                    fields.goalPosX = destWgs.second
                }
                obj.optString("NEXT_ROAD_NAME", "").trim().takeIf { it.isNotEmpty() }?.let {
                    fields.szNearDirName = it
                    fields.szTBTMainText = it
                }
                obj.optString("NEXT_NEXT_ROAD_NAME", "").trim().takeIf { it.isNotEmpty() }?.let {
                    fields.szFarDirName = it
                    fields.szTBTMainTextNext = it
                }
                fieldSources["guidance_current"] = "Broadcast 10001"
                val nextIcon = obj.optString("NEXT_NEXT_TURN_ICON", "").toIntOrNull()
                    ?: obj.optInt("NEXT_NEXT_TURN_ICON", -1)
                val nextDist = obj.optString("NEXT_SEG_REMAIN_DIS", "").toIntOrNull()
                    ?: obj.optInt("NEXT_SEG_REMAIN_DIS", -1)
                if (nextIcon >= 0 && nextDist >= 0) {
                    val mappedNext = AmapManeuver.toCarrotTurnType(nextIcon, AmapIconSource.AUTO_BROADCAST)
                    if (mappedNext >= 0) {
                        lastRawAmapNextIcon = nextIcon
                        fields.nTBTTurnTypeNext = mappedNext
                        fields.nTBTDistNext = nextDist
                        fieldSources["guidance_next"] = "Broadcast 10001"
                        sources.update("guidance_next", nowMs = wall)
                    }
                }
                val roadTypeRaw = obj.optString("ROAD_TYPE").toIntOrNull()?.takeIf { it in 0..9 }
                if (obj.has("ROAD_TYPE")) {
                    lastBroadcastRoadCatMs = wall
                    fields.roadType = roadTypeRaw ?: -1
                    fields.roadcate = when (roadTypeRaw) {
                        0, 6 -> 0
                        null -> -1
                        else -> 8
                    }
                    sources.updateRoadCategory(roadTypeRaw, routeGen, wall)
                }
                // 广播限速（优先，接 SmartSpeedLimiter）
                val limitedSpeed = obj.optString("LIMITED_SPEED", "").toIntOrNull()
                    ?: obj.optInt("LIMITED_SPEED", 0)
                if (limitedSpeed in 1..249 && limitedSpeed.isPlausibleRoadLimitKph()) {
                    lastBroadcastRoadLimitMs = wall
                    lastDynamicRoadLimitMs = wall
                    applyRoadLimitLocked(limitedSpeed, "Broadcast 10001", wall)
                }
                // 广播电子眼 / 区间测速（优先）
                val hasCamType = obj.has("CAMERA_TYPE")
                val hasCamDist = obj.has("CAMERA_DIST")
                val camType = obj.optString("CAMERA_TYPE", "").toIntOrNull() ?: obj.optInt("CAMERA_TYPE", -1)
                val camDist = obj.optString("CAMERA_DIST", "").toIntOrNull() ?: obj.optInt("CAMERA_DIST", -1)
                val camSpeed = obj.optString("CAMERA_SPEED", "").toIntOrNull() ?: obj.optInt("CAMERA_SPEED", 0)
                val startDist = obj.optString("START_DISTANCE", "").toIntOrNull() ?: obj.optInt("START_DISTANCE", -1)
                val endDist = obj.optString("END_DISTANCE", "").toIntOrNull() ?: obj.optInt("END_DISTANCE", -1)
                val intervalDist = obj.optString("INTERVAL_DISTANCE", "").toIntOrNull() ?: obj.optInt("INTERVAL_DISTANCE", -1)
                if (hasCamType && hasCamDist && camType >= 0) {
                    lastBroadcastSdiMs = wall
                    fieldSources["speed"] = "Broadcast 10001"
                    when {
                        camType == 8 -> {
                            fields.nSdiType = 2
                            fields.nSdiDist = camDist.coerceAtLeast(0)
                            fields.nSdiSpeedLimit = camSpeed.takeIf { it.isPlausibleRoadLimitKph() }
                                ?: fields.nRoadLimitSpeed.takeIf { it.isPlausibleRoadLimitKph() } ?: 0
                            fields.nSdiBlockType = when {
                                startDist > 0 && endDist in 1..100 -> 3
                                startDist > 0 -> 2
                                else -> 1
                            }
                            fields.nSdiBlockSpeed = fields.nSdiSpeedLimit
                            fields.nSdiBlockDist = when {
                                endDist > 0 -> endDist
                                intervalDist > 0 -> intervalDist
                                else -> fields.nSdiDist
                            }
                        }
                        camType == 9 -> {
                            fields.nSdiType = 3
                            fields.nSdiDist = camDist.coerceAtLeast(0)
                            fields.nSdiBlockType = 3
                        }
                        camDist > 20 -> {
                            fields.nSdiType = AmapBroadcastHandlers.mapAmapCameraTypeToSdi(camType)
                            fields.nSdiDist = camDist
                            fields.nSdiSpeedLimit = camSpeed.takeIf { it.isPlausibleRoadLimitKph() } ?: 0
                            fields.nSdiBlockType = -1
                            fields.nSdiBlockSpeed = 0
                            fields.nSdiBlockDist = 0
                        }
                        else -> {
                            fields.nSdiType = -1
                            fields.nSdiDist = 0
                            fields.nSdiSpeedLimit = 0
                            fields.nSdiBlockType = -1
                            fields.nSdiBlockSpeed = 0
                            fields.nSdiBlockDist = 0
                        }
                    }
                    sources.updateSdi(
                        if (fields.nSdiType >= 0) {
                            AmapSdiSource(
                                type = fields.nSdiType,
                                distanceM = fields.nSdiDist,
                                speedLimitKph = fields.nSdiSpeedLimit.takeIf { it.isPlausibleRoadLimitKph() },
                                routeGeneration = routeGen,
                                receivedAtMs = wall,
                            )
                        } else null,
                        routeGen,
                        wall,
                    )
                    lastCameraMonoMs = if (fields.nSdiType >= 0 && fields.nSdiDist > 0) mono else -1L
                    sources.update("speed", nowMs = wall)
                }
                if (fields.nTBTTurnType >= 0 && fields.nTBTDist >= 0) {
                    sources.update("guidance_current", nowMs = wall)
                } else fieldSources.remove("guidance_current")
                val speedKph = fields.nPosSpeed.takeIf { it > 1.0 }
                val segRemainTime = (obj.optString("SEG_REMAIN_TIME", "").toIntOrNull() ?: obj.optInt("SEG_REMAIN_TIME", -1))
                    .takeIf { it >= 0 }
                val nextSegRemainTime = (obj.optString("NEXT_SEG_REMAIN_TIME", "").toIntOrNull() ?: obj.optInt("NEXT_SEG_REMAIN_TIME", -1))
                    .takeIf { it >= 0 }
                val routeAllDis = (obj.optString("ROUTE_ALL_DIS", "").toIntOrNull() ?: obj.optInt("ROUTE_ALL_DIS", -1))
                    .takeIf { it > 0 }
                if (routeAllDis != null) {
                    lastTotalDistM = routeAllDis
                    sources.updateRouteTotal(routeAllDis)
                }
                val routeAllTime = (obj.optString("ROUTE_ALL_TIME", "").toIntOrNull() ?: obj.optInt("ROUTE_ALL_TIME", -1))
                    .takeIf { it > 0 }
                val trafficLightNum = (obj.optString("TRAFFIC_LIGHT_NUM", "").toIntOrNull() ?: obj.optInt("TRAFFIC_LIGHT_NUM", -1))
                    .takeIf { it >= 0 }
                val exitNameInfo = obj.optString("EXIT_NAME_INFO", "").trim().ifEmpty { fields.szFarDirName }
                val exitDirectionInfo = obj.optString("EXIT_DIRECTION_INFO", "").trim()
                val sapaName = obj.optString("SAPA_NAME", "").trim()
                val sapaDist = (obj.optString("SAPA_DIST", "").toIntOrNull() ?: obj.optInt("SAPA_DIST", -1))
                    .takeIf { it in 0..1_000_000 }
                sources.updateGuideExtras(
                    AmapGuideExtras(
                        receivedAtMs = wall,
                        routeGeneration = routeGen,
                        roadName = fields.szPosRoadName.ifEmpty { null },
                        destinationName = fields.szGoalName.ifEmpty { null },
                        remainingDistanceM = fields.nGoPosDist.takeIf { it > 0 },
                        remainingTimeSec = fields.nGoPosTime.takeIf { it > 0 },
                        currentIcon = lastRawAmapIcon.takeIf { it >= 0 },
                        nextIcon = lastRawAmapNextIcon.takeIf { it >= 0 },
                        exitName = exitNameInfo.ifEmpty { null },
                        exitDirection = exitDirectionInfo.ifEmpty { null },
                        serviceName = sapaName.ifEmpty { null },
                        serviceDistanceM = sapaDist,
                        currentSegmentSec = segRemainTime ?: GuidanceTimeDerivation.of(fields.nTBTDist.takeIf { it > 0 }, speedKph),
                        nextSegmentSec = nextSegRemainTime ?: GuidanceTimeDerivation.of(fields.nTBTDistNext.takeIf { it > 0 }, speedKph),
                        reportedRoadType = roadTypeRaw,
                        totalTimeSec = routeAllTime,
                        totalTrafficLights = trafficLightNum,
                    ),
                )
                fieldSources["route"] = "Broadcast 10001" + if (bydPolyline.isNotEmpty()) " + SD_ROUTE" else ""
                if (fields.nGoPosDist > 0 && fields.nGoPosTime > 0) sources.updateRoute(
                    AmapRouteSource(
                        remainingDistanceM = fields.nGoPosDist,
                        remainingTimeSec = fields.nGoPosTime,
                        totalDistanceM = lastTotalDistM.takeIf { it > 0 },
                        routeGeneration = routeGen,
                        receivedAtMs = wall,
                    ),
                )
                updateAdasHorizonLocked(wall)
            }
            title.startsWith("10002") -> {
                val obj = runCatching { JSONObject(detail) }.getOrNull() ?: return
                val endName = obj.optString("END_POI_NAME", "").trim()
                if (endName.isNotEmpty()) {
                    if (fields.isNavigating && fields.szGoalName.isNotEmpty() && endName != fields.szGoalName) {
                        restartRouteLocked(wall)
                    }
                    fields.szGoalName = endName
                }
            }
            title.startsWith("10019") -> {
                val obj = runCatching { JSONObject(detail) }.getOrNull() ?: return
                val extra = obj.optString("EXTRA_STATE", "").toIntOrNull() ?: obj.optInt("EXTRA_STATE", -1)
                when (extra) {
                    8 -> markNavigatingLocked(true, wall)
                    9, 10, 12, 25, 39 -> {
                        resetNavigationLocked("broadcast_10019_state=$extra")
                        lastBroadcastStopMs = wall
                    }
                }
            }
            title.startsWith("60021") -> {
                val obj = runCatching { JSONObject(detail) }.getOrNull() ?: return
                val road = obj.optString("curRoadName", "").trim()
                if (road.isNotEmpty()) {
                    fields.szPosRoadName = road
                    lastBroadcastRoadNameMs = wall
                    observationsMap["cur_road_name"] = road
                    refreshPositionRoadNameLocked(wall)
                }
            }
            title.startsWith("13012") -> {
                val (rawLanes, items) = BydLanePreviewBuilder.parseBroadcast13012(
                    detail = detail,
                    canonicalCode = ::canonicalLaneTurnCode,
                    actionLabel = ::laneActionLabel,
                )
                observationsMap["byd_broadcast_13012_count"] = items.size
                if (rawLanes.isEmpty()) {
                    lanePreviewState.clearSource(BydLanePreviewState.SourceKind.BROADCAST_13012)
                    clearControlLaneIfSourceLocked("Broadcast 13012")
                } else {
                    lanePreviewState.updateSource(BydLanePreviewState.SourceKind.BROADCAST_13012, rawLanes, mono)
                    val p0030Fresh = isSourceFreshLocked(BydLanePreviewState.SourceKind.SOMEIP_0030, mono)
                    if (fields.isNavigating && !p0030Fresh) {
                        fields.laneCount = items.size
                        fields.nLaneCount = items.size
                        fields.laneInfoList = items
                        fields.laneInfoLastUpdateTime = wall
                        fieldSources["lane_current"] = "Broadcast 13012"
                        if (sources.updateLaneCurrent(items, routeGen, wall)) {
                            sources.updateLaneDisplay(items, routeGen, wall)
                            sources.update("lane_current", nowMs = wall)
                        }
                    }
                }
            }
            title.startsWith("60031") -> {
                val obj = runCatching { JSONObject(detail) }.getOrNull() ?: return
                val laneCountVal = obj.optString("laneCount", "0").toIntOrNull() ?: obj.optInt("laneCount", 0)
                val laneNoVal = obj.optString("laneNo", "-1").toIntOrNull() ?: obj.optInt("laneNo", -1)
                lanePreviewState.updateDigitalTrack(laneCountVal, laneNoVal, mono)
                observationsMap["byd_digital_track"] = JSONObject().apply {
                    put("laneGroupId", obj.optString("laneGroupId", "0").toLongOrNull() ?: obj.optLong("laneGroupId", 0L))
                    put("laneCount", laneCountVal)
                    put("laneNo", laneNoVal)
                    put("tickTime", obj.optString("tickTime", "0").toLongOrNull() ?: obj.optLong("tickTime", 0L))
                    put("changeAreasCount", obj.optString("changeAreasCount", "0").toIntOrNull() ?: obj.optInt("changeAreasCount", 0))
                    put("receivedAtMs", wall)
                }
            }
        }
    }

    private fun applyRoadLimitLocked(rawLimit: Int, sourceTag: String, wall: Long) {
        val roadTypeArg = sources.snapshot().roadCategory?.takeIf {
            it.routeGeneration == routeGen && wall - it.receivedAtMs in 0..TTL
        }?.roadType
        val guideText = listOf(
            fields.szPosRoadName,
            fields.szNearDirName,
            fields.szFarDirName,
            AmapManeuver.info(lastRawAmapIcon, AmapIconSource.AUTO_BROADCAST)?.labelZh.orEmpty(),
        ).filter { it.isNotBlank() }.joinToString(" ")
        val distValid = has10001 || fields.nTBTDist > 0
        val out = smartSpeedLimiter?.update(
            SmartSpeedInput(
                rawLimit = rawLimit,
                correctedLimit = rawLimit,
                roadType = roadTypeArg,
                remainingDistanceMeters = fields.nTBTDist,
                tbtText = guideText,
                currentOutputLimit = fields.nRoadLimitSpeed.takeIf { it > 0 } ?: rawLimit,
                routeGeneration = routeGen,
                receivedAtMs = wall,
                currentRoadMentionsRamp = fields.szPosRoadName.contains("匝道"),
                distanceValid = distValid,
            ),
        )
        val finalLimit = out?.outputLimit?.takeIf { it.isPlausibleRoadLimitKph() } ?: rawLimit
        fields.nRoadLimitSpeed = finalLimit
        fieldSources["speed"] = sourceTag
        sources.updateRoadSpeedLimit(
            limitKph = rawLimit,
            routeGeneration = routeGen,
            nowMs = wall,
            policyLimitKph = finalLimit.takeIf { out != null },
            policyReceivedAtMs = wall,
        )
        sources.update("speed", nowMs = wall)
    }

    private fun refreshPositionRoadNameLocked(wall: Long) {
        val position = sources.snapshot().mapPosition?.takeIf { wall - it.receivedAtMs in 0..TTL } ?: return
        sources.updatePosition(position.copy(roadName = fields.szPosRoadName), mapMatched = true)
    }

    private fun markNavigatingLocked(active: Boolean, wall: Long) {
        if (!fields.isNavigating && active) {
            routeGen++
            fields.noaRouteGeneration = routeGen
            sources.resetGuideDisplay(wall - 1L)
        }
        fields.isNavigating = active
        fields.active_carrot = if (active) 2 else 0
        fields.source_last = "byd_amap"
        fields.lastUpdateTime = wall
        sources.update("navigation_status", nowMs = wall)
    }

    private fun restartRouteLocked(wall: Long) {
        resetNavigationLocked("route_boundary")
        markNavigatingLocked(true, wall)
        lastEventAt = wall
        confirming = true
    }

    private fun resetNavigationLocked(reason: String) {
        if (fields.isNavigating) {
            Log.i(TAG, "清空比亚迪高德导航状态: $reason")
        }
        fields.isNavigating = false
        fields.isOffRoute = false
        fields.roadType = -1
        fields.roadcate = -1
        fields.nRoadLimitSpeed = 0
        fields.szGoalName = ""
        fields.goalPosX = 0.0
        fields.goalPosY = 0.0
        fields.szPosRoadName = ""
        lastPreciseIconMs = 0L
        pathId = null
        lastEventAt = null
        matchedAt = null
        matchedPosition = null
        horizon = null
        firstGuideAt = null
        confirming = false
        sources.clearPosition()
        fields.active_carrot = 0
        fields.nTBTDist = 0
        fields.nTBTTurnType = -1
        lastRawAmapIcon = -1
        lastRawAmapNextIcon = -1
        fields.szTBTMainText = ""
        fields.szNearDirName = ""
        fields.szFarDirName = ""
        fields.nTBTDistNext = 0
        fields.nTBTTurnTypeNext = -1
        fields.szTBTMainTextNext = ""
        fields.nGoPosDist = 0
        fields.nGoPosTime = 0
        fields.nSdiType = -1
        fields.nSdiSpeedLimit = 0
        fields.nSdiDist = 0
        fields.nSdiBlockType = -1
        fields.nSdiBlockSpeed = 0
        fields.nSdiBlockDist = 0
        lastIntervalSpeedLimitKph = 0
        lastTotalDistM = 0
        routeSegments = emptyList()
        routeLinks = emptyList()
        curSegIdx = -1
        curLinkIdx = -1
        lastDynamicRoadLimitMs = 0L
        lastBroadcastGuidanceMs = 0L
        lastBroadcastRoadLimitMs = 0L
        lastBroadcastSdiMs = 0L
        lastBroadcastRoadCatMs = 0L
        lastBroadcastRoadNameMs = 0L
        lastBroadcastStopMs = 0L
        fields.laneCount = 0
        fields.nLaneCount = 0
        fields.laneInfoList = emptyList()
        rawRoutePointsWgs = emptyList()
        bydPolyline = emptyList()
        clearAheadLocked()
        lastSignalVisible = false
        lastSignalLamp = ""
        lastSignalRemainSec = 0
        lastCameraMonoMs = -1L
        has10001 = false
        lanePreviewState.onNavigationReset()
        fieldSources.clear()
        observationsMap.clear()
        routeGen++
        fields.noaRouteGeneration = routeGen
        smartSpeedLimiter?.reset()
        sources.stopNavigation()
        sources.resetGuideDisplay(System.currentTimeMillis() - 1L)
    }

    /**
     * 按当前车辆 WGS-84 位置从全量轨迹中截取前方 2,000m（前 600m 无损、600..2000m 抽稀至 ≤256 点）。
     */
    private fun updateAheadPolylineLocked(projection: LinkProjection) {
        val pts = rawRoutePointsWgs
        val near = ArrayList<Pair<Double, Double>>()
        val far = ArrayList<Pair<Double, Double>>()
        var accM = 0.0
        var prev = projection.position
        near.add(prev)
        for (i in projection.nextIndex until pts.size) {
            val cur = pts[i]
            if (cur == prev) continue
            accM += approxMeters(prev.first, prev.second, cur.first, cur.second)
            prev = cur
            if (accM <= 600.0) {
                near.add(cur)
            } else if (accM <= 2000.0) {
                far.add(cur)
            } else {
                break
            }
        }
        val budget = (256 - near.size).coerceAtLeast(0)
        val out = ArrayList<Pair<Double, Double>>(minOf(256, near.size + far.size))
        out.addAll(near.take(256))
        if (budget > 0 && far.isNotEmpty()) {
            val step = maxOf(1, (far.size + budget - 1) / budget)
            var i = 0
            while (i < far.size && out.size < 256) {
                out.add(far[i])
                i += step
            }
        }
        bydPolyline = out
    }

    /**
     * 方案 A：基于 NAVI_SD_ROUTE (SegmentsInfo + linkInfos + points) 与 0024 (curSegIdx, curLinkIdx)
     * 合成 ADAS 电子地平线（当前路段静态限速兜底、诱导点 WGS-84 坐标、前方 2km 限速阶梯/匝道预判）。
     */
    private fun updateAdasHorizonLocked(wall: Long) {
        horizon = null
        bydPolyline = emptyList()
        observationsMap.remove("byd_adas_horizon")
        val receipt = matchedAt?.takeIf { wall - it in 0..TTL } ?: return
        val position = matchedPosition ?: return
        val links = routeLinks
        val segs = routeSegments
        val pts = rawRoutePointsWgs
        if (links.isEmpty() || segs.isEmpty() || pts.isEmpty()) return

        val segIdx = curSegIdx
        val seg = segs.getOrNull(segIdx) ?: return
        if (curLinkIdx !in 0 until seg.linkCount || seg.linkBegIdx !in 0..links.size - seg.linkCount) return
        val globalLinkIdx = seg.linkBegIdx + curLinkIdx
        val curLink = links[globalLinkIdx]
        val projection = projectLink(pts, curLink.pntBegIdx, curLink.pntCount, curLink.length,
            position.first, position.second) ?: return
        updateAheadPolylineLocked(projection)

        // 1. 当前路名 & 静态限速兜底（仅在动态限速未生效或已过期时兜底）
        if (curLink.roadName.isNotEmpty() && fields.szPosRoadName.isEmpty()) {
            fields.szPosRoadName = curLink.roadName
        }
        if (wall == receipt && (fields.nRoadLimitSpeed <= 0 || (wall - lastDynamicRoadLimitMs > 10_000L && wall - lastBroadcastRoadLimitMs > 10_000L)) &&
            curLink.speedLimit.isPlausibleRoadLimitKph()
        ) {
            applyRoadLimitLocked(curLink.speedLimit, "SD_ROUTE link", wall)
        }

        // 2. 当前 & 下一诱导点 WGS-84 坐标
        fun segEndPoint(sIdx: Int): Pair<Double, Double>? {
            val s = segs.getOrNull(sIdx) ?: return null
            if (s.linkCount <= 0 || s.linkBegIdx !in 0..links.size - s.linkCount) return null
            val lastLinkIdx = s.linkBegIdx + s.linkCount - 1
            val l = links.getOrNull(lastLinkIdx) ?: return null
            if (l.pntCount <= 0 || l.pntBegIdx !in 0..pts.size - l.pntCount) return null
            val pIdx = l.pntBegIdx + l.pntCount - 1
            return pts.getOrNull(pIdx)
        }
        val curPt = segEndPoint(segIdx)
        val nextPt = segEndPoint(segIdx + 1)
        // 只补同包引导的坐标，定位和路线更新不能为旧引导续期。
        sources.snapshot().guideExtras?.takeIf { it.routeGeneration == routeGen && it.receivedAtMs == wall }?.let {
            sources.updateGuideExtras(it.copy(
                currentPointLat = curPt?.first,
                currentPointLon = curPt?.second,
                nextPointLat = nextPt?.first,
                nextPointLon = nextPt?.second,
            ))
        }

        // 3. 前方 2,000m ADAS 地平线预判（限速变化、匝道、混行岔口）
        var accDist = projection.remainingM
        var nextLimitDist = -1
        var nextLimitKph = 0
        var rampAheadDist = -1
        var mixForkAhead = curLink.hasMixFork
        for (i in (globalLinkIdx + 1) until links.size) {
            val lk = links[i]
            if (accDist > 2000) break
            if (nextLimitDist < 0 && lk.speedLimit.isPlausibleRoadLimitKph() &&
                curLink.speedLimit > 0 && lk.speedLimit != curLink.speedLimit
            ) {
                nextLimitDist = accDist
                nextLimitKph = lk.speedLimit
            }
            if (rampAheadDist < 0 && lk.formway in rampForms && curLink.formway !in rampForms) {
                rampAheadDist = accDist
            }
            if (lk.hasMixFork) mixForkAhead = true
            if (lk.length !in 1..2000) break
            accDist += lk.length
        }
        horizon = BydHorizon(
            receipt, curLink.isOverHead, curLink.formway in rampForms,
            rampAheadDist.takeIf { it >= 0 }, nextLimitDist.takeIf { it >= 0 },
            nextLimitKph.takeIf { nextLimitDist >= 0 }, mixForkAhead, curLink.hasParallel,
            firstRouteBend(bydPolyline),
        )
        observationsMap["byd_adas_horizon"] = JSONObject().apply {
            put("cur_seg_idx", segIdx)
            put("cur_link_idx", globalLinkIdx)
            put("cur_link_speed_limit_kph", curLink.speedLimit)
            put("cur_link_lanes", curLink.laneNum)
            put("cur_link_formway", curLink.formway)
            put("cur_link_road_class", curLink.roadClass)
            put("is_overhead", curLink.isOverHead)
            put("has_mix_fork_ahead", mixForkAhead)
            if (nextLimitDist >= 0) {
                put("next_limit_change_dist_m", nextLimitDist)
                put("next_limit_kph", nextLimitKph)
            }
            if (rampAheadDist >= 0) {
                put("ramp_ahead_dist_m", rampAheadDist)
            }
        }
    }

    private fun approxMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = (lat2 - lat1) * 111_320.0
        val dLon = (lon2 - lon1) * 111_320.0 * kotlin.math.cos(Math.toRadians((lat1 + lat2) * 0.5))
        return kotlin.math.hypot(dLat, dLon)
    }

    private fun readDoubleField(obj: JSONObject, key: String): Double? {
        val sub = obj.optJSONObject(key) ?: return null
        val v = sub.optDouble("double", Double.NaN)
        // 高德 0024 未匹配或无效坐标时会填 -1.0，过滤该哨兵值
        return v.takeIf { it.isFinite() && kotlin.math.abs(it + 1.0) > 1e-6 }
    }

    private fun parseRemainMeters(numStr: String, unit: String): Int? {
        val v = numStr.trim().toDoubleOrNull() ?: return null
        return when {
            unit.contains("公里") || unit.lowercase(Locale.US).contains("km") -> (v * 1000.0).toInt()
            else -> v.toInt()
        }
    }

    private fun inferTurnType(nextRoute: String, exitDir: String): Int {
        val text = "$nextRoute $exitDir"
        return when {
            "到达" in text || "目的地" in text -> ICON_ARRIVE_DEST
            "途经" in text -> ICON_ARRIVE_WAYPOINT
            "掉头" in text -> ICON_UTURN
            "左转掉头" in text -> ICON_TURN_LEFT_BACK
            "驶出环岛" in text || "出环岛" in text -> ICON_EXIT_ROUNDABOUT
            "环岛" in text -> ICON_ENTER_ROUNDABOUT
            "稍向左" in text || "靠左" in text -> ICON_SLIGHT_LEFT
            "稍向右" in text || "靠右" in text -> ICON_SLIGHT_RIGHT
            "左转" in text -> ICON_TURN_LEFT
            "右转" in text -> ICON_TURN_RIGHT
            "直行" in text -> ICON_STRAIGHT
            else -> -1
        }
    }

    private fun parseHexBytes(hex: String): List<Int> {
        val clean = hex.trim()
        if (clean.length < 2 || clean.length % 2 != 0) return emptyList()
        val out = ArrayList<Int>(clean.length / 2)
        for (i in clean.indices step 2) {
            val b = clean.substring(i, i + 2).toIntOrNull(16) ?: return emptyList()
            out.add(b)
        }
        return out
    }

    /**
     * 将 GBL `LaneAction` (0..25) 归一化为 [amapLaneDirection] 可识别的编码字符串，
     * 供 `NaviStreamManager` 翻译为 7714 `turn_info[]`（51=直行, 12=左转, 13=右转, 14=掉头）。
     */
    private fun canonicalLaneTurnCode(code: Int): String = when (code) {
        in 0..12, 15 -> code.toString()
        13 -> "2"   // 左转+直行
        14, 16, 18, 20 -> "11" // 含掉头+左转
        17 -> "12"  // 右转+掉头
        19 -> "10"  // 直行+右掉头
        else -> "unknown"
    }

    private fun laneActionLabel(code: Int): String = when (code) {
        0 -> "直行"
        1 -> "左转"
        2 -> "直行+左转"
        3 -> "右转"
        4 -> "直行+右转"
        5 -> "左掉头"
        6 -> "左转+右转"
        7 -> "直行+左+右"
        8 -> "右掉头"
        9 -> "直行+左掉头"
        10 -> "直行+右掉头"
        11 -> "左转+左掉头"
        12 -> "右转+右掉头"
        else -> "未知"
    }
}
