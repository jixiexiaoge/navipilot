@file:Suppress("FunctionNaming")

package com.jixiexiaoge.drivingassist.ui.components

import androidx.compose.runtime.Composable
import com.jixiexiaoge.drivingassist.data.DashboardSnapshot

@Composable
internal fun NavigationAndLimitsDetails(snapshot: DashboardSnapshot) {
    DashboardPanelGroup(
        snapshot,
        "导航与限速",
        listOf("result", "navigation", "navi-events", "navi-signal"),
        valueMap = { id, value ->
            // `cam` / `section` / `vturn` 这些是协议原码，speedReason() 早就把 15 种来源
            // 翻成了「电子眼约束」「区间测速约束」……之前只在没人调用的卡片里用过。
            if (id == "speed-source") speedReason(value) else value
        },
    )
}
