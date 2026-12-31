package com.jixiexiaoge.drivingassist.data

import com.jixiexiaoge.drivingassist.navigation.LaneLocalizer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 车道线类型，来自 `carState.leftLaneLine` / `rightLaneLine`。
 *
 * ⚠️ 这个字段历史上被误读过，代价是「压着实线变道」。**权威定义是车端 capnp**：
 *
 * `opendbc/car/car.capnp:260`
 * ```
 * leftLaneLine @74 : Int16;
 * # -1: no lane, 0: dashed, 1: solid, +10: white, +20: yellow, +30: blue, ex) 21: solid yellow
 * ```
 * 也就是说编码是 **颜色(十位) + 线型(个位)**，个位只有三种：
 * ```
 * 个位 0 → 虚线      （0 无颜色 / 10 白 / 20 黄 / 30 蓝）
 * 个位 1 → 实线      （1 / 11 / 21 / 31）
 * 个位 4 → 双线      （14 / 24 / 34）
 * ```
 * 车端 UI 就是这么解的（`ui/onroad/model_renderer.py:928`）：
 * `is_dashed = code >= 0 and code % 10 == 0`。
 *
 * **视觉（xiaoge ONNX）写入的也是这套编码**：
 * `xiaoge/lane_inference.py: class_to_type()` 把分类结果转成
 * `1 = Solid / 0 = Dashed`，再由 `xiaoge_vision.merge_xiaoge_lane_type()`
 * 拼成 `color + type` 写回 `leftLaneLine` —— 与 capnp 的个位语义完全一致，
 * 所以这里**不需要也不应该**再区分「ONNX 分类族」。
 *
 * 曾经的错误：把 0~9 当成另一种「ONNX class_id 族」（0 实线 / 1 虚线）去解，
 * 于是「无颜色 + 视觉虚线(0)」被判成实线（该超不超），
 * 「无颜色 + 视觉实线(1)」被判成虚线（**压着实线变道**）。现已统一按 `% 10` 解码。
 */
enum class LaneMarking {
    /** 虚线：可以跨越 */
    Dashed,

    /** 单实线：禁止跨越 */
    Solid,

    /** 双线（含双实线）：禁止跨越 */
    Double,

    /** 车辆未提供分类（code < 0 或字段缺失），不能当作实线也不能当作虚线 */
    Unknown,
    ;

    /** 是否允许跨越这条线 */
    val crossable: Boolean get() = this == Dashed

    val labelZh: String
        get() = when (this) {
            Dashed -> "虚线"
            Solid -> "实线"
            Double -> "双线"
            Unknown -> "未分类"
        }
}

/** 把 `leftLaneLine` / `rightLaneLine` 的原始码翻译成 [LaneMarking]（编码见枚举注释）。 */
fun laneMarkingOf(code: Int?): LaneMarking {
    if (code == null || code < 0) return LaneMarking.Unknown
    // capnp 只定义 0~39（三种颜色 × 三种线型）。超出范围的值当作未分类，
    // 而不是让「个位碰巧是 0」的垃圾值变成「虚线」。
    if (code > 39) return LaneMarking.Unknown
    return when (code % 10) {
        0 -> LaneMarking.Dashed
        4 -> LaneMarking.Double
        // 1 实线；5..9 是车端私有细分，渲染器同样按实线画，这里保守跟随
        else -> LaneMarking.Solid
    }
}

/** 道路弯曲方向（模型坐标系 y 正方向为右）。 */
enum class TurnDirection { Left, Right, Straight }

/**
 * 道路曲率。三个量互相校验，全部可空 —— 拿不到就是 null，不用 0 冒充「直道」。
 *
 * @param curvaturePerM 有符号曲率（1/m），正值 = 向右弯
 * @param radiusM 曲率半径（m，绝对值）
 * @param lateralAccelMps2 维持该曲率所需的侧向加速度 `v²·|k|`（m/s²）
 */
data class RoadCurve(
    val curvaturePerM: Float? = null,
    val radiusM: Float? = null,
    val lateralAccelMps2: Float? = null,
    val direction: TurnDirection = TurnDirection.Straight,
) {
    val known: Boolean get() = curvaturePerM != null

    companion object {
        val UNKNOWN = RoadCurve()
    }
}

/**
 * 自动变道时与**道路形状**和**车道线类型**相关的上下文。
 *
 * 这两个约束在原来的实现里是缺的：曲率因为 compact 不提供 `modelV2.curvature` 被整条跳过，
 * 实线/虚线从来没读过 `carState.leftLaneLine`。高速上这两件事恰恰是硬约束。
 */
data class OvertakeRoadContext(
    val leftMarking: LaneMarking = LaneMarking.Unknown,
    val rightMarking: LaneMarking = LaneMarking.Unknown,
    val curve: RoadCurve = RoadCurve.UNKNOWN,
    /**
     * 该侧还有几条**可行驶**车道；`null` = 测不出来（**不是**「0 条」）。
     *
     * 这里不能用「最外线距离 > 2.5m」那种判断：最左车道 + 1~2m 硬路肩时，
     * 最外线距离正好落在 2.5~3.8m，会把路肩当成一条完整车道，于是出现
     * 「左侧实线、左侧没有车道，却播报向左变道超车」。
     * 现在用实测车道宽折算，算法与 `LaneLocalizer.countOutward` 同一套。
     */
    val lanesToLeft: Int? = null,
    val lanesToRight: Int? = null,
    /** 当前车道（1-based，从左数）；0 = 未知 */
    val currentLane: Int = 0,
    /** 几何可见的总车道数；0 = 未知 */
    val totalLanes: Int = 0,
    /** 定位实际使用的车道宽（米），用于显示与诊断 */
    val laneWidthM: Float? = null,
    /**
     * 左侧**相邻车道**的实测宽度（米）；`null` = 量不出来（**不是**「很宽」）。
     *
     * 来源是 `modelV2.laneLines` 在第 0/1 条线上的横向差分（见 `laneReference()`），
     * 与 `lanesToLeft` 同一把尺子。窄车道（< 3.0m）通常是匝道、应急车道、收费站通道，
     * 或者旁边根本不是行车道 —— 这种地方不能作为超车目标。
     */
    val leftLaneWidthM: Float? = null,
    /** 右侧相邻车道实测宽度（米）；`null` = 量不出来 */
    val rightLaneWidthM: Float? = null,
    /**
     * 左内线在前视 5m 处的横向坐标（米，model 的 y 轴右正，所以车道居中时约 −1.75）。
     *
     * 用来给「变道是否真的完成」做第二个判据：`currentLane` 依赖车道定位，
     * 车道线差的路段恒为 0，此时只能靠横向位移判断有没有跨过一条道。
     */
    val leftInnerLatM: Float? = null,
    /** 线型原始码，仅用于状态卡/日志诊断「车端到底给的是哪一族编码」 */
    val leftMarkingCode: Int? = null,
    val rightMarkingCode: Int? = null,
) {
    companion object {
        val UNKNOWN = OvertakeRoadContext()
    }
}

/**
 * 变道可行性里与道路形状/线型相关的判据。
 *
 * 阈值都属于**保守**取向：宁可少变一次，也不要在弯道里或压着实线变道。
 */
object LaneChangeGuard {
    /** 曲率上限 0.004 1/m ≈ 半径 250m。比这更急的弯不再请求变道。 */
    const val MAX_CURVATURE_PER_M = 0.004f

    /** 侧向加速度上限 2.5 m/s² ≈ 0.25g。超过说明弯道本身已经吃掉大部分抓地力。 */
    const val MAX_LATERAL_ACCEL = 2.5f

    /** 往**弯道外侧**变道时额外收紧到 1.2 m/s²。 */
    const val OUTER_SIDE_LATERAL_ACCEL = 1.2f

    /** 曲率拟合的合理性上限：超过 0.05（半径 < 20m）认为是噪声，直接判为不可知。 */
    const val CURVATURE_SANITY_LIMIT = 0.05f

    /**
     * @param side 变道方向
     * @param marking 该方向要跨越的那条车道线（左变道看左内线、右变道看右内线）
     * @param requireDashed true = 只接受**明确判定为虚线**；false = 未知线型也放行
     * @return null 表示通过；否则返回中文阻止原因
     */
    fun rejectReason(
        side: TurnDirection,
        marking: LaneMarking,
        curve: RoadCurve,
        requireDashed: Boolean = false,
    ): String? {
        val sideText = if (side == TurnDirection.Left) "左侧" else "右侧"

        // 1. 线型：实线/双线一律不允许。
        if (marking == LaneMarking.Solid || marking == LaneMarking.Double) {
            return "$sideText${marking.labelZh}，禁止变道"
        }

        // 2. 线型未分类。
        //    `leftLaneLine` 由两条来源合并：车型 CAN 的颜色位 + 车端视觉（`xiaoge` lane.onnx）
        //    的线型位，车端 `merge_xiaoge_lane_type()` 把两者拼成 `color*10 + type`，
        //    type 的 0/1 与 capnp 个位语义一致（0 虚线 / 1 实线），详见 [laneMarkingOf]。
        //    视觉没跑、车型也没给时该位保持 -1（或旧值被冻住），此时：
        //    - requireDashed（所有会真实下发变道的模式都置 true）→ 拒绝。Unknown 意味着
        //      「不知道是不是实线」，在这上面发起变道就是赌；宁可少变一次；
        //    - requireDashed = false（仅供只读展示/复盘）→ 放行。
        if (requireDashed && marking == LaneMarking.Unknown) {
            return "${sideText}线型未识别（车端未给出实/虚线分类），不发起变道"
        }

        // 3. 曲率：先看半径，再看侧向加速度。两者任一超限都拒。
        val k = curve.curvaturePerM
        if (k != null) {
            val magnitude = abs(k)
            if (magnitude >= MAX_CURVATURE_PER_M) {
                val radius = (1f / magnitude).roundToInt()
                return "弯道过急 (R≈${radius}m)"
            }
            val accel = curve.lateralAccelMps2
            if (accel != null && accel >= MAX_LATERAL_ACCEL) {
                return "弯道侧向加速度过大 (${"%.1f".format(accel)} m/s²)"
            }
            // 4. 同向弯 = 往弯道外侧变道（右弯 + 右变道），半径更小时更危险
            if (curve.direction == side && accel != null && accel >= OUTER_SIDE_LATERAL_ACCEL) {
                return "向弯道外侧变道 (${"%.1f".format(accel)} m/s²)"
            }
        }
        return null
    }
}

/**
 * 从 7000 compact 遥测里取道路上下文（车道线类型 + 曲率）。
 *
 * 曲率优先用**模型车道线拟合**（自车车道中心线），失败才回退到 `controlsState.curvature`。
 * 用模型几何而不是控制量，是因为变道时 `controlsState.curvature` 会包含变道本身的转向，
 * 拿它当「道路曲率」会自我否定。
 */
fun CompactTelemetry.toRoadContext(): OvertakeRoadContext {
    val car = fresh("carState")?.frame?.values
    val model = fresh("modelV2")?.frame?.values
    val vEgo = (car?.get("vEgo") as? Number)?.toFloat()?.takeIf { it.isFinite() && it >= 0f }

    val marking = { key: String ->
        (car?.get(key) as? Number)?.let { laneMarkingOf(it.toInt()) } ?: LaneMarking.Unknown
    }
    val markingCode = { key: String ->
        (car?.get(key) as? Number)?.toInt()
    }

    val lines = model?.get("laneLines") as? List<*>
    val probs = (model?.get("laneLineProbs") as? List<*>)?.mapNotNull { (it as? Number)?.toFloat() }
    val geometric = curvatureFromCenterline(
        leftLine = lines?.getOrNull(1),
        rightLine = lines?.getOrNull(2),
    )
    val fallback = (fresh("controlsState")?.frame?.values?.get("curvature") as? Number)
        ?.toFloat()?.takeIf { it.isFinite() && abs(it) in 0.0001f..LaneChangeGuard.CURVATURE_SANITY_LIMIT }

    val k = geometric ?: fallback
    val curve = if (k == null) {
        RoadCurve.UNKNOWN
    } else {
        RoadCurve(
            curvaturePerM = k,
            radiusM = (1f / abs(k)).takeIf { abs(k) > 0f },
            lateralAccelMps2 = vEgo?.let { it * it * abs(k) },
            direction = when {
                k > 0.0005f -> TurnDirection.Right
                k < -0.0005f -> TurnDirection.Left
                else -> TurnDirection.Straight
            },
        )
    }

    // 车道定位：每次决策周期只算一次，超车（左右可行性）与界面共用这一份结论。
    // `totalLanes = 0` 是刻意的 —— 高德车道数本身在抖（同一段路 2/3 来回跳），
    // 拿它当除数或做左右互校，会把抖动灌进几何结论里。
    val reference = laneReference()
    val located = LaneLocalizer.locate(
        LaneLocalizer.Input(
            reference = reference,
            totalLanes = 0,
            laneLineProbs = probs.orEmpty(),
        )
    )
    // 只有「实测本车道宽 / 相邻车道实测」这两档才拿来当硬判据；
    // SPAN（总宽反解）置信度 0.35，连门控都过不了，直接视为测不出来。
    val usable = located.source != LaneLocalizer.WidthSource.NONE &&
        located.confidence >= LaneLocalizer.Config().minConfidence

    return OvertakeRoadContext(
        leftMarking = marking("leftLaneLine"),
        rightMarking = marking("rightLaneLine"),
        curve = curve,
        lanesToLeft = if (usable && reference.leftOuterDistanceM > 0f) located.lanesToLeft else null,
        lanesToRight = if (usable && reference.rightOuterDistanceM > 0f) located.lanesToRight else null,
        currentLane = located.lane,
        totalLanes = located.totalLanes,
        laneWidthM = located.laneWidthM.takeIf { it > 0f },
        // 相邻车道宽度：与 lanesToLeft/Right 同源（同一把实测尺子），
        // 但**不做 usable 门控** —— 宽度本身有 2.0~5.0m 的合理区间过滤，
        // 一条被量出来的 2.6m 窄道，正是我们要拦的那种。
        leftLaneWidthM = reference.leftWidthM,
        rightLaneWidthM = reference.rightWidthM,
        leftInnerLatM = OvertakeCurve.of(lines?.getOrNull(1))?.at(5f)?.takeIf { it.isFinite() },
        leftMarkingCode = markingCode("leftLaneLine"),
        rightMarkingCode = markingCode("rightLaneLine"),
    )
}

/**
 * 用左右内线的中心线拟合抛物线，取二次项系数作为曲率。
 *
 * 采样点固定在 x = 2 / 8 / 15 米：只用最近 1~2 个点会被逐帧抖动带偏，
 * 拉到 15 米又能保证三个点都在模型的覆盖范围内。
 *
 * 抛物线 p(x) = a(x-x0)(x-x1) + b(x-x0) + y0，其 `p'' = 2a`；
 * 小角度下曲率 k ≈ p''，在高速场景（R > 200m）误差远小于建模噪声。
 */
internal fun curvatureFromCenterline(leftLine: Any?, rightLine: Any?): Float? {
    val left = OvertakeCurve.of(leftLine)
    val right = OvertakeCurve.of(rightLine)
    val xs = floatArrayOf(2f, 8f, 15f)
    val ys = FloatArray(3)
    for (i in xs.indices) {
        val l = left?.at(xs[i])
        val r = right?.at(xs[i])
        // 两条内线都得在，只取单侧会把车道中心的偏移算成曲率
        if (l == null || r == null) return null
        ys[i] = (l + r) / 2f
    }
    val x0 = xs[0]
    val x1 = xs[1]
    val x2 = xs[2]
    val b = (ys[1] - ys[0]) / (x1 - x0)
    val a = ((ys[2] - ys[0]) / (x2 - x0) - b) / (x2 - x1)
    val k = 2f * a
    if (!k.isFinite()) return null
    if (abs(k) > LaneChangeGuard.CURVATURE_SANITY_LIMIT) return null
    return k
}
