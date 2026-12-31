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

@Composable
internal fun MainActivityUI.MembershipPage() {
    val context = LocalContext.current
    val membershipClient = remember { ProjectionMembershipClient(context) }
    val membershipScope = rememberCoroutineScope()
    var membership by remember { mutableStateOf<ProjectionMembership?>(null) }
    var membershipMessage by remember { mutableStateOf<String?>(null) }
    var selectedPlanCode by remember { mutableStateOf<String?>(null) }
    var pendingOrderNo by remember { mutableStateOf<String?>(null) }
    var secretCode by remember { mutableStateOf<String?>(null) }
    var showMembershipDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        when (val result = membershipClient.loadMembership()) {
            is Result.Success -> {
                membership = result.data
                selectedPlanCode = result.data.plans.firstOrNull()?.code
            }
            is Result.Error -> membershipMessage = "会员服务暂不可用：${result.message}"
            Result.Loading -> Unit
        }
    }

    AdaptivePageColumn(modifier = Modifier.background(Surface900)) {
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF14325A)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .background(
                        Brush.verticalGradient(
                            listOf(Color(0xFF1D4F91), Color(0xFF0F1E35)),
                        ),
                    )
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("CP搭子会员", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                Text("让高德车机版投屏更自由", color = Color(0xFFBFDBFE), fontSize = 14.sp)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color.White.copy(alpha = 0.1f),
                ) {
                    Text(
                        when {
                            membership?.entitlement?.enabled != true -> "每日 45 分钟免费试用正在进行中"
                            membership?.entitlement?.isLifetime == true -> "你已拥有永久会员权益"
                            else -> "会员有效至 ${membership?.entitlement?.expiresAt?.substringBefore("T")}"
                        },
                        color = Color.White,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }

        AdaptiveCardGrid {
            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = Surface800.copy(alpha = 0.92f)),
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("开通后可以获得什么？", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    MembershipBenefitRow("不限时高德车机版投屏", "不受每日免费试用时长限制")
                    MembershipBenefitRow("局域网触摸反控", "在浏览器中查看地图画面并进行触控操作")
                    MembershipBenefitRow("持续功能更新", "优先获得投屏稳定性和体验优化")
                    MembershipBenefitRow("换机与恢复支持", "支持安全迁移已开通的会员权益")
                }
            }

            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = Surface800.copy(alpha = 0.92f)),
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("为什么需要收费？", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "投屏功能需要持续维护兼容性、适配系统升级，并承担服务器、测试设备与日常开发成本。会员支持能帮助我们把 CP搭子做得更稳定、更好用。",
                        color = TextSecondary,
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                    )
                }
            }

            Card(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF18334D)),
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("感谢你的使用与支持", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "无论是开通会员、赞助，还是分享给需要的朋友，都是对持续开发最大的鼓励。",
                        color = TextSecondary,
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                    )
                }
                }
        }

        Button(
            onClick = { showMembershipDialog = true },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        ) {
            Text(
                if (membership?.entitlement?.enabled == true) "管理会员与赞助支持" else "开通会员 · 支持 CP搭子",
            )
    }
    }

    if (showMembershipDialog) {
        ProjectionMembershipDialog(
            membership = membership,
            selectedPlanCode = selectedPlanCode,
            message = membershipMessage,
            pendingOrderNo = pendingOrderNo,
            onDismiss = { showMembershipDialog = false },
            onSelectPlan = { selectedPlanCode = it },
            onStartTrial = {
                showMembershipDialog = false
                core.currentPage = Page.Projection
            },
            onCreateOrder = { plan ->
                membershipMessage = "正在创建支付订单"
                membershipScope.launch {
                    when (val result = membershipClient.createOrder(plan.code)) {
                        is Result.Success -> {
                            pendingOrderNo = result.data.orderNo
                            membershipMessage = "已打开支付页面，完成付款后点击“我已完成支付”"
                            val checkoutIntent = Intent(Intent.ACTION_VIEW, Uri.parse(result.data.checkoutUrl))
                            if (checkoutIntent.resolveActivity(context.packageManager) != null) {
                                context.startActivity(checkoutIntent)
                            } else {
                                membershipMessage = "未找到浏览器，请复制订单后在浏览器中完成支付"
                            }
                        }
                        is Result.Error -> membershipMessage = "创建订单失败：${result.message}"
                        Result.Loading -> Unit
                    }
                }
            },
            onRefreshOrder = {
                val orderNo = pendingOrderNo ?: return@ProjectionMembershipDialog
                membershipMessage = "正在确认支付状态"
                membershipScope.launch {
                    when (val result = membershipClient.refreshOrder(orderNo)) {
                        is Result.Success -> {
                            membership = membership?.copy(entitlement = result.data)
                            membershipMessage = if (result.data.enabled) {
                                pendingOrderNo = null
                                "会员已开通，可以不限时投屏"
                            } else {
                                "暂未查询到付款，请稍后重试"
                            }
                        }
                        is Result.Error -> membershipMessage = "查询失败：${result.message}"
                        Result.Loading -> Unit
                    }
                }
            },
            onCreateTransferCode = {
                membershipScope.launch {
                    when (val result = membershipClient.createTransferCode()) {
                        is Result.Success -> secretCode = "换机码（10 分钟内有效）：\n${result.data}"
                        is Result.Error -> membershipMessage = "生成换机码失败：${result.message}"
                        Result.Loading -> Unit
                    }
                }
            },
            onCreateRecoveryCode = {
                membershipScope.launch {
                    when (val result = membershipClient.createRecoveryCode()) {
                        is Result.Success -> secretCode = "恢复码（请妥善保存）：\n${result.data}"
                        is Result.Error -> membershipMessage = "生成恢复码失败：${result.message}"
                        Result.Loading -> Unit
                    }
                }
            },
            onTransferLicense = { code, isRecovery ->
                membershipMessage = "正在迁移会员"
                membershipScope.launch {
                    val result = if (isRecovery) {
                        membershipClient.recoverLicense(code)
                    } else {
                        membershipClient.transferLicense(code)
                    }
                    when (result) {
                        is Result.Success -> {
                            membership = membership?.copy(entitlement = result.data)
                            membershipMessage = "会员已迁移到本机"
                        }
                        is Result.Error -> membershipMessage = "迁移失败：${result.message}"
                        Result.Loading -> Unit
                    }
                }
            },
            onRedeemPermanentUnlock = { code ->
                if (ProjectionPermanentUnlock.redeem(context, code)) {
                    membership = ProjectionMembership(
                        plans = emptyList(),
                        entitlement = ProjectionPermanentUnlock.entitlement(),
                    )
                    membershipMessage = "永久投屏已解锁，不受每日 45 分钟限制"
                } else {
                    membershipMessage = "永久解锁码不正确"
                }
            },
        )
    }

    secretCode?.let { code ->
        AlertDialog(
            onDismissRequest = { secretCode = null },
            title = { Text("会员迁移凭证") },
            text = { Text(code) },
            confirmButton = { TextButton(onClick = { secretCode = null }) { Text("已保存") } },
        )
    }
}


@Composable
internal fun MainActivityUI.MembershipBenefitRow(title: String, description: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(Color(0xFF2563EB).copy(alpha = 0.25f)),
            contentAlignment = Alignment.Center,
        ) {
            Text("✓", color = Color(0xFF93C5FD), fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(description, color = TextSecondary, fontSize = 12.sp)
        }
    }
}


@Composable
internal fun MainActivityUI.ProjectionMembershipDialog(
    membership: ProjectionMembership?,
    selectedPlanCode: String?,
    message: String?,
    pendingOrderNo: String?,
    onDismiss: () -> Unit,
    onSelectPlan: (String) -> Unit,
    onStartTrial: () -> Unit,
    onCreateOrder: (ProjectionPlan) -> Unit,
    onRefreshOrder: () -> Unit,
    onCreateTransferCode: () -> Unit,
    onCreateRecoveryCode: () -> Unit,
    onTransferLicense: (String, Boolean) -> Unit,
    onRedeemPermanentUnlock: (String) -> Unit,
) {
    var migrationCode by remember { mutableStateOf("") }
    var permanentUnlockCode by remember { mutableStateOf("") }
    val entitlement = membership?.entitlement
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("投屏会员") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (entitlement?.enabled == true) {
                    Text(
                        if (entitlement.isLifetime) "投屏会员已永久开通"
                        else "有效至 ${entitlement.expiresAt?.substringBefore("T")}",
                        color = Color(0xFF22C55E),
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onCreateTransferCode) { Text("生成换机码") }
                        TextButton(onClick = onCreateRecoveryCode) { Text("生成恢复码") }
                    }
                } else {
                    Text("未开通时每日可试用 45 分钟；开通后投屏不限时。", color = TextSecondary)
                    membership?.plans?.forEach { plan ->
                        val selected = selectedPlanCode == plan.code
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (selected) Color(0xFF1D4F91).copy(alpha = 0.35f)
                                else Surface700,
                            ),
                            modifier = Modifier.fillMaxWidth().clickable {
                                onSelectPlan(plan.code)
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(if (selected) "◉" else "○", color = Color(0xFF93C5FD), fontSize = 20.sp)
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(plan.name, color = Color.White, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        plan.durationDays?.let { "$it 天投屏权益" } ?: "一次购买，长期使用",
                                        color = TextSecondary,
                                        fontSize = 12.sp,
                                    )
                                }
                                Text(
                                    "¥%.2f".format(plan.priceCents / 100.0),
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                    Text("支付方式：支付宝", color = TextSecondary, fontSize = 12.sp)
                    OutlinedTextField(
                        value = migrationCode,
                        onValueChange = { migrationCode = it },
                        label = { Text("已有换机码或恢复码") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            enabled = migrationCode.isNotBlank(),
                            onClick = { onTransferLicense(migrationCode, false) },
                        ) { Text("迁移会员") }
                        TextButton(
                            enabled = migrationCode.isNotBlank(),
                            onClick = { onTransferLicense(migrationCode, true) },
                        ) { Text("恢复会员") }
                    }
                    OutlinedTextField(
                        value = permanentUnlockCode,
                        onValueChange = { permanentUnlockCode = it },
                        label = { Text("永久解锁码") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        enabled = permanentUnlockCode.isNotBlank(),
                        onClick = { onRedeemPermanentUnlock(permanentUnlockCode) },
                    ) {
                        Text("永久解除 45 分钟限制")
                    }
                }
                pendingOrderNo?.let {
                    TextButton(onClick = onRefreshOrder) { Text("我已完成支付") }
                }
                message?.let { Text(it, color = TextSecondary, fontSize = 12.sp) }
            }
        },
        confirmButton = {
            if (entitlement?.enabled != true) {
                val selectedPlan = membership?.plans?.firstOrNull { it.code == selectedPlanCode }
                Button(
                    enabled = selectedPlan != null,
                    onClick = { selectedPlan?.let(onCreateOrder) },
                ) {
                    Text(selectedPlan?.let { "支付 ${"¥%.2f".format(it.priceCents / 100.0)}" } ?: "加载套餐中")
                }
            }
        },
        dismissButton = {
            Row {
                if (entitlement?.enabled != true) {
                    TextButton(onClick = onStartTrial) { Text("开始今日试用") }
                }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
    )
}
