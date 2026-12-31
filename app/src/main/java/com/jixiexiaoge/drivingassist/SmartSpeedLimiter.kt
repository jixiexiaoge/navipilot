package com.jixiexiaoge.drivingassist

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlin.math.abs

data class SmartSpeedInput(
    val rawLimit: Int,
    val correctedLimit: Int,
    val roadType: Int?,
    val remainingDistanceMeters: Int,
    val tbtText: String,
    val currentOutputLimit: Int,
    val routeGeneration: Long = 0,
    val receivedAtMs: Long = System.currentTimeMillis(),
    val currentRoadMentionsRamp: Boolean = false,
    /**
     * 本帧的 [remainingDistanceMeters] 是否可用（2026-11-25）。
     *
     * `nTBTDist == 0` 在这套数据里已经**同时表示"到达"和"没有距离"**（见
     * `AmapBroadcastHandlers` 里到达/停车两处都写 0）。引导断流时若继续用 0 冒充，
     * `steppedLimit()` 会把"没有距离"当成"已经到匝道口"，一路钳到 60。
     *
     * 所以距离必须三态：真到口（valid=true & 0）/ 没有距离（valid=false）/ 有效距离。
     */
    val distanceValid: Boolean = true,
)

data class SmartSpeedOutput(
    val outputLimit: Int,
    val targetLimit: Int?,
    val transitionType: SmartSpeedTransitionType,
    val remainingDistanceMeters: Int,
    val reason: String,
)

enum class SmartSpeedTransitionType {
    None,
    RampProtection,
    MainlineToRamp,
}

/**
 * 高速/高架限速过渡，**只做两件事**：
 *
 * 1. **匝道 40 → 60**：高德在匝道上报 40 时不直接下发 40，改成匝道基准 60；
 * 2. **主路 → 匝道**：按剩余距离把限速逐档降 10，提前落到 60。
 *
 * 其余情况一律**直通**：导航报多少就下发多少，不做阶梯升速、不做曲率压制、
 * 不做「等主路限速稳定再分两段跳」。
 *
 * ## 为什么删掉汇入恢复
 *
 * 旧实现从匝道汇入主路后要走「确认主路限速 2s → 先到 100 → 1.5s 再到 120」，
 * 而且巡航控制器还要再套一层 `cruise + 10`。实车表现就是：明明已经进了 120 的
 * 主路，车端拿到的限速还是 60/90/100 一档档往上爬，十几秒都到不了真实限速。
 * 现在导航一旦报出主路限速，下一帧就原样下去。
 */
class SmartSpeedLimiter(
    context: Context,
    /**
     * 冻结窗口的计时基准：**单调时钟**，不是墙钟（2026-11-29）。
     *
     * 之前这个参数标了 `@Suppress("UNUSED_PARAMETER")`，`invalidSinceMs` 用的是
     * `input.receivedAtMs`（墙钟）。系统校时/NTP 一跳，`now - since` 可能瞬间变成几小时
     * （立刻放弃冻结，车在隧道里被放开到 120）或变成负数（永远不超时，卡在 60）。
     * 冻结窗口是"过了多久"，本质上就该用单调时间。
     */
    private val monotonicMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLISECOND },
) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("CarrotAmap", Context.MODE_PRIVATE)

    private var transition: RampTransition? = null
    private var routeGeneration: Long? = null
    /**
     * 本段「距离不可用」的起始**单调**时刻；[FREEZE_UNSET] = 当前距离有效。
     *
     * 只用于冻结超时：连续无效超过 [FREEZE_TIMEOUT_MS] 就放弃匝道降速，
     * 避免导航其实已结束（状态没更新）时把车永远卡在 60。
     *
     * 用哨兵而不是 0：`nanoTime()` 的原点是任意的（理论上可为负/极小），0 不是安全的"未开始"。
     */
    private var invalidSinceMono = FREEZE_UNSET
    /** 最近一次真正算出来的限速；巡航控制器用它当目标（40→60 之后车端应该拿 60）。 */
    private var lastPolicyLimit: Int? = null

    @Synchronized
    fun lastPolicyLimit(): Int? = lastPolicyLimit

    @Synchronized
    fun update(input: SmartSpeedInput): SmartSpeedOutput {
        prepareInput(input)
        val distance = input.remainingDistanceMeters
        val corrected = input.correctedLimit

        if (!prefs.getBoolean(KEY_ENABLED, true)) {
            clearTransition()
            return persist(corrected, corrected, SmartSpeedTransitionType.None, distance,
                "智能调速关闭，直接跟随导航限速")
        }
        if (corrected <= 0) {
            clearTransition()
            return persist(0, null, SmartSpeedTransitionType.None, distance, "无有效限速")
        }

        // ① 主路 → 匝道：唯一保留的阶梯调速。
        val exiting = exitTransition(input)
        if (exiting != null) {
            /*
             * 距离无效时**连过渡都不更新**：`transitionFor()` 会拿传入距离改写
             * `lastDistanceMeters`，而此刻的距离是上一帧的旧值，写进去会让"距离从 0 跳到 700"
             * 时误判成换了匝道、重建过渡，产生二次降速（报告"仍待核实 1"）。
             */
            val frozen = if (input.distanceValid) null else transition
            val active = frozen ?: transitionFor(input)
            val output = if (frozen != null) active.lastOutputLimit else steppedLimit(active, distance)
            Log.i(TAG, "🚦 下匝道降速: ${active.startLimit}->${active.targetLimit}, " +
                "dist=${distance}m, out=$output")
            return persist(
                output,
                active.targetLimit,
                exiting,
                distance,
                if (output > active.targetLimit) "下匝道阶梯降速（每档 ${STEP_KPH}km/h）"
                else "已降到匝道限速 ${active.targetLimit}km/h",
            )
        }

        // ② 匝道 40 → 60
        if (rampProtected(input)) {
            clearTransition()
            return persist(DEFAULT_RAMP_LIMIT, DEFAULT_RAMP_LIMIT,
                SmartSpeedTransitionType.RampProtection, distance,
                "匝道限速 ${REPORTED_RAMP_LIMIT}→$DEFAULT_RAMP_LIMIT")
        }

        // ③ 直通：导航显示多少就下发多少。
        clearTransition()
        return persist(corrected, corrected, SmartSpeedTransitionType.None, distance,
            "跟随导航限速 $corrected km/h")
    }

    private fun prepareInput(input: SmartSpeedInput) {
        if (routeGeneration != input.routeGeneration) {
            clearTransition()
        }
        routeGeneration = input.routeGeneration
    }

    /**
     * 是否处于「主路 → 匝道」降速段。
     *
     * 一旦开始就**必须走完**：不能因为播报文本里「出口」两个字消失就跳回主路限速，
     * 那样车会在匝道口突然加速。只有剩余距离反弹（换到下一段）才重置。
     *
     * ## 距离无效时的冻结（2026-11-25 修 bug）
     *
     * 引导断流（隧道/高架下/匝道口，正是 GNSS 最容易丢的地方）时调用方会传
     * `distanceValid=false`。此时**既不能推进档位、也不能新建过渡**：
     * - 已有过渡：冻结在 [RampTransition.lastOutputLimit]，等数据回来继续走；
     * - 无过渡：返回 null（没有"还有多远到匝道"这个前提，就不该开始降速）。
     *
     * 但冻结**必须有上限**：若导航其实已经结束而状态没更新，无限冻结会把车永远卡在 60。
     * 连续无效超过 [FREEZE_TIMEOUT_MS] 就清过渡、直通导航限速。
     */
    private fun exitTransition(input: SmartSpeedInput): SmartSpeedTransitionType? {
        if (!prefs.getBoolean(KEY_DECEL_TO_RAMP, true)) {
            clearTransition()
            return null
        }
        if (!input.distanceValid) {
            val active = transition ?: return null
            val nowMono = monotonicMs()
            if (invalidSinceMono == FREEZE_UNSET) invalidSinceMono = nowMono
            if (nowMono - invalidSinceMono >= FREEZE_TIMEOUT_MS) {
                Log.w(TAG, "🚦 距离连续 ${FREEZE_TIMEOUT_MS}ms 不可用，放弃匝道降速，直通导航限速")
                clearTransition()
                invalidSinceMono = FREEZE_UNSET
                return null
            }
            Log.i(TAG, "🚦 距离不可用，冻结匝道降速在 ${active.lastOutputLimit}km/h")
            return SmartSpeedTransitionType.MainlineToRamp
        }
        invalidSinceMono = FREEZE_UNSET
        val active = transition
        if (active != null &&
            input.remainingDistanceMeters <= active.lastDistanceMeters + TRANSITION_RESET_DISTANCE_METERS
        ) {
            return SmartSpeedTransitionType.MainlineToRamp
        }
        if (!isHighwayLike(input)) return null
        if (!containsAny(input.tbtText, RAMP_EXIT_KEYWORDS)) return null
        if (currentLimit(input) <= DEFAULT_RAMP_LIMIT) return null
        return SmartSpeedTransitionType.MainlineToRamp
    }

    /**
     * 匝道 40 → 60。
     *
     * 高德在匝道上普遍报 40，直接下发会让车在匝道里爬得很慢；但城市道路的 40
     * 绝不能抬成 60，所以必须有「在快速路上」或「道路/播报里明确出现匝道」的证据。
     */
    private fun rampProtected(input: SmartSpeedInput): Boolean {
        if (!prefs.getBoolean(KEY_RAMP_PROTECTION, true)) return false
        if (input.rawLimit != REPORTED_RAMP_LIMIT) return false
        return isHighwayLike(input) ||
            input.currentRoadMentionsRamp ||
            containsAny(input.tbtText, RAMP_KEYWORDS)
    }

    private fun transitionFor(input: SmartSpeedInput): RampTransition {
        val target = DEFAULT_RAMP_LIMIT
        val existing = transition
        val start = currentLimit(input).coerceAtLeast(target)
        if (existing == null ||
            existing.type != SmartSpeedTransitionType.MainlineToRamp ||
            existing.targetLimit != target ||
            input.remainingDistanceMeters > existing.lastDistanceMeters + TRANSITION_RESET_DISTANCE_METERS
        ) {
            return RampTransition(
                type = SmartSpeedTransitionType.MainlineToRamp,
                startLimit = start,
                targetLimit = target,
                initialDistanceMeters = input.remainingDistanceMeters,
            ).also { transition = it }
        }
        existing.lastDistanceMeters = input.remainingDistanceMeters
        return existing
    }

    /**
     * 按剩余距离分配档位，一次只降一档（[STEP_KPH]）。
     *
     * 距离从 800m 走到 0 的过程里均分所需档数；首次发现时已经不足 800m 就按实际
     * 距离重新分配，保证到匝道口刚好落到 60。
     */
    private fun steppedLimit(active: RampTransition, remainingDistanceMeters: Int): Int {
        val transitionDistance = minOf(
            TRANSITION_START_DISTANCE_METERS,
            active.initialDistanceMeters.coerceAtLeast(0),
        )
        val requiredSteps =
            ((abs(active.startLimit - active.targetLimit) + STEP_KPH - 1) / STEP_KPH).coerceAtLeast(1)
        if (remainingDistanceMeters > transitionDistance) return active.lastOutputLimit
        val distanceCovered = (transitionDistance - remainingDistanceMeters)
            .coerceIn(0, transitionDistance)
        val scheduledSteps = if (transitionDistance == 0) requiredSteps else {
            (distanceCovered.toLong() * requiredSteps / transitionDistance).toInt()
        }
        // 出口减速从边界就开始，到匝道口刚好到位，所以多给一档。
        val steps = (scheduledSteps + 1).coerceAtMost(requiredSteps)
        val next = (active.startLimit - steps * STEP_KPH)
            .coerceAtLeast(active.targetLimit)
            .coerceAtMost(active.lastOutputLimit)
            .coerceAtLeast(active.lastOutputLimit - STEP_KPH)
        active.lastOutputLimit = next
        return next
    }

    private fun isHighwayLike(input: SmartSpeedInput): Boolean = input.roadType in HIGHWAY_ROAD_TYPES

    private fun containsAny(text: String, keywords: List<String>): Boolean = keywords.any(text::contains)

    private fun currentLimit(input: SmartSpeedInput): Int =
        input.currentOutputLimit.takeIf { it > 0 } ?: input.correctedLimit

    private fun clearTransition() {
        transition = null
    }

    @Synchronized
    fun reset() {
        clearTransition()
        routeGeneration = null
        lastPolicyLimit = null
    }

    private data class RampTransition(
        val type: SmartSpeedTransitionType,
        val startLimit: Int,
        val targetLimit: Int,
        val initialDistanceMeters: Int,
        var lastDistanceMeters: Int = initialDistanceMeters,
        var lastOutputLimit: Int = startLimit,
    )

    private fun persist(
        outputLimit: Int,
        targetLimit: Int?,
        type: SmartSpeedTransitionType,
        remainingDistance: Int,
        reason: String,
    ): SmartSpeedOutput {
        lastPolicyLimit = outputLimit
        prefs.edit()
            .putInt(KEY_LAST_OUTPUT, outputLimit)
            .putInt(KEY_LAST_TARGET, targetLimit ?: 0)
            .putString(KEY_LAST_TYPE, type.name)
            .putInt(KEY_LAST_DISTANCE, remainingDistance)
            .putString(KEY_LAST_REASON, reason)
            .apply()

        return SmartSpeedOutput(outputLimit, targetLimit, type, remainingDistance, reason)
    }

    companion object {
        private const val TAG = "SmartSpeedLimiter"
        const val KEY_ENABLED = "smart_speed_enabled"
        const val KEY_RAMP_PROTECTION = "smart_speed_ramp_protection"
        const val KEY_DECEL_TO_RAMP = "smart_speed_decel_ramp"
        const val KEY_LAST_OUTPUT = "smart_speed_last_output"
        const val KEY_LAST_TARGET = "smart_speed_last_target"
        const val KEY_LAST_TYPE = "smart_speed_last_type"
        const val KEY_LAST_DISTANCE = "smart_speed_last_distance"
        const val KEY_LAST_REASON = "smart_speed_last_reason"

        /** 匝道基准限速：高德报 40 时下发这个值。 */
        const val DEFAULT_RAMP_LIMIT = 60
        /** 高德在匝道上的典型限速。 */
        const val REPORTED_RAMP_LIMIT = 40

        const val TRANSITION_START_DISTANCE_METERS = 800
        const val STEP_KPH = 10
        private const val TRANSITION_RESET_DISTANCE_METERS = 100

        /**
         * 距离不可用时允许冻结匝道降速的时长。
         *
         * 隧道/高架下断流十几秒是常态，太短会频繁放弃；太长又会在"导航其实结束了
         * 但状态没更新"时把车卡在 60。15 秒覆盖绝大多数隧道间隙。
         */
        private const val FREEZE_TIMEOUT_MS = 15_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000
        /** 单调时钟"尚未开始冻结"的哨兵：`nanoTime()` 的原点任意，0 不安全。 */
        internal const val FREEZE_UNSET = Long.MIN_VALUE

        private val HIGHWAY_ROAD_TYPES = setOf(0, 6)
        private val RAMP_EXIT_KEYWORDS =
            listOf("下匝道", "进入匝道", "靠右下匝道", "驶出高速", "驶出快速路", "高速出口", "出口", "收费站")
        private val RAMP_KEYWORDS = listOf("匝道", "进入高速", "驶入高速", "进入主路", "汇入主路", "高速入口")
    }
}
