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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.windowInsetsPadding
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
import com.jixiexiaoge.drivingassist.ui.theme.AppColors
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
import com.jixiexiaoge.drivingassist.ui.components.localizedLabel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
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

/**
 * 设置用户界面
 */
@Composable
internal fun MainActivityUI.SetupUserInterface() {
    NavipilotTheme {
        /*
         * 10.4.5：把 `safeDrawingPadding()` 换成「只避让挖孔的左右方向」。
         *
         * 原因：`WindowInsets.safeDrawing` 在 Android 15 上**即使状态栏已隐藏**，
         * 仍然按系统栏尺寸返回顶部 inset（它描述的是"可用安全区"，不是"可见栏"）。
         * 于是隐藏了状态栏、顶部却还空着一条状态栏高度的底色 —— 用户看到的
         * 「App 顶部保留了空白区域」。
         *
         * 现在：
         * - 顶部/底部**不再让位**，内容真正铺到屏幕边缘（沉浸形态）；
         * - 左右仍避让 `displayCutout`：横屏时挖孔在侧边，不避让会把九宫格第一列压到挖孔下。
         */
        Box(
            modifier = Modifier.fillMaxSize().background(Surface900)
                .windowInsetsPadding(
                    WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                )
        ) {
            // 拦截返回键：正常返回
            BackHandler(enabled = true) {
                if (core.currentPage !is Page.CpFunctions) {
                    core.currentPage = Page.CpFunctions
                }
                // CP 功能页时什么都不做，防止退出应用
            }

            Column(modifier = Modifier.fillMaxSize()) {
                when (core.currentPage) {
                    is Page.Projection -> SecondaryPageHeader(
                        localized("高德投屏", "AMap projection"),
                        localized("连接浏览器 · 查看投屏状态与设置", "Connect a browser · projection status and settings"),
                    )
                    is Page.Membership -> SecondaryPageHeader(
                        localized("投屏会员", "Projection membership"),
                        localized("查看权益、试用与订单", "Entitlements, trial and orders"),
                    )
                    else -> Unit
                }
                Box(modifier = Modifier.weight(1f)) {
                // 根据当前页面显示不同内容
                when (core.currentPage) {
                    is Page.CpFunctions -> HomePage(
                        userType = core.userType.value,
                        carrotManFields = core.carrotManFields.value,
                        onSendCommand = { command, arg -> core.sendCarrotCommand(command, arg) },
                        // 10.4.0：按运行模式分派（高德→车机 7000 / 腾讯→腾讯地图虚拟屏）
                        onSendDestination = { core.sendDestinationByMode() },
                        onNavigateHome = { core.sendHomeNavigationToAmap() },
                        onNavigateCompany = { core.sendCompanyNavigationToAmap() },
                    )
                    is Page.Projection -> ProjectionPage()
                    is Page.Membership -> MembershipPage()
                    /*
                     * 2026-11-27：`Page.Experiment` / `Page.SmartSpeed` 两个整页路由已删除。
                     *
                     * 它们是零入口的死路由（没人把 currentPage 设成这两个值），
                     * 功能由地图卡片的内嵌面板接管：
                     *   九宫格 4 号「预调」→ MapCardPanel.SMART_SPEED
                     * （原 7 号「实验」→ MapCardPanel.EXPERIMENT 已于 2026-11-28
                     *   整块移除，该格改为「待定」占位）
                     * 页面本体仍在（MapCardPanelHost 在用），只是不再有整页形态。
                     */
                }
            }
            }

        }

    }
}


/**
 * 主页组件
 */
@Composable
internal fun MainActivityUI.HomePage(
    userType: Int,
    carrotManFields: CarrotManFields,
    onSendCommand: (String, String) -> Unit,
    onSendDestination: () -> Unit,
    onNavigateHome: () -> Unit = {},
    onNavigateCompany: () -> Unit = {},
) {
    val carrotFieldsLive by core.carrotManFields

    fun connectionDisplayNow(): CommaConnectionDisplay {
        val client = core.getNetworkClientSafely()
        val compact = core.carrotTelemetry.value
        return resolveCommaConnectionDisplay(
            client?.isRunning() == true, client?.getCurrentDevice() != null,
            core.carrotWsClient?.connectionState?.value
                ?: com.jixiexiaoge.drivingassist.data.ConnectionState.DISCONNECTED,
            core.wsDataTimeout.value,
            compact?.let { value -> value.services.keys.any { value.fresh(it) != null } } == true,
        )
    }
    val owner = LocalLifecycleOwner.current
    var commaConnectionDisplay by remember(core, owner) { mutableStateOf(connectionDisplayNow()) }
    LaunchedEffect(core, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                commaConnectionDisplay = connectionDisplayNow()
                delay(500)
            }
        }
    }

    // ===== 垂直布局：数据面板 + 底部控制栏 =====
    Column(modifier = Modifier.fillMaxSize()) {
        // 顶部：数据面板（占据主要空间），无地图时纯深色背景
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Surface900)
        ) {
            // 数据面板（居中显示）
            // 注意：旧实现还传了 cruiseSetSpeed / carCruiseSpeed / vehicleData 三个参数，
            // 而 HomeControlPanel 体内一次都没用到，却让调用方每次重组都构造一遍完整
            // VehicleData 对象图（20Hz 车端数据 → 每秒白算 20 次）。已删除。
            HomeControlPanel(
                modifier = Modifier
                    .fillMaxSize(),
                carrotManFields = carrotManFields,
                userType = userType,
                carrotParamClient = core.getCarrotParamClientSafely(),
                commaConnectionDisplay = commaConnectionDisplay,
                onPageChange = { page: Page -> core.currentPage = page },
                onSendCommand = onSendCommand,
                onSendDestination = onSendDestination,
                onNavigateHome = onNavigateHome,
                onNavigateCompany = onNavigateCompany,
            )
        }

    }

}


/**
 * 首页功能控制面板
 */
@Composable
internal fun MainActivityUI.HomeControlPanel(
    modifier: Modifier = Modifier,
    carrotManFields: CarrotManFields,
    userType: Int,
    carrotParamClient: CarrotParamClient?,
    commaConnectionDisplay: CommaConnectionDisplay = CommaConnectionDisplay.Disconnected,
    onPageChange: (Page) -> Unit,
    onSendCommand: (String, String) -> Unit = { _, _ -> },
    onSendDestination: () -> Unit = {},
    onNavigateHome: () -> Unit = {},
    onNavigateCompany: () -> Unit = {},
) {
    val panelContext = LocalContext.current
    var aboutOpenTrigger by rememberSaveable { mutableIntStateOf(0) }
    // 只在原始 telemetry 变化时重建显示快照（20Hz 数据 + 每次重组都全量映射 = 掉帧主因之一）
    val telemetryRaw = core.carrotTelemetry.value
    val telemetryDisplay = remember(telemetryRaw) { telemetryRaw.toDisplaySnapshot() }
    val effectiveDrivingMode = if (core.automaticDrivingMode) core.detectedDrivingMode else core.drivingMode
    val amapDisplay = rememberAmapNavigationDisplay(
        carrotManFields, core.naviSources, core.activeNavMode.value, core::sampleAutomaticDrivingMode,
        onStop = {
            if (core.runMode.value.isBydAmap) core.clearDrivingScene()
            com.jixiexiaoge.drivingassist.data.DashboardStore.clearNavigation()
            core.refreshDashboard()
        },
    )

    val coroutineScope = rememberCoroutineScope()

    // ── 车端 ATC（AutoTurnControl）四档圆牌 ──────────────────────────────
    // 复用原来 ShareData 那条链路（7000 `/api/params_bulk` 读、`/api/param_set` 写），
    // 只是把「数据共享开关」换成「自动转向变控速」的档位：0 关 / 1 只提示 / 2 变道+控速 / 3 只控速。
    // 车端只在 `carrot_serv.__init__` 读过一次这个参数，**写完不重启不生效**，
    // 所以 Toast 必须如实说「重启后生效」，不能只报「已设为 2」。
    var atcMode by remember(carrotParamClient) { mutableStateOf<Int?>(null) }
    var atcBusy by remember(carrotParamClient) { mutableStateOf(false) }

    // 进页面读一次当前档位；车机换 IP 会重建成新 client，remember 的 key 变化后自然重读。
    LaunchedEffect(carrotParamClient) {
        atcMode = carrotParamClient?.getParam("AutoTurnControl")?.let(::parseAtcMode)
    }

    /**
     * 把 ATC 写到指定档位（2 = 短按，3 = 长按）。
     *
     * 写前不猜、写后必回读：车端 `/api/param_set` 会按 schema 夹取，
     * 「写成功」不等于「就是这个值」。回读拿到的才是真值，直接喂给圆牌。
     */
    val onAtcModeChange: (Int) -> Unit = atcTarget@{ target ->
        val client = carrotParamClient
        if (client == null) {
            android.widget.Toast.makeText(
                panelContext,
                localized(
                    "设备未连接，无法把 ATC 设为 $target（" + atcModeLabel(target) + "）",
                    "Device not connected, cannot set ATC to $target",
                ),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            return@atcTarget
        }
        if (atcBusy) return@atcTarget
        coroutineScope.launch {
            atcBusy = true
            try {
                val write = client.setParam("AutoTurnControl", target)
                if (write.isFailure) {
                    android.widget.Toast.makeText(
                        panelContext,
                        localized("ATC 写入失败：", "ATC write failed: ") +
                            (write.exceptionOrNull()?.message ?: ""),
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                val actual = client.getParam("AutoTurnControl")?.let(::parseAtcMode)
                if (actual != null) atcMode = actual
                val accepted = actual ?: target
                val message = if (actual != null && actual != target) {
                    // 车端夹取过：如实报「请求 3、车端接受 2」，不要假装成功
                    localized(
                        "车端接受的是 $accepted，与请求的 $target 不一致",
                        "Device accepted $accepted instead of $target",
                    )
                } else {
                    localized(
                        "ATC 已设为 $accepted（" + atcModeLabel(accepted) + "）· 车机重启后生效",
                        "ATC set to $accepted · takes effect after a device reboot",
                    )
                }
                android.widget.Toast.makeText(
                    panelContext, message, android.widget.Toast.LENGTH_LONG,
                ).show()
                android.util.Log.i("MainActivity", "ATC 档位写入: 请求 $target / 回读 ${actual ?: "读不到"}")
            } finally {
                atcBusy = false
            }
        }
    }

    val selectedDeviceIP by core.selectedCameraHost.collectAsState()

    HomeDashboardTabs(footer = { section ->
        // 实时页没有底部标题条：路口引导条在驾驶卡正下方，导航数据在卡片下方滚动区。
        // 控制页（唯一非实时页）：显示大标题、副标题和「手动」标记。
        if (section != 0) {
            com.jixiexiaoge.drivingassist.ui.components.SectionTitleFooter(section)
        }
    }) { section ->
        // 九宫格「巡航」格（9.1.1）：点按在**实时页地图卡片的内嵌浏览器**里打开车机控制台，
        // 长按切回 8080 投屏。旧实现用 ACTION_VIEW 拉外部浏览器，开车时要来回切应用还会盖住投屏画面。
        // 必须在这里读 LocalSectionTabs：CompositionLocal 是 HomeDashboardTabs 内部才提供的。
        val sectionTabs = LocalSectionTabs.current
        // 地图卡片里所有「点按进入 → 长按恢复」统一走 core 的三个入口方法（9.1.2），
        // 这样 WebView 外链与 Compose 面板天然互斥，不会叠加两层。
        // 控制页没有地图卡片：进入前先切回实时页，否则点了看不到任何变化。
        // 只在真的不在实时页时才切——对已经在 0 的页面重复 select(0) 会白白触发一次重组。
        val toLiveSection: () -> Unit = { if (section != 0) sectionTabs?.select(0) }
        // 4/7/8 号格：点按在地图卡片里内嵌显示，不整页跳转（9.1.2）
        val onOpenMapPanel: (MapCardPanel) -> Unit = { panel ->
            core.openMapCardPanel(panel)
            toLiveSection()
        }
        val onRestoreMapProjection: () -> Unit = {
            // 本来就在投屏时不弹提示，避免长按误触也刷一条 Toast
            if (core.restoreMapCard()) {
                android.widget.Toast.makeText(
                    panelContext,
                    localized("已恢复地图投屏", "Map projection restored"),
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
        /*
         * 九宫格整块是否隐藏（11.0.0）。
         *
         * 用 remember 而不是 rememberSaveable：这是「临时把屏幕让给地图」的查看态，
         * 不该跨进程恢复 —— 用户下次打开 App 时看到完整界面才符合预期。
         * 状态放在这一层（而不是 RealTimePage 内部），因为触发它的 5 号格在九宫格里、
         * 恢复按钮在实时页上，两边必须共用同一个布尔值。
         */
        var controlsHidden by remember { mutableStateOf(false) }

        // 控制面板（九宫格 + 状态卡 + 参数区）在三个地方渲染：
        // 地图卡片内嵌（CONTROLS）、展开屏左下角、整页控制页。
        // 16 个回调只在这里写一次 —— 以前是抄三份，加一个参数漏改一处就会静默不一致。
        val controlPanel: @Composable (Modifier, Boolean, (() -> Unit)?) -> Unit = { panelModifier, showExtras, closeFloatingGrid ->
            MainActivityUIComponents.AdvancedFunctionsContent(
                onSendCommand = onSendCommand,
                onSendDestination = onSendDestination,
                // 12.0.0：6 号格点按选中已保存地点后，按运行模式广播 + 发车机 7000
                onSendSavedPlace = { key -> core.sendSavedPlaceByMode(key) },
                onNavigateHome = onNavigateHome,
                onNavigateCompany = onNavigateCompany,
                onPageChange = onPageChange,
                carrotManFields = carrotManFields,
                networkManager = try { core.networkManager } catch (_: Exception) { null },
                context = panelContext,
                overtakeStatus = core.overtakeStatus.value,
                automationObservation = core.automationObservation,
                onRestoreMapProjection = onRestoreMapProjection,
                onOpenMapPanel = onOpenMapPanel,
                // 5 号格右侧的「运行模式」格：10.2.0 起只读显示（高德车机版 / 腾讯车道级）。
                // 切换入口搬到投屏页，改完重启 App 才生效 —— 这里不再提供即时切源动作。
                runMode = core.runMode.value,
                /*
                 * 5 号格长按 = 打开车机实时导航地图（13.24.3）。
                 *
                 * 这次换的是**能力**不是入口：原来的长按目标是 DashPilot 悬浮驾驶卡，
                 * 那张卡盖在 8080 投屏上挡操作，横屏还得把投屏压成全透明给它让位。
                 * 新目标 `MapCardPanel.CARROT_MAP` 走内嵌面板体系，与投屏天然互斥。
                 * 面板内部按 ~3.3Hz 从车机 7000 拉地图帧，收起即停（车端随之休眠）。
                 */
                onNavigateSavedPlace = core::navigateToSavedPlace,
                /*
                 * ## 已知缺口：`onHideControlGrid` 当前**没有任何格子调用**（2026-11-27 核实）
                 *
                 * 原设计是"5 号格长按 = 隐藏整块九宫格"，但那个手势先给了 DashPilot 卡、
                 * 13.24.3 又给了车机地图面板。
                 * 现在 `controlsHidden` 永远是 false，RealTimePage 的恢复条（restoreBar）不会出现。
                 *
                 * 没有在本轮删除的原因：它的恢复条牵涉横屏/竖屏两套布局的高度计算，
                 * 改动面比"换一个手势"大得多。要恢复的话，建议挂在控制页的标题栏，
                 * 而不是再抢一个九宫格手势。
                 */
                onHideControlGrid = {
                    controlsHidden = true
                    core.restoreMapCard()
                },
                onCloseFloatingGrid = closeFloatingGrid,
                showExtras = showExtras,
                modifier = panelModifier,
            )
        }
        when (section) {
            // 实时页：Dashpilot驾驶卡与原看板内容。
            0 -> {
                val cameraHost by core.selectedCameraHost.collectAsState()
                var showConnection by remember(cameraHost) { mutableStateOf(false) }
                if (showConnection) {
                    var ready by remember { mutableStateOf<Boolean?>(null) }
                    var lastGap by remember { mutableStateOf<Long?>(null) }
                    val owner = LocalLifecycleOwner.current
                    LaunchedEffect(owner, cameraHost) {
                        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                            while (isActive) {
                                val client = core.naviV2Client
                                val available = kotlinx.coroutines.withContext(Dispatchers.IO) { client?.isReady() == true }
                                ready = available && client === core.naviV2Client
                                lastGap = core.carrotWsClient?.lastInterruptionAtMs
                                delay(1_000)
                            }
                        }
                    }
                    val gapLabel = lastGap?.let {
                        java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(it))
                    } ?: localized("暂无记录", "None recorded")
                    val navLabel = when (ready) {
                        true -> localized("已就绪", "Ready")
                        false -> localized("未就绪", "Not ready")
                        null -> localized("检查中", "Checking")
                    }
                    AlertDialog(
                        onDismissRequest = { showConnection = false },
                        title = { Text(localized("连接状态", "Connection status")) },
                        text = {
                            val dataLabel = if (commaConnectionDisplay == CommaConnectionDisplay.Compact)
                                localized("已连接 · 有新鲜数据", "Connected · fresh data")
                            else commaConnectionDisplay.localizedLabel()
                            Text("7000 车辆数据：$dataLabel\n" +
                                "7714 导航通道：$navLabel\n本次连接最近断流：$gapLabel\n\n通道就绪不代表车辆已接收或执行。")
                        },
                        confirmButton = {
                            TextButton(onClick = { showConnection = false }) { Text(localized("关闭", "Close")) }
                        },
                    )
                }
                // 车端 ATC 状态：7000 compact carState 的 atcType / xDistToTurn。
                // 直接读紧凑遥测（carState TTL 500ms），不走 DashboardSnapshot —— 那层没有这两个字段，
                // 且 ATC 表达的是"此刻正在发生什么"，宁可短暂消失也不要拿旧值撑场面。
                val atcCarState = core.carrotTelemetry.value?.fresh("carState")?.frame?.values
                com.jixiexiaoge.drivingassist.ui.components.RealTimePage(
                    host = cameraHost,
                    snapshot = core.dashboardSnapshot.value,
                    // 设备搜索/发现结果显示在驾驶卡：显示设备 IP 与 7000 连接状态。
                    deviceIp = selectedDeviceIP,
                    connection = commaConnectionDisplay,
                    onConnectionClick = { showConnection = true },
                    // 驾驶模式（只读）：Auto / EAP / NOA / NOO，显示在驾驶卡右上角
                    drivingMode = effectiveDrivingMode,
                    bydPreview = core.bydPreview,
                    // 车道宽度：左 | 本 | 右（米）。来自 7000 modelV2 的 4 条 laneLines，
                    // 在前视 5 米处插值后相邻差分；不是高德广播给的值。
                    laneGeometry = core.laneGeometry.value,
                    // 车端 ATC 状态：7000 compact carState 的 atcType / xDistToTurn（见上）
                    atcType = atcCarState?.get("atcType") as? String,
                    atcDistanceM = (atcCarState?.get("xDistToTurn") as? Number)?.toInt(),
                    // ATC 档位圆牌（限速牌左侧）：短按写 2（变道+控速）、长按写 3（只控速）。
                    // 值来自 7000 参数库（AutoTurnControl），与上面那个 atcType 实时状态是两回事。
                    atcMode = atcMode,
                    onAtcModeClick = { onAtcModeChange(AtcMode.TURN) },
                    onAtcModeLongPress = { onAtcModeChange(AtcMode.SPEED_ONLY) },
                    // 路口车道引导条：紧跟驾驶卡正下方居中。
                    // 沿用原来的取值优先级：导航短暂断流时优先显示保留的本路线最近图示，避免图标闪没。
                    // 原导航页的全部内容（7.9.44 并入实时页滚动区）
                    amap = amapDisplay,
                    vehicle = telemetryDisplay,
                    delivery = core.naviDeliveryState,
                    routeReady = core.routeTaskState.ready,
                    onAboutClick = { aboutOpenTrigger++ },
                    // 左半屏内嵌浏览器：没开高德 / 投屏未开启时点提示跳投屏页
                    onOpenProjection = { onPageChange(Page.Projection) },
                    // 九宫格「巡航」格点按后，地图卡片里的 WebView 改加载车机 7000 控制台
                    mapExternalUrl = core.mapBrowserExternalUrl,
                    // 九宫格 4/7/8 号格点按后，地图卡片里内嵌对应 Compose 面板（9.1.2）。
                    // 与上面那条互斥，由 core 的三个入口方法保证。
                    mapPanel = core.mapCardPanel,
                    mapPanelContent = { panel, panelModifier ->
                        if (panel == MapCardPanel.CONTROLS) {
                            // 9.3.0：控制页内嵌（方向盘点按进来）。
                            // 参数列表与下面 `else ->` 整页控制页那一份保持一致：
                            // 两处都是同一个 AdvancedFunctionsContent，只是滚动容器归属不同
                            // （整页由 AdaptivePageColumn 滚，卡片里要自己滚）。
                            Column(panelModifier.fillMaxSize()) {
                            /*
                             * 控制页没有自己的页头（内容就是九宫格那一批按钮），
                             * 以前靠外壳的悬浮胶囊退出；胶囊删掉后必须在这里补一个。
                             */
                            com.jixiexiaoge.drivingassist.ui.components.AppPanelHeader(
                                title = com.jixiexiaoge.drivingassist.ui.utils.localized("控制页", "Controls"),
                                subtitle = com.jixiexiaoge.drivingassist.ui.utils.localized(
                                    "长按方向盘也可恢复投屏",
                                    "Hold the wheel to restore",
                                ),
                                onBack = { core.restoreMapCard() },
                            )
                            Column(
                                Modifier.fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                controlPanel(Modifier, true, null)
                            }
                            }
                        } else {
                            MapCardPanelHost(panel, panelModifier)
                        }
                    },
                    onCloseMapPanel = { core.restoreMapCard() },
                    // 9.3.0：驾驶卡上的方向盘 = 控制页入口（内嵌地图卡片），长按恢复投屏
                    onOpenControls = { core.openMapCardPanel(MapCardPanel.CONTROLS) },
                    onRestoreMapProjection = onRestoreMapProjection,
                    // 展开屏（≥600dp）把控制页的九宫格搬到地图下方左侧：
                    // 直接复用同一个 AdvancedFunctionsContent，按钮行为与状态完全同源。
                    controlGrid = { gridModifier, closeFloatingGrid ->
                        controlPanel(gridModifier, false, closeFloatingGrid)
                    },
                    // 九宫格隐藏态：横屏分栏会把整块宽度还给地图，竖屏则把贴底行让给地图
                    controlsHidden = controlsHidden,
                    onShowControls = { controlsHidden = false },
                )
            }
            // 控制页（唯一可写页）；索引越界也落到这里
            else -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                controlPanel(Modifier, true, null)
            }
        }
    }
    MainActivityUIComponents.AboutDialog(
        panelContext,
        aboutOpenTrigger,
        onOpenProjection = { core.currentPage = Page.Projection },
    )
}



@Composable
internal fun MainActivityUI.SecondaryPageHeader(title: String, subtitle: String) {
    Surface(color = Surface800, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { core.currentPage = Page.CpFunctions }) {
                Icon(CustomIcons.ArrowBack, localized("返回首页", "Back to dashboard"), tint = Color.White)
            }
            Column(Modifier.weight(1f)) {
                Text(title, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(subtitle, color = TextSecondary, fontSize = 12.sp)
            }
        }
    }
}


@Composable
internal fun MainActivityUI.ProjectionPage(
    /**
     * 点「投屏会员」时去哪。整页（`Page.Projection`）用默认值跳会员页；
     * 内嵌到地图卡片时（8 号格）先恢复投屏再跳，
     * 否则看完会员退回来，卡片里还压着一个过期的投屏面板。
     */
    onOpenMembership: () -> Unit = { core.currentPage = Page.Membership },
    /** 内嵌到地图卡片（8 号格）时为 true。保留参数以兼容既有调用点 */
    embeddedInCard: Boolean = false,
    /**
     * 返回投屏（2026-11-29）。
     *
     * 内嵌时必传：外壳那个"顶部居中半透明黑胶囊"已经删掉，这一页必须自己给退出入口。
     */
    onBack: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxSize().background(AppColors.Bg)) {
        if (onBack != null) {
            com.jixiexiaoge.drivingassist.ui.components.AppPanelHeader(
                title = com.jixiexiaoge.drivingassist.ui.utils.localized("投屏", "Cast"),
                subtitle = com.jixiexiaoge.drivingassist.ui.utils.localized(
                    "运行状态 · 模式切换",
                    "Cast status · mode",
                ),
                onBack = onBack,
            )
        }
        AdaptivePageColumn(modifier = Modifier.weight(1f)) {
            AmapProjectionDashboardPanel(
                onOpenMembership = onOpenMembership,
            )
        }
    }
}


/**
 * 地图卡片里内嵌面板的内容（9.1.2）。
 *
 * 三个页面**布局一行没改**直接复用：它们各自都有 `onBack`，这里把它接到「关闭面板」
 * （= 恢复 8080 投屏）。语义和「返回上一页」完全一致，用户不用学新手势；
 * 换句话说，以后任何带 `onBack` 的页面都能这样挂进来。
 */
@Composable
internal fun MainActivityUI.MapCardPanelHost(panel: MapCardPanel, modifier: Modifier = Modifier) {
    val close: () -> Unit = { core.restoreMapCard() }
    Box(modifier.fillMaxSize()) {
        when (panel) {
            MapCardPanel.NONE -> Unit
            MapCardPanel.SMART_SPEED -> SmartSpeedPage(
                onBack = close,
                fields = core.carrotManFields.value,
            )
            MapCardPanel.PROJECTION -> ProjectionPage(
                onOpenMembership = {
                    core.restoreMapCard()
                    core.currentPage = Page.Membership
                },
                embeddedInCard = true,
                onBack = close,
            )
            // 控制页（9.3.0）在调用点直接渲染：它需要 HomePage 作用域里那批回调
            // （onSendCommand / onNavigateHome …），这里拿不到，不能塞进这个 host。
            MapCardPanel.CONTROLS -> Unit
            /*
             * 行程中心（2026-11-27）：6 号格长按进入。
             *
             * 连接层交给页面自己管：先拿 [tripCenterAutoIp] 自动探活，
             * 连不上时页面给「手动输入 IP」入口 —— 这里只提供"读地址"和"造客户端"两个能力。
             *
             * `deviceId` 用 App 侧的设备标识（不是 IP）—— 车机热点重连后 IP 会变，
             * 拿 IP 当目录名第二天就打不开自己昨天存的档案。
             */
            MapCardPanel.TRIP_CENTER -> com.jixiexiaoge.drivingassist.tripcenter.TripCenterPage(
                autoIpProvider = { core.tripCenterAutoIp() },
                archive = core.tripArchive,
                deviceId = core.deviceId.value.ifBlank { "unknown" },
                onBack = close,
                clientFactory = { ip ->
                    core.tripCenterClientFor(ip)
                        ?: com.jixiexiaoge.drivingassist.tripcenter.TripCenterClient("http://$ip:7000")
                },
            )
            /*
             * 路测标定（2026-11-29）：7 号格长按进入。
             *
             * 面板自己读写 [CalibrationBookmarkStore]（object，进程级），这里只提供
             * "再抓一帧"和"关面板"两个动作 —— 抓取逻辑必须和九宫格单击完全一致，
             * 所以两边都调同一个 store 方法，不各写一套。
             */
            MapCardPanel.CALIBRATION -> com.jixiexiaoge.drivingassist.ui.components.CalibrationPanel(
                onCaptureNow = {
                    com.jixiexiaoge.drivingassist.tencentcar.CalibrationBookmarkStore.capture(
                        mode = core.runMode.value.storageKey,
                        fields = core.carrotManFields.value,
                    )
                },
                onClose = close,
                modifier = Modifier.fillMaxSize(),
            )
            /*
             * 车机实时导航地图（13.24.3）：5 号格长按进入。
             *
             * 地址优先用 [MainActivityCore.selectedCameraHost]（连接状态一变这里立刻重组），
             * 拿不到再退回 [MainActivityCore.tripCenterAutoIp]（它还会问一次参数客户端）。
             * 两个都为空时面板**不发起任何请求**，只显示"未连接车机" ——
             * 车上最常见的就是还没连上，此时轮询毫无意义。
             */
            MapCardPanel.CARROT_MAP -> {
                val selectedHost by core.selectedCameraHost.collectAsState()
                com.jixiexiaoge.drivingassist.ui.components.CarrotMapPanel(
                    deviceIp = selectedHost ?: core.tripCenterAutoIp(),
                    onBack = close,
                )
            }
        }
    }
}


internal const val AMAP_AUTO_PACKAGE = "com.autonavi.amapauto"

internal fun formatTrialDuration(remainingMillis: Long): String {
val remainingMinutes = (remainingMillis + 59_999L) / 60_000L
return "${remainingMinutes} 分钟"
}
