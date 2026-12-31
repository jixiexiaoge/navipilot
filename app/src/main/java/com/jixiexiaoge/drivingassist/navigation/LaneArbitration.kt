package com.jixiexiaoge.drivingassist.navigation

/**
 * 车道「数量 / 自车位置 / 可见性」的**仲裁**（纯逻辑，可单测）。
 *
 * 三件事分开算，不能谁后来谁覆盖：
 * - **数量**：AIDL `LineInfoModel` 结构长度优先 —— `turn_info`/`available` 必须与它等长，
 *   日志只在这一路缺失时兜底；
 * - **自车位置**：只有日志 `laneNum` 给得出，且必须 ≤ 数量（否则不是同一帧，作废）；
 * - **可见性**：必须**有 AIDL 结构**。日志只能证明"引擎里有个车道数"，
 *   它没有逐车道箭头/可通行信息，撑不起一张车道图。
 *   2026-11-24 修正：以前日志单独也能让车道图"可见"，于是 AIDL 明确 HIDE
 *   （路口结束 / 撤图）之后，下一秒的日志又把图复活了 —— 撤销屏障形同不存在。
 *
 * 自车位置另有一条：`laneNum` 的**基准未标定**（左起第几个？1-based 还是 0-based 没有
 * 独立证据），所以默认 `current = -1`；只有 `laneCurrentCalibrated = true` 才下发。
 */
internal object LaneArbitration {

    data class Result(
        val count: Int,
        /** 1-based；-1 = 未知 */
        val current: Int,
        val recommended: List<Boolean>,
        val available: List<Boolean?>,
        val visible: Boolean,
        /** 数量是否来自 AIDL 结构（false = 只有日志数量） */
        val fromAidl: Boolean,
    )

    fun of(
        aidlCount: Int,
        aidlRecommended: List<Boolean> = emptyList(),
        aidlAvailable: List<Boolean?> = emptyList(),
        logCount: Int? = null,
        logCurrent: Int? = null,
        navigating: Boolean,
        /**
         * `laneNum` 的基准是否已标定。
         *
         * 未标定时一律 -1：把"可能是左起第 2 条"当成"就是第 2 条"发给车端，
         * 比"未知"更糟（车端会画错自车位置）。
         */
        laneCurrentCalibrated: Boolean = false,
    ): Result {
        val a = aidlCount.coerceAtLeast(0)
        val l = logCount?.takeIf { it in 1..12 }
        val count = if (a > 0) a else (l ?: 0)
        val fromAidl = a > 0
        // 自车索引只认日志，且必须已标定 + 落在本帧数量范围内，否则宁可未知
        val current = if (laneCurrentCalibrated) {
            logCurrent?.takeIf { count > 0 && it in 1..count } ?: -1
        } else {
            -1
        }
        // 逐车道信息只来自 AIDL：长度必须与 count 一致，否则整组丢弃（防串位）
        val recommended = if (fromAidl && aidlRecommended.size == a) aidlRecommended else emptyList()
        val available = if (fromAidl && aidlAvailable.size == a) aidlAvailable else emptyList()
        // 有结构才算"有车道图"；只有日志数量时 visible=false（日志不能复活已撤销的图）
        val visible = navigating && count > 0 && fromAidl
        return Result(count, current, recommended, available, visible, fromAidl)
    }
}
