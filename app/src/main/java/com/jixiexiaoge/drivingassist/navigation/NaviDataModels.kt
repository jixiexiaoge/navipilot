package com.jixiexiaoge.drivingassist.navigation

import org.json.JSONArray
import org.json.JSONObject

/**
 * 道路限速合法性判定 —— App 侧唯一口径，`NaviDataModels` 与 `NaviStreamManager` 共用。
 *
 * 国内限速标志按 GB 5768 只设 10 的倍数（30/40/…/120）。高德偶发 55、25 这类值，
 * 基本是字段错位或未初始化；把它发给车端，仪表会显示一个路上并不存在的限速牌，
 * 比「不显示」更危险。所以这里**仍然要求 10 的倍数**，只是丢弃时必须有日志，
 * 否则线上只能看到"没有限速"而查不到原因。
 */
internal fun Int.isPlausibleRoadLimitKph(): Boolean = this in 10..200 && this % 10 == 0

// ═══════════════════════════════════════════════════════════════
// NaviDataModels.kt — Carrot Navi v2 协议数据模型
// 对应 carrot_navi.py 中的协议常量和数据结构
// ═══════════════════════════════════════════════════════════════

// ─── 协议常量 ───

object NaviV2Constants {
    const val PROTOCOL_VERSION = 2
    const val CATALOG_REVISION = 1
    const val DEFAULT_PORT = 7714
    const val DISCOVERY_PORT = 7705
    const val CONTROL_HEARTBEAT_S = 15L
    const val STREAM_HEARTBEAT_S = 10L
    const val CONTROL_RECONNECT_DELAY_MS = 2000L
    const val MAX_RECONNECT_DELAY_MS = 30000L
    const val MAX_MESSAGE_BYTES = 8 * 1024 * 1024
    const val STALE_TIMEOUT_MS = 10000L

    /**
     * 红绿灯的默认过期窗口。
     *
     * 灯是秒级数据：10 秒前的相位对车端没有意义（可能已经变了两个相位）。3 秒 ≈ 探针 3 帧，
     * 够容忍一次丢帧，又不至于让旧灯色继续参与决策。会话若显式下发 `stale_timeout_ms`，
     * 仍以会话为准。
     */
    const val SIGNAL_STALE_TIMEOUT_MS = 3000L
    const val SEND_INTERVAL_MS = 200L
    const val CHECK_INTERVAL_MS = 1000L
    const val CONTROL_FAIL_RESET_THRESHOLD = 3

    /** 所有 JSON 流名称（按协议顺序） */
    val JSON_NAMES = listOf(
        "vehicle", "guidance_current", "guidance_next", "lane_current",
        "lane_ahead", "speed", "traffic_signal", "crossroad", "route",
        "navigation_status", "app_status", "camera_state", "composition_state"
    )

    /** 所有 IMAGE 流名称（跳过不实现，但 manifest 需要） */
    val IMAGE_NAMES = listOf(
        "tbt_current_compact", "tbt_current_full", "tbt_next",
        "traffic_signal", "lane_top", "lane_bottom",
        "safety_primary", "safety_secondary", "safety_section",
        "crossroad_minimized", "crossroad_expanded",
        "center_tbt_icon", "center_tbt_text", "center_tbt_fee"
    )

    /** 所有 RENDER 流名称 */
    val RENDER_NAMES = listOf("map_main")

    /** 完整 CATALOG（28 项） */
    val CATALOG: List<Pair<String, String>> by lazy {
        val list = mutableListOf<Pair<String, String>>()
        JSON_NAMES.forEach { list.add("json" to it) }
        IMAGE_NAMES.forEach { list.add("image" to it) }
        RENDER_NAMES.forEach { list.add("render" to it) }
        list
    }

    /** 实际会启用的 JSON 流（不包括 image/render） */
    val ENABLED_JSON_STREAMS = JSON_NAMES
}

// ─── 会话状态 ───

/** WebSocket v2 连接状态 */
enum class NaviV2ConnectionState {
    DISCONNECTED,
    DISCOVERING,
    CONTROL_CONNECTING,
    NEGOTIATING,
    CONNECTED,
    RECONNECTING,
    FAILED
}

/** 会话信息 */
data class NaviV2Session(
    val sessionId: String = "",
    val revision: Int = 0,
    val streams: Map<String, StreamConfig> = emptyMap(),  // key = "kind:name"
    /**
     * 协商时被跳过的流（2026-11-29）。
     *
     * 交集降级（manifest 与本端 catalog 取交集）只写 `Log.w`，页面上看不出
     * "车端给了什么、我们丢掉了什么"。这两张表跟着会话走，由 8088 映射页健康区展示：
     * - [skipped]：车端有、本端目录里没有 → 只可能是我们没实现，属于缺口线索；
     * - [missing]：本端目录里有、车端没给 → 车端固件没这条流，别去猜"为什么一直是空"。
     */
    val skipped: List<String> = emptyList(),
    val missing: List<String> = emptyList(),
)

/**
 * 一次发送尝试的「归属」：连接代次 + 会话 ID + revision。
 *
 * 诊断里判断「这条决策还是不是当前会话的」必须三项一起对齐：
 * 只比会话 ID，重连后同 ID 的新 revision 会继承旧记录；
 * 把两个 null 当成「同会话」更是会把「没握手」写成「已验证」。
 */
data class NaviBinding(
    val generation: Long = 0,
    val sessionId: String? = null,
    val revision: Int? = null,
) {
    /** 三项都非空且相等才算同一份证据 */
    fun sameAs(other: NaviBinding?): Boolean = other != null &&
        sessionId != null && other.sessionId != null &&
        sessionId == other.sessionId && revision == other.revision && generation == other.generation
}

/** 单个流的配置 */
data class StreamConfig(
    val kind: String,
    val name: String,
    val schemaVersion: Int = 1,
    val streamHandle: Int = 0,
    val enabled: Boolean = true,
    val params: Map<String, Any> = emptyMap()
)

// ─── 消息信封 ───

/** v2 JSON 消息信封 */
data class JsonEnvelope(
    val type: String = "item_update",
    val protocolVersion: Int = NaviV2Constants.PROTOCOL_VERSION,
    val sessionId: String,
    val kind: String = "json",
    val name: String,
    val manifestRevision: Int,
    val streamHandle: Int,
    val schemaVersion: Int = 1,
    val sequence: Long,
    val sourceTimestampMs: Long = System.currentTimeMillis(),
    val sentAtMs: Long = System.currentTimeMillis(),
    val present: Boolean,
    val value: Any? = null,
    val reason: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        put("protocol_version", protocolVersion)
        put("session_id", sessionId)
        put("kind", kind)
        put("name", name)
        put("manifest_revision", manifestRevision)
        put("stream_handle", streamHandle)
        put("schema_version", schemaVersion)
        put("sequence", sequence)
        put("source_timestamp_ms", sourceTimestampMs)
        put("sent_at_ms", sentAtMs)
        put("present", present)
        // 始终写入 value 字段（服务端要求 value key 必须存在）
        if (present && value != null) {
            put("value", value)
        } else {
            put("value", JSONObject.NULL)
        }
        // absent 时必须提供非空 reason
        if (!present) {
            put("reason", (reason ?: "source_absent").take(64))
        }
    }
}

// ─── 数据值结构（对应 carrot_navi_cereal.py 中 build_carrot_navi_payload 的输入）───

/** Vehicle 数据 */
data class VehicleData(
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val headingDeg: Double? = null,
    val speedKph: Double? = null,
    val roadName: String = "",
    val virtualGps: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("lat", lat)
        put("lon", lon)
        headingDeg?.let { put("heading_deg", it) }
        speedKph?.let { put("speed_kph", it) }
        put("road_name", roadName)
        put("virtual_gps", virtualGps)
    }
}

/** 导航引导数据 */
data class GuidanceData(
    val distanceM: Int = 0,
    val turnType: Int = -1,
    val mainText: String = "",
    val nearDirection: String = "",
    /**
     * 中段方向牌（`carrot_navi_cereal.py::_guidance` 的 `midDirection`）。
     *
     * 2026-11-06 补齐字段。**但目前没有数据源**：高德广播只给
     * `NEXT_ROAD_NAME` / `NEXT_NEXT_ROAD_NAME` 两段（一起进 near/far），
     * 没有第三段路名可填。硬把 far 复制一份当 mid 会让车端方向牌出现重复行，
     * 所以保持留空（= 省略该键），等以后有中段源时直接赋值即可。
     */
    val midDirection: String = "",
    val farDirection: String = "",
    val roadName: String = "",
    val timeSec: Int? = null,
    /**
     * 引导点经纬度（carrot 的 `point.lat` / `point.lon`）。
     *
     * carrot 只有在 lat 与 lon **都不为 null** 时才置 `pointValid=true`，
     * 所以两个值必须成对出现，缺一个就整块省略，不做单边发送。
     */
    val pointLat: Double? = null,
    val pointLon: Double? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("distance_m", distanceM)
        put("turn_type", turnType)
        put("main_text", mainText)
        put("near_direction", nearDirection)
        if (midDirection.isNotBlank()) put("mid_direction", midDirection.take(96))
        put("far_direction", farDirection)
        put("road_name", roadName)
        timeSec?.takeIf { it in 0..604800 }?.let { put("time_sec", it) }
        val lat = pointLat
        val lon = pointLon
        if (lat != null && lon != null && lat.isFinite() && lon.isFinite() &&
            lat in -90.0..90.0 && lon in -180.0..180.0 && (lat != 0.0 || lon != 0.0)
        ) {
            put("point", JSONObject().apply {
                put("lat", lat)
                put("lon", lon)
            })
        }
    }
}

/** Speed 数据 */
data class SpeedData(
    val currentKph: Double? = null,
    val roadLimitKph: Int? = null,
    val sectionActive: Boolean = false,
    val sectionSpeedLimitKph: Int = 0,
    val sectionAverageKph: Double? = null,
    val sectionRemainingDistanceM: Double? = null,
    val sectionRemainingTimeSec: Int? = null,
    val sectionProgress: Double? = null,
    val sectionSuspended: Boolean? = null,
    val sectionOffRoute: Boolean? = null,
    val secondarySdi: JSONObject? = null,
    val primarySdi: JSONObject? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        currentKph?.let { put("current_kph", it) }
        roadLimitKph?.takeIf { it.isPlausibleRoadLimitKph() }?.let { put("road_limit_kph", it) }
        primarySdi?.let { put("sdi", it) }
        secondarySdi?.let { put("sdi_secondary", it) }
        if (sectionActive) put("section", JSONObject().apply {
            put("active", sectionActive)
            put("speed_limit_kph", sectionSpeedLimitKph)
            sectionAverageKph?.let { put("average_kph", it) }
            sectionRemainingDistanceM?.let { put("remaining_distance_m", it) }
            sectionRemainingTimeSec?.let { put("remaining_time_sec", it) }
            sectionProgress?.let { put("progress", it) }
            sectionSuspended?.let { put("suspended", it) }
            sectionOffRoute?.let { put("off_route", it) }
        })
    }
}

/** TrafficSignal 数据 */
data class TrafficSignalData(
    val visible: Boolean = false,
    val distanceM: Int? = null,
    val redValid: Boolean = false,
    val redOn: Boolean = false,
    val redRemainSec: Int = 0,
    val greenValid: Boolean = false,
    val greenOn: Boolean = false,
    val greenRemainSec: Int = 0,
    val leftValid: Boolean = false,
    val leftOn: Boolean = false,
    val leftRemainSec: Int = 0,
    val rightValid: Boolean = false,
    val rightOn: Boolean = false,
    val rightRemainSec: Int = 0,
    val uturnValid: Boolean = false,
    val uturnOn: Boolean = false,
    val uturnRemainSec: Int = 0,
    /**
     * 相位来源，透传进车端 cereal 的 `trafficSignal.source`。
     *
     * 2026-11-06 起不再是常量 "navigation"：7711 的 CAN 灯色参与合成时，
     * `TrafficSignalComposer` 会把 `chosenSource` 判成 `car`，
     * 此时再谎报 "navigation" 会让下游按 source 分支的逻辑判断错。
     */
    val source: String = SIGNAL_SOURCE_NAVIGATION,
) {
    /**
     * 按「收到后过了多久」推进相位，返回倒计时已递减的副本。
     *
     * 腾讯源是整帧透传（探针 1Hz），帧本身不会自己走时。如果原样转发，
     * 车端在这一秒内看到的永远是「收到那一刻还剩 N 秒」；再过一秒仍发同一个 N。
     * 高德源走 [AmapDisplaySignal] 时本来就会扣减，这里补齐腾讯这条路。
     */
    fun aged(elapsedMs: Long): TrafficSignalData {
        val d = (elapsedMs / 1000).toInt()
        if (d <= 0) return this
        fun dec(v: Int) = (v - d).coerceAtLeast(0)
        return copy(
            redRemainSec = dec(redRemainSec),
            greenRemainSec = dec(greenRemainSec),
            leftRemainSec = dec(leftRemainSec),
            rightRemainSec = dec(rightRemainSec),
            uturnRemainSec = dec(uturnRemainSec),
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("visible", visible)
        distanceM?.let { put("distance_m", it) }
        put("source", source)
        val lights = JSONObject().apply {
            putLight("red", redValid, redOn, redRemainSec)
            putLight("green", greenValid, greenOn, greenRemainSec)
            putLight("left", leftValid, leftOn, leftRemainSec)
            putLight("right", rightValid, rightOn, rightRemainSec)
            putLight("uturn", uturnValid, uturnOn, uturnRemainSec)
        }
        put("lights", lights)
        // 当前灯组倒计时：**方向箭头灯优先**，再退回绿灯、最后红灯。
        // 原来 red 排第一，左转箭头红灯时（red 与 left 同时 on）会把主红灯的倒计时
        // 当成左转的倒计时显示出去。方向灯更具体，先取它。
        val countdown = sequenceOf("left", "right", "uturn", "green", "red")
            .mapNotNull { lights.optJSONObject(it) }
            .firstOrNull { it.optBoolean("on") && it.has("remain_sec") }
            ?.optInt("remain_sec")
            ?.takeIf { it > 0 }
        countdown?.let {
            put("ui_counter", JSONObject().apply {
                put("remain_sec", it)
            })
        }
    }

    /**
     * 只在「有真实倒计时」或「该相位明确点亮」时写灯对象。
     *
     * 车端 7711 只给灯色、不给倒计时，如果沿用旧的 `valid && remain>=1` 条件，
     * 车端红灯会被整条丢掉。灭灯（on=false）且无倒计时仍然整键省略，
     * 保持「无有效相位 = lights 整对象省略」这一原有保证。
     */
    private fun JSONObject.putLight(name: String, valid: Boolean, on: Boolean, remaining: Int) {
        if (!valid) return
        if (remaining !in 1..MAX_PHASE_SECONDS && !on) return
        put(name, JSONObject().apply {
            put("valid", true)
            put("on", on)
            if (remaining in 1..MAX_PHASE_SECONDS) put("remain_sec", remaining)
        })
    }

    private companion object {
        const val MAX_PHASE_SECONDS = 999
    }
}

/** `traffic_signal.source` 的取值：相位来自高德导航广播（10001） */
internal const val SIGNAL_SOURCE_NAVIGATION = "navigation"

/** `traffic_signal.source` 的取值：相位来自车端 7711 的 CAN 灯色 */
internal const val SIGNAL_SOURCE_CAR = "car"

/** Route 数据 */
data class RouteData(
    val remainDistanceM: Int = 0,
    val remainTimeSec: Int = 0,
    val movedDistanceM: Int? = null,
    val movedTimeSec: Int? = null,
    val totalDistanceM: Int? = null,
    val polyline: List<Pair<Double, Double>> = emptyList(),
    /**
     * **观察数据**（11.0.8）：车端可接收、可记录，但**不参与任何控制**。
     *
     * 存在的意义：像「腾讯 RCLS 原始码」「路口限速候选」这类事实，语义还没核准到
     * 可以直接驱动车端（道路限速/场景判断），但完全丢掉又浪费 —— 放在这里既能让
     * `/api/navi/latest` 查看与回放，又不会误进 `speed.road_limit_kph` 之类的控制字段。
     *
     * 约定：`usage = "observation_only"`，每一项自带来源与年龄。
     * Carrot 侧只记录不使用；将来某项核准后再单独提升为标准字段。
     */
    val observations: JSONObject? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("remain_distance_m", remainDistanceM)
        put("remain_time_sec", remainTimeSec)
        movedDistanceM?.let { put("moved_distance_m", it) }
        movedTimeSec?.let { put("moved_time_sec", it) }
        totalDistanceM?.let { put("total_distance_m", it) }
        observations?.let { put("observations", it) }
        put("polyline", JSONArray().apply {
            polyline.forEach { (lat, lon) ->
                put(JSONObject().apply {
                    put("lat", lat)
                    put("lon", lon)
                })
            }
        })
    }
}

/** NavigationStatus 数据 */
data class NavigationStatusData(
    val mode: String = "idle",
    val guidanceActive: Boolean = false,
    val offRoute: Boolean? = null,
    val routePresent: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("mode", mode)
        put("guidance_active", guidanceActive)
        offRoute?.let { put("off_route", it) }
        put("route_present", routePresent)
    }
}

/** Lane 数据 */
data class LaneData(
    val laneCount: Int = 0,
    /** 仅在需要逐车道方向/可用性时用于派生 `turn_info` / `available`，本身不下发 */
    val lanes: List<LaneItem> = emptyList(),
    val distanceM: Int? = null,
    val visible: Boolean = true,
    val lanePlay: Boolean = false,
    /**
     * 当前车道（**1-based**，-1 = 未知）。
     *
     * 车端 `cluster_renderer.py` 做 `current_lane - 1` 索引高亮，所以这里必须 +1 后发。
     * 2026-11-06 之前恒发 -1，导致原生车道条的当前车道高亮从来没亮过。
     */
    val currentLane: Int = -1,
    val turnCode: Int = -1,
    val roadCategory: Int? = null,
    val voiceCode: Int = 0,
    /** 逐车道转向码（CP 转向码域，见 [LaneTurnCode]）；null = 不可完整翻译，整键省略 */
    val turnInfo: List<Int>? = null,
    /** 逐车道 ETC 标记；长度必须与 [laneCount] 一致，否则整键省略 */
    val etcInfo: List<Int>? = null,
    /** 导流线颜色；无源时为 null，整键省略 */
    val guideLineColor: Int? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("count", laneCount)
        distanceM?.let { put("distance_m", it) }
        put("visible", visible)
        put("lane_play", lanePlay)
        put("current_lane", currentLane)
        put("turn_code", turnCode)
        // turn_info 必须与 count 等长；长度不符时整键省略，避免 CP 逐车道错位
        turnInfo?.takeIf { it.size == laneCount }?.let {
            put("turn_info", JSONArray().apply { it.forEach { code -> put(code) } })
        }
        // etc_info 同样必须与 count 等长，否则车端会把 ETC 标记画到错误车道上
        etcInfo?.takeIf { it.size == laneCount }?.let {
            put("etc_info", JSONArray().apply { it.forEach { flag -> put(flag) } })
        }
        guideLineColor?.let { put("guide_line_color", it) }
        if (lanes.isNotEmpty() && lanes.all { it.isAvailable != null }) {
            put("available", JSONArray().apply {
                lanes.forEach {
                    put(
                        when {
                            it.isRecommended -> 2
                            it.isAvailable == true -> 1
                            else -> 0
                        },
                    )
                }
            })
        }
        roadCategory?.let { put("road_category", it) }
        put("voice_code", voiceCode)
        // 2026-11-06 删掉了 lane_count / recommended_lane / lanes[] 兼容块：
        // carrot `carrot_navi_cereal.py::_lane()` 只认 count/distance_m/visible/lane_play/
        // current_lane/turn_code/turn_info/etc_info/available/guide_line_color/
        // road_category/voice_code，全仓 grep `recommended_lane`/`lane_count` 命中 0。
        // 10 条车道 × 8 字段 ≈ 每帧 400–700 字节纯浪费，1 Hz 下每天约 30–60MB。
    }
}

data class LaneItem(
    val index: Int = 0,
    val direction: String = "",
    val directions: List<String> = listOf("unknown"),
    val isRecommended: Boolean = false,
    val isAvailable: Boolean? = null,
    val driveWayNumber: Int = 0,
    val driveWayLaneExtended: String = "0",
    val trafficLaneExtendedNew: Int = 0,
    val trafficLaneType: Int = 0,
    /**
     * ETC 车道标记（carrot `carrot_navi_cereal.py::_lane()` 的 `etc_info`，单条车道一个值）。
     *
     * 目前**高德广播 10001 的 `driveWayInfo` 里没有这个键**（`AmapBroadcastHandlers`
     * 解析的 6 个字段里没有 ETC），原样透传：将来高德给了就自动生效，
     * 没给就整键省略——绝不按"有 ETC 车道"之类的猜测硬填，
     * 填错会让车端把可通行车道画成不可通行。
     */
    val etcInfo: Int? = null,
    /** 导流线颜色（carrot `_lane()` 的 `guide_line_color`）。同样只在源里有才透传。 */
    val guideLineColor: Int? = null,
)

/** Highway NOA/EAP intent; advisory only, CP owns validation and control decisions. */
data class NoaIntentData(
    val routeGeneration: Long = 0,
    val routeChangeReason: String = "",
    val routeId: String = "",
    val source: String = "amap_auto",
    val roadName: String = "",
    val roadType: Int = 8,
    val roadCategory: Int = 0,
    val controlledAccess: Boolean = false,
    val maneuverType: String = "none",
    val distanceM: Int = 0,
    val exitSide: String = "unknown",
    val mainText: String = "",
    val nearRoad: String = "",
    val exitDirectionInfo: String = "",
    val exitNameInfo: String = "",
    val rawAmapIcon: Int = -1,
    val rawAmapIconSource: String = "",
    val rawSegAssistantAction: Int = -1,
    val laneCount: Int = 0,
    val preferredLaneMask: Int = 0,
    val lanes: List<LaneItem> = emptyList(),
    val lat: Double = 0.0,
    val lon: Double = 0.0,
    val headingDeg: Double = 0.0,
    val speedKph: Double = 0.0,
    val mapMatched: Boolean = false,
    val sourceSequence: Long = 0,
    val sourceTimestampMs: Long = 0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("schema_version", 1)
        put("source", source)
        put("route_id", routeId)
        put("route_generation", routeGeneration)
        put("route", JSONObject().apply {
            put("generation_reason", routeChangeReason)
        })
        put("road", JSONObject().apply {
            put("name", roadName)
            put("road_type", roadType)
            put("road_category", roadCategory)
            put("controlled_access", controlledAccess)
            put("is_highway", controlledAccess)
            put("is_ramp", maneuverType.contains("ramp"))
            put("confidence", if (controlledAccess) 0.8 else 0.3)
        })
        put("maneuver", JSONObject().apply {
            put("type", maneuverType)
            put("distance_m", distanceM)
            put("exit_side", exitSide)
            put("main_text", mainText)
            put("near_road", nearRoad)
            put("exit_direction_info", exitDirectionInfo)
            put("exit_name_info", exitNameInfo)
            put("raw_amap_icon", rawAmapIcon)
            put("raw_amap_icon_source", rawAmapIconSource)
            put("raw_seg_assistant_action", rawSegAssistantAction)
        })
        put("lanes", JSONObject().apply {
            put("lane_count", laneCount)
            put("index_order", "left_to_right")
            put("current_lane_hint", -1)
            put("preferred_lane_mask", preferredLaneMask)
            put("preferred_lanes", JSONArray().apply {
                lanes.forEachIndexed { index, lane ->
                    if (lane.isRecommended) put(index)
                }
            })
            put("lanes", JSONArray().apply {
                lanes.forEach { lane ->
                    put(JSONObject().apply {
                        put("index", lane.index)
                        put("directions", JSONArray().apply { lane.directions.forEach(::put) })
                        put("recommended", lane.isRecommended)
                        put("available", lane.isAvailable)
                        put("raw_icon", lane.direction)
                        put("raw_drive_way_number", lane.driveWayNumber)
                        put("raw_drive_way_lane_extended", lane.driveWayLaneExtended)
                        put("raw_traffic_lane_extended_new", lane.trafficLaneExtendedNew)
                        put("raw_traffic_lane_type", lane.trafficLaneType)
                    })
                }
            })
        })
        put("position", JSONObject().apply {
            put("lat", lat)
            put("lon", lon)
            put("heading_deg", headingDeg)
            put("speed_kph", speedKph)
            put("map_matched", mapMatched)
        })
        put("freshness", JSONObject().apply {
            put("sequence", sourceSequence)
            put("source_timestamp_ms", sourceTimestampMs)
        })
    }
}

/** AppStatus 数据 */
data class AppStatusData(
    val foreground: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("foreground", foreground)
    }
}

/**
 * 路口数据（carrot `carrot_navi_cereal.py` 的 `crossroad`）。
 *
 * 车端 `cluster_navi.py:268` 读 `visible` / `distanceM` / `imageCode`，
 * `cluster_renderer.py:5577` 在 `visible` 为真时于脚注打 `JCT <距离>`。
 *
 * **我们只有距离这一个真实数据源**：高德广播给了到路口的 `nTBTDist`，
 * 但没有路口放大图，所以 `image_url` / `image_code` 一律不发。
 * 之前整条流以 `source_unavailable` 撤回，等于把「还有多远到路口」这个
 * 本来就有的事实也一起藏了。
 */
data class CrossroadData(
    val visible: Boolean = false,
    val distanceM: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("visible", visible)
        put("distance_m", distanceM)
    }
}

/**
 * 相机状态（carrot `cluster_navi_source.py::_compact_camera_status`）。
 *
 * 车端把它渲染成一行 `CAM <模式> L<level>.<sub> T<tilt> B<bearing>`，
 * 字段名和取值域都是车端写死的，多发别的键不会显示但也没用，这里只发这 5 个。
 *
 * 我们不做相机推流（8080 是镜像投屏），`camera_mode` 如实写投屏模式而不是伪装成
 * `app_sync`：`app_sync` 是 carrot 自己「手机按需推帧」的模式名，写上去会让车上
 * 误以为有帧在来。
 */
data class CameraStateData(
    val cameraMode: String = "idle",
    val viewLevel: Int = 0,
    val viewSubLevel: Int = 0,
    val tilt: Int = 0,
    val bearing: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("camera_mode", cameraMode)
        put("view_level", viewLevel)
        put("view_sub_level", viewSubLevel)
        put("tilt", tilt)
        put("bearing", bearing)
    }
}

/**
 * 合成状态（carrot `cluster_navi_source.py::_compact_composition_status`）。
 *
 * 车端的展示逻辑是：**把所有值为真的 `<名字>_active` 键列出来**，
 * 用 ` / ` 连接，一个都没有就显示 `MAP ONLY`。`generation` 是唯一被排除的键。
 *
 * 所以这里只能放 `*_active` 布尔加 `generation`，塞别的键会让状态串出现噪音。
 */
data class CompositionStateData(
    val mapActive: Boolean = false,
    val naviActive: Boolean = false,
    val overlayActive: Boolean = false,
    val generation: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("map_active", mapActive)
        put("navi_active", naviActive)
        put("overlay_active", overlayActive)
        put("generation", generation)
    }
}
