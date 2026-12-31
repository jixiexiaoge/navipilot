package com.jixiexiaoge.drivingassist.data

import com.jixiexiaoge.drivingassist.CarStateData
import com.jixiexiaoge.drivingassist.LeadData
import com.jixiexiaoge.drivingassist.MetaData
import com.jixiexiaoge.drivingassist.ModelV2Data
import com.jixiexiaoge.drivingassist.SideLeadDataExtended
import com.jixiexiaoge.drivingassist.SystemStateData
import com.jixiexiaoge.drivingassist.XiaogeControlsStateData
import com.jixiexiaoge.drivingassist.XiaogeVehicleData
import com.jixiexiaoge.drivingassist.navigation.LaneLocalizer.LaneReference
import kotlin.math.abs

/**
 * 车端横向激活观测，不能替代驾驶员接管和故障信息。
 *
 * 7000 的 compact 契约没有 `controlsState.active`，也没有 `carState.steeringPressed`，
 * 只能组合两个真实存在的信号：
 * - `selfdriveState.enabled` —— CP 整体已激活；
 * - `carControl.latActive` —— 横向执行器正在输出。
 *
 * 两者同时为真才允许 App 提出变道候选，避免「App 以为在跑、车端其实没接管」。
 */
internal data class OvertakeAuthority(
    val engaged: Boolean,
    val lateralActive: Boolean,
) {
    val active: Boolean get() = engaged && lateralActive

    val missingReason: String
        get() = when {
            !engaged -> "CP 未激活"
            !lateralActive -> "CP 横向未接管"
            else -> ""
        }
}

internal fun CompactTelemetry.overtakeAuthority(): OvertakeAuthority {
    val selfdrive = fresh("selfdriveState")?.frame?.values
    val carControl = fresh("carControl")?.frame?.values
    return OvertakeAuthority(
        engaged = selfdrive?.get("enabled") == true,
        lateralActive = carControl?.get("latActive") == true,
    )
}

/**
 * 当前**道路限速**（km/h）—— 不是本车巡航设定值。
 *
 * 两条来源，按可信度取：
 * 1. `carrotNavi.speed`（`NAVI_SPEED_SCHEMA`）：`roadLimitValid == true` 时的
 *    `roadLimitKph`。这是导航链路按当前所在道路给出的限速，带有效性标记；
 * 2. 回退 `carrotMan.nRoadLimitSpeed`（高德车机版广播 10001 带下来的限速）。
 *
 * ⚠️ compact 契约里**没有独立的 `speed` 服务**（id 8 是 `longitudinalPlan`），
 * 限速只能从上面两处取；写 `fresh("speed")` 会永远拿到 null。
 *
 * 只在 10~200 km/h 的合理区间内返回，其余一律 null（拿不到≠限速 0）。
 * `roadLimitValid` 为 false 时**不**采用它的数值 —— 车端此时保留的是上一次的值。
 */
internal fun CompactTelemetry.roadLimitKph(): Int? {
    val naviSpeed = fresh("carrotNavi")?.frame?.values?.get("speed") as? Map<*, *>
    val valid = naviSpeed?.get("roadLimitValid") == true
    val fromNavi = (naviSpeed?.get("roadLimitKph") as? Number)?.toInt()
    if (valid && fromNavi != null && fromNavi in 10..200) return fromNavi
    val fromMan = (fresh("carrotMan")?.frame?.values?.get("nRoadLimitSpeed") as? Number)?.toInt()
    return fromMan?.takeIf { it in 10..200 }
}


/** 一条车道线 / 路缘曲线的 (x 米, y 米)。长度不一致、非单调或非有限值都当不可用。 */
internal data class OvertakeCurve(val x: List<Float>, val y: List<Float>) {
    /** 在给定纵向距离处插值；超出覆盖范围返回 null，不外推。 */
    fun at(xM: Float): Float? {
        if (x.size < 2 || xM < x.first() || xM > x.last()) return null
        val i = x.indexOfFirst { it >= xM }
        if (i <= 0) return y[0]
        return y[i - 1] + (y[i] - y[i - 1]) * (xM - x[i - 1]) / (x[i] - x[i - 1])
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun of(values: Any?): OvertakeCurve? {
            val map = values as? Map<*, *> ?: return null
            fun floats(key: String) = (map[key] as? List<*>)?.mapNotNull { (it as? Number)?.toFloat() }
                ?.takeIf { list -> list.all(Float::isFinite) }
            val x = floats("x") ?: return null
            val y = floats("y") ?: return null
            if (x.size < 2 || x.size != y.size) return null
            if (x.zipWithNext().any { (a, b) -> b <= a }) return null
            return OvertakeCurve(x, y)
        }
    }
}

/**
 * 某一侧的**可用空间**（前视 5 米，到最外侧车道线的横向距离，米）。
 *
 * 为什么不是路缘：compact 的 `roadEdges` 是 `struct_list<XYZ>`，但车端把
 * `ModelDataV2.roadEdges`（二维点数组）直接塞进这个一维结构，取 `x/y` 一律为空，
 * 实际下发的是空列表。所以能用的是 `laneLines` 的第 0 / 第 3 条**外线**。
 *
 * 外线概率不足 0.7 就返回 0 —— 等价于「这一侧没有另一条车道」，
 * 让 `AutoOvertakeManager` 的「空间不足(靠边)」判定按最保守的方向生效。
 */
internal fun sideSpaceM(line: Any?, lineProb: Float?): Float {
    if (lineProb == null || lineProb < 0.7f) return 0f
    val curve = OvertakeCurve.of(line) ?: return 0f
    return curve.at(5f)?.takeIf(Float::isFinite)?.let(::abs) ?: 0f
}

/**
 * 给车道定位器用的**实测几何**：本车道宽、左右相邻车道宽、左右最外线距离。
 *
 * 全部来自 `modelV2.laneLines` 在同一纵向距离（前视 5m）处的横向坐标差分，
 * 不用任何「车道宽 2.5m / 车宽 1.9m」之类的常数：
 * - 本车道宽 = y(右内线) − y(左内线)，model 的 y 轴**右正**，所以左内为负、右内为正；
 * - 相邻车道宽 = |y(外线) − y(相邻内线)|；
 * - 最外线距离 = |y(外线)|，即自车中心到该侧最外线的横向距离。
 *
 * 严格门控走 [measureLaneGeometry]（内线概率 ≥0.7、标准差 ≤0.3，且排除变道过程）。
 * 它判 `Invalid` 时退回宽松量法（内线概率 ≥0.5、宽度落在 2.5~4.5m），并把
 * `egoWidthTrusted` 置 false 让定位器按低一档置信度使用 —— 宽松的**实测**仍然
 * 比凭空假设的车道宽可靠得多。
 */
internal fun CompactTelemetry.laneReference(): LaneReference {
    val model = fresh("modelV2")?.frame?.values
    val probs = (model?.get("laneLineProbs") as? List<*>)?.mapNotNull { (it as? Number)?.toFloat() }
    val lines = model?.get("laneLines") as? List<*>
    val geometry = measureLaneGeometry(this)

    fun lateral(index: Int, atM: Float = 5f): Float? =
        OvertakeCurve.of(lines?.getOrNull(index))?.at(atM)

    // 车道宽取**纵向一段窗口内的中位数**，不是单点 5m。
    // 这和 DashPilot 卡片 `DashboardRoad.laneBand()` 的做法同源：它要求左右两条线在
    // 0~50m 窗口内逐点都保持左右有序，单点成立不算数。这里保留同样的保守取向但更省：
    // 取 5/10/20m 三个探针，至少两个有效才算量出来（近处一条线被斑马线/停止线截断时，
    // 单点会给出偏窄的假车道宽 —— 恰好是「误判窄道 → 该超不超」的来源）。
    val widthProbes = listOf(5f, 10f, 20f)
    fun pairedWidth(innerIndex: Int, outerIndex: Int, minProb: Float): Float? {
        if ((probs?.getOrNull(outerIndex) ?: 0f) < minProb) return null
        if ((probs?.getOrNull(innerIndex) ?: 0f) < minProb) return null
        val samples = widthProbes.mapNotNull { distance ->
            val inner = lateral(innerIndex, distance) ?: return@mapNotNull null
            val outer = lateral(outerIndex, distance) ?: return@mapNotNull null
            abs(outer - inner).takeIf { it in 2.0f..5.0f }
        }
        if (samples.size < 2) return null
        // 中位数：抗单点噪声，且不需要对整条曲线做插值
        return samples.sorted()[samples.size / 2]
    }

    val strictWidth = geometry.widthM?.takeIf { it in 2.5f..4.5f }
    val relaxedWidth = if (strictWidth != null) {
        null
    } else {
        // 宽松量法要求「左右内线在整段窗口里都不交叉」，即 self 必须真的夹在两条线之间，
        // 而不是只在 5m 处勉强成立。探针超出模型覆盖范围（近距模型只推 10m）时跳过该点，
        // 但至少要两个点成立才算数。
        val orderedProbes = widthProbes.mapNotNull { distance ->
            val left = lateral(1, distance) ?: return@mapNotNull null
            val right = lateral(2, distance) ?: return@mapNotNull null
            left < 0f && right > 0f
        }
        val ordered = orderedProbes.size >= 2 && orderedProbes.all { it }
        if (!ordered) null else pairedWidth(1, 2, 0.5f)?.takeIf { it in 2.5f..4.5f }
    }

    // ★ 车端**真实**车道宽，优先级最高。
    //
    //  来源一：`lateralPlan.latDebugText`（见 [LateralDebug]）。这是 7000 上唯一带真实
    //  宽度的通道 —— 车端 `lateral_planner.py:267` 把 `meta.laneWidthLeft / LP.lane_width /
    //  meta.laneWidthRight` 拼成 `lanemode | 2.5m | 3.0m | 3.0m | ...` 发出来，
    //  也就是车机 UI 底部那一行。laneMode=false（laneless）时前缀不是 lanemode，
    //  但三个宽度仍是模型给出的量，不做丢弃。
    //  来源二：若车端把 `modelV2.meta.laneWidthLeft/Right` 平铺进 compact modelV2
    //  （schema 尾部追加），也直接可用；没打补丁就跳过。
    //
    //  两者都拿不到，才回退到上面从 `laneLines` 反推的几何量。
    val debug = lateralDebug()
    fun carrotWidth(key: String): Float? =
        (model?.get(key) as? Number)?.toFloat()
            ?.takeIf { it.isFinite() && it in 2.0f..5.0f }

    // 本车道宽同样优先用车端值；用它时信任度直接算 true —— 这本就是横向规划在用的量，
    // 比我们按内线概率/标准差门控算出来的更贴近车端语义。
    val debugEgoWidth = debug?.egoWidthM

    return LaneReference(
        egoWidthM = debugEgoWidth ?: strictWidth ?: relaxedWidth,
        egoWidthTrusted = debugEgoWidth != null || strictWidth != null,
        leftWidthM = debug?.leftWidthM
            ?: carrotWidth("laneWidthLeft")
            ?: geometry.leftLaneWidthM
            ?: pairedWidth(1, 0, 0.7f),
        rightWidthM = debug?.rightWidthM
            ?: carrotWidth("laneWidthRight")
            ?: geometry.rightLaneWidthM
            ?: pairedWidth(2, 3, 0.7f),
        // 外线概率不达标就等于「这一侧看不见」，宁可少算一条道也不拿外推线当边界
        leftOuterDistanceM = sideSpaceM(lines?.getOrNull(0), probs?.getOrNull(0)),
        rightOuterDistanceM = sideSpaceM(lines?.getOrNull(3), probs?.getOrNull(3)),
    )
}

private fun lead(values: Any?): LeadData? {
    val map = values as? Map<*, *> ?: return null
    val x = (map["x"] as? List<*>)?.firstOrNull() as? Number ?: return null
    val y = (map["y"] as? List<*>)?.firstOrNull() as? Number ?: return null
    val v = (map["v"] as? List<*>)?.firstOrNull() as? Number ?: return null
    val prob = map["prob"] as? Number ?: return null
    if (!x.toFloat().isFinite()) return null
    return LeadData(x.toFloat(), y.toFloat(), v.toFloat(), prob.toFloat())
}

private fun sideLead(values: Any?): SideLeadDataExtended? {
    val map = values as? Map<*, *> ?: return null
    val dRel = map["dRel"] as? Number ?: return null
    val vRel = map["vRel"] as? Number ?: return null
    return SideLeadDataExtended(dRel.toFloat(), vRel.toFloat(), map["status"] == true)
}

/**
 * 把 7000 compact 遥测翻译成 `AutoOvertakeManager` 需要的决策输入。
 *
 * 与 `toDisplayVehicleData` 的区别（这份是**决策用**，那份只给 UI 画图）：
 * - `systemState.active` / `controlsState.active` 反映横向激活（见 [OvertakeAuthority]）；
 * - `modelV2.meta` 用左右相邻车道空间填（见 [sideSpaceM]）；
 * - `lead0` 取模型 `leadsV3[0]` 的 x/y/v/prob，`leadLeft/leadRight` 取 `radarState` 选目标。
 *
 * 仍然缺失、且**明确不伪造**的量：
 * - `steeringPressed` / `gasPressed`：compact 不提供，保持 null，禁止自动请求；
 * - `curvature`：compact 不提供曲率 → null，`checkPrerequisites` 自动跳过该条。
 */
internal fun CompactTelemetry.toOvertakeInput(tbtDistM: Int): XiaogeVehicleData? {
    val car = fresh("carState")?.frame?.values ?: return null
    val model = fresh("modelV2")?.frame?.values ?: return null
    val controls = fresh("controlsState")?.frame?.values
    val radar = fresh("radarState")?.frame?.values
    val authority = overtakeAuthority()

    val vEgo = (car["vEgo"] as? Number)?.toFloat() ?: Float.NaN
    val lines = model["laneLines"] as? List<*>
    val probs = (model["laneLineProbs"] as? List<*>)?.mapNotNull { (it as? Number)?.toFloat() }
    val leads = model["leadsV3"] as? List<*>

    return XiaogeVehicleData(
        sequence = 0,
        timestamp = System.currentTimeMillis() / 1000.0,
        ip = null,
        carState = CarStateData(
            vEgo = vEgo,
            steeringAngleDeg = (car["steeringAngleDeg"] as? Number)?.toFloat() ?: Float.NaN,
            leftLatDist = Float.NaN,
            // ★ 盲区：这里拿到的 `leftBlindspot` **已经是** OEM 与视觉两路逻辑或的融合结果。
            //   车端 `selfdrive/car/card.py`：
            //     CS.leftBlindspotOem   = bool(CS.leftBlindspot)              // 原车 CAN BSM
            //     CS.leftBlindspotOnnx  = xiaoge_blindspot_vision(...)        // xiaoge 视觉
            //   随后 `xiaoge_vision.apply_xiaoge_vision_result()`：
            //     CS.leftBlindspot = bool(CS.leftBlindspot) or left_vision
            //   即 leftBlindspot = Oem OR Onnx。compact 只发布融合后的这一个字段，
            //   所以「OEM 与视觉都没车」⟺ 这里的值为 false —— 不需要也不应该再拆两路判断。
            //   反过来说：只要任一路报警，这里就是 true，超车就会被拦（这是安全的耦合方向）。
            //   拆分源另有 `customReservedRawData1` 的 `xiaogeBlindspotSources` JSON，
            //   但它不在 7000 compact 契约里，只能用于车端本地 UI 着色。
            leftBlindspot = car["leftBlindspot"] == true,
            rightBlindspot = car["rightBlindspot"] == true,
            leftBlinker = car["leftBlinker"] == true,
            rightBlinker = car["rightBlinker"] == true,
            brakePressed = car["brakeLights"] == true || car["brakeHoldActive"] == true,
            standstill = vEgo.isFinite() && vEgo < 0.3f,
        ),
        modelV2 = ModelV2Data(
            lead0 = lead(leads?.getOrNull(0)),
            leadLeft = sideLead(radar?.get("leadLeft")),
            leadRight = sideLead(radar?.get("leadRight")),
            laneLineProbs = probs ?: emptyList(),
            meta = MetaData(
                distanceToRoadEdgeLeft = sideSpaceM(lines?.getOrNull(0), probs?.getOrNull(0)),
                distanceToRoadEdgeRight = sideSpaceM(lines?.getOrNull(3), probs?.getOrNull(3)),
            ),
            curvature = null,
        ),
        systemState = SystemStateData(enabled = authority.engaged, active = authority.active),
        controlsState = XiaogeControlsStateData(
            enabled = authority.engaged,
            active = authority.active,
            vCruise = (controls?.get("vCruiseCluster") as? Number)?.toFloat() ?: 0f,
            curvature = 0f,
        ),
        tbtDist = tbtDistM,
    )
}

/**
 * A 组：道路类型的**数据新鲜度**，不引入「导航中」判断。
 *
 * 高德 10001 广播里没有 ROAD_TYPE 时，`CarrotManFields.roadType` 会沿用上一次的值；
 * `withdrawNavigation()` 也只清 TBT/车道信息、不清 roadType。结果是导航结束后开到
 * 城市道路，字段仍可能是 0（高速），而 `checkPrerequisites` 只看这个数字。
 *
 * 这里改从 [AmapRoadCategorySource] 读：只有 10001 在 [OVERTAKE_ROAD_TYPE_TTL_MS]
 * 内**明确报过**道路类型才认，过期/缺失/导航结束（stopNavigation 会 invalidate
 * road_category）一律返回 null，交给受控道路集合否决。这属于数据 TTL，不是导航开关。
 */
const val OVERTAKE_ROAD_TYPE_TTL_MS = 10_000L

fun freshRoadType(
    category: com.jixiexiaoge.drivingassist.navigation.AmapRoadCategorySource?,
    nowMs: Long,
    ttlMs: Long = OVERTAKE_ROAD_TYPE_TTL_MS,
): Int? = category
    ?.takeIf { nowMs - it.receivedAtMs in 0..ttlMs && it.roadType in 0..10 }
    ?.roadType
