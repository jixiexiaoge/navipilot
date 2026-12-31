package com.jixiexiaoge.drivingassist.data

/**
 * 车端 `AutoTurnControl`（ATC）四档取值。
 *
 * 权威来源是车端 `carrot_settings.json` 的 schema（min 0 / max 3）与
 * `carrot_serv.py::update_auto_turn()` 的门控：
 *
 * | 值 | `atcType` 是否发布 | 是否参与速度 | 含义 |
 * |---|---|---|---|
 * | 0 | 否（强制 `none`） | 否 | 关闭（默认值） |
 * | 1 | 是 | 否 | 只提示 / 只做变道动作 |
 * | 2 | 是 | 是 | 变道或转弯 + 控速 |
 * | 3 | 否 | 是 | 只控速，不发状态 |
 *
 * 注意：ATC **只能压低速度**，它参与的是最终期望速度的 `min()`，永远不会把车开快。
 */
object AtcMode {
    /** 关闭：默认值，`atcType` 被强制成 `none`。 */
    const val OFF = 0

    /** 只提示：发布 `atcType`，但不改车速。 */
    const val PROMPT = 1

    /** 变道/转弯 + 控速：既有状态也有速度。 */
    const val TURN = 2

    /** 只控速：速度参与 `min()`，但不发 `atcType`。 */
    const val SPEED_ONLY = 3

    val VALID = 0..3
}

/**
 * 把 7000 `/api/params_bulk` 读回来的任意类型统一成 0..3；无法判定时返回 null。
 *
 * 车端参数是文本存储，不同版本可能回 `2` / `"2"` / `2.0` / 甚至布尔，
 * 所以四种都要认。**超出 0..3 视为无效**——与其猜它的含义，不如让 UI 显示未知，
 * 至少不会把 4 当成「只控速」开出去。
 */
internal fun parseAtcMode(raw: Any?): Int? = when (raw) {
    is Boolean -> if (raw) AtcMode.PROMPT else AtcMode.OFF
    is Number -> raw.toInt().takeIf { it in AtcMode.VALID }
    is String -> raw.trim().toIntOrNull()?.takeIf { it in AtcMode.VALID }
    else -> null
}

/** 档位的人话说明，用于 Toast / 无障碍描述。 */
internal fun atcModeLabel(mode: Int?): String = when (mode) {
    AtcMode.OFF -> "关闭"
    AtcMode.PROMPT -> "只提示"
    AtcMode.TURN -> "变道+控速"
    AtcMode.SPEED_ONLY -> "只控速"
    else -> "未知"
}

/**
 * 驾驶卡圆牌上的短标签。
 *
 * 圆牌只有 92 设计单位见方（约 40dp），写中文会挤成一团，
 * 所以圆里只放数字，这一行留给无障碍描述与调试日志。
 */
internal fun atcModeShortLabel(mode: Int?): String = when (mode) {
    AtcMode.OFF -> "OFF"
    AtcMode.PROMPT -> "HINT"
    AtcMode.TURN -> "TURN"
    AtcMode.SPEED_ONLY -> "SPD"
    else -> "--"
}
