@file:OptIn(ExperimentalLayoutApi::class)

package com.jixiexiaoge.drivingassist

import androidx.compose.runtime.collectAsState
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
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
import com.navipilot.amap2tesla.projection.KeepAlivePrefs
import com.navipilot.amap2tesla.privileged.AdbWirelessActivator
import com.navipilot.amap2tesla.privileged.PrivilegedBridge
import com.navipilot.amap2tesla.membership.ProjectionMembership
import com.navipilot.amap2tesla.membership.ProjectionMembershipClient
import com.navipilot.amap2tesla.membership.ProjectionPermanentUnlock
import com.navipilot.amap2tesla.membership.ProjectionPlan
import com.jixiexiaoge.drivingassist.core.Result

@Composable
internal fun MainActivityUI.AmapProjectionDashboardPanel(
    onOpenMembership: () -> Unit,
) {
    val context = LocalContext.current
    var refreshTick by remember { mutableIntStateOf(0) }
    var showHelp by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(ConnectionMode.LAN) }
    /*
     * 运行模式（10.2.0）：这一页是**唯一**的切换入口。
     *
     * 展示的是「已落盘、下次启动生效」的那个值 —— 和 App 当前真正在跑的模式可能不同，
     * 所以切换后必须让用户重启；写成「立刻改当前会话」会和虚拟屏里的 app 对不上。
     */
    var selectedRunMode by remember {
        mutableStateOf(com.navipilot.amap2tesla.projection.RunModePrefs.loadOrDefault(context))
    }
    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    val openOfficialDownload: (String) -> Unit = { url ->
        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        if (browserIntent.resolveActivity(context.packageManager) != null) {
            context.startActivity(browserIntent)
        } else {
            android.widget.Toast.makeText(
                context,
                "未找到浏览器，无法打开官方下载页面",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }
    var startRequest by remember { mutableStateOf<ProjectionStartRequest?>(null) }
    var startMessage by remember { mutableStateOf("") }
    var vpnResult by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        vpnResult?.complete(result.resultCode == android.app.Activity.RESULT_OK)
        vpnResult = null
    }
    // 轮询必须绑定生命周期：旧实现是裸 while(isActive)，退到后台仍以 2Hz 唤醒主线程。
    // （CompositionLocal 只能在组合上下文里读，先把 lifecycleOwner 取出来再进协程）
    val pollLifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(pollLifecycleOwner) {
        pollLifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                delay(1_000)
                refreshTick++
            }
        }
    }

    // ⚠️ 不能在组合期做阻塞型 IPC：PrivilegedBridge.probe() 与
    // getPackageInfo() 都是跨进程查询，改为 IO 上低频采样。
    val envLifecycleOwner = LocalLifecycleOwner.current
    var privStatus by remember {
        mutableStateOf(PrivilegedBridge.Status(ready = false, authorized = false, backend = PrivilegedBridge.Backend.NONE))
    }
    var amapAutoInstalled by remember(selectedRunMode) { mutableStateOf(false) }
    val adbActivation by AdbWirelessActivator.state.collectAsState()
    var pairingCodeInput by rememberSaveable { mutableStateOf("") }
    var showPairingInput by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(envLifecycleOwner, selectedRunMode) {
        envLifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                val (priv, installed) = withContext(Dispatchers.IO) {
                    val p = runCatching { PrivilegedBridge.probe(context) }
                        .getOrDefault(PrivilegedBridge.Status(ready = false, authorized = false, backend = PrivilegedBridge.Backend.NONE))
                    AdbWirelessActivator.refreshCapabilities(context, p)
                    val inst = runCatching {
                        context.packageManager.getPackageInfo(selectedRunMode.packageName, 0)
                    }.isSuccess
                    p to inst
                }
                privStatus = priv
                amapAutoInstalled = installed
                delay(2_000)
            }
        }
    }
    val privAuthorized = privStatus.ready && privStatus.authorized
    val projectionRunning = refreshTick.let { ProjectionState.running }
    val accessUrl = refreshTick.let { ProjectionState.accessUrl }
    val projectionStatus = refreshTick.let { ProjectionState.status }
    val virtualIpReady = refreshTick.let { TeslaVirtualIpService.isReady() }
    val permanentlyUnlocked = refreshTick.let { ProjectionPermanentUnlock.isActive(context) }
    // 仅本次点击有效。退出页面会取消协程；系统配对或 VPN 弹窗返回后再核验。
    LaunchedEffect(startRequest) {
        val request = startRequest ?: return@LaunchedEffect
        val lifecycle = envLifecycleOwner.lifecycle
        var startedVpn = false
        try {
            startMessage = "正在检查投屏环境…"
            val installed = withContext(Dispatchers.IO) {
                runCatching { context.packageManager.getPackageInfo(selectedRunMode.packageName, 0) }.isSuccess
            }
            if (!installed) {
                showHelp = true
                startMessage = "请先安装${selectedRunMode.label}"
                return@LaunchedEffect
            }
            val initial = withContext(Dispatchers.IO) { PrivilegedBridge.probe(context) }
            if (startRequest !== request || ProjectionState.running) {
                startMessage = ""
                return@LaunchedEffect
            }
            if (!initial.ready || !initial.authorized) {
                privStatus = initial
                startMessage = "等待无线调试授权，完成后将继续投屏…"
                AdbWirelessActivator.activate(context)
                val ready = withTimeoutOrNull(120_000) {
                    androidx.compose.runtime.snapshotFlow { privStatus.ready && privStatus.authorized }
                        .first { it }
                }
                if (ready != true) {
                    startMessage = "等待授权超时，请重新开始投屏"
                    return@LaunchedEffect
                }
            }
            if (request.mode == ConnectionMode.TESLA) {
                val intent = lifecycle.withResumed { VpnService.prepare(context) }
                if (intent != null) {
                    startMessage = "等待 VPN 授权…"
                    val result = CompletableDeferred<Boolean>()
                    vpnResult = result
                    val granted = try {
                        vpnPermissionLauncher.launch(intent)
                        result.await()
                    } finally {
                        if (vpnResult === result) vpnResult = null
                    }
                    if (!granted) {
                        startMessage = "已取消 VPN 授权"
                        return@LaunchedEffect
                    }
                }
                startMessage = "等待特斯拉专用地址…"
                val ipReady = CompletableDeferred<Boolean>()
                lifecycle.withResumed {
                    if (startRequest !== request) {
                        ipReady.cancel()
                        return@withResumed
                    }
                    startedVpn = !TeslaVirtualIpService.isReady()
                    TeslaVirtualIpService.start(context)
                    TeslaVirtualIpService.whenReady(context, onReady = { ipReady.complete(true) },
                        onTimeout = { ipReady.complete(false) })
                }
                if (!ipReady.await()) {
                    startMessage = "特斯拉专用地址创建失败，请关闭其他 VPN 后重试"
                    return@LaunchedEffect
                }
            }
            if (!lifecycle.withResumed { startRequest === request && !ProjectionState.running }) {
                startMessage = ""
                return@LaunchedEffect
            }
            val verified = withContext(Dispatchers.IO) { PrivilegedBridge.probe(context) }
            val launched = lifecycle.withResumed {
                val trial = !ProjectionPermanentUnlock.isActive(context)
                when {
                    startRequest !== request || ProjectionState.running -> startMessage = ""
                    !verified.ready || !verified.authorized -> startMessage = "授权已失效，请重新连接"
                    trial && DailyProjectionTrial.remainingMillis(context) <= 0L -> startMessage = "今日试用已用完"
                    request.mode == ConnectionMode.TESLA && !TeslaVirtualIpService.isReady() -> startMessage = "专用地址已断开"
                    else -> {
                        ProjectionService.start(context, request.mode, trial,
                            secondaryEnabled = request.mode == ConnectionMode.TESLA && ProjectionService.isSecondaryRequested(context),
                            runMode = selectedRunMode)
                        return@withResumed true
                    }
                }
                false
            }
            if (!launched) return@LaunchedEffect
            startMessage = "投屏已请求，等待主屏首帧…"
            startMessage = if (ProjectionState.awaitFirstFrame()) "" else "未收到主屏首帧：${ProjectionState.status}"
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            startMessage = "启动投屏失败：${e.message}"
        } finally {
            if (startedVpn && !ProjectionState.running) TeslaVirtualIpService.stop(context)
            if (startRequest === request) startRequest = null
            refreshTick++
        }
    }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Surface800.copy(alpha = 0.92f)),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(18.dp)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xFF0F2A3B).copy(alpha = 0.55f), Surface800.copy(alpha = 0.2f)),
                    ),
                )
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 1. 紧凑头部：名称 + 试用状态合并，右侧保留帮助与会员
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0EA5E9).copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.Info,
                        contentDescription = null,
                        tint = Color(0xFF67E8F9),
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "${selectedRunMode.label}投屏",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        if (permanentlyUnlocked) {
                            "永久已解锁"
                        } else {
                            "今日剩余 ${formatTrialDuration(DailyProjectionTrial.remainingMillis(context))}"
                        },
                        color = if (permanentlyUnlocked) Color(0xFF86EFAC) else TextSecondary,
                        fontSize = 11.sp,
                    )
                }
                TextButton(
                    onClick = { showHelp = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text("帮助", color = Color(0xFF93C5FD), fontSize = 12.sp)
                }
                TextButton(
                    onClick = onOpenMembership,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text("会员", color = Color(0xFF93C5FD), fontSize = 12.sp)
                }
            }

            // 2. 紧凑状态清单（单行左右对齐，省去冗余描述）
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF0B1220).copy(alpha = 0.65f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ProjectionCheckRow(
                        label = "连接通道",
                        detail = when {
                            mode == ConnectionMode.LAN -> "局域网"
                            virtualIpReady -> "特斯拉 (${TeslaVirtualIpService.CLIENT_ADDRESS} 就绪)"
                            else -> "特斯拉（启动申请VPN）"
                        },
                        ready = mode == ConnectionMode.LAN || virtualIpReady,
                    )
                    ProjectionCheckRow(
                        label = "特权底座",
                        detail = when {
                            privAuthorized -> "已常驻就绪 (内置ADB)"
                            adbActivation.phase == AdbWirelessActivator.Phase.DISCOVERING -> "正在搜索无线调试…"
                            adbActivation.phase == AdbWirelessActivator.Phase.CONNECTING -> "正在连接无线调试…"
                            adbActivation.phase == AdbWirelessActivator.Phase.PAIRING -> "正在配对…"
                            adbActivation.phase == AdbWirelessActivator.Phase.NEEDS_PAIRING -> "需输入 6 位配对码"
                            else -> "未激活 (可内置无线调试开启)"
                        },
                        ready = privAuthorized,
                    )
                    ProjectionCheckRow(
                        label = selectedRunMode.label,
                        detail = if (amapAutoInstalled) "已安装" else "未安装",
                        ready = amapAutoInstalled,
                    )
                    ProjectionCheckRow(
                        label = "投屏服务",
                        detail = accessUrl ?: projectionStatus,
                        ready = projectionRunning,
                    )
                }
            }

            // 2.5 内置无线调试自激活卡片（未就绪或用户展开配对时显示）
            if (!privAuthorized || showPairingInput) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF0F1E33).copy(alpha = 0.8f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Color(0xFF38BDF8).copy(alpha = 0.25f), RoundedCornerShape(12.dp)),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "内置特权底座 · 无线调试自激活",
                            color = Color(0xFF7DD3FC),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (adbActivation.message.isNotBlank()) {
                            Text(
                                adbActivation.message,
                                color = if (adbActivation.phase == AdbWirelessActivator.Phase.ERROR) {
                                    Color(0xFFFCA5A5)
                                } else {
                                    TextSecondary
                                },
                                fontSize = 11.sp,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Button(
                                onClick = { AdbWirelessActivator.activate(context) },
                                modifier = Modifier.weight(1f).heightIn(min = 36.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text("一键开启并连接", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = { AdbWirelessActivator.openWirelessDebuggingSettings(context) },
                                modifier = Modifier.weight(1f).heightIn(min = 36.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text("去无线调试页", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = { showPairingInput = !showPairingInput },
                                modifier = Modifier.heightIn(min = 36.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            ) {
                                Text("配对码", fontSize = 12.sp)
                            }
                        }
                        if (showPairingInput || adbActivation.phase == AdbWirelessActivator.Phase.NEEDS_PAIRING) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = pairingCodeInput,
                                    onValueChange = { v ->
                                        pairingCodeInput = v.filter { it.isDigit() }.take(6)
                                    },
                                    placeholder = { Text("6位配对码", fontSize = 12.sp) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                Button(
                                    onClick = {
                                        AdbWirelessActivator.pairAndActivate(context, pairingCodeInput)
                                    },
                                    enabled = pairingCodeInput.length == 6,
                                    modifier = Modifier.heightIn(min = 42.dp),
                                ) {
                                    Text("配对激活", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }

            // 3. 主操作按钮前置（投屏 / 通道切换 / 停止）
            if (startMessage.isNotEmpty()) Text(startMessage, color = TextSecondary, fontSize = 12.sp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { startRequest = ProjectionStartRequest(mode) },
                    enabled = supported && !projectionRunning && startRequest == null && vpnResult == null &&
                        (permanentlyUnlocked || DailyProjectionTrial.remainingMillis(context) > 0L),
                    modifier = Modifier.weight(1.1f).heightIn(min = 42.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text("开始投屏", fontSize = 13.sp)
                }
                OutlinedButton(
                    onClick = {
                        startRequest = null
                        startMessage = ""
                        mode = if (mode == ConnectionMode.LAN) {
                            ConnectionMode.TESLA
                        } else {
                            ConnectionMode.LAN
                        }
                        ConnectionMode.save(context, mode)
                    },
                    enabled = !projectionRunning,
                    modifier = Modifier.weight(0.9f).heightIn(min = 42.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = if (mode == ConnectionMode.LAN) Color(0xFF38BDF8) else Color(0xFFF97316),
                    ),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(if (mode == ConnectionMode.LAN) "局域网" else "特斯拉", fontSize = 13.sp)
                }
                Button(
                    onClick = {
                        startRequest = null
                        startMessage = ""
                        if (ProjectionState.running || projectionRunning) ProjectionService.stop(context)
                        if (virtualIpReady || projectionRunning) TeslaVirtualIpService.stop(context)
                        refreshTick++
                    },
                    enabled = startRequest != null || projectionRunning || virtualIpReady,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Surface600,
                        disabledContainerColor = Surface700,
                    ),
                    modifier = Modifier.weight(0.9f).heightIn(min = 42.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text(if (startRequest != null && !projectionRunning) "取消" else "停止", fontSize = 13.sp)
                }
            }

            // 4. 紧凑设置行：启动自动投屏 + 运行模式切换
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF0B1220).copy(alpha = 0.45f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    var autoStartEnabled by remember {
                        mutableStateOf(AutoProjectionStarter.isEnabled(context))
                    }
                    val lastAutoResult = refreshTick.let { AutoProjectionStarter.lastResult(context) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "启动时自动投屏",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            if (lastAutoResult != null) {
                                Text(
                                    lastAutoResult,
                                    color = if (lastAutoResult.startsWith("已自动启动")) {
                                        Color(0xFF86EFAC)
                                    } else {
                                        Color(0xFFFCD34D)
                                    },
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                )
                            }
                        }
                        Switch(
                            checked = autoStartEnabled,
                            onCheckedChange = {
                                autoStartEnabled = it
                                AutoProjectionStarter.setEnabled(context, it)
                            },
                        )
                    }

                    HorizontalDivider(color = Color.White.copy(alpha = 0.06f))

                    var keepAliveEnabled by remember {
                        mutableStateOf(KeepAlivePrefs.load(context))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "退出 App 保持后台投屏",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                if (keepAliveEnabled) "划掉任务卡片不停止投屏，可从通知栏停止" else "划掉任务卡片时自动停止投屏",
                                color = TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                            )
                        }
                        Switch(
                            checked = keepAliveEnabled,
                            onCheckedChange = {
                                keepAliveEnabled = it
                                KeepAlivePrefs.save(context, it)
                            },
                        )
                    }

                    HorizontalDivider(color = Color.White.copy(alpha = 0.06f))

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "导航源模式",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            com.navipilot.amap2tesla.projection.RunMode.entries.forEach { option ->
                                val active = option == selectedRunMode
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .border(
                                            1.dp,
                                            if (active) Color(0xFF60A5FA) else Color(0xFF475569),
                                            RoundedCornerShape(8.dp),
                                        )
                                        .background(
                                            if (active) Color(0x2660A5FA) else Color.Transparent,
                                            RoundedCornerShape(8.dp),
                                        )
                                        .clickable {
                                            if (!active) {
                                                startRequest = null
                                                selectedRunMode = option
                                                com.navipilot.amap2tesla.projection.RunModePrefs.save(context, option)
                                                android.widget.Toast.makeText(
                                                    context,
                                                    "已切换「${option.label}」，正在重启…",
                                                    android.widget.Toast.LENGTH_SHORT,
                                                ).show()
                                                com.jixiexiaoge.drivingassist.core.AppRestart.restart(context)
                                            }
                                        }
                                        .padding(horizontal = 6.dp, vertical = 6.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        option.label,
                                        color = if (active) Color(0xFFBFDBFE) else TextSecondary,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 5. 紧凑底部异常/分辨率状态条（平时只占 1 行或隐藏）
            val siblingWarning = refreshTick.let { ProjectionState.compatibilityWarning }
            if (siblingWarning.isNotBlank()) {
                Text(
                    siblingWarning,
                    color = Color(0xFFFCA5A5),
                    fontSize = 11.sp,
                )
            }
            val encodingProfileNow = refreshTick.let { ProjectionState.encodingProfile }
            if (projectionRunning) {
                val resizingNow = refreshTick.let { ProjectionState.resizing }
                val resizeSeconds = (refreshTick.let { ProjectionState.resizingElapsedMs } / 1000L).coerceAtLeast(0L)
                val resizeTimedOutNow = refreshTick.let { ProjectionState.resizeTimedOut }
                val pxW = refreshTick.let { ProjectionState.width }
                val pxH = refreshTick.let { ProjectionState.height }
                val dpW = refreshTick.let { ProjectionState.logicalWidthDp }
                val dpH = refreshTick.let { ProjectionState.logicalHeightDp }
                val metaParts = buildList {
                    when {
                        resizeTimedOutNow -> add("适配超时，可重试")
                        resizingNow -> add("虚拟屏重建中 ${resizeSeconds}s")
                        else -> add("${pxW}×${pxH} (${dpW}×${dpH}dp)")
                    }
                    if (encodingProfileNow.isNotBlank()) add("编码:$encodingProfileNow")
                }
                Text(
                    metaParts.joinToString(" · "),
                    color = if (resizingNow || resizeTimedOutNow) Color(0xFFFCD34D) else TextTertiary,
                    fontSize = 11.sp,
                )
            } else if (encodingProfileNow.isNotBlank()) {
                Text(
                    "编码档位：$encodingProfileNow",
                    color = TextTertiary,
                    fontSize = 11.sp,
                )
            }
        }
    }

    if (showHelp) {
        AlertDialog(
            onDismissRequest = { showHelp = false },
            title = { Text("地图导航投屏 · 环境检查") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ProjectionCheckRow(
                        label = "Android 版本",
                        detail = "Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}",
                        ready = supported,
                    )
                    ProjectionCheckRow(
                        label = "特权底座",
                        detail = privStatus.detail.ifBlank {
                            if (privAuthorized) "已就绪" else "未激活"
                        },
                        ready = privAuthorized,
                    )
                    ProjectionCheckRow(
                        label = "投屏地图",
                        detail = if (amapAutoInstalled) {
                            "${selectedRunMode.label}已安装"
                        } else {
                            "未安装（${selectedRunMode.packageName}）"
                        },
                        ready = amapAutoInstalled,
                    )
                    ProjectionCheckRow(
                        label = "工作模式",
                        detail = if (mode == ConnectionMode.LAN) {
                            "局域网模式（默认）"
                        } else if (virtualIpReady) {
                            "特斯拉模式 · 专用地址 ${TeslaVirtualIpService.CLIENT_ADDRESS} 已就绪"
                        } else {
                            "特斯拉模式 · 启动时将申请 VPN"
                        },
                        ready = mode == ConnectionMode.LAN || virtualIpReady,
                    )
                    ProjectionCheckRow(
                        label = "投屏服务",
                        detail = accessUrl ?: ProjectionState.status,
                        ready = projectionRunning,
                    )
                    HorizontalDivider(color = Surface600.copy(alpha = 0.7f))
                    Text("使用步骤", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("1. 安装${selectedRunMode.label}。")
                    Text("2. 点本页「一键开启并连接」通过内置无线调试激活特权底座（首次需配对一次 6 位码，之后重启免配对）。")
                    Text(
                        if (mode == ConnectionMode.LAN) {
                            "3. 与浏览器设备连接相同局域网；开始投屏后按本卡片显示的地址访问。"
                        } else {
                            val port = com.navipilot.amap2tesla.ProjectionState.serverPort
                                ?: com.navipilot.amap2tesla.server.LocalProjectionServer.PROJECTION_PORT
                            "3. 手机开启热点，Tesla 连接热点；允许 VPN 后在车机浏览器打开 http://${TeslaVirtualIpService.CLIENT_ADDRESS}:$port/（兼容旧书签 ${TeslaVirtualIpService.LEGACY_CLIENT_ADDRESS}:$port）。"
                        },
                    )
                    Text("画面与触控只在本地网络传输，不经过公网。", color = TextSecondary, fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { showHelp = false }) { Text("知道了") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                        )
                    },
                ) {
                    Text("通知设置")
                }
            },
        )
    }

}


@Composable
internal fun MainActivityUI.ProjectionCheckRow(label: String, detail: String, ready: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (ready) Color(0xFF22C55E) else Color(0xFFFBBF24)),
        )
        Text(
            label,
            color = TextSecondary,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            detail,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

private class ProjectionStartRequest(val mode: ConnectionMode)
