package com.jixiexiaoge.drivingassist

import android.content.Context
import android.util.Log
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 自动超车管理器
 * 分析车辆数据，判断超车条件，发送变道命令
 * 根据超车模式状态决定是否执行自动超车：
 * - 0: 禁止超车 - 不执行任何超车操作
 * - 1: 拨杆超车 - 需要用户手动拨杆触发（暂不实现）
 * - 2: 自动超车 - 系统自动检测并执行超车
 */
class AutoOvertakeManager(
    private val context: Context,
    private val networkManager: NetworkManager
) {
    companion object {
        private const val TAG = "AutoOvertakeManager"

        /**
         * 下发 LANECHANGE 时**不做任何左右对调**。
         *
         * 10.0.4 曾经在这里加过一个 `SWAP_CARROT_LANE_ARG = true`，理由是「实车反馈方向是反的」。
         * 那个判断是错的，核对车端源码可以确认（`openpilot/selfdrive/controls/lib/desire_lib/blinker_manager.py:50`）：
         *
         * ```python
         * self.carrot_blinker_state = BLINKER_LEFT if carrotMan.carrotArg == "LEFT" else BLINKER_RIGHT
         * ```
         *
         * 而 `desire_lib/constants.py` 里 `BLINKER_LEFT = 1`，`desire_helper.py:250` 走同一条路。
         * 也就是说**车端就是标准约定**：`carrotArg = "LEFT"` → 左转向灯 → 向左变道。
         * 再在这里翻一次，结果就是「播报向左、下发 RIGHT、车往右变」——正是 10.0.9 实车报出的那个 bug。
         *
         * 结论：决策方向、播报音、状态卡、下发参数**全部用同一套驾驶员视角的 LEFT/RIGHT**，
         * 只在 [sendLaneChangeCommand] 这一个出口出现，中间不允许再有任何映射层。
         */
        
        // 速度阈值
        private const val MIN_OVERTAKE_SPEED_MS = 19.44f  // 70 km/h = 19.44 m/s
        private const val SPEED_DIFF_THRESHOLD = 2.78f    // 速度差阈值 (10 km/h = 2.78 m/s)
        
        // 远距离超车参数（方案3）
        private const val EARLY_OVERTAKE_SPEED_RATIO = 0.8f   // 前车速度 ≤ 80% 本车速度
        private const val EARLY_OVERTAKE_MIN_LEAD_SPEED_KPH = 50.0f  // 前车速度 ≥ 50 km/h
        private const val EARLY_OVERTAKE_MIN_SPEED_DIFF_KPH = 20.0f  // 速度差 ≥ 20 km/h
        private const val EARLY_OVERTAKE_MIN_DISTANCE = 30.0f  // 最小距离 30m
        private const val EARLY_OVERTAKE_MAX_DISTANCE = 100.0f // 最大距离 100m
        
        // 距离阈值
        /** 前车距离上限固定 100m：不进设置页，与远距条件 30~100m 保持一致。 */
        private const val FIXED_MAX_LEAD_DISTANCE_M = 100.0f
        /**
         * 转向点前的「禁超硬线」由车速决定：`vEgo × TURN_BLOCK_SECONDS`，再夹在
         * [MIN_TURN_BLOCK_M, MAX_TURN_BLOCK_M]。
         *
         * 旧实现是固定的 2000m 全禁，而高德 TBT 距离指向**下一个动作点**——高速公路
         * 上每 1~2km 就有一个出口/分岔，于是「平时几乎不超车」。现在只有两种情况才禁：
         * ① 该动作真的需要本车横向移动（出口/驶出/左右转/掉头）；
         * ② 距离已经小于「按当前车速算出来的变道余量」。
         */
        private const val TURN_BLOCK_SECONDS = 8.0f
        private const val MIN_TURN_BLOCK_M = 450f
        private const val MAX_TURN_BLOCK_M = 1600f
        /** 反向变道（与导航偏好相反）在转向点前的额外收紧倍数 */
        private const val TURN_REVERSE_BLOCK_FACTOR = 1.8f
        
        // 车道线阈值
        private const val MIN_LANE_PROB = 0.6f            // 最小车道线置信度 (60%)
        // Model probabilities do not identify dashed/solid markings or grant crossing permission.
        
        // 时间参数
        private const val DEBOUNCE_FRAMES = 3             // 连续确认帧数默认值（B 组可配 2~6）
        /** 软信号不足时额外要求的确认帧数：两侧都无车道 / 线置信度 < [LOW_LANE_PROB_SOFT] */
        private const val SOFT_EXTRA_CONFIRM_FRAMES = 2
        private const val LOW_LANE_PROB_SOFT = 0.3f
        private const val NO_LANE_SCORE_PENALTY = -15f
        private const val LOW_PROB_SCORE_PENALTY = -2f
        /** 方向盘「稳定」判据：相邻决策帧转角变化超过这个度数就重新计数（软信号，不否决） */
        private const val STEERING_STABILITY_DELTA_DEG = 8f
        private const val CONFIRM_SOUND_COOLDOWN_MS = 2500L  // 🆕 确认音冷却时间（2.5秒）
        private const val OVERTAKE_ACTION_COOLDOWN_MS = 20000L  // 动作冷却默认值（B 组可配 10~40s）
        private const val MIN_ACTION_COOLDOWN_MS = 10_000L
        private const val MAX_ACTION_COOLDOWN_MS = 40_000L
        const val KEY_DEBOUNCE_FRAMES = "overtake_param_debounce_frames"
        const val KEY_ACTION_COOLDOWN_S = "overtake_param_action_cooldown_s"

        // 变道指令重试：通道忙（未连接 / 上一条 LANECHANGE·SPEED 仍在发）时短暂重试。
        // 旧实现是「先播提示音 → 等 2.5 秒 → 重新校验 → 再发送」，中间任一帧抖动就静默取消，
        // 而播报时已经把 20s 冷却写上了 —— 表现就是「只响不动、之后长时间不再尝试」。
        private const val COMMAND_RETRY_LIMIT = 3
        private const val COMMAND_RETRY_INTERVAL_MS = 400L
        /** 重试全部失败后的短暂冷却：不与 20s 超车冷却叠加，一次抢占不该停 20 秒 */
        private const val SEND_FAILURE_COOLDOWN_MS = 5_000L

        /**
         * 没有实测车道宽时的兜底门槛（米）。
         *
         * 判「这一侧还有没有车道」不能用「最外线距离 > 2.5m」：最左车道 + 1~2m 硬路肩时
         * 外线距离正好 2.5~3.8m，路肩会被当成一条完整车道。一条完整车道至少要
         * 「本车道半宽 1.75m + 一个车道 2.85m」，所以兜底取 4.6m。
         */
        private const val MIN_SIDE_LANE_EDGE_M = 4.6f

        /**
         * 目标侧相邻车道的最小可接受宽度（米）。
         *
         * 取 2.8m（用户口径）：国内行车道设计宽度下限在 2.75~3.0m 之间（高速 3.75m、
         * 城市 3.25~3.5m、匝道/收费通道常做到 2.75~3.0m）。低于 2.8m 的车道变过去既
         * 不好走也不合法，多半是匝道、应急车道、收费站通道，或外侧根本不是行车道。
         *
         * 宽度来源与 DashPilot 卡片同一把尺子：`modelV2.laneLines` 在 5/10/20m 三个
         * 纵向探针处的横向差分中位数（见 `OvertakeInputs.laneReference`）。
         * 只对**量得出来**的宽度生效：`null` 放行，交给「车道宽不可测」的软信号降分，
         * 否则一条车道线识别差的路段会把超车彻底禁掉。
         */
        private const val MIN_TARGET_LANE_WIDTH_M = 2.8f

        /**
         * 自动超车要求的最低**道路限速**（km/h）。
         *
         * 注意这是限速牌上的数，不是本车速度、也不是巡航设定值。城市道路（限速 30~60）
         * 里超车没有意义且风险高，一律不做。
         */
        private const val MIN_ROAD_LIMIT_KPH = 70

        /** 前车至少要比**道路限速**慢这么多才值得超（km/h）。差 5 以内属于正常车流。 */
        private const val MIN_LEAD_SPEED_DEFICIT_KPH = 5f

        /**
         * 距前车的最小距离（米）。低于这个距离先减速拉开，不谈变道。
         *
         * 20m 在 120km/h 下只有 0.6s 车头时距，已经是「马上要接管」的量级；
         * 此时并线出去会把后车逼到刹车，也可能直接擦到前车。
         */
        private const val MIN_LEAD_GAP_M = 20f
        
        // 🆕 车道提醒参数
        private const val LANE_REMINDER_COOLDOWN_MS = 15000L  // 15秒提醒一次
        private const val EXIT_TBT_DIST_THRESHOLD = 1500      // 1.5公里内开始提醒
        
        // 返回原车道参数（方案5）
        private const val MAX_LANE_MEMORY_TIME_MS = 30000L  // 30秒超时
        private const val RETURN_MIN_SPEED_ADVANTAGE_KPH = 8.0f  // 返回需要至少8 km/h速度优势
        // 超越完成后等待2秒再返回
        private const val OVERTAKE_COMPLETE_DURATION_MS = 2000L
        /** 返回原车道指令的最小间隔；通道忙时不至于每 100ms 撞一次 */
        private const val RETURN_RETRY_INTERVAL_MS = 3000L

        /**
         * 侧向雷达目标「算占位」的纵向窗口（米，正=在前方）。
         *
         * `radarState.leadLeft/leadRight` 是**最近的那条**侧向轨迹：一条 30m 后方的车
         * 不该拦住变道，但 `status=true` 的老判据会把任何目标都当成盲区来车。
         * 只把「从车尾 6m 往前」的目标算作占位 —— 车尾 6m 之后（dRel < −6）已经不在
         * 后视镜盲区里，硬拦会让高速上几乎永远不能变道。
         */
        private const val SIDE_TARGET_BLOCK_FROM_M = -6.0f

        /**
         * 「变道真的发生了」的横向位移判据：左内线相对自车横移 ≥ 本车道宽 × [LANE_CHANGE_OFFSET_RATIO]。
         * 车道宽测不出来时用 [LANE_CHANGE_OFFSET_FALLBACK_M] 兜底。
         *
         * 为什么需要它：`currentLane` 来自车道定位，车道线差的路段恒为 0；
         * 老实现只看车道号变化，那种路段上「指令发出去 → 12 秒后必判失败 → 20 秒冷却」，
         * 看上去就像自动超车完全不工作。
         */
        private const val LANE_CHANGE_OFFSET_RATIO = 0.55f
        private const val LANE_CHANGE_OFFSET_FALLBACK_M = 2.0f
        
        // 🆕 驾驶风格常量（性能：E）
        private const val DRIVING_STYLE_CONSERVATIVE = 0 // 保守
        private const val DRIVING_STYLE_STANDARD = 1     // 标准
        private const val DRIVING_STYLE_AGGRESSIVE = 2   // 激进
        
        // 🆕 TBT 偏好参数（方案：D）
        private const val TBT_BIAS_DISTANCE_THRESHOLD = 3000   // 3公里内开始考虑转向偏好

        /**
         * TBT 文本里出现这些词，说明本车必须横向移动才能走对。
         * 只有这类动作才把「接近转向点」当作禁超理由；「直行 / 沿主路」不算。
         */
        private val LATERAL_MANEUVER_KEYWORDS = listOf(
            "出口", "驶出", "下匝道", "右转", "左转", "掉头", "靠左", "靠右", "进入辅路",
            "保持左", "保持右", "向左", "向右",
        )
        
        // 魔法数字优化
        private const val LANE_CENTER_OFFSET = 1.5f         // 车道中心偏移 (m)
        private const val NEAR_LEAD_DISTANCE = 20f          // 近距离前车判断阈值 (m)
        private const val LANE_MATCH_TOLERANCE = 1.0f       // 车道匹配容差 (m)
        private const val TARGET_SPEED_BOOST_KPH = 10f      // 目标车道假设提速 (km/h)
        private const val SAFE_PASS_REL_SPEED_KPH = 5f      // 安全超越相对速度 (km/h)
        private const val SAFE_DISTANCE_MIN = 30f           // 最小安全距离 (m)
        private const val SAFE_DISTANCE_FACTOR = 0.4f       // 安全距离系数 (相对于速度)
        /** A 组：去掉 7「主要道路」——城市主干道不应被当成受控道路。 */
        private val CONTROLLED_ACCESS_ROAD_TYPES = setOf(0, 6)
        
        // 单位转换（km/h -> m/s）
        private const val MS_PER_KMH = 1.0f / 3.6f
        
        // 声音播放（SoundPool）
        private var soundPool: android.media.SoundPool? = null
        private var soundIdLeft: Int? = null
        private var soundIdRight: Int? = null
        private var soundIdLeftConfirm: Int? = null
        private var soundIdRightConfirm: Int? = null
        private var soundIdGoto: Int? = null
        private val soundLoadedMap = mutableMapOf<Int, Boolean>()

        // 🆕 车道提醒状态
        private var lastLaneReminderTime = 0L
    }

    /**
     * 检查结果密封类
     * 替代 Pair<Boolean, String?>，提供更清晰的语义
     */
    private sealed class CheckResult {
        object Pass : CheckResult()
        data class Fail(val reason: String, val gate: OvertakeGate = OvertakeGate.DATA) : CheckResult()
    }

    /**
     * 超车决策数据类
     */
    private data class OvertakeDecision(
        val direction: String,  // "LEFT" 或 "RIGHT"
        val reason: String      // 决策原因
    )
    
    // ===============================
    // 状态变量
    // ===============================
    
    // 配置管理器
    private val config = OvertakeConfig(context)
    
    // 防抖状态
    private var debounceCounter = 0
    private var lastOvertakeDirection: String? = null
    
    // 确认音冷却机制（用于拨杆模式）
    private var lastConfirmSoundTime = 0L
    
    // 🆕 超车操作冷却机制（20秒，用于所有超车相关操作）
    private var lastOvertakeActionTime = 0L  // 最后一次超车操作时间（播放提示音、确认音或发送命令）
    
    // 超车结果跟踪
    private enum class OvertakeResult { NONE, PENDING, SUCCESS, FAILED, CONDITION_NOT_MET }
    private var lastOvertakeResult = OvertakeResult.NONE
    private var pendingOvertakeStartTime = 0L  // 待确认超车开始时间
    private var originalLaneIndex = 0          // 🆕 变道前的原始车道索引
    /** 变道开始时「左内线在前视 5m 的横向坐标」，用于车道号不可用时判断有没有跨道 */
    private var startLeftInnerLatM: Float? = null
    /** 返回原车道请求的最小间隔：通道异常时不要每 100ms 撞一次 */
    private var lastReturnAttemptAtMs = 0L
    
    // 返回原车道策略（方案5）
    private var originalLanePosition: Float? = null  // 原始车道位置（使用横向距离）
    private var netLaneChanges = 0  // 净变道数：>0表示在左侧，<0表示在右侧
    private var laneMemoryStartTime = 0L
    private var overtakeCompleteTimer = 0L
    
    /**
     * 待发送变道的重试状态。
     *
     * 决策一旦做出就**立即下发**（不再等 2.5 秒再校验一遍），只有通道拒绝时才进入这里：
     * 未连接 = 直接放弃；通道忙 = 400ms 后重试，最多 [COMMAND_RETRY_LIMIT] 次。
     * 声音只在真正入队之后播放，所以「听到播报」等于「指令已经发出去」。
     */
    private data class CommandRetry(
        val direction: String,
        var attempts: Int,
        var nextAttemptAtMs: Long,
    )
    private var commandRetry: CommandRetry? = null

    /** 重试耗尽后的冷却起点；0 = 从未失败 */
    private var lastSendFailureAtMs = 0L
    
    // 日志频率控制
    private val logThrottleMap = mutableMapOf<String, Long>()
    private val DEFAULT_LOG_THROTTLE_MS = 3000L

    // 🆕 导航车道数缓存（由外部从 CarrotManFields.nLaneCount 更新）
    @Volatile var navLaneCountCache: Int = 0

    /**
     * 最近一次 [update] 传入的道路上下文（车道线类型 + 曲率）。
     * 放成员变量而不是层层传参，是因为 [checkPrerequisites] 被 3 处复用。
     */
    @Volatile private var roadContext = com.jixiexiaoge.drivingassist.data.OvertakeRoadContext.UNKNOWN

    /**
     * 本周期生效的超车模式（0 禁止 / 1 拨杆 / 2 自动）。
     * 自动模式下「线型未分类」要拒绝，拨杆模式下放行 —— 所以下层检查得知道模式。
     */
    @Volatile private var activeOvertakeMode = 0

    /**
     * 本周期导航动作的分类结果（每帧在 [update] 里刷新一次，供被复用的下层函数读取）。
     *
     * - [tbtRequiresLateral]：这个动作要不要本车横向移动。高速公路「沿主路直行」
     *   哪怕 300m 后就是出口，也不该拦住超车 —— 旧实现只看 `tbtDist` 一律当转向点，
     *   直接把自动超车的触发率压到接近 0。
     * - [tbtBias]：动作偏好方向（LEFT/RIGHT）。
     */
    @Volatile private var tbtRequiresLateral = false
    @Volatile private var tbtBias: String? = null

    /**
     * 本周期生效的**道路限速**（km/h），`null` = 车端这帧没给。
     *
     * 同样放成员变量：`checkPrerequisites` 被 3 处复用，而限速要在
     * 「限速 ≥ 70」和「前车比限速慢 ≥ 5」两处用到。
     */
    @Volatile private var roadLimitKph: Int? = null

    /** 最近一次左右可行性评估，供 `generateBlockingReason` / 状态卡复用，避免重复计算。 */
    private var lastSideEvaluation: Pair<SideEvaluation?, SideEvaluation?> = null to null

    /** 本帧所有已发现的未通过门禁；每帧 [update] 开头清空，状态卡一次列全而不是只显示第一条。 */
    private val gateFailures = mutableListOf<GateFailure>()

    /** 上一决策帧的方向盘角度：转角突变只重置防抖计数（软信号），不再单独否决。 */
    private var lastSteeringAngleDeg: Float? = null

    /** 本轮实际生效的动作冷却（含风格系数），状态卡据此显示剩余时间。 */
    @Volatile private var activeCooldownMs = OVERTAKE_ACTION_COOLDOWN_MS

    /**
     * 单侧变道可行性评估结果。
     *
     * 把「失败原因」和「打分依据」一起带出来：老实现只返回 null，界面只能显示
     * 「左侧空间不足(靠边)」这种笼统文案，现场分不清是「真没有车道」「线型没分类」
     * 还是「盲区有车」。
     */
    private data class SideEvaluation(
        val direction: String,
        val feasible: Boolean,
        /** 失败/通过原因（中文，直接进状态卡） */
        val reason: String,
        /** 该侧可行驶车道数；null = 测不出来 */
        val lanes: Int?,
        /** 要跨越的那条线的置信度 */
        val laneProb: Float?,
        /** 与导航偏好是否同向 */
        val biasMatch: Boolean,
        /**
         * 软信号说明：车道数 / 线置信度 / 外线可见度不再否决决策，只在这里留痕并压低打分。
         */
        val softReasons: List<String> = emptyList(),
    ) {
        /**
         * 打分：车道数 > 线置信度 > 导航同向（同分才由偏好决定）。
         * 9.9.16 起「没有车道」与「线置信度低」从硬拦截降级为负分，不再单独否决。
         */
        val score: Float
            get() {
                val laneScore = (lanes ?: 0) * 10f + if (lanes == 0) NO_LANE_SCORE_PENALTY else 0f
                val prob = laneProb ?: 0f
                val probScore = prob + if (prob < LOW_LANE_PROB_SOFT) LOW_PROB_SCORE_PENALTY else 0f
                return laneScore + probScore + if (biasMatch) 6f else 0f
            }
    }
    
    private fun logThrottled(key: String, message: String, level: Int = Log.INFO) {
        val now = System.currentTimeMillis()
        val lastLog = logThrottleMap[key] ?: 0L
        if (now - lastLog > DEFAULT_LOG_THROTTLE_MS) {
            when (level) {
                Log.DEBUG -> Log.d(TAG, message)
                Log.INFO -> Log.i(TAG, message)
                Log.WARN -> Log.w(TAG, message)
                Log.ERROR -> Log.e(TAG, message)
            }
            logThrottleMap[key] = now
        }
    }

    /**
     * 配置管理内部类
     * 负责 SharedPreferences 读取和缓存
     */
    private inner class OvertakeConfig(private val context: Context) {
        private val prefs = context.getSharedPreferences("CarrotAmap", Context.MODE_PRIVATE)
        private var cachedOvertakeMode: Int? = null
        private var cachedOvertakeModeTime = 0L
        private val OVERTAKE_MODE_CACHE_DURATION_MS = 1000L
        
        private var cachedMinOvertakeSpeedKph: Float? = null
        private var cachedSpeedDiffThresholdKph: Float? = null
        private var cachedDebounceFrames: Int? = null
        private var cachedActionCooldownMs: Long? = null
        private var cachedDrivingStyle: Int? = null
        private val preferenceChangeListener =
            android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                when (key) {
                    "overtake_mode" -> {
                        cachedOvertakeMode = null
                        cachedOvertakeModeTime = 0L
                    }
                    "overtake_driving_style" -> clearTuningCache()
                    "overtake_param_min_speed_kph",
                    "overtake_param_speed_diff_kph",
                    KEY_DEBOUNCE_FRAMES,
                    KEY_ACTION_COOLDOWN_S -> clearTuningCache()
                }
            }

        init {
            prefs.registerOnSharedPreferenceChangeListener(preferenceChangeListener)
        }

        fun cleanup() {
            prefs.unregisterOnSharedPreferenceChangeListener(preferenceChangeListener)
            cachedOvertakeMode = null
            cachedOvertakeModeTime = 0L
            clearTuningCache()
        }

        private fun clearTuningCache() {
            cachedMinOvertakeSpeedKph = null
            cachedSpeedDiffThresholdKph = null
            cachedDebounceFrames = null
            cachedActionCooldownMs = null
            cachedDrivingStyle = null
        }
        
        fun getOvertakeMode(): Int {
            val now = System.currentTimeMillis()
            if (cachedOvertakeMode != null && 
                (now - cachedOvertakeModeTime) < OVERTAKE_MODE_CACHE_DURATION_MS) {
                return cachedOvertakeMode ?: 0
            }
            
            val mode = try {
                prefs.getInt("overtake_mode", 1)  // 默认值改为 1（拨杆超车）
            } catch (e: Exception) {
                Log.w(TAG, "⚠️ 获取超车模式失败，使用默认值1（拨杆超车）: ${e.message}")
                1  // 默认值改为 1（拨杆超车）
            }
            
            cachedOvertakeMode = mode
            cachedOvertakeModeTime = now
            return mode
        }

        /**
         * 🆕 获取驾驶风格 (E)
         */
        fun getDrivingStyle(): Int {
            cachedDrivingStyle?.let { return it }
            val style = try {
                prefs.getInt("overtake_driving_style", DRIVING_STYLE_STANDARD)
            } catch (e: Exception) {
                DRIVING_STYLE_STANDARD
            }
            cachedDrivingStyle = style
            return style
        }
        
        /** 获取 Float 类型自适应参数（类型安全，无泛型强转） */
        fun getAdaptiveParameter(key: String, defaultValue: Float): Float {
            val style = getDrivingStyle()
            return when (key) {
                "SPEED_DIFF_THRESHOLD" -> when (style) {
                    DRIVING_STYLE_CONSERVATIVE -> defaultValue * 1.5f
                    DRIVING_STYLE_AGGRESSIVE   -> defaultValue * 0.7f
                    else -> defaultValue
                }
                "EARLY_OVERTAKE_SPEED_RATIO" -> when (style) {
                    DRIVING_STYLE_CONSERVATIVE -> (defaultValue * 0.8f).coerceIn(0.5f, 0.95f)
                    DRIVING_STYLE_AGGRESSIVE   -> (defaultValue * 1.1f).coerceIn(0.5f, 0.95f)
                    else -> defaultValue
                }
                "RETURN_MIN_SPEED_ADVANTAGE" -> when (style) {
                    DRIVING_STYLE_CONSERVATIVE -> defaultValue * 1.5f
                    DRIVING_STYLE_AGGRESSIVE   -> defaultValue * 0.5f
                    else -> defaultValue
                }
                else -> defaultValue
            }
        }

        /** 获取 Long 类型自适应参数（类型安全，无泛型强转） */
        fun getAdaptiveParameter(key: String, defaultValue: Long): Long {
            val style = getDrivingStyle()
            return when (key) {
                "ACTION_COOLDOWN" -> when (style) {
                    DRIVING_STYLE_CONSERVATIVE -> (defaultValue * 1.5).toLong()
                    DRIVING_STYLE_AGGRESSIVE   -> (defaultValue * 0.5).toLong()
                    else -> defaultValue
                }
                else -> defaultValue
            }
        }
        
        fun getMinOvertakeSpeedKph(): Float {
            cachedMinOvertakeSpeedKph?.let { return it }
            
            val value = try {
                val defaultValue = MIN_OVERTAKE_SPEED_MS * 3.6f  // 70 km/h
                val v = prefs.getFloat("overtake_param_min_speed_kph", defaultValue)
                v.coerceIn(50f, 120f)  // 允许范围 50-120 km/h
            } catch (e: Exception) {
                Log.w(TAG, "⚠️ 获取最小超车速度失败，使用默认值70: ${e.message}")
                MIN_OVERTAKE_SPEED_MS * 3.6f  // 70 km/h
            }
            
            cachedMinOvertakeSpeedKph = value
            return value
        }
        
        fun getSpeedDiffThresholdKph(): Float {
            cachedSpeedDiffThresholdKph?.let { return it }
            
            val rawValue = try {
                val defaultValue = SPEED_DIFF_THRESHOLD * 3.6f
                val v = prefs.getFloat("overtake_param_speed_diff_kph", defaultValue)
                v.coerceIn(5f, 30f)
            } catch (e: Exception) {
                Log.w(TAG, "⚠️ 获取速度差阈值失败，使用默认值10: ${e.message}")
                SPEED_DIFF_THRESHOLD * 3.6f
            }
            
            // 风格系数必须在 clamp 之前作用、之后重新夹紧：
            // 旧实现是「coerceIn(5,30) 后再乘 0.7/1.5」，实际能到 3.5 或 45，突破 UI 范围。
            val styled = getAdaptiveParameter("SPEED_DIFF_THRESHOLD", rawValue)
            val value = styled.coerceIn(5f, 30f)
            
            cachedSpeedDiffThresholdKph = value
            return value
        }

        /** B 组：连续确认帧数，默认 3（10Hz ≈ 300ms），可配 2~6。 */
        fun getDebounceFrames(): Int {
            cachedDebounceFrames?.let { return it }
            val value = try {
                prefs.getFloat(KEY_DEBOUNCE_FRAMES, DEBOUNCE_FRAMES.toFloat()).toInt().coerceIn(2, 6)
            } catch (e: Exception) {
                DEBOUNCE_FRAMES
            }
            cachedDebounceFrames = value
            return value
        }

        /** B 组：动作冷却毫秒，默认 20s，可配 10~40s；风格系数在外层作用后再次夹紧。 */
        fun getActionCooldownMs(): Long {
            cachedActionCooldownMs?.let { return it }
            val value = try {
                (prefs.getFloat(KEY_ACTION_COOLDOWN_S, OVERTAKE_ACTION_COOLDOWN_MS / 1000f) * 1000)
                    .toLong().coerceIn(MIN_ACTION_COOLDOWN_MS, MAX_ACTION_COOLDOWN_MS)
            } catch (e: Exception) {
                OVERTAKE_ACTION_COOLDOWN_MS
            }
            cachedActionCooldownMs = value
            return value
        }
    }

    /**
     * 更新数据并判断是否需要超车
     * ✅ 优化：拆分逻辑，提高可读性和可维护性
     * @param data 车辆数据
     * @param roadType 道路类型（高德地图 ROAD_TYPE：0=高速公路，6=快速路，8=未知等）。如果为null，则不检查道路类型（向后兼容）
     * @param segAssistantAction 导航辅助动作（1表示驶出）
     * @param tbtMainText TBT主文本
     * @return 更新后的超车状态数据，用于更新 XiaogeVehicleData
     */
    fun update(
        data: XiaogeVehicleData?, 
        roadType: Int? = null,
        segAssistantAction: Int? = null,
        tbtMainText: String? = null,
        road: com.jixiexiaoge.drivingassist.data.OvertakeRoadContext =
            com.jixiexiaoge.drivingassist.data.OvertakeRoadContext.UNKNOWN,
        /** 当前**道路限速**（km/h），来自 `CompactTelemetry.roadLimitKph()`；null = 本帧没有 */
        roadLimit: Int? = null,
    ): OvertakeStatusData? {
        gateFailures.clear()
        // 道路上下文（车道线类型 + 曲率）每个决策周期先落一次，
        // 供 checkPrerequisites / 左右可行性检查读取（它们是被多处复用的下层函数）。
        roadContext = road
        roadLimitKph = roadLimit
        // 导航动作分类每帧刷新：只有「真的要横向移动」的动作才算转向点。
        tbtRequiresLateral = maneuverRequiresLateral(tbtMainText, segAssistantAction)
        tbtBias = biasDirectionFromText(tbtMainText)
        if (data == null) {
            gateFailures += GateFailure(OvertakeGate.DATA, "车辆遥测为空")
            suspendForIncompleteTelemetry()
            return null
        }
        // 授权判定：CP 必须真的在横向控车（`selfdriveState.enabled` + `carControl.latActive`），
        // 并且要拿到车道线与模型数据。任一缺失都直接挂起，不做任何请求。
        if (data.carState == null || data.systemState?.active != true ||
            data.controlsState?.active != true || data.modelV2?.meta == null) {
            val reason = when {
                data.carState == null || data.modelV2?.meta == null -> "车辆或模型数据缺失"
                else -> "CP 未激活或横向未接管"
            }
            val gate = if (data.carState == null || data.modelV2?.meta == null) OvertakeGate.DATA
                       else OvertakeGate.AUTHORITY
            gateFailures += GateFailure(gate, reason)
            suspendForIncompleteTelemetry()
            return OvertakeStatusData(
                statusText = "待接管",
                canOvertake = false,
                blockingReason = reason,
                blockedGates = gateFailures.map { it.text },
            )
        }
        
        val overtakeMode = config.getOvertakeMode()
        activeOvertakeMode = overtakeMode
        if (overtakeMode != 2) {
            clearCommandRetry()
        } else if (data.carState.steeringPressed == null || data.carState.gasPressed == null) {
            // 必须在重试、返回原车道和首次决策之前撤销。
            suspendForIncompleteTelemetry()
            val reason = "缺少方向盘或油门接管数据"
            return OvertakeStatusData(
                statusText = "条件不足 · 自动请求暂停",
                canOvertake = false,
                blockingReason = reason,
                blockedGates = listOf(GateFailure(OvertakeGate.AUTHORITY, reason).text),
            )
        }

        // 🆕 1. 车道信息只认实测几何（由 OvertakeRoadContext 传进来的那一份）。
        //    原来这里用「路沿距离 / 2.5m」估算，最左车道 + 硬路肩会被算成「左边还有一条道」，
        //    直接导致「左侧无车道仍播报向左超车」。
        val (currentLane, totalLanes) = lanePosition()


        // 🆕 2. 检查驶出提醒。
        // 关闭态（mode 0）连提示音一起停：App 真的在跑决策之后，如果「关掉了还在响」会很怪。
        val laneReminder = if (overtakeMode == 0) null else checkExitLaneReminder(
            data, roadType, segAssistantAction, tbtMainText, currentLane, totalLanes
        )

        // 3. 处理禁止超车模式
        if (overtakeMode == 0) {
            return handleOvertakeModeDisabled(data, currentLane, totalLanes, laneReminder)
        }
        
        // 4. 通道忙时的变道指令重试（决策已经做出，这里只补发，不重新决策）
        processCommandRetry(data, roadType, currentLane, totalLanes, laneReminder)?.let { return it }

        // 5. 处理变道中状态
        val laneChangeCheck = checkLaneChangeProgress(data, currentLane, totalLanes, laneReminder)
        if (laneChangeCheck != null) return laneChangeCheck
        
        // 6. 处理变道完成状态
        handleLaneChangeCompleted()
        
        // 7. 检查返回原车道条件
        val returnCheck = checkReturnToOriginalLane(
            data, overtakeMode, roadType, currentLane, totalLanes, laneReminder
        )
        if (returnCheck != null) return returnCheck
        
        // 8. 评估超车条件并执行决策
        return evaluateOvertakeConditions(data, overtakeMode, roadType, currentLane, totalLanes, laneReminder, tbtMainText)
    }
    
    /**
     * ✅ 优化：处理禁止超车模式
     */
    private fun handleOvertakeModeDisabled(
        data: XiaogeVehicleData,
        currentLane: Int,
        totalLanes: Int,
        laneReminder: String?
    ): OvertakeStatusData {
        gateFailures += GateFailure(OvertakeGate.MODE, "超车模式为「关闭」")
        debounceCounter = 0
        resetLaneMemory()
        clearCommandRetry()
        return createOvertakeStatus(data, "禁止超车", false, null, 
            currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder)
    }
    
    /**
     * 🆕 检查变道进度
     * 由于 Python 端不再发送 laneChangeState，我们通过车道索引的变化来推断变道是否完成
     */
    private fun checkLaneChangeProgress(
        data: XiaogeVehicleData,
        currentLane: Int,
        totalLanes: Int,
        laneReminder: String?
    ): OvertakeStatusData? {
        if (lastOvertakeResult != OvertakeResult.PENDING) return null

        val now = System.currentTimeMillis()
        val elapsed = now - pendingOvertakeStartTime

        // 1. 检查变道是否完成。
        //    两个判据取「或」：车道号变化（定位可信时最准）+ 横向位移过半条车道
        //    （车道号恒为 0 的路段上这是唯一可用的信号）。
        val laneIndexChanged = currentLane != 0 && originalLaneIndex != 0 && currentLane != originalLaneIndex
        val offsetCrossed = laneChangeConfirmedByOffset()
        if (laneIndexChanged || offsetCrossed) {
            Log.i(
                TAG,
                "✅ 变道完成: 车道号 $originalLaneIndex -> $currentLane, " +
                    "横移判据=$offsetCrossed"
            )
            handleLaneChangeCompleted()
            return null // 让 update 流程继续，进入下一阶段
        }

        // 2. 检查超时（12秒未完成变道则认为失败/取消）
        if (elapsed > 12000L) {
            Log.w(TAG, "⏱️ 变道超时 (12s)，标记为失败")
            lastOvertakeResult = OvertakeResult.FAILED
            pendingOvertakeStartTime = 0L
            originalLaneIndex = 0
            return null
        }

        // 3. 仍在变道中
        val direction = lastOvertakeDirection
        return createOvertakeStatus(data, "变道中", false, direction, 
            currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder)
    }
    
    /**
     * ✅ 优化：处理变道完成状态
     */
    private fun handleLaneChangeCompleted() {
        if (lastOvertakeResult == OvertakeResult.PENDING) {
            lastOvertakeResult = OvertakeResult.SUCCESS
            pendingOvertakeStartTime = 0L
            originalLaneIndex = 0
            startLeftInnerLatM = null
            Log.i(TAG, "✅ 变道成功完成")
        }
    }

    /**
     * 横移判据：从左内线相对自车的位置变化，判断有没有真的跨过一条车道。
     *
     * 车端 `carState.leftLatDist` 在 compact 契约里恒为 NaN，没法用来做这个判断；
     * 但 `modelV2.laneLines[1]`（左内线）在 5m 处的横向坐标是可信的：
     * 车道居中时约 −1.75m，跨到右侧车道后变成 +1.75m，位移约等于一个车道宽。
     */
    private fun laneChangeConfirmedByOffset(): Boolean {
        val start = startLeftInnerLatM ?: return false
        val current = roadContext.leftInnerLatM ?: return false
        val width = roadContext.laneWidthM?.takeIf { it in 2.0f..5.0f }
        val threshold = width?.let { it * LANE_CHANGE_OFFSET_RATIO } ?: LANE_CHANGE_OFFSET_FALLBACK_M
        return abs(current - start) >= threshold
    }

    /**
     * 当前车道 / 总车道数，**只认实测几何**（`OvertakeRoadContext` 里那一份）。
     *
     * 旧实现是「左侧路沿距离 / 2.5m + 1」，把车道宽当常量：城市 2.8~3.5m、
     * 高速 3.5~3.75m，同一条路换段就会错一条；更糟的是最左车道旁边的 1~2m
     * 硬路肩会被整除出「左边还有一条道」。
     *
     * 几何测不出来时返回 (0, 0) —— 「不知道第几道」比「猜错第几道」安全。
     * 高德车道数只在几何完全缺失时参与显示，不参与左右可行性判断。
     */
    private fun lanePosition(): Pair<Int, Int> {
        val ctx = roadContext
        if (ctx.currentLane > 0) {
            val total = when {
                ctx.totalLanes > 0 -> ctx.totalLanes
                navLaneCountCache > 0 -> maxOf(navLaneCountCache, ctx.currentLane)
                else -> 0
            }
            return ctx.currentLane to total
        }
        return 0 to 0
    }

    /**
     * 🆕 检查是否需要驶出高速/高架的车道提醒
     */
    private fun checkExitLaneReminder(
        data: XiaogeVehicleData,
        roadType: Int?,
        segAssistantAction: Int?,
        tbtMainText: String?,
        currentLane: Int,
        totalLanes: Int
    ): String? {
        // 1. 检查道路类型：只在高速公路(0)或快速路(6)时才提醒
        // 注意：道路类型限制仅用于驶出提醒，不影响超车功能
        if (roadType != 0 && roadType != 6) return null
        
        // 2. 检查是否接近出口
        // 方案A: 检查 segAssistantAction (1表示驶出)
        // 方案B: 检查 TBT 文本和距离
        val isExiting = segAssistantAction == 1 || 
                      (data.tbtDist > 0 && data.tbtDist < EXIT_TBT_DIST_THRESHOLD && 
                       (tbtMainText?.contains("出口") == true || tbtMainText?.contains("驶出") == true))
        
        if (!isExiting) return null
        
        // 3. 检查是否在最右侧车道
        // 高速公路(roadType=0)时，如果 totalLanes > 1，最右侧通常是第 totalLanes 车道
        // 用户提到：高速时则忽略应急车道。通常模型识别出的 totalLanes 已经是不含应急车道的行驶车道。
        if (totalLanes > 1 && currentLane < totalLanes) {
            val now = System.currentTimeMillis()
            if (now - lastLaneReminderTime > LANE_REMINDER_COOLDOWN_MS) {
                lastLaneReminderTime = now
                playGotoSound()
                return "请靠右行驶以准备驶出"
            }
        }
        
        return null
    }

    private fun playGotoSound() {
        try {
            ensureSoundPool()
            val id = soundIdGoto ?: return
            if (soundLoadedMap[id] == true) {
                soundPool?.play(id, 1f, 1f, 1, 0, 1f)
                Log.i(TAG, "🎵 播放驶出提醒音效 (go_to.mp3)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ 播放驶出提醒音效失败: ${e.message}")
        }
    }

    // 注意：checkLaneChangeProgress 的 2 参数版本已移除（与 4 参数版本逻辑重复）
    // 统一使用 checkLaneChangeProgress(data, currentLane, totalLanes, laneReminder) 版本

    /**
     * ✅ 优化：检查返回原车道条件
     *
     * **2026-11-28（S0-1）**：回正也是一次真实的横向变道，必须过与超车同一套**安全**门禁。
     * 之前这条链只查 `checkReturnConditions`（是否完全超越 / 效率 / 盲区来车），
     * 于是超车后 30 秒记忆窗口内会出现：出口前自动向右回正、驾驶员打转向灯时同时下发回正、
     * 踩刹车减速时照样回正 —— 这三条都是 `checkPrerequisites` 本来就能拦住的。
     *
     * `forReturn = true` 只跳过"值不值得超"的收益类判据（前车距离 / 前车速度差 / 限速高低），
     * 安全类判据（授权、驾驶员接管、道路类型、转向点、车速、变道中）全部保留。
     *
     * **2026-11-28（R-2）** 补齐三处仍然漏掉的：
     * 1. D 区硬护栏（实线 / 弯道曲率 / 目标车道过窄 / 盲区 / 侧向目标）本来只在
     *    [evaluateSide] 里，回正没调用它 —— 于是隧道口白实线、急弯、右侧收窄成硬路肩时
     *    照样下发回正。现在与超车共用同一次 [evaluateSide]。
     * 2. 统一的变道动作冷却：本函数排在 `update()` 第 7 步、冷却检查在第 8 步，
     *    回正不受冷却约束 → 刚变完道就能立刻再变回去，体感像"车自己来回晃"。
     * 3. 下发成功后进入 PENDING：否则物理执行期间 `checkPrerequisites` 的"变道中"
     *    拦不住新一轮超车，状态卡也不会显示"变道中"。
     *
     * 拨杆模式（mode 1）直接返回 null：横向动作由驾驶员发起，这里不发指令，
     * 也不该清空原车道记忆或冒充"返回原车道请求"（旧实现会同时做这两件错事）。
     */
    private fun checkReturnToOriginalLane(
        data: XiaogeVehicleData,
        overtakeMode: Int,
        roadType: Int?,
        currentLane: Int,
        totalLanes: Int,
        laneReminder: String?
    ): OvertakeStatusData? {
        if (overtakeMode != 2) return null
        if (!checkReturnConditions(data)) return null

        val carState = data.carState ?: return null
        val modelV2 = data.modelV2 ?: return null
        val now = System.currentTimeMillis()

        // 1. 统一动作冷却。注意 `update()` 里本函数在冷却检查**之前**，
        //    不在这里自己查一遍就等于绕过了它。
        val adaptiveCooldown = config.getAdaptiveParameter("ACTION_COOLDOWN", config.getActionCooldownMs())
            .coerceIn(MIN_ACTION_COOLDOWN_MS, MAX_ACTION_COOLDOWN_MS)
        if (lastOvertakeActionTime > 0 && now - lastOvertakeActionTime < adaptiveCooldown) {
            // 冷却期内直接不介入：状态卡由第 8 步的"冷却中"负责，
            // 这里再出一张卡会把"还要等几秒"的信息盖住。
            return null
        }

        // 2. 安全类门禁（授权 / 驾驶员接管 / 道路类型 / 转向点 / 车速 / 变道中）
        val gate = checkPrerequisites(data, roadType, forReturn = true)
        if (gate is CheckResult.Fail) {
            // 刻意**不**resetLaneMemory：条件恢复后下一帧自然重试；
            // 只把原因显示到状态卡，否则用户会看到车"该回不回"却没有任何解释。
            return createOvertakeStatus(
                data, "回正已暂缓", false, null,
                blockingReason = "回正暂缓：${gate.reason}",
                currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder,
            )
        }

        val returnDirection = if (netLaneChanges > 0) "RIGHT" else "LEFT"

        // 3. 与超车同一套 D 区硬护栏：线型 / 曲率 / 目标车道宽度 / 盲区 / 侧向目标。
        //    只评估回正方向这一侧，避免把另一侧的理由混进状态卡。
        val sideEval = evaluateSide(returnDirection, carState, modelV2)
        if (!sideEval.feasible) {
            return createOvertakeStatus(
                data, "回正已暂缓", false, null,
                blockingReason = "回正暂缓：${sideEval.reason}",
                currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder,
            )
        }
        // 目标侧没有可行驶车道：大概已经开到匝道/路肩边上了，此时"回正"没有落点。
        // 超车侧把 lanes==0 当软信号（还有其它判据兜底），回正侧这里直接当硬约束。
        if (sideEval.lanes == 0) {
            val sideText = if (returnDirection == "LEFT") "左侧" else "右侧"
            return createOvertakeStatus(
                data, "回正已暂缓", false, null,
                blockingReason = "回正暂缓：${sideText}无可行驶车道",
                currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder,
            )
        }

        // 通道忙时上一轮已经试过：不要每帧重发，也不要沉默地一直「返回原车道请求」。
        if (now - lastReturnAttemptAtMs < RETURN_RETRY_INTERVAL_MS) {
            val remaining = ((RETURN_RETRY_INTERVAL_MS - (now - lastReturnAttemptAtMs)) / 1000 + 1)
            return createOvertakeStatus(
                data, "返回原车道重试中", false, returnDirection,
                blockingReason = "返回指令通道忙，${remaining} 秒后重试",
                currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder,
            )
        }

        lastReturnAttemptAtMs = now
        val accepted = sendLaneChangeCommand(returnDirection)
        if (accepted) {
            // 返回原车道同样是一次变道：要播报、要写冷却。
            // 旧实现既不响也不写冷却，用户只看到「返回原车道请求」一行字，
            // 而紧接着又能立刻发起一次超车 —— 体感像「自己乱变道」。
            playLaneChangeSound(returnDirection)
            lastOvertakeActionTime = now
            resetLaneMemory()
            // 进入"变道中"：让 checkLaneChangeProgress 跟踪完成/12s 超时，
            // 也让 checkPrerequisites 的"变道中"在物理执行期间拦住新的超车。
            lastOvertakeDirection = returnDirection
            lastOvertakeResult = OvertakeResult.PENDING
            pendingOvertakeStartTime = now
            originalLaneIndex = currentLane
            startLeftInnerLatM = roadContext.leftInnerLatM
            Log.i(TAG, "🔄 返回原车道: $returnDirection")
        }
        return createOvertakeStatus(
            data, if (accepted) "返回原车道请求" else "变道请求未发送", false,
            returnDirection.takeIf { accepted },
            blockingReason = if (accepted) null else "设备未连接或命令通道忙",
            currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder,
        )
    }
        
    /**
     * ✅ 优化：评估超车条件并执行决策
     */
    private fun evaluateOvertakeConditions(
        data: XiaogeVehicleData,
        overtakeMode: Int,
        roadType: Int?,
        currentLane: Int,
        totalLanes: Int,
        laneReminder: String?,
        tbtMainText: String?
    ): OvertakeStatusData {
        // 🆕 检查超车操作冷却时间 (🆕 自适应冷却: E)
        val now = System.currentTimeMillis()
        val timeSinceLastAction = now - lastOvertakeActionTime
        val adaptiveCooldown = config.getAdaptiveParameter("ACTION_COOLDOWN", config.getActionCooldownMs())
            .coerceIn(MIN_ACTION_COOLDOWN_MS, MAX_ACTION_COOLDOWN_MS)
        activeCooldownMs = adaptiveCooldown
        
        if (lastOvertakeActionTime > 0 && timeSinceLastAction < adaptiveCooldown) {
            gateFailures += GateFailure(OvertakeGate.COOLDOWN,
                "剩余 ${(adaptiveCooldown - timeSinceLastAction) / 1000} 秒")
            val remainingCooldown = adaptiveCooldown - timeSinceLastAction
            val remainingSec = String.format(Locale.US, "%.1f", remainingCooldown / 1000.0)
            logThrottled("cooldown", "⏱️ 超车冷却中，剩余 $remainingSec 秒", Log.DEBUG)
            return createOvertakeStatus(
                data,
                "冷却中",
                false,
                null,
                blockingReason = "超车操作冷却中，剩余 $remainingSec 秒",
                cooldownRemaining = remainingCooldown,
                currentLane = currentLane,
                totalLanes = totalLanes,
                laneReminder = laneReminder
            )
        }
        
        // 上一次指令因通道不可用而彻底失败：短暂静默，避免每帧都去撞同一个通道。
        // 这里刻意用 5 秒而不是 20 秒的超车冷却 —— 通道忙是瞬时故障，不该让超车停 20 秒。
        if (lastSendFailureAtMs > 0 && now - lastSendFailureAtMs < SEND_FAILURE_COOLDOWN_MS) {
            gateFailures += GateFailure(OvertakeGate.CHANNEL, "上一次指令未入队，短暂静默中")
            return createOvertakeStatus(
                data, "变道请求未发送", false, null,
                blockingReason = "指令通道不可用，${(SEND_FAILURE_COOLDOWN_MS - (now - lastSendFailureAtMs)) / 1000 + 1} 秒后重试",
                currentLane = currentLane,
                totalLanes = totalLanes,
                laneReminder = laneReminder)
        }

        // 检查前置条件
        val prerequisites = checkPrerequisites(data, roadType)
        if (prerequisites is CheckResult.Fail) {
            gateFailures += GateFailure(prerequisites.gate, prerequisites.reason)
            lastSteeringAngleDeg = null
            lastOvertakeResult = OvertakeResult.CONDITION_NOT_MET
            return createOvertakeStatus(data, "监控中", false, null, 
                blockingReason = prerequisites.reason,
                currentLane = currentLane,
                totalLanes = totalLanes,
                laneReminder = laneReminder)
        }
        
        // 检查是否需要超车
        val overtakeCheck = shouldOvertake(data)
        if (overtakeCheck is CheckResult.Fail) {
            gateFailures += GateFailure(overtakeCheck.gate, overtakeCheck.reason)
            debounceCounter = 0
            lastSteeringAngleDeg = null
            lastOvertakeResult = OvertakeResult.CONDITION_NOT_MET
            return createOvertakeStatus(data, "监控中", false, null, 
                blockingReason = overtakeCheck.reason,
                currentLane = currentLane,
                totalLanes = totalLanes,
                laneReminder = laneReminder)
        }
        
        // 方向盘稳定性（软信号）：转角突变只重置连续计数，不再单独否决一次决策。
        val steerDeg = data.carState?.steeringAngleDeg?.takeIf { it.isFinite() }
        val previousSteer = lastSteeringAngleDeg
        if (steerDeg != null && previousSteer != null &&
            abs(steerDeg - previousSteer) > STEERING_STABILITY_DELTA_DEG) {
            debounceCounter = 0
        }
        lastSteeringAngleDeg = steerDeg

        // 先算一次左右评估，只为拿软信号：两侧都无车道 / 线置信度过低 → 多确认 2 帧。
        val (leftSoft, rightSoft) = evaluateSides(data)
        val bothNoLane = leftSoft.lanes == 0 && rightSoft.lanes == 0
        val lowConfidence = minOf(leftSoft.laneProb ?: 1f, rightSoft.laneProb ?: 1f) < LOW_LANE_PROB_SOFT
        val extraFrames = if (bothNoLane || lowConfidence) SOFT_EXTRA_CONFIRM_FRAMES else 0
        val requiredFrames = config.getDebounceFrames() + extraFrames

        debounceCounter++
        if (debounceCounter < requiredFrames) {
            gateFailures += GateFailure(OvertakeGate.DEBOUNCE,
                "连续确认 $debounceCounter/$requiredFrames 帧" +
                    if (extraFrames > 0) "（软信号追加 $extraFrames 帧）" else "")
            return createOvertakeStatus(data, "监控中", true, null,
                currentLane = currentLane,
                totalLanes = totalLanes,
                laneReminder = laneReminder)
        }
        
        // 评估超车方向（已通过连续确认）
        var decision = checkOvertakeConditions(data)
        var suppressedByBias = false
        
        // 🆕 导航方向偏好只在**决策出来之后**参与：与偏好相反才收紧，同向放行。
        //    旧实现是「距离 < 1km 且有偏好 → 一律禁止」，连「导航让左转、本车也往左变」
        //    这种刚好正确的场景一起拦了。
        val bias = tbtBias
        if (decision != null && bias != null && decision.direction != bias && tbtRequiresLateral &&
            data.tbtDist in 1..TBT_BIAS_DISTANCE_THRESHOLD
        ) {
            val vEgoKph = (data.carState?.vEgo ?: 0f) * 3.6f
            val reverseBlockM = (turnBlockDistanceM(vEgoKph) * TURN_REVERSE_BLOCK_FACTOR).toInt()
            if (data.tbtDist in 1 until reverseBlockM) {
                Log.i(
                    TAG,
                    "🛑 反向变道抑制：导航偏好 $bias，本车想往 ${decision.direction}，" +
                        "距离 ${data.tbtDist}m < ${reverseBlockM}m"
                )
                decision = null
                suppressedByBias = true
                gateFailures += GateFailure(OvertakeGate.TBT_BIAS,
                    "与导航方向相反的变道被抑制（偏好 $bias，距转向点 ${data.tbtDist}m）")
            } else {
                // 距离还远：不直接禁，只把「速度差」门槛按距离加码
                val vLead = data.modelV2?.lead0?.v ?: 0f
                val speedDiff = (vEgoKph - vLead * 3.6f)
                val ratio = ((data.tbtDist.coerceIn(reverseBlockM, TBT_BIAS_DISTANCE_THRESHOLD) - reverseBlockM)
                    .toFloat() / (TBT_BIAS_DISTANCE_THRESHOLD - reverseBlockM).coerceAtLeast(1))
                val requiredSpeedDiff = 40f - ratio * 25f   // 近端 40km/h → 3km 处 15km/h
                if (speedDiff < requiredSpeedDiff) {
                    Log.i(
                        TAG,
                        "⚖️ 反向变道抑制：偏好 $bias，距离 ${data.tbtDist}m，" +
                            "要求速度差 ${requiredSpeedDiff.toInt()}km/h（当前 ${speedDiff.toInt()}km/h）"
                    )
                    decision = null
                    suppressedByBias = true
                    gateFailures += GateFailure(OvertakeGate.TBT_BIAS,
                        "反向变道速度差不足（距转向点 ${data.tbtDist}m）")
                }
            }
        }

        if (decision != null) {
            return handleOvertakeDecision(data, decision, overtakeMode, currentLane, totalLanes, laneReminder)
        } else {
            // 超车方向不可行，重置防抖计数
            debounceCounter = 0
            lastOvertakeResult = OvertakeResult.CONDITION_NOT_MET
            // 两侧其实都可行、只是被导航方向偏好压掉的，要说清楚，不能只显示「监控中」
            val blockingReason = if (suppressedByBias) {
                "与导航方向相反的变道已抑制（偏好 $bias，距转向点 ${data.tbtDist}m）"
            } else {
                generateBlockingReason(data) ?: "条件不足，暂不发起变道"
            }
            return createOvertakeStatus(data, if (suppressedByBias) "导航抑制" else "监控中", false, null, 
                blockingReason = blockingReason,
                currentLane = currentLane,
                totalLanes = totalLanes,
                laneReminder = laneReminder)
        }
    }
    
    /**
     * ✅ 优化：处理超车决策
     *
     * 自动模式**先发送、后播报**：只有指令真的进了发送队列才播放提示音。
     * 这样「听到声音」= 「指令已经发出去」，不会再出现「只响不动」。
     * 拨杆模式仍然只播确认音（指令由驾驶员拨杆产生）。
     */
    private fun handleOvertakeDecision(
        data: XiaogeVehicleData,
        decision: OvertakeDecision,
        overtakeMode: Int,
        currentLane: Int,
        totalLanes: Int,
        laneReminder: String?
    ): OvertakeStatusData {
        val carState = data.carState
        val lead0 = data.modelV2?.lead0

        val queued = if (overtakeMode == 2) {
            sendAndAnnounce(decision, data, currentLane)
        } else {
            handleManualOvertakeMode(decision)
            true
        }

        if (queued) {
            lastOvertakeDirection = decision.direction
            debounceCounter = 0
        }

        // 记录日志
        logOvertakeDecision(decision, carState, lead0, overtakeMode, queued)

        return createOvertakeStatus(
            data,
            when {
                overtakeMode != 2 -> "可超车"
                queued -> "变道请求已入队"
                else -> "变道请求未发送"
            },
            queued,
            decision.direction.takeIf { queued },
            blockingReason = if (queued) null else "指令通道忙（设备未连接或上一条指令仍在发送），正在重试",
            currentLane = currentLane,
            totalLanes = totalLanes,
            laneReminder = laneReminder
        )
    }

    /**
     * 下发变道指令；**入队成功才播报**。失败时登记短重试，不占用 20 秒超车冷却。
     */
    private fun sendAndAnnounce(
        decision: OvertakeDecision,
        data: XiaogeVehicleData,
        currentLane: Int,
    ): Boolean {
        val direction = decision.direction
        if (!sendLaneChangeCommand(direction)) {
            gateFailures += GateFailure(OvertakeGate.CHANNEL, "变道指令未入队，登记短重试")
            commandRetry = CommandRetry(
                direction = direction,
                attempts = 1,
                nextAttemptAtMs = System.currentTimeMillis() + COMMAND_RETRY_INTERVAL_MS,
            )
            Log.w(TAG, "⚠️ 变道指令未入队（通道忙），${COMMAND_RETRY_INTERVAL_MS}ms 后重试: $direction")
            return false
        }

        commandRetry = null
        // 先发后播：入队成功才响，避免「播报过但没下发」
        playLaneChangeSound(direction)
        recordOvertakeStart(direction, data, currentLane)
        lastOvertakeResult = OvertakeResult.PENDING
        pendingOvertakeStartTime = System.currentTimeMillis()
        // ⚠️ 冷却必须在这里写：9.9.12 把它从「播报」挪走之后忘了补回来，
        // 自动模式于是完全没有 20 秒冷却 —— 变道完成后条件仍满足就立刻再变一条道，
        // 能从最右一路变到最左。写在「入队成功」这一行才是对的：
        // 通道忙不写（不占用冷却），真正发出去才写。
        lastOvertakeActionTime = System.currentTimeMillis()
        Log.i(TAG, "✅ 变道指令已入队并播报: $direction, 原因: ${decision.reason}")
        return true
    }

    /**
     * 通道忙时的补发。只重试「发送」，不重新做决策（决策已经成立），
     * 但每次补发前仍然快速过一遍前置条件与方向可行性 —— 这 1~2 秒里
     * 盲区来车、驾驶员接管、车道线变化都必须能拦下来。
     */
    private fun processCommandRetry(
        data: XiaogeVehicleData,
        roadType: Int?,
        currentLane: Int,
        totalLanes: Int,
        laneReminder: String?,
    ): OvertakeStatusData? {
        val retry = commandRetry ?: return null
        val now = System.currentTimeMillis()
        if (now < retry.nextAttemptAtMs) {
            return createOvertakeStatus(
                data, "变道请求重试中", false, null,
                blockingReason = "指令通道忙，正在补发 ${retry.direction}",
                currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder,
            )
        }

        if (checkPrerequisites(data, roadType) is CheckResult.Fail ||
            shouldOvertake(data) is CheckResult.Fail ||
            checkOvertakeConditions(data)?.direction != retry.direction
        ) {
            Log.w(TAG, "❌ 变道补发取消：条件已变化 ${retry.direction}")
            gateFailures += GateFailure(OvertakeGate.CHANNEL, "补发前条件已变化，取消 ${retry.direction}")
            clearCommandRetry()
            return createOvertakeStatus(
                data, "监控中", false, null,
                blockingReason = "条件已变化，取消补发",
                currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder,
            )
        }

        if (sendLaneChangeCommand(retry.direction)) {
            playLaneChangeSound(retry.direction)
            recordOvertakeStart(retry.direction, data, currentLane)
            lastOvertakeResult = OvertakeResult.PENDING
            pendingOvertakeStartTime = now
            lastOvertakeDirection = retry.direction
            lastOvertakeActionTime = now
            clearCommandRetry()
            Log.i(TAG, "✅ 变道指令补发成功: ${retry.direction}（第 ${retry.attempts} 次重试）")
            return createOvertakeStatus(
                data, "变道请求已入队", false, retry.direction,
                currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder,
            )
        }

        retry.attempts++
        if (retry.attempts > COMMAND_RETRY_LIMIT) {
            clearCommandRetry()
            lastSendFailureAtMs = now
            gateFailures += GateFailure(OvertakeGate.CHANNEL, "补发重试耗尽，暂停 ${SEND_FAILURE_COOLDOWN_MS}ms")
            Log.w(TAG, "❌ 变道指令补发失败，已重试 ${COMMAND_RETRY_LIMIT} 次，暂停 ${SEND_FAILURE_COOLDOWN_MS}ms")
            return createOvertakeStatus(
                data, "变道请求未发送", false, null,
                blockingReason = "指令通道不可用（设备未连接或持续占用）",
                currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder,
            )
        }
        retry.nextAttemptAtMs = now + COMMAND_RETRY_INTERVAL_MS
        return createOvertakeStatus(
            data, "变道请求重试中", false, null,
            blockingReason = "指令通道忙，正在补发 ${retry.direction}",
            currentLane = currentLane, totalLanes = totalLanes, laneReminder = laneReminder,
        )
    }

    /**
     * ✅ 优化：处理拨杆超车模式
     */
    private fun handleManualOvertakeMode(decision: OvertakeDecision) {
        val now = System.currentTimeMillis()
        if (now - lastConfirmSoundTime >= CONFIRM_SOUND_COOLDOWN_MS) {
            playConfirmSound(decision.direction)
            lastConfirmSoundTime = now
            // 🆕 记录超车操作时间（播放确认音）
            lastOvertakeActionTime = now
            Log.i(TAG, "🔔 拨杆模式播放确认音: ${decision.direction}, 原因: ${decision.reason}")
        } else {
            val remainingCooldown = (CONFIRM_SOUND_COOLDOWN_MS - (now - lastConfirmSoundTime)) / 1000
            Log.d(TAG, "⏱️ 拨杆模式冷却中，剩余${remainingCooldown}秒")
        }
    }

    /**
     * ✅ 优化：记录超车决策日志
     */
    private fun logOvertakeDecision(
        decision: OvertakeDecision,
        carState: CarStateData?,
        lead0: LeadData?,
        overtakeMode: Int,
        queued: Boolean,
    ) {
        val logContext = if (carState != null && lead0 != null) {
            ", 本车${(carState.vEgo * 3.6f).toInt()}km/h, 前车${(lead0.v * 3.6f).toInt()}km/h, 距离${lead0.x.toInt()}m"
        } else {
            ""
        }

        if (overtakeMode == 2) {
            logThrottled(
                "auto_overtake_send",
                (if (queued) "📤 自动超车请求已入队: " else "⚠️ 自动超车指令未入队: ") +
                    "${decision.direction}, 原因: ${decision.reason}$logContext",
            )
        }
    }

    /**
     * ✅ 优化：检查前置条件（必须全部满足）
     * 简化版：只保留6项必要检查
     * 优化：使用快速失败原则，先检查最可能失败的条件
     * @param data 车辆数据
     * @param roadType 道路类型（高德地图 ROAD_TYPE）。自动超车仅限高速/快速路
     * @return CheckResult 检查结果
     */
    private fun checkPrerequisites(
        data: XiaogeVehicleData,
        roadType: Int?,
        /**
         * true = 本次判定是「返回原车道」而不是「发起超车」。
         *
         * 两类判据必须分开（2026-11-28，S0-1）：
         * - **安全类**（道路类型 / 授权 / 驾驶员接管 / 转向点 / 变道中 / 车速）：
         *   两种情况都要过，回正同样是一次横向变道；
         * - **收益类**（前车距离、前车是否明显慢于限速、限速够不够高）：
         *   只回答"值不值得超"。刚超完车时前车条件天然不满足，
         *   拿它拦回正等于"永远回不去"，所以 forReturn 时跳过。
         */
        forReturn: Boolean = false,
    ): CheckResult {
        val carState = data.carState ?: return CheckResult.Fail("车辆状态缺失")
        val modelV2 = data.modelV2 ?: return CheckResult.Fail("模型数据缺失")
        
        // ✅ 优化：快速失败 - 先检查最可能失败的条件
        
        // 0. 自动超车只允许在受控道路；城市交叉口、辅路和未知道路必须降级为不请求。
        if (roadType !in CONTROLLED_ACCESS_ROAD_TYPES) {
            return CheckResult.Fail("仅高速/快速路可自动超车（道路类型需新鲜）", OvertakeGate.ROAD_TYPE)
        }

        // 1. 必须由 CP 主动控制。App 只提出一次候选请求，不得在未接管的状态下发起变道。
        if (data.systemState?.active != true || data.controlsState?.active != true) {
            return CheckResult.Fail("CP 驾驶辅助未激活", OvertakeGate.AUTHORITY)
        }

        // 2. 驾驶员接管、制动/油门、转向灯或转向故障均立即取消候选请求。
        if (carState.steeringPressed == true || carState.brakePressed || carState.gasPressed == true) {
            return CheckResult.Fail("驾驶员正在接管", OvertakeGate.DRIVER_TAKEOVER)
        }
        if (carState.leftBlinker || carState.rightBlinker) {
            return CheckResult.Fail("转向灯已开启", OvertakeGate.DRIVER_TAKEOVER)
        }
        if (carState.steerFaultTemporary || carState.steerFaultPermanent || carState.standstill) {
            return CheckResult.Fail("转向控制不可用", OvertakeGate.DRIVER_TAKEOVER)
        }
        
        // 3. 转向点：只有「这个动作真的要本车横向移动」且距离已小于变道余量时才禁超。
        //    旧实现是「tbtDist < 2000 一律禁」，可高速上每 1~2km 就有出口/分岔，
        //    哪怕本车只是沿主路直行也会被拦 —— 这是自动超车「平时几乎不触发」的主因。
        if (tbtRequiresLateral) {
            val blockM = turnBlockDistanceM(carState.vEgo * 3.6f)
            if (data.tbtDist in 1 until blockM) {
                return CheckResult.Fail("接近转向点 (${data.tbtDist}m < ${blockM}m)", OvertakeGate.TURN_POINT)
            }
        }
        
        // 4. 若系统正在变道，禁止新的超车（快速失败）
        // 🆕 适配：由于 Python 端不再发送 laneChangeState，我们使用本地状态判断
        if (lastOvertakeResult == OvertakeResult.PENDING) {
            return CheckResult.Fail("变道中", OvertakeGate.LANE_CHANGE_IN_PROGRESS)
        }
        
        // ── 以下是「收益类」判据：仅用于决定是否发起超车，回正时跳过（见 forReturn 注释）
        if (!forReturn) {
            // 5. 前车存在、距离合适且置信度够（快速失败）
            val lead0 = modelV2.lead0
            // B 组取消了「前车距离上限」设置项：固定 100m，与远距条件 30~100m 同源，
            // 也顺手删掉那个被 max(...,100) 吃掉的失效风格系数。
            if (lead0 == null || lead0.x >= FIXED_MAX_LEAD_DISTANCE_M || lead0.prob < 0.5f) {
                return CheckResult.Fail("前车距离过远或置信度不足", OvertakeGate.LEAD)
            }
            // 5b. 距前车**太近**（< 20m）：先减速拉开，不在这时变道。
            //     20m 在 120km/h 下只有 0.6s 车头时距，并出去会把后车逼到刹车，也可能擦到前车。
            if (lead0.x < MIN_LEAD_GAP_M) {
                return CheckResult.Fail(
                    "距前车仅 ${lead0.x.roundToInt()}m (< ${MIN_LEAD_GAP_M.roundToInt()}m)，先减速拉开",
                    OvertakeGate.LEAD,
                )
            }

            // 6. 道路限速必须够高（**限速牌上的数**，不是本车速度）。
            //    城市道路 30~60 的限速下超车没有意义且风险高。
            //    限速数据缺失（null）时不在这里否决 —— 已经由「只能在高速/快速路」的
            //    ROAD_TYPE 门禁兜底；拿不到限速就当作没有这条判据，而不是当作 0。
            val limitKph = roadLimitKph
            if (limitKph != null && limitKph < MIN_ROAD_LIMIT_KPH) {
                return CheckResult.Fail(
                    "道路限速 ${limitKph}km/h (< ${MIN_ROAD_LIMIT_KPH}km/h)，不做自动超车",
                    OvertakeGate.ROAD_LIMIT,
                )
            }
        }

        // 7. 速度满足要求（使用可配置参数，最低 70 km/h）
        val minOvertakeSpeedKph = config.getMinOvertakeSpeedKph()
        val minOvertakeSpeedMs = minOvertakeSpeedKph * MS_PER_KMH
        if (carState.vEgo < minOvertakeSpeedMs) {
            return CheckResult.Fail("速度过低 (< ${minOvertakeSpeedKph.toInt()} km/h)", OvertakeGate.SPEED)
        }

        // 8. 前车必须**明显慢于道路限速**，才值得超。
        //    - 有限速：前车速度 ≤ 限速 − 5km/h 才超（限速 120、前车 118 属于正常车流，
        //      超过去毫无收益，反而连着变两次道）；
        //    - 无限速：回退到「前车 ≥ 50km/h 且明显慢于本车」的老口径，避免堵车误判。
        if (!forReturn) {
            val lead0 = modelV2.lead0 ?: return CheckResult.Pass
            val leadSpeedKmh = lead0.v * 3.6f
            val limitKph = roadLimitKph
            if (limitKph != null) {
                val requiredMaxLeadKph = limitKph - MIN_LEAD_SPEED_DEFICIT_KPH
                if (leadSpeedKmh > requiredMaxLeadKph) {
                    return CheckResult.Fail(
                        "前车 ${leadSpeedKmh.roundToInt()}km/h 未明显低于限速 ${limitKph}km/h" +
                            "（需 ≤ ${requiredMaxLeadKph.roundToInt()}），无超车收益",
                        OvertakeGate.SPEED,
                    )
                }
            } else {
                val minLeadSpeed = 50.0f  // 统一使用50 km/h作为最低速度阈值
                if (leadSpeedKmh < minLeadSpeed) {
                    return CheckResult.Fail("前车速度过低 (< ${minLeadSpeed.toInt()} km/h)", OvertakeGate.SPEED)
                }
            }
        }
        
        // 曲率与方向盘不再在这里重复判定：
        // · 曲率统一由 [evaluateSide] → LaneChangeGuard.rejectReason 分侧检查（D 区硬护栏）；
        // · 方向盘降级为软信号，只在 [evaluateOvertakeConditions] 的连续确认阶段要求转角稳定。
        
        return CheckResult.Pass
    }
    
    /**
     * 判断是否需要超车
     * @return CheckResult 检查结果
     */
    private fun shouldOvertake(data: XiaogeVehicleData): CheckResult {
        val carState = data.carState ?: return CheckResult.Fail("车辆状态缺失", OvertakeGate.DATA)
        val lead0 = data.modelV2?.lead0 ?: return CheckResult.Fail("前车数据缺失", OvertakeGate.LEAD)
        
        // 方案3：远距离超车支持（优先检查）
        if (checkEarlyOvertakeConditions(data)) {
            return CheckResult.Pass
        }
        
        val vEgo = carState.vEgo
        val vLead = lead0.v
        
        // 前车速度明显低于本车（只检查速度差，移除速度比例检查）
        val speedDiff = vEgo - vLead

        // 使用可配置参数（只检查速度差）
        val speedDiffThreshold = config.getSpeedDiffThresholdKph() * MS_PER_KMH  // 转换为 m/s
        val needsOvertake = speedDiff >= speedDiffThreshold
        return if (needsOvertake) {
            CheckResult.Pass
        } else {
            CheckResult.Fail("速度差不足 (< ${config.getSpeedDiffThresholdKph().toInt()} km/h)", OvertakeGate.SPEED)
        }
    }
    
    /**
     * 左右两侧都评估一遍，然后**严格按「先左后右」定方向**。
     *
     * 这是一条由驾驶习惯（超车道在左）与用户口径共同决定的硬规则：
     * 左侧可行就一定往左；只有左侧被硬护栏拦下（实线 / 盲区 / 窄车道 / 曲率）时才看右侧。
     *
     * 9.9.16 曾经改成「车道数 > 线置信度 > 导航同向」打分比较，理由是「右侧有两条空车道就别挤左边」。
     * 实际效果是两侧都可行时经常选右，与超车道习惯、与用户反复强调的口径都不一致，
     * 已回退为左侧优先；打分只作为日志里的诊断信息保留，**不再参与选向**。
     */
    private fun checkOvertakeConditions(data: XiaogeVehicleData): OvertakeDecision? {
        val (left, right) = evaluateSides(data)

        // 不是新增硬条件：两侧都明确报告 0 条可行驶车道时，本来就没有「可去的方向」。
        // 软信号只在单侧为 0 时降分，两侧都为 0 不能选出一个方向来下发。
        if (left.lanes == 0 && right.lanes == 0) {
            gateFailures += GateFailure(OvertakeGate.NO_DIRECTION, "两侧均无可行驶车道，没有可去的方向")
            return null
        }
        // 左侧优先：左可行就绝不去右。
        //
        // `lanes == 0` 在 evaluateSide 里只是「软信号降分不否决」，但**选向**时它是一条事实：
        // 车端明确说左边 0 条车道，那就是没路，不能因为「左侧优先」往左变。
        // null（测不出来）不算没路，仍然允许左侧优先。
        val leftUsable = left.feasible && left.lanes != 0
        val rightUsable = right.feasible && right.lanes != 0
        val best = when {
            leftUsable -> left
            rightUsable -> right
            else -> return null
        }
        val other = if (best.direction == "LEFT") right else left

        val why = buildString {
            append(if (best.direction == "LEFT") "左超车" else "右超车")
            append("（车道 ")
            append(best.lanes?.toString() ?: "?")
            append(" 条，线置信度 ")
            append("%.2f".format(best.laneProb ?: 0f))
            // 打分只留作诊断：看得出「这次虽然走了左，但右打分更高」这种历史回归
            append("，打分 ")
            append("%.1f".format(best.score))
            append("）")
            if (best.direction == "LEFT") {
                when {
                    !other.feasible -> {
                        append("，右侧不可用：")
                        append(other.reason)
                    }
                    other.lanes == 0 -> {
                        append("，右侧没有可行驶车道：")
                        append(other.reason)
                    }
                    else -> append("，右侧同样可行但按左侧优先")
                }
            } else {
                append("，左侧不可用：")
                append(left.reason)
            }
        }
        return OvertakeDecision(best.direction, why)
    }

    /**
     * 左右两侧各算一次并缓存。防抖阶段为了读取软信号会先调一次，决策阶段再调一次；
     * 门禁快照在输出时按文本去重，不会重复显示。
     */
    private fun evaluateSides(data: XiaogeVehicleData): Pair<SideEvaluation, SideEvaluation> {
        val carState = data.carState
        val modelV2 = data.modelV2
        if (carState == null || modelV2 == null) {
            val unavailable = SideEvaluation("LEFT", false, "车辆或模型数据缺失", null, null, false)
            return unavailable to unavailable.copy(direction = "RIGHT")
        }
        val left = evaluateSide("LEFT", carState, modelV2)
        val right = evaluateSide("RIGHT", carState, modelV2)
        lastSideEvaluation = left to right
        return left to right
    }

    /**
     * 单侧变道可行性。
     *
     * 这里的每一条都是**硬约束**，顺序按「越硬、越便宜」排：先看线型（碰实线直接否），
     * 再看盲区（有人直接否），然后才是几何与置信度。
     */
    private fun evaluateSide(
        direction: String,
        carState: CarStateData,
        modelV2: ModelV2Data,
    ): SideEvaluation {
        val isLeft = direction == "LEFT"
        val sideText = if (isLeft) "左侧" else "右侧"
        val marking = if (isLeft) roadContext.leftMarking else roadContext.rightMarking
        val rawCode = if (isLeft) roadContext.leftMarkingCode else roadContext.rightMarkingCode
        val lanes = if (isLeft) roadContext.lanesToLeft else roadContext.lanesToRight
        // 变道要跨越的是**内线**：左变道 = laneLines[1]，右变道 = laneLines[2]
        val laneProb = modelV2.laneLineProbs.getOrNull(if (isLeft) 1 else 2)
        val sideLead = if (isLeft) modelV2.leadLeft else modelV2.leadRight
        val blindspot = if (isLeft) carState.leftBlindspot else carState.rightBlindspot
        val biasMatch = tbtBias == direction
        val codeText = if (rawCode != null && rawCode >= 0) "（原始码 $rawCode）" else ""

        val soft = mutableListOf<String>()
        fun hardFail(gate: OvertakeGate, reason: String): SideEvaluation {
            gateFailures += GateFailure(gate, reason)
            return SideEvaluation(direction, false, reason, lanes, laneProb, biasMatch, soft)
        }

        // D-1 线型 + 曲率（硬护栏，唯一检查曲率的地方；G1 不再重复判定）。
        // rejectReason 返回的线型问题只在 marking != Dashed 时出现，其余都是曲率问题。
        //
        // 口径（9.9.x 收紧）：**只要这个模式会真的下发变道**（拨杆 1 / 自动 2），就要求
        // 该侧内线被明确判定为虚线。原因很直接 —— 车端 `carState.leftLaneLine` 拿不到
        // 分类时是 -1（8082 vision 没开、ONNX 没跑、或旧值被冻住），此时「Unknown」
        // 既可能是虚线也可能是实线。以前只有自动模式(2)要求明确虚线，拨杆模式(1)把
        // Unknown 当放行，于是「左侧其实压着白实线，App 照样建议向左超车」。
        // 现在一律按「看不到就不赌」处理：实线/双线直接拒，未识别也拒，并在理由里
        // 说清是「实线」还是「没拿到分类」，方便现场区分是违规还是数据没开。
        com.jixiexiaoge.drivingassist.data.LaneChangeGuard.rejectReason(
            side = if (isLeft) com.jixiexiaoge.drivingassist.data.TurnDirection.Left
                   else com.jixiexiaoge.drivingassist.data.TurnDirection.Right,
            marking = marking,
            curve = roadContext.curve,
            requireDashed = activeOvertakeMode >= 1,
        )?.let {
            val gate = if (marking != com.jixiexiaoge.drivingassist.data.LaneMarking.Dashed) {
                OvertakeGate.MARKING
            } else OvertakeGate.CURVE
            return hardFail(gate, it + codeText)
        }

        // D-1.5 目标车道宽度（硬护栏）。
        // 3.0m 是国内行车道宽度的下限；实测比这更窄，多半是匝道、应急车道、收费站通道，
        // 或者外侧根本不是一条行车道（模型把路肩外沿当成了线）。这种地方变过去既不好走
        // 也不合法。`null` **不算窄** —— 量不出来时放行，交给下面「车道宽不可测」的软信号降分，
        // 否则一条车道线识别差的路段会把超车彻底禁掉。
        val targetWidthM = if (isLeft) roadContext.leftLaneWidthM else roadContext.rightLaneWidthM
        if (targetWidthM != null && targetWidthM < MIN_TARGET_LANE_WIDTH_M) {
            return hardFail(
                OvertakeGate.LANE_WIDTH,
                "${sideText}车道仅 ${"%.1f".format(targetWidthM)}m" +
                    "（< ${"%.1f".format(MIN_TARGET_LANE_WIDTH_M)}m），不往${sideText}变道",
            )
        }

        // D-2 盲区（车端 BSD 直读，最可信的一条）
        if (blindspot) return hardFail(OvertakeGate.BLINDSPOT, "${sideText}盲区有车")

        // D-3 侧向雷达目标：只拦「车尾 6m 往前」的目标，更后方的车不在盲区里
        if (sideLead?.status == true && sideLead.dRel >= SIDE_TARGET_BLOCK_FROM_M) {
            return hardFail(OvertakeGate.SIDE_TARGET, "${sideText}有车 (${sideLead.dRel.roundToInt()}m)")
        }

        // ── 以下三项为 9.9.16 起降级后的**软信号**：只降分 / 追加确认帧，不单独否决 ──
        if (lanes == 0) {
            soft += "${sideText}没有可行驶车道（软信号：降分）"
        }
        if (lanes == null) {
            val edge = if (isLeft) modelV2.meta?.distanceToRoadEdgeLeft ?: 0f
                        else modelV2.meta?.distanceToRoadEdgeRight ?: 0f
            if (edge < MIN_SIDE_LANE_EDGE_M) {
                soft += "${sideText}车道宽不可测且外线不可见（空间 ${"%.1f".format(edge)}m，软信号）"
            }
        }
        if (laneProb == null || laneProb < MIN_LANE_PROB) {
            soft += "${sideText}车道线置信度不足 (${"%.2f".format(laneProb ?: 0f)})（软信号）"
        }

        return SideEvaluation(
            direction = direction,
            feasible = true,
            reason = if (soft.isEmpty()) "${sideText}可用" else soft.joinToString("；"),
            lanes = lanes,
            laneProb = laneProb,
            biasMatch = biasMatch,
            softReasons = soft,
        )
    }

    /**
     * 发送变道命令
     * 发送命令给comma3（不播放提示音，因为已在2.5秒前播放）
     */
    private fun sendLaneChangeCommand(direction: String, playSound: Boolean = false): Boolean {
        // 决策侧（evaluateSide / 状态卡 / 播报音）与下发参数**共用同一套驾驶员视角**的
        // LEFT/RIGHT，这里不做任何对调（原因见文件顶部 `carrotLaneArg` 位置的长注释：
        // 车端 blinker_manager 就是标准约定）。对调过一次，代价是「播报向左、车往右变」。
        val arg = direction.trim().uppercase()
        return try {
            // 发送变道命令给comma3
            if (!networkManager.sendControlCommand("LANECHANGE", arg)) {
                Log.w(TAG, "变道请求未入队: 方向=$arg")
                return false
            }
            // 🆕 记录超车操作时间（发送变道命令）
            lastOvertakeActionTime = System.currentTimeMillis()
            Log.i(TAG, "📤 变道请求已入队（方向=$arg，与播报/状态卡一致）")
            
            // 🆕 可选：播放变道提示音（默认不播放，因为已在2.5秒前播放过）
            if (playSound) {
                playLaneChangeSound(direction)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "❌ 发送变道命令失败: ${e.message}", e)
            false
        }
    }
    
    /**
     * 播放变道提示音
     * 左变道播放left音效，右变道播放right音效
     */
    private fun playLaneChangeSound(direction: String) {
        try {
            ensureSoundPool()
            val idOpt = when (direction.uppercase()) {
                "LEFT" -> soundIdLeft
                "RIGHT" -> soundIdRight
                else -> {
                    Log.w(TAG, "⚠️ 未知的变道方向: $direction，不播放音效")
                    return
                }
            }
            val id = idOpt ?: return
            if (soundLoadedMap[id] == true) {
                soundPool?.play(id, 1f, 1f, 1, 0, 1f)
            } else {
                Log.d(TAG, "⏱️ 音效尚未加载完成: $direction")
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ 播放${direction}变道提示音失败: ${e.message}", e)
        }
    }

    private fun playConfirmSound(direction: String) {
        try {
            ensureSoundPool()
            val idOpt = when (direction.uppercase()) {
                "LEFT" -> soundIdLeftConfirm
                "RIGHT" -> soundIdRightConfirm
                else -> null
            }
            val id = idOpt ?: return
            if (soundLoadedMap[id] == true) {
                soundPool?.play(id, 1f, 1f, 1, 0, 1f)
            } else {
                Log.d(TAG, "⏱️ 确认音尚未加载完成: $direction")
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ 播放确认音失败(${direction}): ${e.message}", e)
        }
    }

    private fun ensureSoundPool() {
        if (soundPool != null) return
        
        soundPool = android.media.SoundPool.Builder().setMaxStreams(4).build().apply {
            setOnLoadCompleteListener { _, sampleId, status ->
                if (status == 0) {
                    soundLoadedMap[sampleId] = true
                    Log.d(TAG, "🎵 音效加载成功: ID=$sampleId")
                } else {
                    Log.e(TAG, "❌ 音效加载失败: ID=$sampleId, Status=$status")
                }
            }
        }
        
        soundIdLeft = soundPool?.load(context, R.raw.left, 1)
        soundIdRight = soundPool?.load(context, R.raw.right, 1)
        soundIdLeftConfirm = soundPool?.load(context, R.raw.left_confirm, 1)
        soundIdRightConfirm = soundPool?.load(context, R.raw.right_confirm, 1)
        soundIdGoto = soundPool?.load(context, R.raw.go_to, 1)
    }
    
    /**
     * 方案3：远距离超车支持（提前超车，提高通行效率）
     */
    private fun checkEarlyOvertakeConditions(data: XiaogeVehicleData): Boolean {
        // 道路类型检查已移除（carrotMan.roadcate 不再可用）
        // 远距离超车功能在所有道路类型上启用
        
        val carState = data.carState ?: return false
        val lead0 = data.modelV2?.lead0 ?: return false
        
        val vEgoKph = carState.vEgo * 3.6f
        val leadSpeedKph = lead0.v * 3.6f
        val leadDistance = lead0.x
        val speedDiff = vEgoKph - leadSpeedKph
        
        // 条件0：本车速度与速度差仍然受**用户配置**约束。
        // 旧实现走这条远距分支时完全跳过 minSpeed / speedDiff 两个滑杆，
        // 用户把阈值从 10 调到 25、最低速调到 120，远距条件照样放行 —— 配置形同虚设。
        val minSpeedKph = config.getMinOvertakeSpeedKph()
        if (vEgoKph < minSpeedKph) return false
        val requiredDiffKph = maxOf(EARLY_OVERTAKE_MIN_SPEED_DIFF_KPH, config.getSpeedDiffThresholdKph())
        if (speedDiff < requiredDiffKph) return false

        // 条件1：前车最低速度检查（避免堵车）
        if (leadSpeedKph < EARLY_OVERTAKE_MIN_LEAD_SPEED_KPH) return false
        
        // 条件2：前车速度 ≤ 80% 本车速度（🆕 使用自适应比例: E）
        val speedRatio = if (vEgoKph > 0.1f) leadSpeedKph / vEgoKph else 1.0f
        val adaptiveRatio = config.getAdaptiveParameter("EARLY_OVERTAKE_SPEED_RATIO", EARLY_OVERTAKE_SPEED_RATIO)
        if (speedRatio > adaptiveRatio) return false
        
        // 条件4：距离在 30-100 米范围内
        if (leadDistance < EARLY_OVERTAKE_MIN_DISTANCE || leadDistance > EARLY_OVERTAKE_MAX_DISTANCE) return false
        
        Log.i(TAG, "🚀 远距离超车触发: 前车${leadSpeedKph.toInt()}km/h vs 本车${vEgoKph.toInt()}km/h (慢${speedDiff.toInt()}km/h, 距离${leadDistance.toInt()}m)")
        return true
    }
    
    /**
     * 方案5：记录超车开始（用于返回原车道策略）
     * 优化：使用横向距离而非绝对车道号
     */
    private fun recordOvertakeStart(direction: String, data: XiaogeVehicleData, currentLane: Int) {
        // 记录原车道索引 (🆕 适配：用于本地判断变道进度)
        originalLaneIndex = currentLane
        // 记录变道起点的横向位置，供 laneChangeConfirmedByOffset 使用
        startLeftInnerLatM = roadContext.leftInnerLatM

        // 记录原车道位置（使用横向距离，更准确）
        if (originalLanePosition == null) {
            // compact 契约里 `carState.leftLatDist` 恒为 NaN（旧实现直接把 NaN 存进来，
            // 之后 `originalLanePosition == null` 永远不成立，记忆窗口再也重置不了）。
            // 现在优先用真实 leftLatDist，缺失时退到左内线横向坐标（米）。
            val leftLatDist = data.carState?.leftLatDist?.takeIf { it.isFinite() }
            originalLanePosition = leftLatDist ?: roadContext.leftInnerLatM
            laneMemoryStartTime = System.currentTimeMillis()
            Log.d(
                TAG,
                "🎯 开始原车道记忆: 横距=${originalLanePosition ?: "未知"}, " +
                    "车道索引: $originalLaneIndex, 方向: $direction"
            )
        }
        
        // 更新净变道数
        when (direction.uppercase()) {
            "LEFT" -> netLaneChanges++
            "RIGHT" -> netLaneChanges--
        }
        
        // 重置超越完成计时器
        overtakeCompleteTimer = 0L
    }
    
    /**
     * 方案5：检查返回原车道条件
     */
    private fun checkReturnConditions(data: XiaogeVehicleData): Boolean {
        // 没变过道就不需要返回。老实现还要求 `originalLanePosition != null`，
        // 但 compact 的 leftLatDist 恒为 NaN，那个条件在部分路段会永久挡住返回。
        if (netLaneChanges == 0) {
            return false
        }
        
        // 检查超时
        if (laneMemoryStartTime > 0 && 
            System.currentTimeMillis() - laneMemoryStartTime > MAX_LANE_MEMORY_TIME_MS) {
            Log.d(TAG, "⏰ 返回超时(30秒)，重置状态")
            resetLaneMemory()
            return false
        }
        
        // 检查是否完全超越
        if (!hasCompletelyOvertaken(data)) {
            return false
        }
        
        // 检查返回效率（需要8 km/h速度优势）
        if (!isReturnEfficient(data)) {
            return false
        }
        
        // 检查返回安全
        if (!isReturnSafe(data)) {
            return false
        }
        
        return true
    }
    
    /**
     * 方案5：判断是否完全超越
     * 优化：不仅检查侧方车辆，还检查原车道前车是否已在后方
     */
    private fun hasCompletelyOvertaken(data: XiaogeVehicleData): Boolean {
        // 使用 modelV2 数据（纯视觉方案）
        val targetSide = if (netLaneChanges > 0) "right" else "left"
        val targetLead = if (targetSide == "right") {
            data.modelV2?.leadRight
        } else {
            data.modelV2?.leadLeft
        }
        
        // 检查原车道前车是否已在后方（优化：结合横向位置判断）
        val lead0 = data.modelV2?.lead0
        if (lead0 != null && lead0.prob > 0.5f) {
            // ✅ 修复：使用横向位置判断前车是否在原车道
            // 根据 Python 端定义：y > 0 表示车辆在右侧，y < 0 表示车辆在左侧
            // netLaneChanges > 0 表示在左侧，原车道在右侧（y > 0）
            // netLaneChanges < 0 表示在右侧，原车道在左侧（y < 0）
            val targetY = if (netLaneChanges > 0) {
                // 在左侧，原车道在右侧，y 应该 > 0
                LANE_CENTER_OFFSET
            } else {
                // 在右侧，原车道在左侧，y 应该 < 0
                -LANE_CENTER_OFFSET
            }
            
            // 检查前车是否在原车道（横向位置接近 targetY）
            // 如果前车距离较近（< 20m）且横向位置接近原车道（|y - targetY| < 1.0m），说明仍在原车道前方
            if (lead0.x < NEAR_LEAD_DISTANCE && abs(lead0.y - targetY) < LANE_MATCH_TOLERANCE) {
                // 前车仍在前方20米内且在原车道，未完全超越
                overtakeCompleteTimer = 0L
                return false
            }
        }
        
        // 目标侧无车或距离很远，已超越
        if (targetLead == null || !targetLead.status || targetLead.dRel > 50f) {
            // 等待一段时间确保完全超越
            if (overtakeCompleteTimer == 0L) {
                overtakeCompleteTimer = System.currentTimeMillis()
            }
            return System.currentTimeMillis() - overtakeCompleteTimer >= OVERTAKE_COMPLETE_DURATION_MS
        }
        
        // 重置计时器
        overtakeCompleteTimer = 0L
        return false
    }
    
    /**
     * 方案5：检查返回效率
     */
    private fun isReturnEfficient(data: XiaogeVehicleData): Boolean {
        val carState = data.carState ?: return false
        val currentSpeed = carState.vEgo * 3.6f
        // 巡航速度已移除（carrotMan.desiredSpeed 不再可用），使用当前速度作为参考
        
        // 获取目标车道（返回方向）的速度预期
        // 使用 modelV2 数据（纯视觉方案）
        val targetSide = if (netLaneChanges > 0) "right" else "left"
        val targetLead = if (targetSide == "right") {
            data.modelV2?.leadRight
        } else {
            data.modelV2?.leadLeft
        }
        
        val targetSpeed = if (targetLead == null || !targetLead.status) {
            // 目标车道无车，假设可以达到更高速度（当前速度 + 10 km/h）
            currentSpeed + TARGET_SPEED_BOOST_KPH
        } else {
            // ✅ 修复：目标车道有车，预期速度受前车限制
            // vRel 是相对速度 (m/s)，需要加上本车速度才是目标车道前车的绝对速度
            (carState.vEgo + targetLead.vRel) * 3.6f
        }
        
        // 当前车道的预期速度
        val lead0 = data.modelV2?.lead0
        val currentSpeedExpected = if (lead0 == null) {
            currentSpeed  // 无前车时使用当前速度
        } else {
            lead0.v * 3.6f
        }
        
        // 需要至少8 km/h的速度优势（🆕 使用自适应阈值: B + E）
        val baseAdvantage = RETURN_MIN_SPEED_ADVANTAGE_KPH
        val adaptiveAdvantage = config.getAdaptiveParameter("RETURN_MIN_SPEED_ADVANTAGE", baseAdvantage)
        
        // 🆕 动态调整：如果在超车道时间过长，逐步降低返回门槛 (B)
        val timeInOvertakeLane = if (laneMemoryStartTime > 0) System.currentTimeMillis() - laneMemoryStartTime else 0L
        val timeBonus = when {
            timeInOvertakeLane > 30000L -> 10.0f // 超过30秒，大幅降低门槛
            timeInOvertakeLane > 15000L -> {
                // 15秒到30秒之间，从 2km/h 线性增加到 10km/h
                2.0f + (timeInOvertakeLane - 15000f) / 15000f * 8.0f
            }
            else -> 0f
        }
        
        val finalThreshold = (adaptiveAdvantage - timeBonus).coerceAtLeast(1.0f) // 最低保留 1km/h 优势
        val speedAdvantage = targetSpeed - currentSpeedExpected
        
        if (speedAdvantage < finalThreshold) {
            // logThrottled("return_eff", "⏳ 返回效率不足: 优势 ${speedAdvantage.toInt()}km/h < 阈值 ${finalThreshold.toInt()}km/h", Log.DEBUG)
            return false
        }
        return true
    }
    
    /**
     * 方案5：检查返回安全
     */
    private fun isReturnSafe(data: XiaogeVehicleData): Boolean {
        // 使用 modelV2 数据（纯视觉方案）
        val targetSide = if (netLaneChanges > 0) "right" else "left"
        val rawLead = if (targetSide == "right") {
            data.modelV2?.leadRight
        } else {
            data.modelV2?.leadLeft
        }
        // 与变道可行性同一套口径：车尾 6m 之后的目标不算占位，否则高速上永远「不返回」
        val targetLead = rawLead?.takeIf { it.status && it.dRel >= SIDE_TARGET_BLOCK_FROM_M }
        
        val blindspot = if (targetSide == "right") {
            data.carState?.rightBlindspot ?: false
        } else {
            data.carState?.leftBlindspot ?: false
        }
        
        // 盲区检查
        if (blindspot) {
            return false
        }
        
        // 目标车道无车，安全返回
        if (targetLead == null) {
            return true
        }
        
        // 目标车道有车，判断是否安全
        val carState = data.carState ?: return false
        val currentSpeed = carState.vEgo * 3.6f
        val targetRelativeSpeed = targetLead.vRel * 3.6f
        
        // 目标车道车辆比我们快+5km/h以上，且距离安全
        if (targetRelativeSpeed > SAFE_PASS_REL_SPEED_KPH) {
            val safeDistance = kotlin.math.max(SAFE_DISTANCE_MIN, currentSpeed * SAFE_DISTANCE_FACTOR)
            return targetLead.dRel > safeDistance
        }
        
        // 目标车道车辆距离超过50米，安全返回
        if (targetLead.dRel > 50f) {
            return true
        }
        
        return false
    }
    
    /**
     * 方案5：重置车道记忆
     */
    private fun resetLaneMemory() {
        originalLanePosition = null
        netLaneChanges = 0
        laneMemoryStartTime = 0L
        overtakeCompleteTimer = 0L
        startLeftInnerLatM = null
    }
    
    /**
     * 🆕 创建超车状态数据
     * @param statusText 状态文本
     * @param canOvertake 是否可以超车
     * @param lastDirection 最后超车方向
     * @param blockingReason 阻止超车的原因
     * @param cooldownRemaining 冷却剩余时间（毫秒），如果为null则自动计算
     */
    private fun createOvertakeStatus(
        data: XiaogeVehicleData,
        statusText: String,
        canOvertake: Boolean,
        lastDirection: String?,
        blockingReason: String? = null,  // 🆕 阻止超车的原因
        cooldownRemaining: Long? = null, // 🆕 冷却剩余时间（毫秒），如果为null则自动计算
        currentLane: Int = 0,           // 🆕 当前车道
        totalLanes: Int = 0,            // 🆕 总车道数
        laneReminder: String? = null    // 🆕 车道提醒
    ): OvertakeStatusData {
        // 🆕 自动计算冷却剩余时间（如果未指定）
        val calculatedCooldown = cooldownRemaining ?: run {
            if (lastOvertakeActionTime > 0) {
                val elapsed = System.currentTimeMillis() - lastOvertakeActionTime
                if (elapsed < activeCooldownMs) {
                    activeCooldownMs - elapsed
                } else {
                    null  // 冷却已完成
                }
            } else {
                null  // 没有操作记录
            }
        }
        
        return OvertakeStatusData(
            statusText = statusText,
            canOvertake = canOvertake,
            lastDirection = lastDirection,
            blockingReason = blockingReason,
            cooldownRemaining = calculatedCooldown,
            currentLane = currentLane,
            totalLanes = totalLanes,
            laneReminder = laneReminder,
            roadSummary = roadSummaryText(),
            blockedGates = gateFailures.distinctBy { it.text }.map { it.text },
        )
    }

    /** 状态卡上那一行「左线 虚线(10) · 右线 实线(11) · R≈420m · 限速 100km/h · 左宽3.2m」。 */
    private fun roadSummaryText(): String {
        val marking = roadContext
        val curve = marking.curve
        val curveText = curve.radiusM?.let { "R≈${it.roundToInt()}m" } ?: "曲率未知"
        val accelText = curve.lateralAccelMps2?.let { " · ${"%.1f".format(it)} m/s²" } ?: ""
        // 后面括号里的是**车端原始码**：编码为「颜色(十位) + 线型(个位)，0 虚线 / 1 实线 /
        // 4 双线」（见 LaneChangeGuard 与 opendbc/car/car.capnp:260）。
        // 把原始码显示出来，现场一眼能确认解码有没有跑偏。
        fun label(value: com.jixiexiaoge.drivingassist.data.LaneMarking, code: Int?): String =
            if (code != null && code >= 0) "${value.labelZh}($code)" else value.labelZh
        // 限速与两侧实测车道宽：这两条是本轮新增的硬判据，现场要能直接核对
        val limitText = roadLimitKph?.let { "限速 ${it}km/h" } ?: "限速未知"
        val widthText = buildList {
            marking.leftLaneWidthM?.let { add("左宽${"%.1f".format(it)}m") }
            marking.rightLaneWidthM?.let { add("右宽${"%.1f".format(it)}m") }
        }.joinToString(" · ")
        return "左线 ${label(marking.leftMarking, marking.leftMarkingCode)} · " +
            "右线 ${label(marking.rightMarking, marking.rightMarkingCode)} · " +
            "$curveText$accelText · $limitText" +
            if (widthText.isBlank()) "" else " · $widthText"
    }
    
    /**
     * 清除补发状态。**不再写 lastOvertakeActionTime** —— 只有「真正入队」才算一次操作，
     * 否则一次通道忙就会把 20 秒冷却一起写上，表现为「响过一声之后长时间不再尝试」。
     */
    private fun clearCommandRetry() {
        commandRetry?.let {
            Log.d(TAG, "🔄 清除变道补发状态: ${it.direction}")
            commandRetry = null
        }
    }

    fun suspendForIncompleteTelemetry() {
        clearCommandRetry()
        debounceCounter = 0
        lastSteeringAngleDeg = null
        resetLaneMemory()
        lastOvertakeDirection = null
        lastOvertakeResult = OvertakeResult.NONE
        pendingOvertakeStartTime = 0L
        originalLaneIndex = 0
    }
    
    /**
     * 🆕 生成阻止超车的原因（当左右都不能超车时）
     * 优化：复用 checkFeasibility 逻辑，消除冗余
     */
    private fun generateBlockingReason(data: XiaogeVehicleData): String? {
        val (left, right) = lastSideEvaluation
        val failures = listOfNotNull(
            left?.takeUnless { it.feasible }?.reason,
            right?.takeUnless { it.feasible }?.reason,
        )
        if (failures.isNotEmpty()) return failures.joinToString("；")
        // 软信号不是「未通过」，但要让现场知道为什么多等了几帧
        val soft = listOfNotNull(left, right).flatMap { it.softReasons }
        if (soft.isNotEmpty()) return "软信号（不拦截）：" + soft.joinToString("；")
        // 两侧都通过却没决策，说明是被导航方向 / 曲率等上层条件压掉的
        return if (left == null && right == null) "左右车道均不可用" else null
    }

    /**
     * 🆕 检查 TBT 方向偏好 (D)
     * 根据导航文本判断接下来的走向
     */
    /**
     * 从 TBT 主文本判断导航偏好方向。
     *
     * 只看文本，不看距离 —— 调用方自己决定「多远以内才生效」，因为
     * 「禁超」和「反向抑制」用的距离窗口不一样。
     */
    private fun biasDirectionFromText(tbtMainText: String?): String? {
        if (tbtMainText.isNullOrBlank()) return null
        return when {
            tbtMainText.contains("左") -> "LEFT"
            tbtMainText.contains("右") || tbtMainText.contains("出口") || tbtMainText.contains("驶出") -> "RIGHT"
            else -> null
        }
    }

    /**
     * 这个导航动作要不要本车横向移动。
     *
     * 高速公路「沿当前道路继续行驶」哪怕 300m 后就是出口，也不需要本车变道；
     * 旧实现只看距离就把整条链路禁掉，是自动超车触发率极低的主因。
     *
     * @param segAssistantAction 高德分段辅助动作，1 = 驶出
     */
    private fun maneuverRequiresLateral(tbtMainText: String?, segAssistantAction: Int?): Boolean {
        if (segAssistantAction == 1) return true
        val text = tbtMainText ?: return false
        return LATERAL_MANEUVER_KEYWORDS.any { text.contains(it) }
    }

    /**
     * 转向点前多少米停止超车：按当前车速 8 秒的行程，夹在 450~1600m。
     *
     * 120km/h → 960m；100km/h → 800m；80km/h → 640m。既保证有足够距离从
     * 超车道回到出口车道，也不会像固定 2000m 那样把所有超车都拦死。
     */
    private fun turnBlockDistanceM(vEgoKph: Float): Int {
        val raw = (vEgoKph.takeIf { it.isFinite() && it > 0f } ?: 80f) * TURN_BLOCK_SECONDS
        val clamped = raw.coerceIn(MIN_TURN_BLOCK_M, MAX_TURN_BLOCK_M)
        // 驾驶风格仍然作用于这条距离：保守 ×1.3，激进 ×0.8
        val styleFactor = when (config.getDrivingStyle()) {
            DRIVING_STYLE_CONSERVATIVE -> 1.3f
            DRIVING_STYLE_AGGRESSIVE -> 0.8f
            else -> 1f
        }
        return (clamped * styleFactor).toInt().coerceIn(MIN_TURN_BLOCK_M.toInt(), 2000)
    }

    /**
     * 清理资源，释放 SoundPool 等原生资源
     */
    fun cleanup() {
        try {
            clearCommandRetry()
            resetLaneMemory()
            logThrottleMap.clear()
            // 释放 SoundPool 原生资源（避免内存泄漏）
            soundPool?.release()
            config.cleanup()
            soundPool = null
            soundIdLeft = null
            soundIdRight = null
            soundIdLeftConfirm = null
            soundIdRightConfirm = null
            soundIdGoto = null
            soundLoadedMap.clear()
            lastLaneReminderTime = 0L
            Log.i(TAG, "🧹 自动超车管理器资源已清理")
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ 清理自动超车管理器资源失败: ${e.message}")
        }
    }
}
