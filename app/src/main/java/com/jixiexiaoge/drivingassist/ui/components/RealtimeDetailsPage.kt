@file:Suppress("FunctionNaming", "MagicNumber")

package com.jixiexiaoge.drivingassist.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jixiexiaoge.drivingassist.data.CarrotDisplaySnapshot
import com.jixiexiaoge.drivingassist.bydprobe.BydRoadPreview
import com.jixiexiaoge.drivingassist.data.NavigationReception
import com.jixiexiaoge.drivingassist.data.TelemetryAvailability
import com.jixiexiaoge.drivingassist.data.DashboardSnapshot
import com.jixiexiaoge.drivingassist.navigation.AmapDisplayState
import com.jixiexiaoge.drivingassist.navigation.AmapNavigationDisplay
import com.jixiexiaoge.drivingassist.navigation.NaviDeliverySnapshot
import com.jixiexiaoge.drivingassist.ui.theme.Surface900
import com.jixiexiaoge.drivingassist.ui.theme.TextSecondary
import com.jixiexiaoge.drivingassist.ui.utils.localized

/**
 * 「导航与车辆数据」详情页（8.1.47）。
 *
 * 主页原来在地图下方堆了一列文字卡（行程条 / 巡航灯组 / 巡航道路 / 导航对照 /
 * 数据与诊断 / 告警与规划）。开车时这些卡片把主页挤成两屏，而真正要看的只有
 * 地图 + Dashpilot + 九宫格。8.1.47 起整列搬到本页：
 *
 * - 入口：点 Dashpilot 驾驶卡上的**自车**（`drive-view-car`）
 * - 出口：页头返回箭头，或系统返回键（由 [RealTimePage] 的 BackHandler 接管）
 * - 主页不再滚动，本页自己滚动，数据源与之前完全一致，没有第二套取数逻辑
 */
@Composable
internal fun RealtimeDetailsPage(
    amap: AmapNavigationDisplay?,
    vehicle: CarrotDisplaySnapshot?,
    delivery: NaviDeliverySnapshot,
    routeReady: Boolean,
    snapshot: DashboardSnapshot?,
    onBack: () -> Unit,
    onAboutClick: () -> Unit,
    modifier: Modifier = Modifier,
    bydPreview: BydRoadPreview? = null,
) {
    Column(modifier.fillMaxSize().background(Surface900)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 2.dp, bottom = 2.dp)
                .testTag("details-header"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("details-back")) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = localized("返回主页", "Back to home"),
                    tint = Color.White,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    localized("导航与车辆数据", "Navigation & vehicle data"),
                    color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                )
                Text(
                    localized("高德广播 · 7000 回传 · 7714 下发", "AMap · 7000 · 7714"),
                    color = TextSecondary, fontSize = 11.sp,
                )
            }
        }
        Column(
            Modifier.fillMaxWidth().weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 2.dp)
                .testTag("realtime-details"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (bydPreview != null) {
                BydPreviewDetails(bydPreview, vehicle, delivery)
                if (snapshot != null) NavigationAndLimitsDetails(snapshot)
            } else if (amap != null) {
                // 行程信息放第一行（8.1.46 从折叠区提上来的位置，这里继续放最上）
                JourneyStrip(amap, vehicle, routeReady)
                // 高德巡航灯组（红绿灯 7.9.59 起改成胶囊画进驾驶卡，不再走这里）
                NaviCruiseLampsRow(amap)
                // 高德巡航道路（仅巡航态且数据新鲜时出现）
                AmapCruiseRoadCard(amap)
                // 高德 / 车端导航对照（含 7714 下发状态）：没有车端快照时不画，
                // 否则整张卡都是「—」，反而挡住下面的内容
                if (vehicle != null) {
                    NavigationComparisonCard(amap, vehicle, delivery, routeReady)
                }

                // 8.1.46 起「高德详细数据」「7000 回传核对」合并成一张
                if (amap.state == AmapDisplayState.Fresh || snapshot != null) {
                    CollapsibleCard(
                        title = localized("数据与诊断", "Data & diagnostics"),
                        subtitle = localized(
                            "高德原始广播 · 7000 回传 · 测速/区间/灯组",
                            "AMap raw · 7000 telemetry · events/sections/lamps",
                        ),
                        tag = "data-diagnostics",
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (amap.state == AmapDisplayState.Fresh) {
                                AmapNavigationCard(amap, routeReady)
                            }
                            if (snapshot != null) {
                                NavigationAndLimitsDetails(snapshot)
                            }
                        }
                    }
                }
            }
            if (snapshot != null) {
                DashboardDetailBlocks(snapshot)
            }
            // 关于 / 版本：原导航页点应用名进入，导航页删除后放在本页末尾
            TextButton(
                onClick = onAboutClick,
                modifier = Modifier.fillMaxWidth().testTag("about-entry"),
            ) {
                Text(
                    localized("关于 CP搭子 · 版本与致谢", "About · version and credits"),
                    color = TextSecondary,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

@Composable
private fun BydPreviewDetails(map: BydRoadPreview, vehicle: CarrotDisplaySnapshot?, delivery: NaviDeliverySnapshot) {
    val accent = Color(0xFF67D4FF)
    val feedbackSource = vehicle?.takeIf { it.navigationAvailability == TelemetryAvailability.Fresh }
    val guiding = feedbackSource?.takeIf { it.navigation == NavigationReception.Guiding }
    Column(
        Modifier.fillMaxWidth().background(Color(0xFF102234)).padding(12.dp).testTag("byd-road-preview"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("比亚迪高德 · ${map.scene}", color = accent, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        val quality = when {
            map.offRoute || map.confirming -> "已撤下旧路线引导"
            !map.navigating || map.current == null -> "等待有效引导"
            map.roadType == null || map.junctions.isEmpty() -> "引导可用 · 道路或车道信息不全"
            else -> "当前动作、道路与车道信息有效"
        }
        Info(quality)
        map.horizon?.let { h ->
            h.rampAheadM?.let { Info("约 $it 米后可能进入匝道", emphasis = true) }
            h.limitAheadM?.let { Info("约 $it 米后路段限速 ${h.nextLimitKph} km/h（地图预告）") }
            h.bendAheadM?.let { Info("约 $it 米后路线转折（地图估算）") }
            if (h.forkAhead) Info("前方存在复杂岔路，请核对出口")
            if (h.parallel) Info("当前路段有平行道路，请核对主辅路")
        }
        map.junctions.forEachIndexed { index, lanes ->
            val title = if (index == 0) "当前路口" else "随后第 $index 个路口"
            Text("$title  ${lanes.joinToString("  |  ")}", color = Color.White, fontSize = 15.sp)
        }
        if (map.junctions.isNotEmpty()) Info("★ 地图推荐，不代表本车位置或变道许可")
        Text("地图引导 / 车端回传", color = accent, fontWeight = FontWeight.Bold)
        fun feedback(action: com.jixiexiaoge.drivingassist.data.ReceivedGuidance?) =
            listOfNotNull(action?.distanceM?.let { "$it 米" }, action?.text).joinToString(" · ").ifEmpty { "—" }
        Info("当前：${map.current ?: "—"} / ${feedback(guiding?.currentGuidance)}")
        Info("随后航段：${map.next ?: "—"} / ${feedback(guiding?.nextGuidance)}")
        Info("地图原始限速 / 车端采用：${map.limitKph ?: "—"} / ${guiding?.adoptedLimitKph ?: "—"} km/h")
        val recommendations = guiding?.navigationLanes?.recommendedIndices
        val labels = recommendations?.joinToString("、") { (it + 1).toString() }?.ifEmpty { "无推荐" }
        Info("车端推荐（左起）：${labels ?: "—"}")
        if (feedbackSource?.navigation == NavigationReception.OffRoute) Info("车端报告偏航，请核对路线", emphasis = true)
        Info(if (delivery.ready) "7714 就绪 · 最近入队 ${delivery.enqueuedStreams.size}/4 项" else "7714 未就绪")
        Info("仅供导航参考。入队和回传均不代表车辆执行，场景标签不表示已开启自动驾驶。")
    }
}
