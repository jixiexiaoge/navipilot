package com.navipilot.amap2tesla

import android.content.Context
import android.util.Log
import com.navipilot.amap2tesla.projection.ProjectionService

/**
 * 双地图并行导航协调器（9.9.7）。
 *
 * 用户点「回家 / 回公司」后的链路：
 * 1. 照旧广播 KEY_TYPE=10040 给高德**车机版**（虚拟屏 A）——现有逻辑一行不改；
 * 2. 车机版开始导航后，KEY_TYPE=10001 引导广播每秒带出 endPOIName / endPOILatitude /
 *    endPOILongitude（GCJ-02 原始坐标）；
 * 3. 本协调器在这条广播流里「截获」新目的地，通过 URI Scheme
 *    （`qqmap://map/routeplan?type=drive&to=..&tocoord=lat,lon&referer=..`）把
 *    **同一个目的地**送进**腾讯地图**（虚拟屏 B），由特权服务定向到副屏启动。
 *
 * 2026-11-14：虚拟屏 B 里的应用从高德手机版换成了腾讯地图，本协调器的判定逻辑
 * 一行没改，只有下游的 URI 与包名变了。注意腾讯地图只有「路线规划页」入口，
 * 没有直达导航的 scheme，副屏上要再点一次「导航」才真正开始导航。
 *
 * 为什么不等 10040 的回包：车机版对 10040 没有「家/公司地址回执」的稳定协议，
 * 唯一可靠的目的地数据源就是导航起来之后的 10001 流（通常 1~3 秒内首条到达）。
 *
 * 触发判定（[DualNavCore]）要处理三种时序：
 * - 按下时**没有**活动导航 → 第一条有效目的地直接触发；
 * - 按下时正导航去别处（如正在去公司，按了回家）→ 等目的地**变成**回家才触发；
 * - 按下时已经在导航去同一个地方（已在回家路上又按回家）→ 目的地不变，
 *   靠 [SAME_DEST_FALLBACK_MS] 超时兜底触发（车机版重启导航到同一地点）。
 */
object DualNavigationCoordinator {
    private const val TAG = "DualNav"
    private const val PREFS = "amap2tesla_dual_nav"
    private const val KEY_ENABLED = "dual_navigation_enabled"

    /** 开关默认**开**：这是本功能的主形态，关掉才是例外。 */
    const val DEFAULT_ENABLED = true

    fun isEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    /** 核心判定逻辑（可单测，不碰 Android）。 */
    internal val core = DualNavCore()

    /**
     * 「回家/回公司」按下时布防。必须在发完 10040 广播**之后**调用，
     * 这样 baseline 记录的是旧导航的目的地，新目的地一来就能对上。
     */
    fun arm(context: Context, label: String) {
        if (!isEnabled(context)) {
            Log.i(TAG, "Dual navigation disabled; skip arm($label)")
            return
        }
        core.arm(label)
        Log.i(TAG, "Armed dual navigation ($label); waiting for destination from car navi")
    }

    /**
     * 每条 10001 引导广播都喂进来（坐标无效时也喂，用来刷新流的活跃时间）。
     * 命中触发条件时把目的地转投给腾讯地图副屏。
     */
    fun onGuideDestination(context: Context?, latitude: Double, longitude: Double, name: String) {
        val appContext = context?.applicationContext ?: return
        val fired = core.onDestination(latitude, longitude, name)
        if (fired == null) return
        Log.i(
            TAG,
            "Dual navigation fire: ${fired.label} -> ${fired.name} " +
                "(${fired.latitude}, ${fired.longitude})"
        )
        ProjectionService.startSecondaryNavigation(
            appContext,
            fired.latitude,
            fired.longitude,
            fired.name,
        )
    }

    /**
     * 车机版**当前正在导航**的目的地（GCJ-02）。
     *
     * 只在引导广播流还活着（[STREAM_FRESH_MS_FOR_RESUME] 内收到过 10001）时才返回：
     * 「全屏腾讯地图」切布局要把副屏改成折叠屏大屏尺寸，高德会按大屏重排，万一把导航
     * 丢了就用这个目的地再发一次 URI，腾讯地图会自动重新起导航。导航结束后不会因为
     * 还留着旧坐标而莫名其妙又起一次。
     */
    fun activeDestination(nowMs: Long = System.currentTimeMillis()): Triple<Double, Double, String>? {
        val latitude = core.lastDestLat
        val longitude = core.lastDestLon
        if (latitude == 0.0 && longitude == 0.0) return null
        if (nowMs - core.lastGuideAtMs > STREAM_FRESH_MS_FOR_RESUME) return null
        return Triple(latitude, longitude, core.lastDestName)
    }

    /** 补发导航的新鲜度窗口：比布防那 5 秒宽，覆盖「切布局 + 大屏重排」那几秒。 */
    internal const val STREAM_FRESH_MS_FOR_RESUME = 15_000L
}

/**
 * 纯逻辑状态机：布防 → 从引导流截获目的地 → 判定何时触发。
 *
 * 所有时间都由注入的 [nowMs] 提供，方便单测拨时钟。
 */
internal class DualNavCore(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    internal data class Pending(
        val label: String,
        val armedAtMs: Long,
        val baselineLat: Double?,
        val baselineLon: Double?,
        val baselineName: String,
    )

    internal data class FiredDestination(
        val label: String,
        val latitude: Double,
        val longitude: Double,
        val name: String,
    )

    internal var pending: Pending? = null
        private set

    /** 最近一次有效目的地（GCJ-02），同时是「广播流是否活跃」的依据。 */
    internal var lastDestLat: Double = 0.0
        private set
    internal var lastDestLon: Double = 0.0
        private set
    internal var lastDestName: String = ""
        private set
    internal var lastGuideAtMs: Long = 0L
        private set

    fun arm(label: String) {
        val now = nowMs()
        // 按下那一刻广播流是否还在跳（5 秒内有 10001）：
        // 在跳 → baseline = 当前目的地（等它变化）；
        // 不跳 → 没有活动导航（或刚结束），第一条有效目的地直接触发。
        val fresh = now - lastGuideAtMs <= STREAM_FRESH_MS
        pending = Pending(
            label = label,
            armedAtMs = now,
            baselineLat = if (fresh) lastDestLat else null,
            baselineLon = if (fresh) lastDestLon else null,
            baselineName = if (fresh) lastDestName else "",
        )
    }

    /** 返回触发的目的地；未触发返回 null。 */
    fun onDestination(latitude: Double, longitude: Double, name: String): FiredDestination? {
        val now = nowMs()
        val current = pending ?: run {
            // 没在等：只维护「流里最后一个目的地」供下次布防做 baseline。
            if (validCoordinates(latitude, longitude)) {
                lastDestLat = latitude
                lastDestLon = longitude
                lastDestName = name
                lastGuideAtMs = now
            }
            return null
        }

        if (!validCoordinates(latitude, longitude)) return null
        lastDestLat = latitude
        lastDestLon = longitude
        lastDestName = name
        lastGuideAtMs = now

        if (now - current.armedAtMs > EXPIRY_MS) {
            pending = null
            return null
        }

        val changedFromBaseline = current.baselineLat == null ||
            differsFromBaseline(current, latitude, longitude, name)
        val sameDestRestart = now - current.armedAtMs >= SAME_DEST_FALLBACK_MS
        if (!changedFromBaseline && !sameDestRestart) return null

        pending = null
        return FiredDestination(
            label = current.label,
            latitude = latitude,
            longitude = longitude,
            name = name,
        )
    }

    /** 丢弃布防（例如用户关掉开关 / 服务停止时）。 */
    fun disarm() {
        pending = null
    }

    private fun validCoordinates(latitude: Double, longitude: Double): Boolean =
        latitude != 0.0 && longitude != 0.0 &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0

    private fun differsFromBaseline(
        current: Pending,
        latitude: Double,
        longitude: Double,
        name: String,
    ): Boolean {
        if (name.isNotBlank() && current.baselineName.isNotBlank() && name != current.baselineName) {
            return true
        }
        // ~0.002° ≈ 200m：导航目的地不会漂移这么远，GPS 抖动更不可能。
        return kotlin.math.abs(latitude - (current.baselineLat ?: 0.0)) > COORD_EPSILON_DEG ||
            kotlin.math.abs(longitude - (current.baselineLon ?: 0.0)) > COORD_EPSILON_DEG
    }

    companion object {
        /** 布防时判断广播流是否活跃的窗口。 */
        internal const val STREAM_FRESH_MS = 5_000L

        /** 布防有效期：超过这个时间车机版还没出目的地就放弃（静默）。 */
        internal const val EXPIRY_MS = 25_000L

        /**
         * 同目的地重启的兜底触发时间：已在导航回家又按了一次回家，目的地
         * 永远不会「变化」，只能等超时。10 秒足够车机版重启完导航
         * （10040 → 重算路线 → 首条 10001），又不至于让用户等太久。
         */
        internal const val SAME_DEST_FALLBACK_MS = 10_000L

        internal const val COORD_EPSILON_DEG = 0.002
    }
}
