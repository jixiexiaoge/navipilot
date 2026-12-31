package com.jixiexiaoge.drivingassist.navigation

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 车道定位器：判断「车现在在第几条车道」。
 *
 * ## 参照尺寸必须是实测的
 *
 * 最早的做法是 `左侧路沿距离 / 2.5m` 取整——它把车道宽当常量 2.5m。
 * 实际城市 2.8~3.5m、高速 3.5~3.75m，于是一条 4 车道、左侧路沿 10m 的路会被
 * 算成「左边 4 条道、自己在第 5 条」，变道方向与「还差几次」全错。
 *
 * 中间版本改成「总路宽 ÷ 高德车道数」，仍然不对：openpilot 只给 4 条车道线
 * （自车左右各 2 条），`laneLines[0]/[3]` 是**模型可见的最外线**，不是真正的路沿；
 * 拿它当全路总宽再去除以高德的全路车道数，等于把 2 条道的宽度摊给 4 条道。
 *
 * 唯一正确的尺子是 [LaneReference.egoWidthM] —— 自车左右两条**内线**的间距
 * （`y(右内线) − y(左内线)`，model 的 y 轴右正）。同一帧、同一纵向距离处量出来的
 * 当前车道宽度，任何常数都不如它准，而且它天然吸收「这段路 3.75m、下一段 3.2m」的变化。
 *
 * 相邻车道同样实测（[LaneReference.leftWidthM] / [LaneReference.rightWidthM]
 * = 外线与内线的差值），所以左右不等宽时也能逐条累加，不是按同一个宽度硬乘。
 *
 * ## 计数方式
 *
 * ```
 * 一侧车道数 = 1 + round((外线距离 − 本车道宽/2 − 该侧相邻车道宽) / 本车道宽)
 * 当前车道   = 左侧车道数 + 1                    （从最左数起，1-based）
 * ```
 *
 * 左右两侧各算一次；高德给了总车道数时，再从右侧反推 `总车道数 − 右侧车道数`
 * 做交叉校验，两侧一致才给高置信度。
 *
 * ## 尺子的可信度分层
 *
 * | 来源 | 系数 | 说明 |
 * | --- | --- | --- |
 * | 本车道实测 | 1.0 | 内线概率/标准差达标 |
 * | 本车道实测（宽松） | 0.9 | 内线概率一般，仍远好于常数 |
 * | 相邻车道实测 | 0.75 | 本车道两条内线都缺失时借用 |
 * | 总宽 ÷ 高德车道数 | 0.35 | 最后兜底，低于门控不会拿去变道 |
 *
 * 一层都取不到就报 `lane = 0`（未知），**绝不退回常数**——
 * 用错尺子算出的车道号，比「不知道自己是第几道」危险得多。
 */
object LaneLocalizer {

    /**
     * 定位用的实测几何，由 `data` 层从 `modelV2` 量出来。
     *
     * 这里刻意不接受「路沿距离 / 车道数」这类间接量：定位器只认实测宽度，
     * 换算的责任交给产出方，避免同一套假设在两层里各写一遍。
     */
    data class LaneReference(
        /** 本车道实测宽度（米）= 右内线 − 左内线；null = 量不出来 */
        val egoWidthM: Float? = null,
        /** 实测值是否通过了严格要求（内线概率 ≥0.7、标准差 ≤0.3） */
        val egoWidthTrusted: Boolean = true,
        /** 左侧相邻车道实测宽度（米） */
        val leftWidthM: Float? = null,
        /** 右侧相邻车道实测宽度（米） */
        val rightWidthM: Float? = null,
        /** 自车中心 → 左侧最外车道线的横向距离（米，正数；0 = 该侧没有线） */
        val leftOuterDistanceM: Float = 0f,
        /** 自车中心 → 右侧最外侧车道线的横向距离（米，正数；0 = 该侧没有线） */
        val rightOuterDistanceM: Float = 0f,
    )

    /** 尺子来源：决定置信度，也直接显示给用户看 */
    enum class WidthSource(val label: String) {
        MEASURED("实测本车道"),
        MEASURED_RELAXED("实测本车道(宽松)"),
        NEIGHBOR("借用相邻车道"),
        SPAN("总宽反解"),
        NONE("不可测"),
    }

    data class Input(
        val reference: LaneReference = LaneReference(),
        /** 高德给的车道数：只用来从另一侧反推 + 夹取，**不做除数** */
        val totalLanes: Int = 0,
        /** `[左外侧线, 左内边界, 右内边界, 右外侧线]` 的存在概率 */
        val laneLineProbs: List<Float> = emptyList(),
    )

    data class Result(
        /** 1-based 从左数；`0` = 定位不可用 */
        val lane: Int = 0,
        val totalLanes: Int = 0,
        /** 实际使用的车道宽（米），供滞回与 UI 显示 */
        val laneWidthM: Float = 0f,
        val lanesToLeft: Int = 0,
        val lanesToRight: Int = 0,
        /** 0..1，低于 [Config.minConfidence] 时调用方不应据此变道 */
        val confidence: Float = 0f,
        val source: WidthSource = WidthSource.NONE,
        val reason: String = "",
    )

    data class Config(
        /** 本车道宽合理区间（米）：超出即认为两条内线不在同一车道 */
        val minLaneWidthM: Float = 2.5f,
        val maxLaneWidthM: Float = 4.5f,
        /** 相邻车道宽合理区间（米）：窄于 2.0 是压线误判，宽于 5.0 通常是路肩/匝道口 */
        val minNeighborWidthM: Float = 2.0f,
        val maxNeighborWidthM: Float = 5.0f,
        /** 一侧最多数出几条道：模型只给 4 条线，每侧最多 2 条，留 1 条余量 */
        val maxLanesEachSide: Int = 3,
        /** 高德车道数的合理上限 */
        val maxTotalLanes: Int = 8,
        /** 自车两条内线的概率低于此值就降置信度 */
        val minInnerLineProb: Float = 0.6f,
        /** 低于这个置信度就不要拿去变道 */
        val minConfidence: Float = 0.5f,
        /** 边界滞回带：离车道边界不足这个比例的车道宽时保持上一拍结果 */
        val hysteresisRatio: Float = 0.18f,
    )

    /** 无状态定位：给定一帧实测几何算出车道号，不做滞回。适合单测与离线回放。 */
    @Suppress("ReturnCount")
    fun locate(input: Input, config: Config = Config()): Result {
        val ref = input.reference
        val width = resolveWidth(ref, input.totalLanes, config)
            ?: return Result(
                source = WidthSource.NONE,
                reason = "本车道宽不可测（内线与相邻车道都没有可用实测）",
            )

        val declared = input.totalLanes.takeIf { it in 1..config.maxTotalLanes }
        val lanesLeft = countOutward(ref.leftOuterDistanceM, width.valueM, ref.leftWidthM, config)
        val lanesRight = countOutward(ref.rightOuterDistanceM, width.valueM, ref.rightWidthM, config)
        val hasLeft = ref.leftOuterDistanceM > 0f
        val hasRight = ref.rightOuterDistanceM > 0f
        val geometricTotal = (lanesLeft + lanesRight + 1).coerceIn(1, config.maxTotalLanes)
        val totalLanes = declared ?: geometricTotal

        var confidence = width.confidence
        val notes = mutableListOf("${width.source.label} ${"%.2f".format(width.valueM)}m")

        val fromLeft = if (hasLeft) lanesLeft + 1 else null
        val fromRight = if (hasRight) totalLanes - lanesRight else null

        var lane = when {
            fromLeft != null && fromRight != null -> {
                val gap = abs(fromLeft - fromRight)
                if (gap <= 1) {
                    if (gap == 1) {
                        confidence *= 0.8f
                        notes += "左右推算差 1 道（左 $fromLeft / 右 $fromRight）"
                    }
                    fromLeft
                } else {
                    // 差 2 道以上说明某一侧数错了（常见于外线把匝道/导流线当成车道线）
                    confidence *= 0.4f
                    notes += "左右矛盾（左 $fromLeft / 右 $fromRight）"
                    fromLeft
                }
            }
            // 左侧没有外线：只能从右边反推，仍然不用常数
            fromRight != null -> {
                notes += "左侧无外线，由右侧反推"
                fromRight
            }
            fromLeft != null -> fromLeft
            // 两侧都没有外线：只有单车道时才能确定位置
            totalLanes <= 1 -> 1
            else -> 0
        }

        if (lane <= 0) {
            return Result(
                lane = 0,
                totalLanes = totalLanes,
                laneWidthM = width.valueM,
                lanesToLeft = lanesLeft,
                lanesToRight = lanesRight,
                confidence = 0f,
                source = width.source,
                reason = (notes + "两侧都没有外线，无法定位").joinToString("；"),
            )
        }

        if (declared != null) {
            if (lane > declared) {
                confidence *= 0.5f
                notes += "算出第 $lane 道但高德只有 $declared 道"
                lane = declared
            }
            if (geometricTotal > declared) {
                confidence *= 0.7f
                notes += "视觉可见 $geometricTotal 道，多于高德 $declared 道"
            }
            if (geometricTotal < declared) {
                // 模型只输出 4 条线，宽路上看不到全部车道：绝对序号可能整体偏一侧。
                // 结论仍然给（演练阶段要能看），但降置信度让调用方知道它没那么硬。
                confidence *= 0.6f
                notes += "视觉可见 $geometricTotal 道，少于高德 $declared 道（可能有未识别车道）"
            }
        }

        // 内线概率：宽松实测路径下这是唯一的软校验
        val leftInner = input.laneLineProbs.getOrNull(1)
        val rightInner = input.laneLineProbs.getOrNull(2)
        if (leftInner != null && rightInner != null && minOf(leftInner, rightInner) < config.minInnerLineProb) {
            confidence *= 0.6f
            notes += "自车车道线概率偏低"
        }

        return Result(
            lane = lane,
            totalLanes = totalLanes,
            laneWidthM = width.valueM,
            lanesToLeft = lanesLeft,
            lanesToRight = lanesRight,
            confidence = confidence.coerceIn(0f, 1f),
            source = width.source,
            reason = notes.joinToString("；"),
        )
    }

    private data class Width(val valueM: Float, val source: WidthSource, val confidence: Float)

    /** 按「实测本车道 → 相邻车道实测 → 总宽反解」的顺序取尺子，取不到就 null */
    private fun resolveWidth(
        ref: LaneReference,
        totalLanes: Int,
        config: Config,
    ): Width? {
        ref.egoWidthM?.takeIf { it in config.minLaneWidthM..config.maxLaneWidthM }?.let { measured ->
            return if (ref.egoWidthTrusted) {
                Width(measured, WidthSource.MEASURED, 1f)
            } else {
                Width(measured, WidthSource.MEASURED_RELAXED, 0.9f)
            }
        }
        // 借用相邻车道当尺子时，要求它自己也得落在**本车道宽**的合理区间里：
        // 4.8m 那种宽度的「相邻车道」多半是路肩或识别错误，拿来当尺子会整段算错。
        val neighbors = listOfNotNull(ref.leftWidthM, ref.rightWidthM)
            .filter { it in config.minLaneWidthM..config.maxLaneWidthM }
        if (neighbors.isNotEmpty()) {
            return Width(neighbors.average().toFloat(), WidthSource.NEIGHBOR, 0.75f)
        }
        val declared = totalLanes.takeIf { it in 1..config.maxTotalLanes } ?: return null
        val span = ref.leftOuterDistanceM + ref.rightOuterDistanceM
        if (span <= 0f) return null
        return (span / declared)
            .takeIf { it in config.minLaneWidthM..config.maxLaneWidthM }
            ?.let { Width(it, WidthSource.SPAN, 0.35f) }
    }

    /**
     * 一侧有多少条车道。
     *
     * `distance` 是自车中心到该侧最外线的距离，先扣掉半个本车道（车在自己的道中心），
     * 剩下的 `available` 才是「这条线之外的真实空间」：
     *
     * - `available` 连一条最窄车道（[Config.minNeighborWidthM]）都不够 → 那条线是
     *   **本车道的边线/路肩线**，该侧没有车道，返回 0；
     * - 否则 `1 + round((available − 相邻车道宽) / 本车道宽)`。
     *
     * 旧实现在 `available < 半个车道宽` 时仍然 `return 1`，等于把 1~2m 的硬路肩
     * 当成一条完整车道 —— 这就是「左侧实线、左侧没有车道，却还要向左变道超车」的根因。
     */
    private fun countOutward(distance: Float, width: Float, neighbor: Float?, config: Config): Int {
        if (distance <= 0f) return 0
        val available = distance - width / 2f
        if (available < config.minNeighborWidthM) return 0
        val nearest = neighbor?.takeIf { it in config.minNeighborWidthM..config.maxNeighborWidthM } ?: width
        return (1 + ((available - nearest) / width).roundToInt())
            .coerceIn(1, config.maxLanesEachSide)
    }

    /**
     * 带滞回的连续定位。
     *
     * 只在「上一拍结果可信」且「本拍位置离车道边界太近」时沿用上一拍，避免跨线抖动。
     * 一旦本拍置信度跌破门限，就接受新值并清空历史——宁可从零开始，也不拿旧值硬撑。
     */
    class Tracker(private val config: Config = Config()) {

        private var lastLane: Int = 0
        private var lastConfidence: Float = 0f

        fun locate(input: Input): Result {
            val fresh = locate(input, config)
            if (fresh.lane == 0 || fresh.confidence < config.minConfidence) {
                lastLane = fresh.lane
                lastConfidence = fresh.confidence
                return fresh
            }
            if (lastLane <= 0 || lastLane == fresh.lane) {
                lastLane = fresh.lane
                lastConfidence = fresh.confidence
                return fresh
            }
            // 没有左侧外线时无法判断「离左边边界多近」，不能滞回：
            // 那种情况下的车道号是从右侧反推的，只有真的跨过右侧一条道才会变，应当直接采信。
            if (input.reference.leftOuterDistanceM <= 0f) {
                lastLane = fresh.lane
                lastConfidence = fresh.confidence
                return fresh
            }
            // 与上一拍不同：算一下离边界有多近。若在滞回带内，保持上一拍。
            val band = fresh.laneWidthM * config.hysteresisRatio
            val distanceInto = input.reference.leftOuterDistanceM - fresh.lanesToLeft * fresh.laneWidthM
            val nearBoundary = distanceInto < band || distanceInto > fresh.laneWidthM - band
            if (nearBoundary) {
                return fresh.copy(
                    lane = lastLane,
                    confidence = (fresh.confidence * 0.8f).coerceIn(0f, 1f),
                    reason = fresh.reason + "；跨线滞回保持第 $lastLane 道",
                )
            }
            lastLane = fresh.lane
            lastConfidence = fresh.confidence
            return fresh
        }

        fun reset() {
            lastLane = 0
            lastConfidence = 0f
        }

        val currentLane: Int get() = lastLane
        val currentConfidence: Float get() = lastConfidence
    }
}
