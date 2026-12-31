package com.jixiexiaoge.drivingassist.data

/**
 * `lateralPlan.latDebugText` 的解析结果 —— **车端自己算的车道宽**。
 *
 * 车端 `selfdrive/controls/lib/lateral_planner.py:267` 每帧拼出这个字符串，
 * 也就是车机 UI 底部显示的那一行：
 *
 * ```
 * lanemode | 2.5m | 3.0m | 3.0m | offset=12.3cm turn=45km/h
 *            ↑左相邻  ↑本车道  ↑右相邻
 * ```
 *
 * 三个宽度的来源（同一份 `LateralPlanner`）：
 * - 左相邻 = `md.meta.laneWidthLeft`（`modeld.py:645` 每帧由模型写出）
 * - 本车道 = `lateral_planner` 融合后的 `LP.lane_width`
 * - 右相邻 = `md.meta.laneWidthRight`
 *
 * 这是 7000 上**唯一**能拿到的真实车道宽数值：
 * compact 契约不转发 `modelV2.meta`（`compact_state.py` 的 modelV2 只有
 * frameId..modelExecutionTime），只有 `latDebugText` 这个文本把它们带出来。
 * 我们从 `laneLines` 反推的宽度是几何估算，而这份是车端横向规划真正在用的量。
 *
 * 前导词 `lanemode` / `laneless` 表示横向规划当前是否在用车道线
 * （`self.lanelines_active`）。laneless 时三个宽度仍会打印（是模型/缓存值），
 * 所以不做丢弃，只记录该标志 —— 由上层决定要不要信。
 */
internal data class LateralDebug(
    /** true = lanemode（横向规划在用车道线）；false = laneless；null = 前缀不认识 */
    val laneMode: Boolean? = null,
    /** 左相邻车道宽（米） */
    val leftWidthM: Float? = null,
    /** 本车道宽（米） */
    val egoWidthM: Float? = null,
    /** 右相邻车道宽（米） */
    val rightWidthM: Float? = null,
    /** 规划的横向偏移（厘米），lanemode 才有 */
    val offsetCm: Float? = null,
    /** 弯道限速目标（km/h），lanemode 才有 */
    val turnSpeedKph: Float? = null,
) {
    val hasAnyWidth: Boolean get() = leftWidthM != null || egoWidthM != null || rightWidthM != null
}

internal object LateralDebugText {
    /** 车道宽合理区间：低于 1.5m 是没初始化/压线，高于 6m 是把匝道口当车道 */
    private const val MIN_WIDTH_M = 1.5f
    private const val MAX_WIDTH_M = 6.0f

    private val WIDTH = Regex("""(-?\d+(?:\.\d+)?)\s*m""")
    private val OFFSET = Regex("""offset=(-?\d+(?:\.\d+)?)\s*cm""")
    private val TURN = Regex("""turn=(-?\d+(?:\.\d+)?)\s*km/h""")

    /**
     * 解析失败或一个宽度都没拿到时返回 null —— 让上层回退到几何估算，
     * 而不是把 0.0m 当成「车道宽度为零」。
     */
    fun parse(text: String?): LateralDebug? {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val parts = raw.split('|').map { it.trim() }
        // 必须至少有 lanemode/laneless + 三个宽度
        if (parts.size < 4) return null

        fun widthAt(index: Int): Float? {
            val part = parts.getOrNull(index) ?: return null
            val value = WIDTH.find(part)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: return null
            return value.takeIf { it.isFinite() && it in MIN_WIDTH_M..MAX_WIDTH_M }
        }

        val head = parts[0].lowercase()
        val laneMode = when {
            head.contains("lanemode") -> true
            head.contains("laneless") -> false
            else -> null
        }

        val left = widthAt(1)
        val ego = widthAt(2)
        val right = widthAt(3)
        if (left == null && ego == null && right == null) return null

        val tail = parts.drop(4).joinToString("|")
        return LateralDebug(
            laneMode = laneMode,
            leftWidthM = left,
            egoWidthM = ego,
            rightWidthM = right,
            offsetCm = OFFSET.find(tail)?.groupValues?.getOrNull(1)?.toFloatOrNull()
                ?.takeIf { it.isFinite() },
            turnSpeedKph = TURN.find(tail)?.groupValues?.getOrNull(1)?.toFloatOrNull()
                ?.takeIf { it.isFinite() },
        )
    }
}

/**
 * 从 7000 compact 的 `lateralPlan` 里取车道宽。
 *
 * `lateralPlan` 的通道号是 12，字段顺序：`useLaneLines / latDebugText / position /
 * distances / laneChangeState / laneChangeDirection`（`compact_state.py:340`），
 * App 侧的 schema 已在 `CompactStateDecoder` 里对齐。
 */
internal fun CompactTelemetry.lateralDebug(): LateralDebug? =
    LateralDebugText.parse(fresh("lateralPlan")?.frame?.values?.get("latDebugText") as? String)
