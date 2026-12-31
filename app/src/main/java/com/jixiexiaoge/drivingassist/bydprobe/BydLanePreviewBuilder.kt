package com.jixiexiaoge.drivingassist.bydprobe

import com.jixiexiaoge.drivingassist.LaneInfo
import com.jixiexiaoge.drivingassist.navigation.amapBroadcastFlag
import com.jixiexiaoge.drivingassist.ui.components.LaneAvailability
import com.jixiexiaoge.drivingassist.ui.components.LaneCell
import com.jixiexiaoge.drivingassist.ui.components.LaneDirection
import com.jixiexiaoge.drivingassist.ui.components.LanePreview
import com.jixiexiaoge.drivingassist.ui.components.LanePreviewBuilder
import org.json.JSONArray
import org.json.JSONObject

/**
 * 比亚迪高德（`io.dushu.car`）多源车道状态机与 [LanePreview] 构建器。
 *
 * 数据源与展示优先级（均以单调时钟 `elapsedRealtime` 毫秒计龄）：
 * 1. SOME/IP `0030`（`aheadIntersectionsLanesInfo`）：前方路口逐车道动作 + 推荐位（`rec == 0`）
 * 2. Broadcast `13012`（`DRIVE_WAY_INFO`）：高德标准车道线广播动作 + 推荐位 + 可用位
 * 3. SOME/IP `0028`（`nextIntersectionLanesInfo`）：十六进制字节串逐车道动作 + 推荐位
 * 4. AIDL `onSdLaneArray`（code 19）：导航态车道动作整型数组
 * 5. AIDL `巡航车道`（code 16，`onShowCruiseLaneInfo`）：未导航日常巡航态车道动作数组
 * 6. `held` 保持显示（120s）：路口驶过或收到隐藏回调后保留最近一次有效车道结构并清除推荐绿
 *
 * 道路车道总数与位置槽位旁路（10s 有效期）：
 * - 优先取 Broadcast `60031`（`BYD数字轨迹`）的 `laneCount`；次选导航 `SD_ROUTE` 当前 `link.laneNum`。
 * - 严守不猜 `currentLane` 索引基准原则：仅当同会话实测出现 `60031.laneNo == 0` 证伪 1-based 后，
 *   才将 `0 until laneCount` 换算为 1-based 槽位且要求上下车道数一致；否则一律置 `-1`（位置未知）。
 */
internal class BydLanePreviewState {

    enum class SourceKind(val label: String, val isNavigationOnly: Boolean) {
        SOMEIP_0030("0030", true),
        BROADCAST_13012("13012", true),
        SOMEIP_0028("0028", true),
        AIDL_SD_ARRAY("AIDL19", true),
        AIDL_CRUISE("巡航车道", false),
    }

    data class RawBydLane(
        val actionCode: Int,
        val recommended: Boolean = false,
        val explicitAvailable: Boolean? = null,
    )

    private data class DirectionSnapshot(
        val source: SourceKind,
        val lanes: List<RawBydLane>,
        val monoMs: Long,
    )

    private data class RoadCountSnapshot(
        val label: String,
        val laneCount: Int,
        val rawLaneNo: Int,
        val monoMs: Long,
    )

    private val activeGroups = EnumMapHolder()
    private var lastValidGroup: DirectionSnapshot? = null
    private var digitalTrackCount: RoadCountSnapshot? = null
    private var sdRouteLinkCount: RoadCountSnapshot? = null
    private var sawZeroBasedDigitalLaneNo: Boolean = false

    fun updateSource(source: SourceKind, lanes: List<RawBydLane>, monoMs: Long) {
        val valid = lanes.take(MAX_LANE_COUNT)
        if (valid.isEmpty()) {
            clearSource(source)
            return
        }
        val snap = DirectionSnapshot(source = source, lanes = valid, monoMs = monoMs)
        activeGroups.put(source, snap)
        lastValidGroup = snap
    }

    fun clearSource(source: SourceKind) {
        activeGroups.remove(source)
    }

    fun clearNavigationLanes() {
        SourceKind.entries.filter { it.isNavigationOnly }.forEach { activeGroups.remove(it) }
    }

    fun onNavigationReset() {
        clearNavigationLanes()
        sdRouteLinkCount = null
        if (lastValidGroup?.source?.isNavigationOnly == true) {
            lastValidGroup = activeGroups.get(SourceKind.AIDL_CRUISE)
        }
    }

    fun clearAll() {
        activeGroups.clear()
        lastValidGroup = null
        digitalTrackCount = null
        sdRouteLinkCount = null
        sawZeroBasedDigitalLaneNo = false
    }

    fun lastActiveMonoMs(source: SourceKind): Long = activeGroups.get(source)?.monoMs ?: -1L

    fun updateDigitalTrack(laneCount: Int, laneNo: Int, monoMs: Long) {
        if (laneCount in 1..MAX_LANE_COUNT && laneNo == 0) {
            sawZeroBasedDigitalLaneNo = true
        }
        if (laneCount in 1..MAX_LANE_COUNT) {
            digitalTrackCount = RoadCountSnapshot(
                label = LABEL_DIGITAL_TRACK,
                laneCount = laneCount,
                rawLaneNo = laneNo,
                monoMs = monoMs,
            )
        }
    }

    fun updateSdRouteLinkCount(laneNum: Int, monoMs: Long) {
        if (laneNum in 1..MAX_LANE_COUNT) {
            sdRouteLinkCount = RoadCountSnapshot(
                label = LABEL_SD_ROUTE,
                laneCount = laneNum,
                rawLaneNo = -1,
                monoMs = monoMs,
            )
        }
    }

    fun build(monoNow: Long, nearbyCameraDistM: Int? = null): LanePreview {
        val roadSnap = selectFreshRoadCount(monoNow)
        val roadAge = roadSnap?.let { monoNow - it.monoMs } ?: -1L
        val activeSnap = selectFreshDirectionGroup(monoNow)
        val cameraBadge = nearbyCameraDistM?.takeIf { it in 1..LanePreviewBuilder.CAMERA_BADGE_MAX_M }

        if (activeSnap != null) {
            return buildFromDirections(
                snap = activeSnap,
                monoNow = monoNow,
                held = false,
                roadSnap = roadSnap,
                roadAge = roadAge,
                cameraBadge = cameraBadge,
            )
        }

        val heldCandidate = lastValidGroup
        val heldAge = heldCandidate?.let { monoNow - it.monoMs } ?: -1L
        if (heldCandidate != null && heldAge in 0..HELD_TTL_MS) {
            return buildFromDirections(
                snap = heldCandidate,
                monoNow = monoNow,
                held = true,
                roadSnap = roadSnap,
                roadAge = roadAge,
                cameraBadge = cameraBadge,
            )
        }

        if (roadSnap != null && roadAge >= 0L) {
            return buildRoadCountOnly(roadSnap, roadAge, cameraBadge)
        }

        return BydLanePreviewBuilder.empty(cameraBadge)
    }

    private fun selectFreshDirectionGroup(monoNow: Long): DirectionSnapshot? {
        for (kind in SourceKind.entries) {
            val snap = activeGroups.get(kind) ?: continue
            val age = monoNow - snap.monoMs
            if (age in 0..STALE_MS && snap.lanes.isNotEmpty()) {
                return snap
            }
        }
        return null
    }

    private fun selectFreshRoadCount(monoNow: Long): RoadCountSnapshot? {
        val dt = digitalTrackCount
        if (dt != null && monoNow - dt.monoMs in 0..ROAD_COUNT_TTL_MS) return dt
        val sd = sdRouteLinkCount
        if (sd != null && monoNow - sd.monoMs in 0..ROAD_COUNT_TTL_MS) return sd
        return null
    }

    private fun resolveEgoLane(roadSnap: RoadCountSnapshot?, targetLaneCount: Int): Int {
        if (roadSnap == null || roadSnap.label != LABEL_DIGITAL_TRACK) return -1
        if (!sawZeroBasedDigitalLaneNo || roadSnap.laneCount != targetLaneCount) return -1
        return if (roadSnap.rawLaneNo in 0 until targetLaneCount) roadSnap.rawLaneNo + 1 else -1
    }

    private fun buildFromDirections(
        snap: DirectionSnapshot,
        monoNow: Long,
        held: Boolean,
        roadSnap: RoadCountSnapshot?,
        roadAge: Long,
        cameraBadge: Int?,
    ): LanePreview {
        val dirAge = monoNow - snap.monoMs
        val cells = List(snap.lanes.size) { idx ->
            BydLanePreviewBuilder.toCell(
                index = idx + 1,
                lane = snap.lanes[idx],
                clearRecommendation = held,
            )
        }
        val count = cells.size
        val egoLane = resolveEgoLane(roadSnap, count)
        val combinedAge = if (roadSnap != null && roadAge > dirAge) roadAge else dirAge
        val sourceCode = if (roadSnap != null) "byd:dir+road" else "byd:dir"
        return LanePreview(
            laneCount = count,
            currentLane = egoLane,
            cells = cells,
            source = sourceCode,
            ageMs = combinedAge,
            stale = held || dirAge > STALE_MS,
            sourceLabel = if (held) "held" else snap.source.label,
            held = held,
            logCount = roadSnap?.laneCount ?: 0,
            aidlAgeMs = dirAge,
            logAgeMs = if (roadSnap != null) roadAge else -1L,
            nearbyCameraDistM = cameraBadge,
            rawDiagnosticLine = BydLanePreviewBuilder.formatDiagnosticLine(
                sourceLabel = snap.source.label,
                lanes = snap.lanes,
                held = held,
            ),
        )
    }

    private fun buildRoadCountOnly(
        roadSnap: RoadCountSnapshot,
        roadAge: Long,
        cameraBadge: Int?,
    ): LanePreview {
        val count = roadSnap.laneCount
        val cells = List(count) { idx ->
            LaneCell(
                index = idx + 1,
                arrowRaw = '-',
                direction = LaneDirection.NONE,
                rough = false,
                availability = LaneAvailability.UNKNOWN,
                recommended = false,
                flagRaw = '-',
                propertyRaw = '-',
            )
        }
        return LanePreview(
            laneCount = count,
            currentLane = resolveEgoLane(roadSnap, count),
            cells = cells,
            source = "byd:road",
            ageMs = roadAge,
            stale = roadAge > STALE_MS,
            sourceLabel = roadSnap.label,
            held = false,
            logCount = count,
            aidlAgeMs = -1L,
            logAgeMs = roadAge,
            nearbyCameraDistM = cameraBadge,
            rawDiagnosticLine = "道路车道数 $count（${roadSnap.label}，待路口转向箭头）",
        )
    }

    private class EnumMapHolder {
        private val map = HashMap<SourceKind, DirectionSnapshot>()
        fun get(key: SourceKind): DirectionSnapshot? = map[key]
        fun put(key: SourceKind, value: DirectionSnapshot) {
            map[key] = value
        }
        fun remove(key: SourceKind) {
            map.remove(key)
        }
        fun clear() {
            map.clear()
        }
    }

    companion object {
        const val STALE_MS = 15_000L
        const val HELD_TTL_MS = 120_000L
        const val ROAD_COUNT_TTL_MS = 10_000L
        const val PRIORITY_GUARD_MS = 5_000L
        private const val MAX_LANE_COUNT = 16
        private const val LABEL_DIGITAL_TRACK = "60031"
        private const val LABEL_SD_ROUTE = "路段"
    }
}

/**
 * 比亚迪高德车道协议解析与 GBL `LaneAction` 映射工具。
 */
internal object BydLanePreviewBuilder {

    private const val ACTION_SENTINEL = 255
    private const val ACTION_STRAIGHT = 0
    private const val ACTION_LEFT = 1
    private const val ACTION_STRAIGHT_LEFT = 2
    private const val ACTION_RIGHT = 3
    private const val ACTION_STRAIGHT_RIGHT = 4
    private const val ACTION_LEFT_UTURN = 5
    private const val ACTION_LEFT_RIGHT = 6
    private const val ACTION_STRAIGHT_LEFT_RIGHT = 7
    private const val ACTION_RIGHT_UTURN = 8
    private const val ACTION_STRAIGHT_LUTURN = 9
    private const val ACTION_STRAIGHT_RUTURN = 10
    private const val ACTION_LEFT_LUTURN = 11
    private const val ACTION_RIGHT_RUTURN = 12
    private const val ACTION_EXT_LEFT_IN_AHEAD = 13
    private const val ACTION_EXT_LEFT_LUTURN = 14
    private const val ACTION_EXT_STRAIGHT = 15
    private const val ACTION_STRAIGHT_LEFT_LUTURN = 16
    private const val ACTION_RIGHT_LUTURN = 17
    private const val ACTION_LEFT_RUTURN = 18
    private const val ACTION_EXT_AHEAD_RUTURN = 19
    private const val ACTION_LEFT_LUTURN_EX = 20
    private const val ACTION_BUS = 21
    private const val ACTION_EMPTY = 22
    private const val ACTION_VARIABLE = 23
    private const val ACTION_DEDICATED = 24
    private const val ACTION_TIDAL = 25

    private data class MappedLane(
        val direction: LaneDirection,
        val availability: LaneAvailability,
        val rough: Boolean = false,
    )

    fun empty(nearbyCameraDistM: Int? = null): LanePreview = LanePreview(
        laneCount = 0,
        currentLane = -1,
        cells = emptyList(),
        source = "byd:none",
        ageMs = -1L,
        stale = true,
        sourceLabel = "none",
        held = false,
        nearbyCameraDistM = nearbyCameraDistM?.takeIf { it in 1..LanePreviewBuilder.CAMERA_BADGE_MAX_M },
    )

    fun toCell(
        index: Int,
        lane: BydLanePreviewState.RawBydLane,
        clearRecommendation: Boolean = false,
    ): LaneCell {
        val mapped = mapAction(lane.actionCode)
        val availability = if (lane.explicitAvailable == false) {
            LaneAvailability.UNAVAILABLE
        } else {
            mapped.availability
        }
        val recommended = !clearRecommendation &&
            lane.recommended &&
            availability != LaneAvailability.UNAVAILABLE
        return LaneCell(
            index = index,
            arrowRaw = actionDigitChar(lane.actionCode),
            direction = mapped.direction,
            rough = mapped.rough,
            availability = availability,
            recommended = recommended,
            flagRaw = if (availability == LaneAvailability.UNAVAILABLE) '0' else 'a',
            propertyRaw = when (availability) {
                LaneAvailability.VARIABLE -> 'g'
                LaneAvailability.SPECIAL -> '1'
                else -> '0'
            },
        )
    }

    private fun actionDigitChar(code: Int): Char = when (code) {
        in 0..9 -> ('0'.code + code).toChar()
        in 10..35 -> ('a'.code + (code - 10)).toChar()
        else -> '?'
    }

    @Suppress("CyclomaticComplexMethod")
    private fun mapAction(code: Int): MappedLane = when (code) {
        ACTION_STRAIGHT, ACTION_EXT_STRAIGHT -> MappedLane(LaneDirection.STRAIGHT, LaneAvailability.AVAILABLE)
        ACTION_LEFT -> MappedLane(LaneDirection.LEFT, LaneAvailability.AVAILABLE)
        ACTION_STRAIGHT_LEFT, ACTION_EXT_LEFT_IN_AHEAD ->
            MappedLane(LaneDirection.STRAIGHT_LEFT, LaneAvailability.AVAILABLE)
        ACTION_RIGHT -> MappedLane(LaneDirection.RIGHT, LaneAvailability.AVAILABLE)
        ACTION_STRAIGHT_RIGHT -> MappedLane(LaneDirection.STRAIGHT_RIGHT, LaneAvailability.AVAILABLE)
        ACTION_LEFT_UTURN, ACTION_RIGHT_UTURN -> MappedLane(LaneDirection.UTURN, LaneAvailability.AVAILABLE)
        ACTION_LEFT_RIGHT -> MappedLane(LaneDirection.LEFT_RIGHT, LaneAvailability.AVAILABLE)
        ACTION_STRAIGHT_LEFT_RIGHT ->
            MappedLane(LaneDirection.STRAIGHT_LEFT_RIGHT, LaneAvailability.AVAILABLE)
        ACTION_STRAIGHT_LUTURN ->
            MappedLane(LaneDirection.STRAIGHT_LEFT_UTURN, LaneAvailability.AVAILABLE)
        ACTION_STRAIGHT_RUTURN ->
            MappedLane(LaneDirection.STRAIGHT_RIGHT_UTURN, LaneAvailability.AVAILABLE)
        ACTION_LEFT_LUTURN, ACTION_EXT_LEFT_LUTURN, ACTION_LEFT_LUTURN_EX ->
            MappedLane(LaneDirection.LEFT_UTURN, LaneAvailability.AVAILABLE)
        ACTION_RIGHT_RUTURN ->
            MappedLane(LaneDirection.RIGHT_RIGHT_UTURN, LaneAvailability.AVAILABLE)
        ACTION_STRAIGHT_LEFT_LUTURN ->
            MappedLane(LaneDirection.STRAIGHT_LEFT_UTURN_EXTRA, LaneAvailability.AVAILABLE, rough = true)
        ACTION_RIGHT_LUTURN ->
            MappedLane(LaneDirection.RIGHT_LEFT_UTURN, LaneAvailability.AVAILABLE)
        ACTION_LEFT_RUTURN ->
            MappedLane(LaneDirection.LEFT_UTURN, LaneAvailability.AVAILABLE, rough = true)
        ACTION_EXT_AHEAD_RUTURN ->
            MappedLane(LaneDirection.STRAIGHT_RIGHT_UTURN, LaneAvailability.AVAILABLE, rough = true)
        ACTION_BUS, ACTION_DEDICATED ->
            MappedLane(LaneDirection.STRAIGHT, LaneAvailability.SPECIAL)
        ACTION_EMPTY ->
            MappedLane(LaneDirection.EMPTY_LANE, LaneAvailability.SPECIAL)
        ACTION_VARIABLE, ACTION_TIDAL ->
            MappedLane(LaneDirection.VARIABLE_MARK, LaneAvailability.VARIABLE)
        else -> MappedLane(LaneDirection.UNKNOWN, LaneAvailability.UNKNOWN, rough = true)
    }

    fun formatDiagnosticLine(
        sourceLabel: String,
        lanes: List<BydLanePreviewState.RawBydLane>,
        held: Boolean,
    ): String {
        val actions = lanes.joinToString(",") { it.actionCode.toString() }
        val recs = lanes.joinToString("") { if (it.recommended) "1" else "0" }
        return buildString {
            append("src ").append(sourceLabel)
            if (held) append("(保持)")
            append(" · action [").append(actions).append(']')
            append(" · rec ").append(recs)
        }
    }

    /** 解析 AIDL `巡航车道` JSON（`{"backLane":[...],"frontLane":[...]}`）。 */
    fun parseCruiseLaneJson(detail: String): List<BydLanePreviewState.RawBydLane> {
        val obj = runCatching { JSONObject(detail) }.getOrNull() ?: return emptyList()
        val back = parseActionIntArray(obj.optJSONArray("backLane"))
        val chosen = back.ifEmpty { parseActionIntArray(obj.optJSONArray("frontLane")) }
        return chosen.map { BydLanePreviewState.RawBydLane(actionCode = it, recommended = false) }
    }

    /** 解析 AIDL `onSdLaneArray` 字符串（如 `"[0, 1, 3, 255]"`）。 */
    fun parseSdLaneArray(detail: String): List<BydLanePreviewState.RawBydLane> {
        val arr = runCatching { JSONArray(detail.trim()) }.getOrNull() ?: return emptyList()
        return parseActionIntArray(arr).map {
            BydLanePreviewState.RawBydLane(actionCode = it, recommended = false)
        }
    }

    private fun parseActionIntArray(arr: JSONArray?): List<Int> {
        if (arr == null) return emptyList()
        val out = ArrayList<Int>(arr.length())
        for (i in 0 until arr.length()) {
            val code = arr.optInt(i, ACTION_SENTINEL)
            if (code in 0 until ACTION_SENTINEL) {
                out.add(code)
            }
        }
        return out
    }

    /**
     * 解析 Broadcast `13012`（`DRIVE_WAY_INFO`）详情 JSON。
     * 返回 `Pair(previewLanes, controlLaneInfos)`；当明确关闭或为空时返回两个空列表。
     */
    fun parseBroadcast13012(
        detail: String,
        canonicalCode: (Int) -> String,
        actionLabel: (Int) -> String,
    ): Pair<List<BydLanePreviewState.RawBydLane>, List<LaneInfo>> {
        val outer = runCatching { JSONObject(detail) }.getOrNull() ?: return emptyList<BydLanePreviewState.RawBydLane>() to emptyList()
        val nestedStr = listOf("EXTRA_DRIVE_WAY", "DRIVE_WAY", "drive_way")
            .firstNotNullOfOrNull { k -> outer.optString(k, "").trim().takeIf { it.isNotEmpty() } }
        val root = when {
            nestedStr != null && nestedStr.startsWith("[") ->
                runCatching { JSONObject().put("drive_way_info", JSONArray(nestedStr)) }.getOrNull()
            nestedStr != null && nestedStr.startsWith("{") ->
                runCatching { JSONObject(nestedStr) }.getOrNull()
            else -> outer
        } ?: return emptyList<BydLanePreviewState.RawBydLane>() to emptyList()

        val enabledKey = listOf("drive_way_enabled", "driveWayEnabled").firstOrNull { root.has(it) }
        if (enabledKey != null && amapBroadcastFlag(root.opt(enabledKey)) != true) {
            return emptyList<BydLanePreviewState.RawBydLane>() to emptyList()
        }

        val arr = listOf("drive_way_info", "driveWayInfo", "lanes", "lane_info")
            .firstNotNullOfOrNull { root.optJSONArray(it) }
            ?: return emptyList<BydLanePreviewState.RawBydLane>() to emptyList()

        val rawList = ArrayList<BydLanePreviewState.RawBydLane>(arr.length())
        val infoList = ArrayList<LaneInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val action = extract13012ActionCode(item) ?: continue
            if (action < 0 || action == ACTION_SENTINEL) continue
            val advised = listOf("trafficLaneAdvised", "isRecommended", "recommended", "is_recommended")
                .any { amapBroadcastFlag(item.opt(it)) == true }
            val availKey = listOf("isAvailable", "is_available", "available").firstOrNull { item.has(it) }
            val explicitAvail = availKey?.let { amapBroadcastFlag(item.opt(it)) }
            rawList.add(
                BydLanePreviewState.RawBydLane(
                    actionCode = action,
                    recommended = advised,
                    explicitAvailable = explicitAvail,
                ),
            )
            infoList.add(
                LaneInfo(
                    id = canonicalCode(action),
                    isRecommended = advised,
                    driveWayNumber = infoList.size,
                    driveWayLaneExtended = actionLabel(action),
                    trafficLaneType = action,
                    isAvailable = explicitAvail,
                ),
            )
        }
        return rawList to infoList
    }

    private fun extract13012ActionCode(item: JSONObject): Int? {
        val strCode = listOf(
            "drive_way_lane_Back_icon",
            "drive_way_lane_back_icon",
            "driveWayLaneBackIcon",
            "back_icon",
            "direction",
            "icon",
        ).firstNotNullOfOrNull { k -> item.optString(k, "").trim().toIntOrNull() }
        if (strCode != null) return strCode
        return listOf("trafficLaneType", "traffic_lane_type", "action")
            .firstOrNull { item.has(it) }
            ?.let { item.optString(it, "").trim().toIntOrNull() ?: item.optInt(it, -1) }
    }
}
