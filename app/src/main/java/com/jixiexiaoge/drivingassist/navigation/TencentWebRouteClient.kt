package com.jixiexiaoge.drivingassist.navigation

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

internal data class TencentRouteStep(
    val roadName: String,
    val actDesc: String,
    val accessorialDesc: String,
    val distanceM: Int,
    val durationSec: Int,
    val startIdx: Int,
    val endIdx: Int,
) {
    val speedKph: Double
        get() = if (durationSec > 0 && distanceM > 0) (distanceM * 3.6) / durationSec else -1.0
}

internal data class WebRouteStepAhead(
    val roadName: String,
    val actDesc: String,
    val accessorialDesc: String,
    val distanceM: Int,
)

internal data class WebRouteCurveWarning(
    val distanceM: Int,
    val maxTurnAngleDeg: Double,
    val isRampOrRoundabout: Boolean,
    val hint: String,
)

internal data class WebRouteCongestionWarning(
    val distanceM: Int,
    val lengthM: Int,
    val avgSpeedKph: Double,
)

internal data class WebRouteSnapshot(
    val polyline: List<Pair<Double, Double>> = emptyList(),
    val trafficLightsTotal: Int = -1,
    val nextSteps: List<WebRouteStepAhead> = emptyList(),
    val curveAhead: WebRouteCurveWarning? = null,
    val congestionAhead: WebRouteCongestionWarning? = null,
    val egoLatWgs: Double = 0.0,
    val egoLonWgs: Double = 0.0,
    val updatedAtMs: Long = 0L,
) {
    fun toObservationJson(): JSONObject? {
        if (polyline.isEmpty() && trafficLightsTotal < 0 && nextSteps.isEmpty() &&
            curveAhead == null && congestionAhead == null
        ) {
            return null
        }
        return JSONObject().apply {
            put("usage", "observation_only")
            put("polyline_count", polyline.size)
            if (trafficLightsTotal >= 0) put("traffic_lights", trafficLightsTotal)
            if (nextSteps.isNotEmpty()) {
                put("next_steps", JSONArray().apply {
                    nextSteps.forEach { step ->
                        put(JSONObject().apply {
                            put("road_name", step.roadName)
                            put("act_desc", step.actDesc)
                            if (step.accessorialDesc.isNotBlank()) {
                                put("accessorial_desc", step.accessorialDesc)
                            }
                            put("distance_m", step.distanceM)
                        })
                    }
                })
            }
            curveAhead?.let { curve ->
                put("curve_ahead", JSONObject().apply {
                    put("distance_m", curve.distanceM)
                    put("max_turn_angle_deg", (curve.maxTurnAngleDeg * 10.0).toInt() / 10.0)
                    put("ramp_or_roundabout", curve.isRampOrRoundabout)
                    put("hint", curve.hint)
                })
            }
            congestionAhead?.let { cong ->
                put("congestion_ahead", JSONObject().apply {
                    put("distance_m", cong.distanceM)
                    put("length_m", cong.lengthM)
                    put("avg_speed_kph", (cong.avgSpeedKph * 10.0).toInt() / 10.0)
                })
            }
        }
    }
}

/** 供 HUD 与 AI 只读消费的最新 Web 算路增强快照 */
internal object TencentWebRouteStore {
    private val _latest = MutableStateFlow<WebRouteSnapshot?>(null)
    val latest: StateFlow<WebRouteSnapshot?> = _latest.asStateFlow()

    fun update(snapshot: WebRouteSnapshot?) {
        _latest.value = snapshot
    }
}

/**
 * 腾讯位置服务 WebService 驾车路线客户端（个人开发版免费 6,000 次/日）。
 *
 * 启动地图导航后无需手动按钮即可自动触发：
 * - 检测到正在导航但还没有路径点时自动异步发起 `/ws/direction/v1/driving/` 请求；
 * - 终点变更或偏航 >60m（且距离上次请求 >=15s）时自动重算；
 * - 同一次请求同时解析 `polyline`（抽稀 <=256 点）、多步路口前瞻 `steps`、
 *   前方大弯道/匝道预判、分段拥堵识别与全程红绿灯数量 `traffic_lights`。
 */
class TencentWebRouteClient(
    private val apiKey: String = DEFAULT_TENCENT_WEB_KEY,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        private const val TAG = "TencentWebRoute"
        const val DEFAULT_TENCENT_WEB_KEY = "PKQBZ-A2QKL-NZ3PK-EAJ3R-VCIP3-IPF35"
        private const val BASE_URL = "https://apis.map.qq.com/ws/direction/v1/driving/"
        private const val MIN_RETRY_INTERVAL_MS = 15_000L
        private const val REROUTE_DISTANCE_M = 60.0
        private const val BEHIND_BUFFER_M = 100.0
        private const val NEAR_LOSSLESS_WINDOW_M = 600.0
        private const val AHEAD_WINDOW_M = 2_000.0
        private const val RESLICE_MOVE_THRESHOLD_M = 200.0
        private const val MIN_HEADING_SPEED_KPH = 3.0
        private const val CURVE_SCAN_MAX_M = 400.0
        private const val CURVE_MIN_ANGLE_DEG = 30.0
        private const val CONGESTION_SCAN_MAX_M = 1_500.0
        private const val CONGESTION_MIN_STEP_M = 80
        private const val CONGESTION_MAX_SPEED_KPH = 15.0
        const val MAX_CARROT_POINTS = 256
    }

    internal data class ParsedRoute(
        val wgsPoints: List<Pair<Double, Double>>,
        val steps: List<TencentRouteStep>,
        val trafficLights: Int,
    )

    private data class CachedRoute(
        val routeKey: String,
        val parsed: ParsedRoute,
        val fetchedAtMs: Long,
    )

    private data class CachedSlice(
        val routeKey: String,
        val anchorLat: Double,
        val anchorLon: Double,
        val points: List<Pair<Double, Double>>,
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = AtomicBoolean(false)

    @Volatile
    private var cached: CachedRoute? = null

    @Volatile
    private var cachedSlice: CachedSlice? = null

    @Volatile
    private var lastAttemptKey: String? = null

    @Volatile
    private var lastAttemptMs: Long = 0L

    /** 清空缓存（退出导航或终点无效时调用） */
    fun clear() {
        cached = null
        cachedSlice = null
        lastAttemptKey = null
        TencentWebRouteStore.update(null)
    }

    /**
     * 非阻塞获取当前车前方的 WGS-84 抽稀路径点与同源衍生前瞻信息。
     * 若正在导航且暂无路径点（或终点变化/偏航 >60m），会自动在后台 IO 线程主动算路。
     */
    internal fun getSnapshot(
        egoLatWgs: Double,
        egoLonWgs: Double,
        goalLatWgs: Double,
        goalLonWgs: Double,
        routeGeneration: Long,
        headingDeg: Double? = null,
        speedKph: Double? = null,
        expectedRemainingDistanceM: Int? = null,
    ): WebRouteSnapshot {
        if (apiKey.isBlank() ||
            !NaviPositionSample.validCoordinates(egoLatWgs, egoLonWgs) ||
            !NaviPositionSample.validCoordinates(goalLatWgs, goalLonWgs)
        ) {
            return WebRouteSnapshot()
        }

        val key = buildRouteKey(goalLatWgs, goalLonWgs, routeGeneration)
        val now = clock()
        val current = cached

        val needFetch = when {
            current == null || current.routeKey != key -> true
            nearestDistanceMeters(current.parsed.wgsPoints, egoLatWgs, egoLonWgs) > REROUTE_DISTANCE_M -> true
            else -> false
        }

        if (needFetch && !inFlight.get()) {
            val sameKeyCooling = (lastAttemptKey == key) && (now - lastAttemptMs < MIN_RETRY_INTERVAL_MS)
            if (!sameKeyCooling && inFlight.compareAndSet(false, true)) {
                lastAttemptKey = key
                lastAttemptMs = now
                scope.launch {
                    try {
                        val parsed = fetchRouteBlocking(
                            fromLatWgs = egoLatWgs,
                            fromLonWgs = egoLonWgs,
                            toLatWgs = goalLatWgs,
                            toLonWgs = goalLonWgs,
                            headingDeg = headingDeg,
                            speedKph = speedKph,
                            expectedDistanceM = expectedRemainingDistanceM,
                        )
                        if (parsed != null && parsed.wgsPoints.size >= 2) {
                            cached = CachedRoute(key, parsed, clock())
                            cachedSlice = null
                            Log.i(
                                TAG,
                                "✅ 腾讯 Web 算路成功: ${parsed.wgsPoints.size} 点, " +
                                    "${parsed.steps.size} 步, 红绿灯=${parsed.trafficLights}",
                            )
                        }
                    } finally {
                        inFlight.set(false)
                    }
                }
            }
        }

        val validCache = cached?.takeIf { it.routeKey == key } ?: return WebRouteSnapshot()
        val points = validCache.parsed.wgsPoints
        val nearestIdx = findNearestIndex(points, egoLatWgs, egoLonWgs)

        // 仅在首次切片或自车移动超过 300m 时刷新 256 点切片，防止车端 RouteTracker 频繁重置
        val existingSlice = cachedSlice?.takeIf { it.routeKey == key }
        val slicePoints = if (existingSlice != null &&
            haversineMeters(existingSlice.anchorLat, existingSlice.anchorLon, egoLatWgs, egoLonWgs) < RESLICE_MOVE_THRESHOLD_M
        ) {
            existingSlice.points
        } else {
            sliceAhead(points, nearestIdx, MAX_CARROT_POINTS).also { newSlice ->
                cachedSlice = CachedSlice(key, egoLatWgs, egoLonWgs, newSlice)
            }
        }

        val snapshot = buildInsightsSnapshot(validCache.parsed, nearestIdx, slicePoints, now).copy(
            egoLatWgs = egoLatWgs,
            egoLonWgs = egoLonWgs,
        )
        TencentWebRouteStore.update(snapshot)
        return snapshot
    }

    /** 兼容简洁调用：仅获取前向 <=256 点折线 */
    fun getAheadPolyline(
        egoLatWgs: Double,
        egoLonWgs: Double,
        goalLatWgs: Double,
        goalLonWgs: Double,
        routeGeneration: Long,
    ): List<Pair<Double, Double>> =
        getSnapshot(egoLatWgs, egoLonWgs, goalLatWgs, goalLonWgs, routeGeneration).polyline

    private fun buildRouteKey(goalLat: Double, goalLon: Double, generation: Long): String =
        "$generation:${"%.5f".format(goalLat)},${"%.5f".format(goalLon)}"

    internal fun buildDrivingUrl(
        fromLatGcj: Double,
        fromLonGcj: Double,
        toLatGcj: Double,
        toLonGcj: Double,
        headingDeg: Double? = null,
        speedKph: Double? = null,
    ): String = buildString {
        append(BASE_URL)
        append("?from=").append("%.6f".format(fromLatGcj)).append(',').append("%.6f".format(fromLonGcj))
        append("&to=").append("%.6f".format(toLatGcj)).append(',').append("%.6f".format(toLonGcj))
        append("&policy=REAL_TRAFFIC&get_mp=1")
        if (headingDeg != null && headingDeg.isFinite() && headingDeg in 0.0..360.0 &&
            (speedKph == null || (speedKph.isFinite() && speedKph >= MIN_HEADING_SPEED_KPH))
        ) {
            val h = ((Math.round(headingDeg) % 360) + 360) % 360
            append("&heading=").append(h)
        }
        append("&key=").append(apiKey)
    }

    private fun fetchRouteBlocking(
        fromLatWgs: Double,
        fromLonWgs: Double,
        toLatWgs: Double,
        toLonWgs: Double,
        headingDeg: Double? = null,
        speedKph: Double? = null,
        expectedDistanceM: Int? = null,
    ): ParsedRoute? {
        val (fromLatGcj, fromLonGcj) = CoordinateConverter.wgs84ToGcj02(fromLatWgs, fromLonWgs)
        val (toLatGcj, toLonGcj) = CoordinateConverter.wgs84ToGcj02(toLatWgs, toLonWgs)

        val url = buildDrivingUrl(fromLatGcj, fromLonGcj, toLatGcj, toLonGcj, headingDeg, speedKph)

        return runCatching {
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "HTTP ${resp.code}")
                    return null
                }
                val body = resp.body?.string() ?: return null
                parseDrivingResponse(body, expectedDistanceM)
            }
        }.onFailure {
            Log.w(TAG, "算路异常: ${it.message}")
        }.getOrNull()
    }

    internal fun parseDrivingResponse(body: String, expectedDistanceM: Int? = null): ParsedRoute? {
        val json = JSONObject(body)
        if (json.optInt("status", -1) != 0) {
            Log.w(TAG, "腾讯 API 返回错误: status=${json.optInt("status")} msg=${json.optString("message")}")
            return null
        }
        val routes = json.optJSONObject("result")?.optJSONArray("routes") ?: return null
        if (routes.length() == 0) return null

        var bestIdx = 0
        if (routes.length() > 1 && expectedDistanceM != null && expectedDistanceM > 0) {
            var bestDiff = Int.MAX_VALUE
            for (i in 0 until routes.length()) {
                val dist = routes.optJSONObject(i)?.optInt("distance", -1) ?: -1
                if (dist > 0) {
                    val diff = abs(dist - expectedDistanceM)
                    if (diff < bestDiff) {
                        bestDiff = diff
                        bestIdx = i
                    }
                }
            }
        }

        val routeObj = routes.getJSONObject(bestIdx)
        val polyArr = routeObj.optJSONArray("polyline") ?: return null
        val wgsPoints = decodeAndConvertPolyline(polyArr)
        if (wgsPoints.size < 2) return null

        val steps = parseSteps(routeObj.optJSONArray("steps"), wgsPoints.size)
        val trafficLights = routeObj.optInt("traffic_lights", -1)
        return ParsedRoute(wgsPoints = wgsPoints, steps = steps, trafficLights = trafficLights)
    }

    /** 前向差分解压腾讯 polyline，并转回 Carrot 需要的 WGS-84 */
    internal fun decodeAndConvertPolyline(arr: JSONArray): List<Pair<Double, Double>> {
        val len = arr.length()
        if (len < 4) return emptyList()

        val wgs = ArrayList<Pair<Double, Double>>(len / 2)
        var lat = arr.getDouble(0)
        var lon = arr.getDouble(1)
        wgs.add(CoordinateConverter.gcj02ToWgs84(lat, lon))

        var i = 2
        while (i + 1 < len) {
            lat += arr.getDouble(i) / 1_000_000.0
            lon += arr.getDouble(i + 1) / 1_000_000.0
            wgs.add(CoordinateConverter.gcj02ToWgs84(lat, lon))
            i += 2
        }
        return wgs
    }

    internal fun parseSteps(stepsArr: JSONArray?, pointCount: Int): List<TencentRouteStep> {
        if (stepsArr == null || stepsArr.length() == 0 || pointCount <= 0) return emptyList()
        val out = ArrayList<TencentRouteStep>(stepsArr.length())
        for (i in 0 until stepsArr.length()) {
            val obj = stepsArr.optJSONObject(i) ?: continue
            val idxArr = obj.optJSONArray("polyline_idx")
            // 腾讯 polyline_idx 是扁平数组下标 [start*2, end*2]，转为点下标需整除 2
            val startPt = ((idxArr?.optInt(0, 0) ?: 0) / 2).coerceIn(0, pointCount - 1)
            val endPt = ((idxArr?.optInt(1, startPt * 2) ?: (startPt * 2)) / 2).coerceIn(startPt, pointCount - 1)
            out.add(
                TencentRouteStep(
                    roadName = obj.optString("road_name", ""),
                    actDesc = obj.optString("act_desc", ""),
                    accessorialDesc = obj.optString("accessorial_desc", ""),
                    distanceM = obj.optInt("distance", 0),
                    durationSec = obj.optInt("duration", 0),
                    startIdx = startPt,
                    endIdx = endPt,
                ),
            )
        }
        return out
    }

    /** 保留车后 100m 缓冲 + 车前 2km 窗口；前 600m 全量无损保留，远端超出 256 点时才抽稀 */
    internal fun sliceAhead(
        points: List<Pair<Double, Double>>,
        nearestIdx: Int,
        maxPoints: Int,
    ): List<Pair<Double, Double>> {
        if (points.size <= 1) return points
        val idx = nearestIdx.coerceIn(0, points.lastIndex)

        var startIdx = idx
        var backM = 0.0
        while (startIdx > 0 && backM < BEHIND_BUFFER_M) {
            backM += haversineMeters(
                points[startIdx - 1].first,
                points[startIdx - 1].second,
                points[startIdx].first,
                points[startIdx].second,
            )
            startIdx--
        }

        val window = ArrayList<Pair<Double, Double>>(min(points.size - startIdx, maxPoints * 2))
        var aheadM = 0.0
        var nearSplitInWindow = 0
        window.add(points[startIdx])
        for (i in (startIdx + 1) until points.size) {
            val prev = points[i - 1]
            val cur = points[i]
            if (i > idx) {
                aheadM += haversineMeters(prev.first, prev.second, cur.first, cur.second)
            }
            window.add(cur)
            if (aheadM <= NEAR_LOSSLESS_WINDOW_M) {
                nearSplitInWindow = window.lastIndex
            }
            if (aheadM >= AHEAD_WINDOW_M) break
        }

        if (window.size <= maxPoints) return window

        // 优先保证近处 600m 折点 1:1 无损保留（至少给远端留 2 个点），远端按等步长抽稀填满 maxPoints
        val nearEnd = nearSplitInWindow.coerceIn(0, maxPoints - 2)
        val sampled = ArrayList<Pair<Double, Double>>(maxPoints)
        for (i in 0..nearEnd) {
            sampled.add(window[i])
        }
        val farCount = maxPoints - sampled.size
        val farStart = nearEnd + 1
        val farSpan = window.size - farStart
        if (farCount > 0 && farSpan > 0) {
            if (farSpan <= farCount) {
                for (i in farStart until window.size) sampled.add(window[i])
            } else if (farCount == 1) {
                sampled.add(window.last())
            } else {
                val step = (farSpan - 1).toDouble() / (farCount - 1)
                for (k in 0 until (farCount - 1)) {
                    sampled.add(window[farStart + (k * step).toInt()])
                }
                sampled.add(window.last())
            }
        }
        return sampled
    }

    internal fun buildInsightsSnapshot(
        parsed: ParsedRoute,
        nearestIdx: Int,
        slicePoints: List<Pair<Double, Double>>,
        nowMs: Long,
    ): WebRouteSnapshot {
        val points = parsed.wgsPoints
        val steps = parsed.steps

        // 1. 定位当前 step 并提取前方最多 3 个路口前瞻
        val currentStepIdx = steps.indexOfFirst { nearestIdx in it.startIdx..it.endIdx }
            .takeIf { it >= 0 }
            ?: steps.indexOfFirst { it.startIdx >= nearestIdx }

        val nextSteps = mutableListOf<WebRouteStepAhead>()
        var distToNextStepM = 0
        if (currentStepIdx >= 0 && currentStepIdx < steps.size) {
            val curStep = steps[currentStepIdx]
            distToNextStepM = pathDistanceMeters(points, nearestIdx, curStep.endIdx)
            var accumDist = distToNextStepM
            for (sIdx in (currentStepIdx + 1) until min(steps.size, currentStepIdx + 4)) {
                val nextStep = steps[sIdx]
                if (nextStep.actDesc.isNotBlank() || nextStep.roadName.isNotBlank()) {
                    nextSteps.add(
                        WebRouteStepAhead(
                            roadName = nextStep.roadName,
                            actDesc = nextStep.actDesc.ifBlank { "直行" },
                            accessorialDesc = nextStep.accessorialDesc,
                            distanceM = accumDist,
                        ),
                    )
                }
                accumDist += nextStep.distanceM
            }
        }

        // 2. 前方 400m 几何急弯 + 匝道/环岛识别
        val curveAhead = detectCurveAhead(points, steps, currentStepIdx, nearestIdx)

        // 3. 前方 1.5km 拥堵识别（预估均速 < 15 km/h）
        val congestionAhead = detectCongestionAhead(points, steps, currentStepIdx, nearestIdx)

        return WebRouteSnapshot(
            polyline = slicePoints,
            trafficLightsTotal = parsed.trafficLights,
            nextSteps = nextSteps,
            curveAhead = curveAhead,
            congestionAhead = congestionAhead,
            updatedAtMs = nowMs,
        )
    }

    private fun detectCurveAhead(
        points: List<Pair<Double, Double>>,
        steps: List<TencentRouteStep>,
        currentStepIdx: Int,
        nearestIdx: Int,
    ): WebRouteCurveWarning? {
        var maxAngle = 0.0
        var maxAngleDist = 0
        var accumM = 0.0
        for (i in (nearestIdx + 1) until (points.size - 1)) {
            val prev = points[i - 1]
            val cur = points[i]
            val next = points[i + 1]
            accumM += haversineMeters(prev.first, prev.second, cur.first, cur.second)
            if (accumM > CURVE_SCAN_MAX_M) break
            if (accumM >= 30.0) {
                val b1 = bearingDeg(prev.first, prev.second, cur.first, cur.second)
                val b2 = bearingDeg(cur.first, cur.second, next.first, next.second)
                val turn = abs(((b2 - b1 + 540.0) % 360.0) - 180.0)
                if (turn > maxAngle) {
                    maxAngle = turn
                    maxAngleDist = accumM.toInt()
                }
            }
        }

        var rampDist = -1
        var rampHint = ""
        if (currentStepIdx >= 0) {
            var d = pathDistanceMeters(points, nearestIdx, steps[currentStepIdx].endIdx)
            for (sIdx in currentStepIdx until min(steps.size, currentStepIdx + 4)) {
                val st = steps[sIdx]
                val combined = "${st.actDesc} ${st.accessorialDesc}"
                if (("匝道" in combined || "环岛" in combined) && d <= CURVE_SCAN_MAX_M.toInt()) {
                    rampDist = d
                    rampHint = st.actDesc.ifBlank { st.accessorialDesc }
                    break
                }
                if (sIdx > currentStepIdx) d += st.distanceM
            }
        }

        if (maxAngle < CURVE_MIN_ANGLE_DEG && rampDist < 0) return null
        val reportDist = if (rampDist >= 0 && (maxAngle < CURVE_MIN_ANGLE_DEG || rampDist < maxAngleDist)) {
            rampDist
        } else {
            maxAngleDist
        }
        val hint = when {
            rampHint.isNotBlank() -> rampHint
            maxAngle >= 60.0 -> "前方急弯"
            else -> "前方弯道"
        }
        return WebRouteCurveWarning(
            distanceM = reportDist,
            maxTurnAngleDeg = maxAngle,
            isRampOrRoundabout = rampDist >= 0,
            hint = hint,
        )
    }

    private fun detectCongestionAhead(
        points: List<Pair<Double, Double>>,
        steps: List<TencentRouteStep>,
        currentStepIdx: Int,
        nearestIdx: Int,
    ): WebRouteCongestionWarning? {
        if (currentStepIdx < 0 || currentStepIdx >= steps.size) return null
        var distToStepM = 0
        for (sIdx in currentStepIdx until steps.size) {
            val st = steps[sIdx]
            if (distToStepM > CONGESTION_SCAN_MAX_M) break
            val speed = st.speedKph
            if (st.distanceM >= CONGESTION_MIN_STEP_M && speed in 0.1..CONGESTION_MAX_SPEED_KPH) {
                return WebRouteCongestionWarning(
                    distanceM = distToStepM,
                    lengthM = st.distanceM,
                    avgSpeedKph = speed,
                )
            }
            distToStepM += if (sIdx == currentStepIdx) {
                pathDistanceMeters(points, nearestIdx, st.endIdx)
            } else {
                st.distanceM
            }
        }
        return null
    }

    private fun pathDistanceMeters(points: List<Pair<Double, Double>>, fromIdx: Int, toIdx: Int): Int {
        if (toIdx <= fromIdx || points.isEmpty()) return 0
        val end = min(toIdx, points.lastIndex)
        var sum = 0.0
        for (i in (fromIdx.coerceAtLeast(0) + 1)..end) {
            sum += haversineMeters(points[i - 1].first, points[i - 1].second, points[i].first, points[i].second)
        }
        return sum.toInt()
    }

    private fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    private fun findNearestIndex(points: List<Pair<Double, Double>>, lat: Double, lon: Double): Int {
        var nearestIdx = 0
        var best = Double.MAX_VALUE
        for (i in points.indices) {
            val d = haversineMeters(lat, lon, points[i].first, points[i].second)
            if (d < best) {
                best = d
                nearestIdx = i
            }
        }
        return nearestIdx
    }

    private fun nearestDistanceMeters(points: List<Pair<Double, Double>>, lat: Double, lon: Double): Double {
        var best = Double.MAX_VALUE
        for (p in points) {
            val d = haversineMeters(lat, lon, p.first, p.second)
            if (d < best) best = d
        }
        return best
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2.0 * r * asin(sqrt(a))
    }
}
