package com.jixiexiaoge.drivingassist

/**
 * Compatibility display/decision models populated only by the 7000 compact adapter.
 * Legacy Xiaoge type names do not imply TCP input or complete control authority.
 */

data class XiaogeVehicleData(
    val sequence: Long,
    val timestamp: Double,
    val ip: String?,
    val receiveTime: Long = 0L,
    val carState: CarStateData?,
    val modelV2: ModelV2Data?,
    val systemState: SystemStateData?,
    val controlsState: XiaogeControlsStateData? = null,
    val noaLaneLocalization: NoaLaneLocalizationData? = null,
    val noaBehaviorPlan: NoaBehaviorPlanData? = null,
    val overtakeStatus: OvertakeStatusData? = null,
    val tbtDist: Int = 0
)

/**
 * 自动超车门禁。
 *
 * 只有 [OvertakeGate.MARKING] / [BLINDSPOT] / [CURVE] / [DRIVER_TAKEOVER] /
 * [TBT_BIAS] 属于「不可关的硬护栏」；车道数、线置信度、方向盘在 9.9.16 起降级为
 * 软信号（只影响打分与确认帧数），不再单独否决一次决策。
 */
enum class OvertakeGate(val labelZh: String) {
    DATA("数据"),
    AUTHORITY("控制授权"),
    MODE("模式"),
    ROAD_TYPE("道路类型"),
    DRIVER_TAKEOVER("接管/转向灯"),
    TURN_POINT("转向点"),
    LEAD("前车"),
    SPEED("车速"),
    /** 当前**道路限速**（不是本车速度）：低于 70km/h 的路段不考虑自动超车 */
    ROAD_LIMIT("道路限速"),
    DEBOUNCE("连续确认"),
    MARKING("车道线虚线"),
    LANE_WIDTH("目标车道宽度"),
    BLINDSPOT("盲区"),
    SIDE_TARGET("侧向目标"),
    CURVE("曲率"),
    TBT_BIAS("导航反向抑制"),
    COOLDOWN("冷却"),
    NO_DIRECTION("无可用方向"),
    LANE_CHANGE_IN_PROGRESS("变道中"),
    CHANNEL("指令通道"),
}

/** 一次「没发起变道」的具体原因；[text] 直接进状态卡。 */
data class GateFailure(val gate: OvertakeGate, val reason: String) {
    val text: String get() = "${gate.labelZh}：$reason"
}

data class OvertakeStatusData(
    val statusText: String,
    val canOvertake: Boolean,
    val lastDirection: String? = null,
    val blockingReason: String? = null,
    val cooldownRemaining: Long? = null,
    val currentLane: Int = 0,
    val totalLanes: Int = 0,
    val laneReminder: String? = null,
    /** 左右车道线类型 + 道路曲率的一行人话摘要，来自 `OvertakeRoadContext` */
    val roadSummary: String? = null,
    /** 本帧所有已发现的未通过门禁；不再只显示第一条 */
    val blockedGates: List<String> = emptyList(),
)

data class CarStateData(
    val vEgo: Float,
    val steeringAngleDeg: Float,
    val leftLatDist: Float,
    val leftBlindspot: Boolean,
    val rightBlindspot: Boolean,
    val leftBlinker: Boolean = false,
    val rightBlinker: Boolean = false,
    val steeringPressed: Boolean? = null,
    val standstill: Boolean = false,
    val steerFaultTemporary: Boolean = false,
    val steerFaultPermanent: Boolean = false,
    val brakePressed: Boolean = false,
    val gasPressed: Boolean? = null,
)

data class ModelV2Data(
    val lead0: LeadData?,
    val leadLeft: SideLeadDataExtended?,
    val leadRight: SideLeadDataExtended?,
    val laneLineProbs: List<Float>,
    val meta: MetaData?,
    val curvature: CurvatureData?
)

data class LeadData(
    val x: Float,
    val y: Float,
    val v: Float,
    val prob: Float
)

data class MetaData(
    val distanceToRoadEdgeLeft: Float = 0.0f,
    val distanceToRoadEdgeRight: Float = 0.0f
)

data class CurvatureData(
    val maxOrientationRate: Float
)

data class SideLeadDataExtended(
    val dRel: Float,
    val vRel: Float,
    val status: Boolean
)

data class SystemStateData(
    val enabled: Boolean,
    val active: Boolean,
    val engageable: Boolean = false,
)

data class XiaogeControlsStateData(
    val enabled: Boolean = false,
    val active: Boolean = false,
    val vCruise: Float = 0f,
    val curvature: Float = 0f,
    val state: String = "",
    val experimentalMode: Boolean = false,
)

/** CP shadow-only lane localization; never grants control authority. */
data class NoaLaneLocalizationData(
    val valid: Boolean = false,
    val estimatedLane: Int = -1,
    val laneProbabilities: List<Float> = emptyList(),
    val confidence: Float = 0f,
    val laneCount: Int = 0,
    val reason: String = "",
)

/** CP shadow-only NOA behavior decision; it never requests vehicle control. */
data class NoaBehaviorPlanData(
    val state: String = "OFF",
    val requestActive: Boolean = false,
    val direction: String = "none",
    val requiredDistanceM: Float = 0f,
    val remainingLaneChanges: Int = 0,
    val confidence: Float = 0f,
    val rejectReason: String = "",
)
