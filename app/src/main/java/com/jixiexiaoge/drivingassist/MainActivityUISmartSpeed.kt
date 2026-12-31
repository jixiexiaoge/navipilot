@file:OptIn(ExperimentalLayoutApi::class)

package com.jixiexiaoge.drivingassist

import androidx.compose.runtime.collectAsState
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.jixiexiaoge.drivingassist.ui.theme.Surface700
import com.jixiexiaoge.drivingassist.ui.theme.Surface600
import com.jixiexiaoge.drivingassist.ui.theme.Surface800
import com.jixiexiaoge.drivingassist.ui.theme.Surface900
import com.jixiexiaoge.drivingassist.ui.theme.TextSecondary
import com.jixiexiaoge.drivingassist.ui.theme.TextTertiary
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jixiexiaoge.drivingassist.ui.components.AdaptiveCardGrid
import com.jixiexiaoge.drivingassist.ui.components.AdaptivePageColumn
import com.jixiexiaoge.drivingassist.ui.components.HomeDashboardTabs
import com.jixiexiaoge.drivingassist.ui.components.LocalSectionTabs
import com.jixiexiaoge.drivingassist.ui.components.rememberAmapNavigationDisplay
import com.jixiexiaoge.drivingassist.data.toDisplaySnapshot
import com.jixiexiaoge.drivingassist.data.AtcMode
import com.jixiexiaoge.drivingassist.data.atcModeLabel
import com.jixiexiaoge.drivingassist.data.parseAtcMode
import com.jixiexiaoge.drivingassist.data.CommaConnectionDisplay
import com.jixiexiaoge.drivingassist.data.resolveCommaConnectionDisplay
import com.jixiexiaoge.drivingassist.ui.components.DeviceDiscoveryCard
import com.jixiexiaoge.drivingassist.ui.theme.NavipilotTheme
import com.jixiexiaoge.drivingassist.ui.utils.localized
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.foundation.layout.heightIn
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.navipilot.amap2tesla.ConnectionMode
import com.navipilot.amap2tesla.DualNavigationCoordinator
import com.navipilot.amap2tesla.ProjectionLayout
import com.navipilot.amap2tesla.ProjectionState
import com.navipilot.amap2tesla.network.TeslaVirtualIpService
import com.navipilot.amap2tesla.projection.ProjectionService
import com.navipilot.amap2tesla.projection.DailyProjectionTrial
import com.navipilot.amap2tesla.projection.AutoProjectionStarter
import com.navipilot.amap2tesla.membership.ProjectionMembership
import com.navipilot.amap2tesla.membership.ProjectionMembershipClient
import com.navipilot.amap2tesla.membership.ProjectionPermanentUnlock
import com.navipilot.amap2tesla.membership.ProjectionPlan
import com.jixiexiaoge.drivingassist.core.Result
import androidx.compose.ui.platform.testTag
import com.jixiexiaoge.drivingassist.ui.components.AppPanelHeader
import com.jixiexiaoge.drivingassist.ui.theme.AppColors

@Composable
internal fun MainActivityUI.SmartSpeedPage(
    onBack: () -> Unit,
    fields: CarrotManFields,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("CarrotAmap", Context.MODE_PRIVATE) }
    var enabled by remember { mutableStateOf(prefs.getBoolean(SmartSpeedLimiter.KEY_ENABLED, true)) }
    var rampProtection by remember { mutableStateOf(prefs.getBoolean(SmartSpeedLimiter.KEY_RAMP_PROTECTION, true)) }
    var decelRamp by remember { mutableStateOf(prefs.getBoolean(SmartSpeedLimiter.KEY_DECEL_TO_RAMP, true)) }

    fun save() {
        prefs.edit()
            .putBoolean(SmartSpeedLimiter.KEY_ENABLED, enabled)
            .putBoolean(SmartSpeedLimiter.KEY_RAMP_PROTECTION, rampProtection)
            .putBoolean(SmartSpeedLimiter.KEY_DECEL_TO_RAMP, decelRamp)
            .apply()
    }

    LaunchedEffect(enabled, rampProtection, decelRamp) {
        save()
    }

    val lastOutput = prefs.getInt(SmartSpeedLimiter.KEY_LAST_OUTPUT, fields.nRoadLimitSpeed)
    val lastTarget = prefs.getInt(SmartSpeedLimiter.KEY_LAST_TARGET, 0)
    val lastType = prefs.getString(SmartSpeedLimiter.KEY_LAST_TYPE, SmartSpeedTransitionType.None.name) ?: SmartSpeedTransitionType.None.name
    val lastDistance = prefs.getInt(SmartSpeedLimiter.KEY_LAST_DISTANCE, fields.nTBTDist)
    val lastReason = prefs.getString(SmartSpeedLimiter.KEY_LAST_REASON, "等待导航数据") ?: "等待导航数据"
    val cardColor = Color(0xFF0F766E)

    /*
     * 2026-11-29：页头改成与其他内嵌页一致的 AppPanelHeader，并移出滚动区。
     *
     * 原来是「返回箭头图标 + 22sp 标题 + 右侧开关」—— 22sp 比其它页面的 15sp 大一半，
     * 返回只有一个没有文字的箭头。现在统一成「‹ 返回投屏 + 15sp 标题 + 副标题 + 开关」，
     * 开关仍留在右侧（它是这一页最常用的操作，不该被压到内容里）。
     *
     * testTag 从 AdaptivePageColumn 挪到最外层 Column：tag 不变，
     * 布局测试仍能断言"这一页真的打开了"。
     */
    Column(Modifier.fillMaxSize().background(AppColors.Bg).testTag("smart-speed-page")) {
        AppPanelHeader(
            title = "智能调速",
            subtitle = "NOA 路线速度预调，仅高速 / 高架 / 快速路场景启用",
            onBack = onBack,
            trailing = {
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            },
        )
        AdaptivePageColumn(modifier = Modifier.weight(1f)) {

        Card(
            colors = CardDefaults.cardColors(containerColor = cardColor),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("最近策略输出 ${lastOutput.takeIf { it > 0 } ?: fields.nRoadLimitSpeed} km/h", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SmartSpeedStatusChip("状态", smartSpeedTypeText(lastType))
                    SmartSpeedStatusChip("路线目标", if (lastTarget > 0) "${lastTarget}km/h" else "--")
                    SmartSpeedStatusChip("距离", if (lastDistance > 0) "${lastDistance}m" else "--")
                }
                Text(lastReason, color = Color.White.copy(alpha = 0.86f), fontSize = 13.sp)
                Text(
                    "地图原始限速在看板独立显示；有效策略通过 7714 导航限速发送。此处为最近计算记录，非实时发送、车端采用或执行确认。",
                    color = Color.White.copy(alpha = 0.86f), fontSize = 12.sp,
                )
            }
        }

        AdaptiveCardGrid {
            Card(
                colors = CardDefaults.cardColors(containerColor = Surface800.copy(alpha = 0.72f)),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("固定规则", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    SmartSpeedInfoRow("匝道 40", "高德在匝道/高速上给 40 时下发 60（匝道基准），避免车在匝道里按 40 爬。城市道路的 40 不动。")
                    SmartSpeedInfoRow("下匝道", "距匝道口 800m 开始，每档降 10km/h，按剩余距离分配档位，到口前降到 60km/h；首次发现时不足 800m 就按实际距离安排。")
                    SmartSpeedInfoRow("其余情况", "直通——导航报 100 就发 100、报 120 就发 120，不再做阶梯升速，也没有「等主路限速稳定」的确认窗。")
                    // 2026-11-11：App 侧自动改巡航（carrotCmd=SPEED）已移除，
                    // 原来这条「巡航设定值跟随策略结果」的说明不再成立，一并删掉。
                }
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = Surface800.copy(alpha = 0.72f)),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmartSpeedSwitchRow("匝道 40→60 保护", "高德在高速/快速路/匝道上给 40 时，输出匝道基准限速 60", rampProtection) { rampProtection = it }
                    SmartSpeedSwitchRow("主路进入匝道降速", "准备下匝道/出口时提前平滑降到匝道限速，每档 10km/h", decelRamp) { decelRamp = it }
                }
            }
        }
        }
    }
}


@Composable
internal fun MainActivityUI.SmartSpeedStatusChip(label: String, value: String) {
    Surface(color = Color.White.copy(alpha = 0.16f), shape = RoundedCornerShape(10.dp)) {
        Text("$label $value", color = Color.White, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp))
    }
}


@Composable
internal fun MainActivityUI.SmartSpeedSwitchRow(title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = TextSecondary, fontSize = 11.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}


@Composable
internal fun MainActivityUI.SmartSpeedInfoRow(title: String, detail: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Surface(color = Color(0xFF0F766E), shape = RoundedCornerShape(8.dp)) {
            Text(title, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp))
        }
        Text(detail, color = TextSecondary, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.weight(1f))
    }
}


internal fun MainActivityUI.smartSpeedTypeText(type: String): String = when (type) {
    SmartSpeedTransitionType.RampProtection.name -> "匝道保护 40→60"
    SmartSpeedTransitionType.MainlineToRamp.name -> "下匝道阶梯降速"
    else -> "跟随导航（直通）"
}
