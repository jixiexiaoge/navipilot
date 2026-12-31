package com.jixiexiaoge.drivingassist

import com.jixiexiaoge.drivingassist.data.laneReference
import com.jixiexiaoge.drivingassist.data.overtakeAuthority
import com.jixiexiaoge.drivingassist.data.toOvertakeInput
import com.jixiexiaoge.drivingassist.data.toDisplaySnapshot
import com.jixiexiaoge.drivingassist.data.toOvertakeInput

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.jixiexiaoge.drivingassist.ui.theme.NavipilotTheme
import com.jixiexiaoge.drivingassist.ui.utils.localized
import com.navipilot.amap2tesla.ConnectionMode
import com.navipilot.amap2tesla.ProjectionState
import com.navipilot.amap2tesla.projection.ProjectionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.content.pm.PackageManager
import com.jixiexiaoge.drivingassist.navigation.NaviWebSocketV2Client
import com.jixiexiaoge.drivingassist.navigation.NaviStreamManager
import com.jixiexiaoge.drivingassist.navigation.DrivingMode
import com.jixiexiaoge.drivingassist.navigation.NaviPositionSample
import com.jixiexiaoge.drivingassist.navigation.CoordinateConverter
import com.jixiexiaoge.drivingassist.data.CarrotDestinationClient


/**
 * 自检查状态数据类
 */
data class SelfCheckStatus(
    val currentComponent: String = "",
    val currentMessage: String = "",
    val isCompleted: Boolean = false,
    val completedComponents: List<String> = emptyList(),
    val completedMessages: Map<String, String> = emptyMap() // 存储组件名称和对应的消息内容
)

/** 应用页面路由 */
sealed class Page {
    /** CP 搭子功能 */
    data object CpFunctions : Page()
    /** 地图投屏 */
    data object Projection : Page()
    /** 投屏会员 */
    data object Membership : Page()
    /*
     * 2026-11-27 删除了两个**零入口**的整页路由：
     * - `Experiment`（自动切换实验配置）—— 2026-11-28 连内嵌面板一起移除，见下
     * - `SmartSpeed`（智能调速）
     *
     * 它们的渲染分支还在、但没有任何代码把 `currentPage` 设成它们 ——
     * 功能早已被地图卡片的内嵌面板接管（九宫格 4 号格）：
     *   `MapCardPanel.SMART_SPEED`
     * 整页形态是历史遗留，内嵌形态才是现行交互（9.1.2 起）。
     *
     * 注意：**页面本体 `SmartSpeedPage` 必须保留**，内嵌面板仍在用它。
     *
     * 2026-11-28：条件实验模式整块移除（用户要求）。九宫格 7 号改为「待定」占位，
     * `MapCardPanel.EXPERIMENT`、`ConditionalExperimentManager`、
     * `AutoSwitchExperimentPage` 全部删除 —— 没有任何残留入口。
     */
}

/**
 * 实时页地图卡片里可以**内嵌显示**的面板（9.1.2）。
 *
 * 与 [MainActivityCore.mapBrowserExternalUrl] **互斥**：卡片同一时刻只显示一种内容。
 * 交互统一为「点按九宫格对应格进入 → 长按同一格恢复 8080 投屏」，
 * 所以新增面板只要：① 这里加一项；② [MapCardPanelHost] 加一个分支；
 * ③ 九宫格里那格改成 `Box + combinedClickable`。
 */
enum class MapCardPanel {
    /** 没有内嵌面板，显示 8080 投屏（默认） */
    NONE,

    /** 4 号「预调」→ 智能调速页 */
    SMART_SPEED,

    /** 8 号「投屏」→ 投屏状态 / 起停面板 */
    PROJECTION,

    /** 驾驶卡上的方向盘 → 控制页（9.3.0，取代原来的整页控制分区） */
    CONTROLS,

    /**
     * 6 号格**长按** → 行程中心（2026-11-27）：行程列表 / 分段视频 / 报告 / 事件。
     *
     * 这一格的手势史（改版时连着看，别再一次次易主还不留痕）：
     * - 10.2.0 长按 = 切投屏布局；
     * - 10.2.1 长按 = DashPilot 悬浮窗；
     * - 2026-11-25 按用户要求**移除**长按，退回 `clickable`；
     * - 2026-11-27 长按 = 行程中心（本次）。
     *
     * 点按始终是"按运行模式发送目的地"，四次改动都没动过它。
     */
    TRIP_CENTER,

    /**
     * 7 号格**长按** → 路测标定工作台（2026-11-29）。
     *
     * 这一格的历史：10.2.x 是「实验」入口，2026-11-28 整套条件实验模式被移除、
     * 变成不可点的「待定」占位。现在挂「路测标定」：**单击 = 盲打一枪**（不跳转、
     * 不挡投屏），**长按 = 进本面板**补真值。位置仍是第 7 格，顺序不变。
     */
    CALIBRATION,

    /**
     * 5 号格**长按** → 车机实时导航地图（13.24.3）。
     *
     * 取代原来的 DashPilot 悬浮卡：悬浮卡会盖在 8080 投屏上挡操作，而走这个面板体系
     * 与投屏天然互斥、自带返回键与统一页头。数据由 [ui.components.CarrotMapPanel]
     * 从车机 7000 按 ~3.3Hz 拉帧，面板一关就停（车端随之休眠）。
     */
    CARROT_MAP,
}

/**
 * MainActivity核心逻辑类
 * 负责核心业务逻辑、状态管理、权限处理等
 */
class MainActivityCore(
    private val activity: ComponentActivity,
    private val context: Context
) {
    companion object {
        private const val TAG = AppConstants.Logging.MAIN_ACTIVITY_TAG
        /** 与停车/坐标等共用，保存用户选择的地图/导航源 */
        private const val PREF_CARROT_AMAP = "CarrotAmap"
        private const val KEY_USER_SELECTED_NAV_MODE = "user_selected_nav_mode"
        private const val KEY_DRIVING_MODE = "driving_assistance_mode"
        private const val KEY_AUTOMATIC_DRIVING_MODE = "automatic_driving_assistance_mode"
        private val VALID_USER_NAV_MODES = setOf("AMAP")
    }

    // ===============================
    // 核心状态管理
    // ===============================

    /** Comma3 CarrotMan字段映射数据 */
    val carrotManFields = mutableStateOf(CarrotManFields())
    val naviSources = com.jixiexiaoge.drivingassist.navigation.NaviSourceTracker()

    val runMode = mutableStateOf(com.navipilot.amap2tesla.projection.RunMode.AMAP)

    // 设备状态
    val deviceId = mutableStateOf("")
    val userType = mutableStateOf(0) // 用户类型：0=未知，1=新用户，2=支持者，3=赞助者，4=铁粉
    
    // 使用统计状态（仅时长，单位：分钟）
    val usageDurationMinutes = mutableStateOf(0L)
    
    // 页面状态
    var currentPage: Page by mutableStateOf(Page.CpFunctions)

    /**
     * 内嵌地图浏览器临时指向的外部地址（车机 `http://<IP>:7000` 控制台）。
     *
     * - `null` = 正常显示 8080 投屏地图（默认）；
     * - 非空 = 实时页地图卡片里的 WebView 直接加载这个地址。
     *
     * 由九宫格 9 号格「运维」控制：长按进入、再次长按（或点击角标 / 按返回键）恢复。
     * 为什么不新开一个 WebView：地图卡片的实例复用时只走 `loadUrl`，
     * 而新建一个要重新握手 8080 投屏流，开车时黑屏几秒不可接受。
     */
    var mapBrowserExternalUrl: String? by mutableStateOf(null)

    /**
     * 地图卡片里正在内嵌的 Compose 面板（9.1.2）。
     *
     * 九宫格 4/7/8/9 号格进入、返回键或长按恢复；与 [mapBrowserExternalUrl] 互斥。
     * 只通过下面三个方法改它——直接赋值会让两条链路各自置位，
     * 出现「WebView 外链 + Compose 面板」两层叠加。
     */
    var mapCardPanel: MapCardPanel by mutableStateOf(MapCardPanel.NONE)

    /** 点按九宫格 → 卡片内嵌 Compose 面板（顺手清掉外链，保证互斥） */
    fun openMapCardPanel(panel: MapCardPanel) {
        mapBrowserExternalUrl = null
        mapCardPanel = panel
    }

    /** 长按 9 号格「运维」→ 卡片内嵌网页（顺手关掉 Compose 面板，保证互斥） */
    fun openMapCardWebPage(url: String) {
        mapCardPanel = MapCardPanel.NONE
        mapBrowserExternalUrl = url
    }

    /**
     * 长按任意格 → 恢复 8080 投屏。
     *
     * @return 之前是否真的有内嵌内容。调用方用它决定要不要弹「已恢复」提示，
     *   避免长按误触、本来就在投屏时也刷一条 Toast。
     */
    fun restoreMapCard(): Boolean {
        val wasOpen = mapBrowserExternalUrl != null || mapCardPanel != MapCardPanel.NONE
        mapBrowserExternalUrl = null
        mapCardPanel = MapCardPanel.NONE
        return wasOpen
    }

    // 存储启动Intent用于页面导航
    var pendingNavigationIntent: Intent? = null
    
    // 自检查状态
    val selfCheckStatus = mutableStateOf(SelfCheckStatus())
    
    val activeNavMode = mutableStateOf("AMAP")  // 当前活跃导航模式
    /** 底部切换器上用户选择的模式 */
    var userSelectedMode by mutableStateOf("AMAP")
    var drivingMode by mutableStateOf(DrivingMode.HIGHWAY_EAP)
        private set
    var automaticDrivingMode by mutableStateOf(true)
        private set
    internal var detectedDrivingMode by mutableStateOf<DrivingMode?>(null)
        private set
    internal var drivingSceneEvidence by mutableStateOf<com.jixiexiaoge.drivingassist.navigation.DrivingSceneEvidence?>(null)
        private set
    private val modeDetector = com.jixiexiaoge.drivingassist.navigation.AutomaticDrivingMode()
    internal var bydPreview by mutableStateOf<com.jixiexiaoge.drivingassist.bydprobe.BydRoadPreview?>(null)
        private set
    private val routeTaskTracker = com.jixiexiaoge.drivingassist.navigation.RouteTaskTracker()
    internal var routeTaskState by mutableStateOf(com.jixiexiaoge.drivingassist.navigation.RouteTaskState())
        private set
    internal var naviDeliveryState by mutableStateOf(com.jixiexiaoge.drivingassist.navigation.NaviDeliverySnapshot())
        private set
    val lastAmapBroadcastTime = mutableStateOf(0L) // 最后一次接收到高德广播的时间

    init {
        // 恢复上次选择的地图/导航源（与 OsmMapView 传入的 mapServiceType 一致）
        try {
            val prefs = context.getSharedPreferences(PREF_CARROT_AMAP, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_USER_SELECTED_NAV_MODE, null)
            if (raw != null) {
                val normalized = when (raw) {
                    "BAIDU" -> "AMAP" // 国内单包：已移除百度导航选项
                    else -> raw
                }
                if (normalized in VALID_USER_NAV_MODES) {
                    userSelectedMode = normalized
                    if (raw != normalized) {
                        persistUserSelectedNavMode() // 将旧存储（如 GOOGLE）写回为有效模式
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "读取用户地图偏好失败: ${e.message}")
        }
        try {
            val saved = context.getSharedPreferences(PREF_CARROT_AMAP, Context.MODE_PRIVATE)
                .getString(KEY_DRIVING_MODE, null)
            if (saved != null) {
                val restored = DrivingMode.fromStorage(saved)
                if (restored != null) drivingMode = restored
                else Log.w(TAG, "未知驾驶辅助模式配置，恢复高速路线提示: $saved")
            }
        } catch (e: ClassCastException) {
            Log.w(TAG, "驾驶辅助模式配置类型错误，恢复高速路线提示", e)
        }
        try {
            automaticDrivingMode = context.getSharedPreferences(PREF_CARROT_AMAP, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTOMATIC_DRIVING_MODE, true)
        } catch (e: ClassCastException) {
            Log.w(TAG, "自动场景配置类型错误，恢复自动路线提示", e)
        }
    }

    fun applyRunMode(mode: com.navipilot.amap2tesla.projection.RunMode) {
        if (mode != runMode.value) clearDrivingScene()
        runMode.value = mode
        /*
         * 切源必须**显式**撤掉上一条来源的诊断快照。
         *
         * 以前只靠「等租约到期」：切到腾讯后看板还会留一小段高德旧数值，
         * 而 probe.html 会把这段时间读成「实时广播」。清空后重建，不留窗口。
         */
        com.jixiexiaoge.drivingassist.data.DashboardStore.clearNavigation()
        refreshDashboard()
        if (mode.isTencent) {
            runCatching { com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.stop() }
            carrotManFields.value = CarrotManFields()
            naviSources.stopNavigation()
            naviSources.clearPosition()
            naviSources.clearCruise()
            naviSources.resetGuideDisplay()
            naviStreamManager?.update(CarrotManFields(), selected = false)
            // 腾讯采集由业务层持有：切进来就开始采，不等 7714 / 投屏 / 网页
            runCatching { com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge.ensureStarted(context) }
        } else if (mode.isBydAmap) {
            runCatching { com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge.stop() }
            com.jixiexiaoge.drivingassist.data.DashboardStore.clearTencent()
            carrotManFields.value = CarrotManFields()
            naviSources.stopNavigation()
            naviSources.clearPosition()
            naviSources.clearCruise()
            naviSources.resetGuideDisplay()
            naviStreamManager?.update(CarrotManFields(), selected = false)
            runCatching { com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.ensureStarted(context) }
        } else {
            // 切走时必须**立即停采**并丢弃旧快照，否则 8899 上还留着上一次的腾讯值
            runCatching { com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge.stop() }
            runCatching { com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.stop() }
            // 回到高德模式时同样不留腾讯的旧面板
            com.jixiexiaoge.drivingassist.data.DashboardStore.clearTencent()
        }
    }

    // 第二个 init 块：初始化高德画面投射管理器（必须在属性声明之后）
    /** 将当前 [userSelectedMode] 写入 SharedPreferences，供下次启动恢复 */
    fun persistUserSelectedNavMode() {
        try {
            context.getSharedPreferences(PREF_CARROT_AMAP, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_USER_SELECTED_NAV_MODE, userSelectedMode)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "保存用户地图偏好失败: ${e.message}")
        }
    }

    fun selectDrivingMode(mode: DrivingMode) {
        if (drivingMode == mode && !automaticDrivingMode) return
        getAutoOvertakeManagerOrNull()?.suspendForIncompleteTelemetry()
        context.getSharedPreferences(PREF_CARROT_AMAP, Context.MODE_PRIVATE)
            .edit().putString(KEY_DRIVING_MODE, mode.storageKey)
            .putBoolean(KEY_AUTOMATIC_DRIVING_MODE, false).apply()
        automaticDrivingMode = false
        modeDetector.reset()
        detectedDrivingMode = null
        drivingSceneEvidence = null
        drivingMode = mode
        Log.i(TAG, "驾驶辅助提示模式切换: ${mode.storageKey}，不发送车辆控制命令")
    }

    fun enableAutomaticDrivingMode() {
        if (automaticDrivingMode) return
        getAutoOvertakeManagerOrNull()?.suspendForIncompleteTelemetry()
        context.getSharedPreferences(PREF_CARROT_AMAP, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTOMATIC_DRIVING_MODE, true).apply()
        modeDetector.reset()
        detectedDrivingMode = null
        drivingSceneEvidence = null
        automaticDrivingMode = true
    }

    internal fun clearDrivingScene() {
        modeDetector.reset()
        detectedDrivingMode = null
        drivingSceneEvidence = null
        bydPreview = null
    }

    /** Dashboard 快照重建的最小间隔（见 sampleAutomaticDrivingMode 内的说明） */
    private val DASHBOARD_PUBLISH_INTERVAL_MS = 1_000L

    /** 上次重建 dashboard 的**单调**毫秒（墙钟只用来算高德源年龄，不参与节流判断） */
    private var lastDashboardPublishElapsedMs = 0L

    /** 上一次已发布的显示状态，用于「导航结束」时立即撤旧，不等 1 Hz 节流 */
    private var lastDashboardDisplayState: com.jixiexiaoge.drivingassist.navigation.AmapDisplayState? = null
    internal fun sampleAutomaticDrivingMode(map: com.jixiexiaoge.drivingassist.navigation.AmapNavigationDisplay) {
        val now = System.currentTimeMillis()
        // 节流用单调时钟：用户改时间/NTP 回跳时，墙钟差值会变成负数，节流会被绕过
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val vehicle = carrotTelemetry.value.toDisplaySnapshot()
        routeTaskState = routeTaskTracker.update(map, vehicle.navigation,
            vehicle.alert?.status in setOf("critical", "userPrompt"), now)
        // Dashboard 快照重建（全量面板 + 每个 panel 的 TTL 重算）限制到 1Hz：
        // 本函数以 2Hz 被调用，而 CP 侧并不消费 dashboard，500ms 一轮只是把主线程负载翻倍。
        // routeTask / modeDetector 仍然每轮都跑（它们对时间敏感，超时判定不能跳过）。
        //
        // 例外：**离开导航**这一拍必须立刻重建（见下面的 transition），否则页面上会多留
        // 最多一个节流周期的旧数值；这属于「撤回」，不属于「刷新」。
        val stateChanged = map.state != lastDashboardDisplayState
        lastDashboardDisplayState = map.state
        val leavingNavigation = stateChanged && map.state != com.jixiexiaoge.drivingassist.navigation.AmapDisplayState.Fresh
        if (leavingNavigation || elapsed - lastDashboardPublishElapsedMs >= DASHBOARD_PUBLISH_INTERVAL_MS) {
            lastDashboardPublishElapsedMs = elapsed
            val sources = naviSources.snapshot()
            com.jixiexiaoge.drivingassist.data.DashboardStore.publishNavigation(
                map, routeTaskState.ready,
                sources.updatedAt + listOfNotNull(
                    sources.roadSpeedLimit?.let { "dashboard_road_limit" to it.receivedAtMs },
                    sources.guideExtras?.let { "dashboard_guide" to it.receivedAtMs },
                    (map.sectionDetails?.receivedAtMs ?: sources.updatedAt["section"])?.let { "dashboard_section" to it },
                ),
                now, System.nanoTime() / 1_000_000,
            )
            refreshDashboard()
        }
        val delivery = naviStreamManager?.deliverySnapshot()
            ?: com.jixiexiaoge.drivingassist.navigation.NaviDeliverySnapshot()
        if (naviDeliveryState != delivery) naviDeliveryState = delivery
        val byd = if (runMode.value.isBydAmap) {
            com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.preview(now)
        } else null
        bydPreview = byd
        if (!automaticDrivingMode) return
        val guide = map.guideDetails
        val detected = if (byd != null) {
            modeDetector.update(byd.roadType, byd.roadReceipt, byd.generation, now)
        } else modeDetector.update(map.reportedRoadType, guide?.receivedAtMs, guide?.routeGeneration, now)
        if (detectedDrivingMode != detected) getAutoOvertakeManagerOrNull()?.suspendForIncompleteTelemetry()
        detectedDrivingMode = detected
        val evidence = modeDetector.evidence
        if (drivingSceneEvidence != evidence) drivingSceneEvidence = evidence
    }
    
    /**
     * 标记收到高德广播
     */
    fun markAmapBroadcastReceived() {
        lastAmapBroadcastTime.value = System.currentTimeMillis()
        activeNavMode.value = "AMAP"
    }

    // 实时网络流程事件（用于在主页顶部显示发现->连接链路）
    val pipelineEvents = mutableStateListOf<String>()

    fun addPipelineEvent(message: String) {
        // 带时间戳入队，最多保留20条
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        pipelineEvents.add("[$ts] $message")
        if (pipelineEvents.size > 40) {
            pipelineEvents.removeAt(0)
        }
    }

    // ===============================
    // 管理器实例
    // ===============================
    
    // 广播接收器管理器
    lateinit var amapBroadcastManager: AmapBroadcastManager
    // 位置和传感器管理器
    lateinit var locationSensorManager: LocationSensorManager
    // 权限管理器
    lateinit var permissionManager: PermissionManager
    // 网络管理器
    lateinit var networkManager: NetworkManager

    /**
     * 安全获取 CarrotParamClient（用于 UI 组件）
     * 如果未创建，返回 null
     */
    fun getCarrotParamClientSafely(): CarrotParamClient? {
        return carrotParamClient
    }

    /**
     * 行程中心的档案仓库（进程内单例）。
     *
     * 用 `context.applicationContext` 而不是 activity：下载可能比页面活得久，
     * 拿 activity 会出现"关掉页面后文件句柄指向已销毁上下文"的隐患。
     */
    internal val tripArchive: com.jixiexiaoge.drivingassist.tripcenter.TripArchiveStore by lazy {
        com.jixiexiaoge.drivingassist.tripcenter.TripArchiveStore(context.applicationContext)
    }

    /**
     * 行程中心：**当前已知的车机 IP**（没有就是 null，交给页面引导手动输入）。
     *
     * 与 [getCarrotOpsClientSafely] 的区别是不在这里造客户端 —— 页面要先用这个地址
     * 探活，失败后可能换成用户手输的地址，客户端的生命周期归页面管。
     *
     * 两级来源：7000 参数客户端（IP 变化时会被重建）→ NetworkManager 的发现结果。
     * 只看第一级的话，"广播到了但参数客户端还没建"这一小段窗口里会误报没有地址。
     */
    internal fun tripCenterAutoIp(): String? {
        val fromParamClient = getCarrotParamClientSafely()?.getDeviceIP()?.takeIf { it.isNotBlank() }
        if (fromParamClient != null) return fromParamClient
        return getDeviceIPSafely()?.takeIf { it.isNotBlank() }
    }

    /** 行程中心：按指定 IP 造只读客户端（自动发现的地址与手动输入的地址都走这里） */
    internal fun tripCenterClientFor(ip: String): com.jixiexiaoge.drivingassist.tripcenter.TripCenterClient? {
        val host = ip.trim().takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            com.jixiexiaoge.drivingassist.tripcenter.TripCenterClient("http://$host:7000")
        }.getOrNull()
    }

    // ── 转向车道就位（9.6.0）：已于 9.9.12 下线 ──────────────────────
    //
    // 现场实测：高德 13012 的车道组在 2/3 之间切换，绝对车道号不稳，虽然相对位置
    // 演算正确，但「第 N/M 道」本身会抖，不足以支撑自动跨道。整个入口（UI 卡片、
    // 开关、每帧评估）已移除，纯逻辑类 navigation/TurnLane*.kt 与 LaneLocalizer 保留：
    // 前者等有更稳的车道数来源再接回来，后者已被自动超车的左右可行性判断复用。

    
    /**
     * 安全获取 NetworkClient（用于 UI 组件）
     * 如果 networkManager 未初始化，返回 null
     */
    fun getNetworkClientSafely(): CarrotManNetworkClient? {
        return try {
            if (::networkManager.isInitialized) {
                networkManager.getNetworkClient()
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }
    
    /**
     * 安全获取设备 IP（用于 UI 组件）
     * 如果 networkManager 未初始化，返回 null
     */
    fun getDeviceIPSafely(): String? {
        return try {
            if (::networkManager.isInitialized) {
                networkManager.getCurrentDeviceIP()
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    // 高德地图相关管理器（已整合到AmapBroadcastHandlers中）
    // 设备管理器
    lateinit var deviceManager: DeviceManager
    
    // ===== WebSocket 数据源 =====
    var carrotWsClient: com.jixiexiaoge.drivingassist.data.CarrotWsClient? = null
    // ===== Carrot Navi v2 WebSocket 客户端（新增） =====
    var naviV2Client: com.jixiexiaoge.drivingassist.navigation.NaviWebSocketV2Client? = null
    var naviStreamManager: com.jixiexiaoge.drivingassist.navigation.NaviStreamManager? = null

    /**
     * 车端 7711 广播（`xiaoge_data.py`，Tesla `DAS_road` 红绿灯 / 停止线）。
     * 与 7000 的 compact_state 是两条独立通道：7000 走 1 Hz~20 Hz 的车端状态，
     * 7711 只有路口两字段，但那是 CAN 直读，比导航灯组更接近实景。
     */
    var xiaogeBridge: com.jixiexiaoge.drivingassist.data.XiaogeBridgeClient? = null

    // 车辆数据（兼容 XiaogeVehicleData 结构）
    val xiaogeData = mutableStateOf<XiaogeVehicleData?>(null)
    internal val dashboardSnapshot = mutableStateOf(
        com.jixiexiaoge.drivingassist.data.DashboardSnapshot(emptyList()))

    internal fun refreshDashboard() {
        dashboardPublisher.refresh()
    }
    val carrotTelemetry = mutableStateOf<com.jixiexiaoge.drivingassist.data.CompactTelemetry?>(null)
    internal val laneGeometry = mutableStateOf(com.jixiexiaoge.drivingassist.data.LaneGeometry(
        com.jixiexiaoge.drivingassist.data.LaneGeometryStatus.Missing))
    private val laneGeometryTracker = com.jixiexiaoge.drivingassist.data.LaneGeometryTracker()

    internal fun updateLaneGeometry(telemetry: com.jixiexiaoge.drivingassist.data.CompactTelemetry?) {
        laneGeometry.value = laneGeometryTracker.update(telemetry)
    }
    val compactVehicleDisplayOnly = mutableStateOf(true)

    // WebSocket 连接状态
    val wsConnected = mutableStateOf(false)
    val wsDataTimeout = mutableStateOf(false)
    internal val automationObservation: com.jixiexiaoge.drivingassist.data.AutomationObservation
        get() = com.jixiexiaoge.drivingassist.data.resolveAutomationObservation(
            wsConnected.value, wsDataTimeout.value, carrotTelemetry.value)
    internal val selectedCameraHost = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    // 自动超车管理器
    lateinit var autoOvertakeManager: AutoOvertakeManager

    /**
     * 自动超车的最新决策状态（由 [MainActivityLifecycle] 在每帧 compact 遥测上刷新）。
     * 控制页的九宫格第一个按钮用它显示「此刻到底在做什么」，而不是只显示保存下来的配置。
     */
    val overtakeStatus = mutableStateOf<OvertakeStatusData?>(null)
    // HTTP参数客户端（替代ZMQ用于参数读写）
    var carrotParamClient: CarrotParamClient? = null

    // 内存监控定时器
    var memoryMonitorTimer: java.util.Timer? = null
    
    // 🔧 修复1.1：协程作用域管理 - 使用统一的作用域，确保可以在onDestroy时取消
    private val coreScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val dashboardPublisher by lazy {
        com.jixiexiaoge.drivingassist.data.DashboardSnapshotPublisher(coreScope) {
            dashboardSnapshot.value = it
        }
    }
    /** 车端 7000 `/api/navigation/destination` 客户端（下发高德目的地给车机自己算路）。 */
    private val destinationClient = CarrotDestinationClient()
    
    // 🔧 修复1.3：线程安全 - 使用Mutex保护carrotManFields的并发修改
    private val fieldsMutex = kotlinx.coroutines.sync.Mutex()
    
    /**
     * 🔧 修复1.3：线程安全的字段更新方法
     * 使用Mutex确保多线程修改carrotManFields时的原子性
     */
    suspend fun updateFieldsSafely(block: (CarrotManFields) -> CarrotManFields) {
        fieldsMutex.withLock {
            carrotManFields.value = block(carrotManFields.value)
        }
    }

    // ===============================
    // 权限处理
    // ===============================
    
    // Android 13+ 通知权限请求
    val notificationPermissionLauncher = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Log.i(TAG, "🔔 通知权限已授予")
        } else {
            Log.w(TAG, "🔔 通知权限被拒绝")
        }
    }

    // ===============================
    // 控制指令广播接收器
    // ===============================
    
    val carrotCommandReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "com.jixiexiaoge.drivingassist.SEND_CARROT_COMMAND" -> {
                    val command = intent.getStringExtra("command") ?: return
                    val arg = intent.getStringExtra("arg") ?: return
                    
                    Log.i(TAG, "📡 收到控制指令广播: carrotCmd=$command, carrotArg=$arg")
                    
                    // 通过NetworkManager发送指令到设备
                    if (::networkManager.isInitialized) {
                        networkManager.sendControlCommand(command, arg)
                    } else {
                        Log.w(TAG, "⚠️ NetworkManager未初始化，无法发送控制指令")
                    }
                }
                "com.jixiexiaoge.drivingassist.CHANGE_SPEED_MODE" -> {
                    val mode = intent.getIntExtra("mode", 0)
                    val modeNames = arrayOf("智能控速", "原车巡航", "弯道减速")
                    // 广播 extra 来自外部，必须先做范围校验再索引，越界会直接崩在 onReceive 里
                    val modeLabel = modeNames.getOrElse(mode) { "未知($mode)" }

                    Log.i(TAG, "🔄 收到模式切换广播: $modeLabel (SpeedFromPCM=$mode)")
                    
                    // 通过NetworkManager发送模式切换到设备
                    if (::networkManager.isInitialized) {
                        coreScope.launch {
                            try {
                                val result = networkManager.sendModeChangeToComma3(mode)
                                if (result.isSuccess) {
                                    Log.i(TAG, "✅ 模式切换成功: $modeLabel")
                                } else {
                                    Log.e(TAG, "❌ 模式切换失败: ${result.exceptionOrNull()?.message}")
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "❌ 模式切换异常: ${e.message}", e)
                            }
                        }
                    } else {
                        Log.w(TAG, "⚠️ NetworkManager未初始化，无法切换模式")
                    }
                }
                "com.jixiexiaoge.drivingassist.CHANGE_AUTO_TURN_CONTROL" -> {
                    val mode = intent.getIntExtra("mode", 2)
                    val modeNames = arrayOf("禁用控制", "自动变道", "控速变道", "导航限速")
                    // 同上：外部 extra 必须先校验范围
                    val modeLabel = modeNames.getOrElse(mode) { "未知($mode)" }

                    Log.i(TAG, "🔄 收到自动转向控制模式切换广播: $modeLabel (AutoTurnControl=$mode)")

                    if (::networkManager.isInitialized) {
                        coreScope.launch {
                            try {
                                val result = networkManager.sendAutoTurnControlChangeToComma3(mode)
                                if (result.isSuccess) {
                                    Log.i(TAG, "✅ 自动转向控制模式切换成功: $modeLabel")
                                } else {
                                    Log.e(TAG, "❌ 自动转向控制模式切换失败: ${result.exceptionOrNull()?.message}")
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "❌ 自动转向控制模式切换异常: ${e.message}", e)
                            }
                        }
                    } else {
                        Log.w(TAG, "⚠️ NetworkManager未初始化，无法切换自动转向控制模式")
                    }
                }
            }
        }
    }

    // ===============================
    // 权限管理方法
    // ===============================
    
    /**
     * 请求忽略电池优化，防止app被系统杀死
     */
    fun requestIgnoreBatteryOptimizations() {
        try {
            val powerManager = activity.getSystemService(PowerManager::class.java)
            val packageName = activity.packageName

            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                Log.i(TAG, "🔋 请求忽略电池优化")
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                activity.startActivity(intent)
            } else {
                Log.i(TAG, "🔋 已忽略电池优化")
            }
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ 请求电池优化权限失败: ${e.message}")
        }
    }

    /**
     * Android 13+ 请求通知权限，确保前台服务通知正常显示
     */
    fun requestNotificationPermissionIfNeeded() {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                val granted = activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    Log.i(TAG, "🔔 请求通知权限 (Android 13+)")
                    notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    Log.i(TAG, "🔔 已有通知权限")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ 请求通知权限失败: ${e.message}")
        }
    }

    // ===============================
    // 服务管理方法
    // ===============================
    
    /**
     * 启动前台服务
     */
    fun startForegroundService() {
        try {
            Log.i(TAG, "🔔 启动前台服务...")
            
            val serviceIntent = Intent(activity, CarrotAmapForegroundService::class.java).apply {
                action = CarrotAmapForegroundService.ACTION_START_SERVICE
            }
            
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                activity.startForegroundService(serviceIntent)
            } else {
                activity.startService(serviceIntent)
            }
            
            Log.i(TAG, "✅ 前台服务启动成功")
            
        } catch (e: Exception) {
            Log.e(TAG, "❌ 启动前台服务失败: ${e.message}", e)
        }
    }
    
    /**
     * 重新声明前台服务的类型（R-6）。
     *
     * 只在**服务已经在跑**时发：没跑的时候发一条 START 也不该由权限回调触发，
     * 那会把"用户没打算开启"变成"开机就常驻"。
     * `startForegroundService` 对已在前台的服务是幂等的，重新调用即更新类型。
     */
    fun refreshForegroundServiceType() {
        try {
            val intent = Intent(activity, CarrotAmapForegroundService::class.java).apply {
                action = CarrotAmapForegroundService.ACTION_REFRESH_TYPE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                activity.startForegroundService(intent)
            } else {
                activity.startService(intent)
            }
            Log.i(TAG, "🔁 已请求重新声明前台服务类型（定位权限到位）")
        } catch (e: Exception) {
            Log.w(TAG, "重新声明前台服务类型失败: ${e.message}")
        }
    }

    /**
     * 停止前台服务
     */
    fun stopForegroundService() {
        try {
            Log.i(TAG, "🛑 停止前台服务...")
            
            val serviceIntent = Intent(activity, CarrotAmapForegroundService::class.java).apply {
                action = CarrotAmapForegroundService.ACTION_STOP_SERVICE
            }
            
            activity.stopService(serviceIntent)
            
            Log.i(TAG, "✅ 前台服务停止成功")
            
        } catch (e: Exception) {
            Log.e(TAG, "❌ 停止前台服务失败: ${e.message}", e)
        }
    }

    // ===============================
    // 广播接收器管理
    // ===============================
    
    /**
     * 注册控制指令广播接收器
     */
    fun registerCarrotCommandReceiver() {
        try {
            val filter = android.content.IntentFilter().apply {
                addAction("com.jixiexiaoge.drivingassist.SEND_CARROT_COMMAND")
                addAction("com.jixiexiaoge.drivingassist.CHANGE_SPEED_MODE")
                addAction("com.jixiexiaoge.drivingassist.CHANGE_AUTO_TURN_CONTROL")
            }
            // ⚠️ 必须走 ContextCompat：`Context.RECEIVER_NOT_EXPORTED` 是 API 33 才有的 flag，
            // 直接传给 `registerReceiver` 在 Android 12/12L（本 App minSdk 31）上会被系统忽略，
            // 接收器实际仍是导出的 —— 同机任意 App 都能伪造这几个 action 直接下发驾驶指令。
            // ContextCompat 在 API < 33 时用「校验发送方包名」的方式实现同样的限制，
            // 让 12 与 13+ 的行为一致。App 内目前没有发送方，加上它不会影响自身功能。
            androidx.core.content.ContextCompat.registerReceiver(
                activity,
                carrotCommandReceiver,
                filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            Log.i(TAG, "✅ 控制指令广播接收器已注册（包含模式切换）")
        } catch (e: Exception) {
            Log.e(TAG, "❌ 注册控制指令广播接收器失败: ${e.message}", e)
        }
    }

    /**
     * 注销控制指令广播接收器
     */
    fun unregisterCarrotCommandReceiver() {
        try {
            activity.unregisterReceiver(carrotCommandReceiver)
            Log.i(TAG, "✅ 控制指令广播接收器已注销")
        } catch (e: Exception) {
            Log.e(TAG, "❌ 注销控制指令广播接收器失败: ${e.message}", e)
        }
    }

    // ===============================
    // 用户类型和API管理
    // ===============================
    
    // ===============================
    // 命令发送方法
    // ===============================
    
    /**
     * 发送Carrot命令到设备
     */
    fun sendCarrotCommand(command: String, arg: String): Boolean {
        return try {
            Log.i(TAG, "🎮 主页发送Carrot命令: $command $arg")
            
            // 检查NetworkManager是否已初始化
            if (::networkManager.isInitialized) {
                Log.d(TAG, "✅ NetworkManager已初始化，准备发送控制指令")
                val accepted = networkManager.sendControlCommand(command, arg) { reason ->
                    android.widget.Toast.makeText(
                        activity,
                        localized(
                            "指令投递中断，未确认执行：$reason",
                            "Command delivery interrupted; execution unconfirmed: $reason",
                        ),
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
                if (accepted) {
                    Log.i(TAG, "✅ 指令已进入发送队列: $command $arg")
                } else {
                    // 没连上设备 / 上一条仍在发送 / 命令名不支持：必须给用户明确反馈，
                    // 否则变道按钮照常播放音效，看起来"点了但车没反应"。
                    android.widget.Toast.makeText(
                        activity,
                        localized("指令未发送：设备未连接或上一条指令仍在执行", "Command not sent: device offline or busy"),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
                accepted
            } else {
                Log.w(TAG, "⚠️ NetworkManager未初始化，无法发送指令")
                Log.w(TAG, "⚠️ 请等待网络服务启动完成后再试")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ 发送Carrot命令失败: ${e.message}", e)
            false
        }
    }

    /** 换设备时复位策略限速的恢复状态（匝道 40→60 / 阶梯降速的记忆）。 */
    fun resetSpeedRecovery() {
        getAmapBroadcastManagerOrNull()?.resetSpeedRecovery()
    }

    /**
     * 把**当前高德目的地**写成车端导航目的地，让车机用自己的 navd 规划路线。
     *
     * 走 `POST http://<设备IP>:7000/api/navigation/destination`
     * （车端 `server/features/navigation.py::set_destination`），body 为
     * `{latitude, longitude, place_name}`：车端只校验数值范围就落盘到
     * `/dev/shm/params::NavDestinationTemporary`，随后 `navd` 用 Mapbox 算路并
     * 发布 `navRouteNavd` / `navInstruction`。所以**不需要先调搜索接口**。
     *
     * 坐标取 `CarrotManFields.goalPosY/goalPosX`——那已经是
     * `AmapBroadcastHandlers` 从高德 GCJ-02 转好的 WGS-84，正好是 Mapbox 要的坐标系，
     * 这里绝不能再转一次，否则会偏出去几十米。
     */
    fun sendNavigationDestination() {
        val fields = carrotManFields.value
        val latitude = fields.goalPosY
        val longitude = fields.goalPosX
        if (!NaviPositionSample.validCoordinates(latitude, longitude)) {
            Log.w(TAG, "⚠️ 没有可用的高德目的地坐标: lat=$latitude, lon=$longitude")
            android.widget.Toast.makeText(
                activity,
                localized(
                    "还没有收到高德目的地，请先在高德里开始导航",
                    "No AMap destination yet — start navigation in AMap first",
                ),
                android.widget.Toast.LENGTH_LONG,
            ).show()
            return
        }
        val placeName = fields.szGoalName.takeIf { it.isNotBlank() }
        pushDestinationToCarrot(
            latitude, longitude, placeName,
            placeName ?: localized("目的地", "Destination"),
        )
    }

    /**
     * 把一对坐标写到车端 7000（`/api/navigation/destination`）。
     *
     * 与 [sendNavigationDestination] 只差坐标来源：那个读当前广播目的地，
     * 这个给「6 号格选中的已保存地点」用。
     */
    private fun pushDestinationToCarrot(
        latitude: Double,
        longitude: Double,
        placeName: String?,
        label: String,
    ) {
        try {
            if (!::networkManager.isInitialized) {
                Log.w(TAG, "⚠️ NetworkManager 未初始化，无法下发目的地")
                return
            }
            val host = networkManager.getCurrentDeviceIP()
            if (host.isNullOrBlank()) {
                Log.w(TAG, "⚠️ 未连接车机，无法下发目的地")
                android.widget.Toast.makeText(
                    activity,
                    localized("请先连接车机", "Connect the device first"),
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                return
            }
            Log.i(TAG, "🧭 下发目的地: $label ($latitude, $longitude) → $host:7000")

            coreScope.launch(Dispatchers.IO) {
                val outcome = runCatching {
                    destinationClient.setDestination(host, latitude, longitude, placeName)
                }
                withContext(Dispatchers.Main) {
                    outcome.fold(
                        onSuccess = { destination ->
                            Log.i(
                                TAG,
                                "✅ 车机已接受目的地: name=${destination.placeName} " +
                                    "lat=${destination.latitude} lon=${destination.longitude} " +
                                    "mapboxKey=${destination.mapboxKeyConfigured}",
                            )
                            // 车端 navd 没有 Mapbox Key 就不会算路，POST 却是 200，
                            // 只报"成功"会让用户以为车机上该出现路线却没出现。
                            val missingKey = destination.mapboxKeyConfigured == false
                            android.widget.Toast.makeText(
                                activity,
                                if (missingKey) {
                                    localized(
                                        "已写入车机，但车机还没配 Mapbox Key，暂时不会生成路线",
                                        "Saved on device, but no Mapbox key — no route will be built",
                                    )
                                } else {
                                    localized(
                                        "已把「$label」设为车机目的地",
                                        "Destination \"$label\" sent to device",
                                    )
                                },
                                if (missingKey) android.widget.Toast.LENGTH_LONG
                                else android.widget.Toast.LENGTH_SHORT,
                            ).show()
                            // 10.4.0：**不再**顺手把目的地塞给腾讯地图。
                            // 现在「目的地」是按运行模式分派的（高德模式只发车机、
                            // 腾讯模式只发腾讯地图，见 sendDestinationByMode），
                            // 在发往车机的成功回调里再唤起一次手机地图，等于高德模式下
                            // 也把腾讯拉起来了，与模式语义直接冲突。
                        },
                        onFailure = { error ->
                            Log.e(TAG, "❌ 下发目的地失败: ${error.message}", error)
                            android.widget.Toast.makeText(
                                activity,
                                localized(
                                    "下发失败：${error.message}",
                                    "Send failed: ${error.message}",
                                ),
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        },
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ 下发目的地异常: ${e.message}", e)
        }
    }

    /**
     * 腾讯模式的「目的地」入口（12.0.0-rc.11）。
     *
     * 高德模式的目的地来自 `endPOI*` 广播（`AmapBroadcastHandlers.handleDestinationInfo`），
     * 腾讯模式没有那套字段，唯一带坐标的是**导航开始**那一帧：
     * `2000 / TYPE=6`（ROUTE_GUIDE_BEGIN）或 `TYPE=22`（模拟导航开始），
     * 里面是 `DestLAT / DestLNG / DestName`。所以点 3 号格一键回家/去公司之后，
     * 腾讯真正开始导航时会把终点回吐一次 —— 这里把它收敛进同一份 `CarrotManFields`
     * （WGS-84 + 名称），下游（6 号格下发 7000、AI 上下文、详情页）就不必区分来源。
     *
     * 只写目的地三件套 + 时间戳：**不动 `isNavigating`**，也不往 7714 塞任何东西，
     * 「腾讯源只读、未接入发送」的边界没有变化。
     */
    internal fun applyTencentDestination(
        destination: com.jixiexiaoge.drivingassist.tencentcar.TencentDestination,
    ) {
        if (!runMode.value.isTencent) return
        if (!NaviPositionSample.validCoordinates(destination.wgsLat, destination.wgsLon)) {
            Log.w(TAG, "⚠️ 腾讯目的地坐标无效: ${destination.wgsLat}, ${destination.wgsLon}")
            return
        }
        val name = destination.name.ifBlank { localized("腾讯导航目的地", "Tencent destination") }
        val current = carrotManFields.value
        if (current.goalPosX == destination.wgsLon && current.goalPosY == destination.wgsLat &&
            current.szGoalName == name
        ) {
            return
        }
        carrotManFields.value = current.copy(
            goalPosX = destination.wgsLon,
            goalPosY = destination.wgsLat,
            szGoalName = name,
            lastUpdateTime = System.currentTimeMillis(),
        )
        Log.i(TAG, "🧭 腾讯目的地已写入: $name (${destination.wgsLat}, ${destination.wgsLon})")
    }

    /**
     * 腾讯导航结束（2000 的 2 退出 / 7 结束 / 23 模拟结束 / 26 到达）时撤销目的地。
     *
     * 不等 TTL、也不靠下一次导航覆盖：否则下一趟一按「目的地」发出去的是上一趟的终点。
     */
    internal fun clearTencentDestination() {
        if (!runMode.value.isTencent) return
        /*
         * 结束事件必须**统一清场**：目的地清了、导航控制数据还活着，是之前的分裂状态。
         * 定位不在清理范围内（车还在路上，位置是独立事实）。
         */
        runCatching {
            com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge.onNavigationEnded("broadcast_end")
        }
        val current = carrotManFields.value
        if (current.goalPosX == 0.0 && current.goalPosY == 0.0 && current.szGoalName.isEmpty()) return
        carrotManFields.value = current.copy(goalPosX = 0.0, goalPosY = 0.0, szGoalName = "")
        Log.i(TAG, "🧭 腾讯目的地已撤销（导航结束）")
    }

    fun sendDestinationByMode() {
        // 12.0.0：这是「没存过常用地点」时的降级路径——把当前广播目的地直接写车机 7000。
        // 存过地点的走 sendSavedPlaceByMode（按模式广播 + 7000），入口在 6 号格点按。
        val fields = carrotManFields.value
        val latitude = fields.goalPosY
        val longitude = fields.goalPosX
        if (!NaviPositionSample.validCoordinates(latitude, longitude)) {
            Log.w(TAG, "⚠️ 目的地按钮：没有有效坐标 lat=$latitude lon=$longitude")
            android.widget.Toast.makeText(
                activity,
                localized(
                    "还没有可用的目的地：请先在地图里选中一个终点",
                    "No destination yet — pick one in the map app first",
                ),
                android.widget.Toast.LENGTH_LONG,
            ).show()
            return
        }

        sendNavigationDestination()
    }

    /**
     * 6 号格选中已保存地点后：**按运行模式**用广播通知对应地图，并始终把坐标写到车机 7000。
     *
     * 为什么自定义地点不能广播：高德（10040）和腾讯（1004）的标准 RECV 协议都只定义了
     * 「回家 / 去公司」两种目的地；腾讯的 NAVI_TO_POI(1008) 需要传它内部的
     * `POILIST`（ParcelableArrayList），第三方 App 没有那个类、构造不出来。
     * 所以自定义地点这里**如实提示**，只发车机，不假装成功。
     */
    fun sendSavedPlaceByMode(key: String) {
        val place = com.jixiexiaoge.drivingassist.navigation.SavedDestinations.get(activity, key)
            ?: return
        val isHome = key == com.jixiexiaoge.drivingassist.navigation.SavedDestinations.KEY_HOME
        val isCompany = key == com.jixiexiaoge.drivingassist.navigation.SavedDestinations.KEY_COMPANY
        when {
            isCompany -> sendCompanyNavigationToAmap()
            isHome -> sendHomeNavigationToAmap()
            else -> android.widget.Toast.makeText(
                activity,
                localized(
                    "自定义地点无法用广播导航（高德/腾讯只接受家/公司），已只发给车机",
                    "Custom places can't be broadcast (home/work only) — sent to device only",
                ),
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
        pushDestinationToCarrot(place.latitude, place.longitude, place.label, place.label)
    }

    private fun navigateMapAppToCoordinate(latWgs: Double, lonWgs: Double, name: String) {
        try {
            if (runMode.value.isTencent) {
                val intent = Intent(
                    com.jixiexiaoge.drivingassist.tencentcar.TencentCarNavCommand.ACTION_RECV,
                ).apply {
                    com.jixiexiaoge.drivingassist.tencentcar.TencentCarNavCommand
                        .naviToCoordinateExtras(latWgs, lonWgs, name)
                        .forEach { (key, value) ->
                            when (value) {
                                is Int -> putExtra(key, value)
                                is Double -> putExtra(key, value)
                                else -> putExtra(key, value.toString())
                            }
                        }
                    setPackage(com.navipilot.amap2tesla.projection.RunMode.TENCENT.packageName)
                    flags = Intent.FLAG_INCLUDE_STOPPED_PACKAGES
                }
                activity.sendBroadcast(intent)
                Log.i(TAG, "✅ AI 已发送坐标导航广播给腾讯车机版: $name ($latWgs, $lonWgs)")
            } else {
                val (latGcj, lonGcj) = com.jixiexiaoge.drivingassist.navigation.CoordinateConverter
                    .wgs84ToGcj02(latWgs, lonWgs)
                val targetPkg = if (runMode.value.isBydAmap) {
                    com.navipilot.amap2tesla.projection.RunMode.BYD_AMAP.packageName
                } else {
                    com.navipilot.amap2tesla.projection.RunMode.AMAP.packageName
                }
                val intent = Intent("AUTONAVI_STANDARD_BROADCAST_RECV").apply {
                    putExtra("KEY_TYPE", 10038)
                    putExtra("SOURCE_APP", "Navipilot")
                    putExtra("POINAME", name)
                    putExtra("LAT", latGcj)
                    putExtra("LON", lonGcj)
                    putExtra("DEV", 0)
                    putExtra("STYLE", 0)
                    setPackage(targetPkg)
                    flags = Intent.FLAG_INCLUDE_STOPPED_PACKAGES
                }
                activity.sendBroadcast(intent)
                Log.i(TAG, "✅ AI 已发送坐标导航广播给 ${runMode.value.label}($targetPkg): $name ($latGcj, $lonGcj)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ 发送地图导航广播失败: ${e.message}", e)
        }
    }

    private fun showTencentManualDestination() {
        android.widget.Toast.makeText(
            activity,
            localized("请在腾讯车机投屏画面中选择目的地", "Select a destination in the Tencent car map projection"),
            android.widget.Toast.LENGTH_LONG,
        ).show()
    }

    /**
     * 把当前目的地存成常用地点（10.4.0，九宫格 6 号格**长按**）。
     *
     * @param key [SavedDestinations.KEY_HOME] / [SavedDestinations.KEY_COMPANY] / 自定义 key
     * @param customLabel 自定义地点的显示名；为空时用目的地原名
     */
    fun saveCurrentDestination(key: String, customLabel: String? = null) {
        val fields = carrotManFields.value
        val latitude = fields.goalPosY
        val longitude = fields.goalPosX
        if (!NaviPositionSample.validCoordinates(latitude, longitude)) {
            android.widget.Toast.makeText(
                activity,
                localized(
                    "还没有可保存的目的地：请先在地图里选中一个终点",
                    "Nothing to save — pick a destination first",
                ),
                android.widget.Toast.LENGTH_LONG,
            ).show()
            return
        }
        val fallbackName = fields.szGoalName.ifBlank { localized("目的地", "Destination") }
        val label = customLabel?.takeIf { it.isNotBlank() } ?: fallbackName
        val place = com.jixiexiaoge.drivingassist.navigation.SavedPlace(
            key = key,
            label = label,
            latitude = latitude,
            longitude = longitude,
            updatedAtMs = System.currentTimeMillis(),
        )
        val replaced = com.jixiexiaoge.drivingassist.navigation.SavedDestinations.save(activity, place)
        val displayName = when {
            key == com.jixiexiaoge.drivingassist.navigation.SavedDestinations.KEY_HOME ->
                localized("家", "Home")
            key == com.jixiexiaoge.drivingassist.navigation.SavedDestinations.KEY_COMPANY ->
                localized("公司", "Work")
            else -> label
        }
        addPipelineEvent("目的地已${if (replaced) "更新" else "保存"}：$displayName")
        android.widget.Toast.makeText(
            activity,
            if (replaced) {
                localized("已更新「$displayName」：$label", "Updated \"$displayName\": $label")
            } else {
                localized("已保存「$displayName」：$label", "Saved \"$displayName\": $label")
            },
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }

    /**
     * 九宫格 3 号格在**腾讯模式**下的一键导航（10.4.0）。
     *
     * 高德模式仍然走高德广播（`KEY_TYPE=10040`，车机版原生支持回家/回公司）；
     * 腾讯地图没有这类系统入口，只能自己记住坐标再用 URI 规划。
     *
     * 2026-11-25：6 号格长按「保存常用地点」已移除，**目前没有 UI 写入口**。
     * 已保存的地点仍然可读可发；这里不再提示"长按保存"（那是做不到的指引）。
     */
    fun navigateToSavedPlace(key: String) {
        if (runMode.value.isTencent) {
            showTencentManualDestination()
            return
        }
        val place = com.jixiexiaoge.drivingassist.navigation.SavedDestinations.get(activity, key)
        val displayName = when (key) {
            com.jixiexiaoge.drivingassist.navigation.SavedDestinations.KEY_HOME ->
                localized("家", "Home")
            com.jixiexiaoge.drivingassist.navigation.SavedDestinations.KEY_COMPANY ->
                localized("公司", "Work")
            else -> place?.label ?: key
        }
        if (place == null) {
            android.widget.Toast.makeText(
                activity,
                localized(
                    "还没有保存「$displayName」",
                    "No saved \"$displayName\"",
                ),
                android.widget.Toast.LENGTH_LONG,
            ).show()
            return
        }
        if (key == com.jixiexiaoge.drivingassist.navigation.SavedDestinations.KEY_COMPANY) {
            sendCompanyNavigationToAmap()
        } else {
            sendHomeNavigationToAmap()
        }
    }


    /**
     * 手动发送导航确认到comma3设备（"开地图"按钮功能）
     * 前提条件：active 为 true（OpenpPilot已激活）
     *
     * 注意：当前没有 UI 入口（原「开地图」按钮已下线），保留供调试或后续重新接入。
     */
    fun sendNavigationConfirmationManually() {
        try {
            Log.i(TAG, "🗺️ 用户点击'开地图'按钮")
            
            // 检查NetworkManager是否已初始化
            if (!::networkManager.isInitialized) {
                Log.w(TAG, "⚠️ NetworkManager未初始化，无法发送导航确认")
                return
            }
            
            // 检查 active 状态
            val isActive = carrotManFields.value.active
            if (!isActive) {
                Log.w(TAG, "⚠️ OpenpPilot未激活（active=false），无法发送导航确认")
                return
            }
            
            // 获取目的地信息
            val goalName = carrotManFields.value.szGoalName.ifEmpty { "目的地" }
            val goalLat = carrotManFields.value.goalPosY
            val goalLon = carrotManFields.value.goalPosX
            
            // 检查坐标有效性
            if (goalLat == 0.0 || goalLon == 0.0) {
                Log.w(TAG, "⚠️ 无有效坐标信息: lat=$goalLat, lon=$goalLon")
                return
            }
            
            Log.i(TAG, "📍 准备发送导航确认: name=$goalName, lat=$goalLat, lon=$goalLon")
            
            // 使用 coreScope 而非匿名 CoroutineScope，与 Activity 生命周期绑定
            coreScope.launch(Dispatchers.IO) {
                try {
                    val result = networkManager.sendNavigationConfirmationToComma3(goalName, goalLat, goalLon)
                    withContext(Dispatchers.Main) {
                        if (result.isSuccess) {
                            Log.i(TAG, "✅ 导航确认发送成功")
                            android.widget.Toast.makeText(activity, "✅ 导航确认已发送", android.widget.Toast.LENGTH_SHORT).show()
                        } else {
                            Log.e(TAG, "❌ 导航确认发送失败: ${result.exceptionOrNull()?.message}")
                            android.widget.Toast.makeText(activity, "❌ 导航确认发送失败", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "❌ 导航确认发送异常: ${e.message}", e)
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(activity, "❌ 发送失败: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
            
        } catch (e: Exception) {
            Log.e(TAG, "❌ 发送导航确认失败: ${e.message}", e)
        }
    }

    // ===============================
    // 高德地图相关方法
    // ===============================
    
    /**
     * 启动高德地图车机版
     */
    fun launchAmapAuto() {
        val pkgName = if (runMode.value.isBydAmap) {
            com.navipilot.amap2tesla.projection.RunMode.BYD_AMAP.packageName
        } else {
            "com.autonavi.amapauto"
        }
        try {
            // 尝试启动高德地图主界面
            val launchIntent = Intent().apply {
                setComponent(
                    ComponentName(
                        pkgName,
                        "com.autonavi.auto.MainMapActivity" // 主地图Activity
                    )
                )
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }

            activity.startActivity(launchIntent)
            Log.i(TAG, "已启动${runMode.value.label}($pkgName)")

            // 更新UI状态
            amapBroadcastManager.receiverStatus.value = "已启动${runMode.value.label}"

        } catch (e: Exception) {
            Log.e(TAG, "启动高德地图失败: ${e.message}", e)
            amapBroadcastManager.receiverStatus.value = "启动高德地图失败: ${e.message}"

            // 尝试使用隐式Intent启动
            try {
                val intent = activity.packageManager.getLaunchIntentForPackage(pkgName)
                if (intent != null) {
                    activity.startActivity(intent)
                    Log.i(TAG, "已通过隐式Intent启动${runMode.value.label}($pkgName)")
                    amapBroadcastManager.receiverStatus.value = "已启动${runMode.value.label}"
                } else {
                    amapBroadcastManager.receiverStatus.value = "未找到${runMode.value.label}应用"
                }
            } catch (e2: Exception) {
                Log.e(TAG, "隐式启动高德地图失败: ${e2.message}", e2)
                amapBroadcastManager.receiverStatus.value = "启动高德地图失败: ${e2.message}"
            }
        }
    }

    /**
     * 发送一键回家指令给高德地图
     */
    fun sendHomeNavigationToAmap() {
        // 12.0.0：按运行模式分发。腾讯车机版有自己的一套 RECV 广播
        // （WECARNAVIAUTO_STANDARD_BROADCAST_RECV + KEY_TYPE=1004 + EXTRA_OPERA），
        // 语义与高德 10040 的 DEST 完全对应，不能把高德 action 发给腾讯——它只认自己的。
        if (runMode.value.isTencent) {
            sendTencentHomeCompany(opera = 0, label = "回家")
            return
        }
        val targetPkg = if (runMode.value.isBydAmap) {
            com.navipilot.amap2tesla.projection.RunMode.BYD_AMAP.packageName
        } else {
            "com.autonavi.amapauto"
        }
        try {
            Log.i(TAG, "🏠 发送一键回家指令给${runMode.value.label}($targetPkg)")

            val homeIntent = Intent("AUTONAVI_STANDARD_BROADCAST_RECV").apply {
                putExtra("KEY_TYPE", 10040)
                putExtra("SOURCE_APP", "Navipilot")
                putExtra("DEST", 0) // 0: 回家；1: 回公司
                putExtra("IS_START_NAVI", 0) // 0: 是直接开始导航；1: 否
                setPackage(targetPkg)
                flags = Intent.FLAG_INCLUDE_STOPPED_PACKAGES
            }

            activity.sendBroadcast(homeIntent)
            Log.i(TAG, "✅ 一键回家导航广播已发送 (pkg=$targetPkg, KEY_TYPE: 10040, DEST: 0)")

            // 🚗 双地图并行导航：布防等待车机版 10001 流报出「家」的目的地，
            // 到达后自动把同一目的地转投给腾讯地图副屏（开关默认开，可在投屏设置里关）。
            runCatching {
                com.navipilot.amap2tesla.DualNavigationCoordinator.arm(activity, "home")
            }

        } catch (e: Exception) {
            Log.e(TAG, "❌ 发送一键回家指令失败: ${e.message}", e)
        }
    }

    /**
     * 发送导航到公司指令给高德地图
     */
    fun sendCompanyNavigationToAmap() {
        if (runMode.value.isTencent) {
            sendTencentHomeCompany(opera = 1, label = "去公司")
            return
        }
        val targetPkg = if (runMode.value.isBydAmap) {
            com.navipilot.amap2tesla.projection.RunMode.BYD_AMAP.packageName
        } else {
            "com.autonavi.amapauto"
        }
        try {
            Log.i(TAG, "🏢 发送导航到公司指令给${runMode.value.label}($targetPkg)")

            val companyIntent = Intent("AUTONAVI_STANDARD_BROADCAST_RECV").apply {
                putExtra("KEY_TYPE", 10040)
                putExtra("SOURCE_APP", "Navipilot")
                putExtra("DEST", 1) // 0: 回家；1: 回公司
                putExtra("IS_START_NAVI", 0) // 0: 是直接开始导航；1: 否
                setPackage(targetPkg)
                flags = Intent.FLAG_INCLUDE_STOPPED_PACKAGES
            }

            activity.sendBroadcast(companyIntent)
            Log.i(TAG, "✅ 导航到公司广播已发送 (pkg=$targetPkg, KEY_TYPE: 10040, DEST: 1)")

            // 🚗 双地图并行导航：同「回家」，等 10001 流报出公司的目的地后转投腾讯地图。
            runCatching {
                com.navipilot.amap2tesla.DualNavigationCoordinator.arm(activity, "company")
            }

        } catch (e: Exception) {
            Log.e(TAG, "❌ 发送导航到公司指令失败: ${e.message}", e)
        }
    }

    /**
     * 腾讯车机版「回家 / 去公司」（12.0.0）。
     *
     * 协议依据（真机 + jadx 双重确认）：
     * `WECARNAVIAUTO_STANDARD_BROADCAST_RECV`
     *   → `com.tencent.wecarnavi.sdk.broadcast.NaviBroadcastReceiver`
     *   → `mt.b.r()`（handleActionGoHomeOrCompany）读取 `EXTRA_OPERA`。
     * 实测：EXTRA_OPERA=0 → 回家（1 分钟 286 米）；=1 → 去公司（8 分钟 3.6 公里）。
     *
     * 已知限制：腾讯在**导航进行中**会直接拒绝该指令
     * （日志 "The operation is not supported in navigation!"），所以这里只提示，
     * 不做重试——重试同样会被拒。
     */
    private fun sendTencentHomeCompany(opera: Int, label: String) {
        try {
            val intent = Intent(
                com.jixiexiaoge.drivingassist.tencentcar.TencentCarNavCommand.ACTION_RECV
            ).apply {
                // 常量集中放在 TencentCarNavCommand，并配单测锁定——写错不会报错，只会"点了没反应"。
                com.jixiexiaoge.drivingassist.tencentcar.TencentCarNavCommand
                    .homeCompanyExtras(opera)
                    .forEach { (key, value) ->
                        when (value) {
                            is Int -> putExtra(key, value)
                            else -> putExtra(key, value.toString())
                        }
                    }
                setPackage(com.navipilot.amap2tesla.projection.RunMode.TENCENT.packageName)
                flags = Intent.FLAG_INCLUDE_STOPPED_PACKAGES
            }
            activity.sendBroadcast(intent)
            Log.i(TAG, "✅ 腾讯车机版一键导航已发送：$label (KEY_TYPE=1004, EXTRA_OPERA=$opera)")
            android.widget.Toast.makeText(
                activity,
                localized(
                    "已发送「$label」给腾讯车机版；若正在导航，请先退出导航再点",
                    "Sent \"$label\" to Tencent car navi — exit navigation first if running",
                ),
                android.widget.Toast.LENGTH_LONG,
            ).show()
        } catch (e: Exception) {
            Log.e(TAG, "❌ 发送腾讯车机版导航失败: ${e.message}", e)
        }
    }

    // ===============================
    // 内存管理
    // ===============================
    
    /**
     * 启动内存监控 - 优化版：减少监控频率
     */
    fun startMemoryMonitoring() {
        memoryMonitorTimer = java.util.Timer("MemoryMonitor", true).apply {
            // 用 schedule（固定延迟）而不是 scheduleAtFixedRate：
            // performMemoryCleanup() 偶尔会跑超过 60s，固定速率会让后续任务排队补发，
            // 一次高负载就连续触发多次清理。固定延迟保证两次检查之间至少隔 60s。
            schedule(object : java.util.TimerTask() {
                override fun run() {
                    try {
                        val runtime = Runtime.getRuntime()
                        val usedMemory = runtime.totalMemory() - runtime.freeMemory()
                        val maxMemory = runtime.maxMemory()
                        val usagePercent = (usedMemory.toFloat() / maxMemory * 100).toInt()
                        
                        // 优化：只在内存使用较高时才记录日志
                        if (usagePercent > 60) {
                            Log.d(TAG, "📊 内存使用: ${usedMemory / 1024 / 1024}MB / ${maxMemory / 1024 / 1024}MB ($usagePercent%)")
                        }
                        
                        if (usagePercent > 80) {
                            Log.w(TAG, "⚠️ 内存使用过高 ($usagePercent%)，触发清理")
                            performMemoryCleanup()
                        }
                    } catch (t: Throwable) {
                        // 必须捕获 Throwable：TimerTask 抛出任何未捕获异常都会让整个 Timer 线程静默退出，
                        // 之后内存监控再也不跑，日志里也不会有任何提示。OOM 恰恰是最需要继续监控的场景。
                        Log.e(TAG, "❌ 内存监控失败: ${t.message}", t)
                    }
                }
            }, 60000, 60000) // 优化：改为60秒检查一次，减少系统开销
        }
        Log.i(TAG, "📊 内存监控已启动（优化版：60秒间隔）")
    }
    
    /**
     * 获取自动超车管理器实例（如果已初始化）
     */
    fun getAutoOvertakeManagerOrNull(): AutoOvertakeManager? {
        return if (::autoOvertakeManager.isInitialized) autoOvertakeManager else null
    }

    /**
     * 获取高德广播管理器实例（如果已初始化）
     */
    fun getAmapBroadcastManagerOrNull(): AmapBroadcastManager? {
        return if (::amapBroadcastManager.isInitialized) amapBroadcastManager else null
    }
    
    /**
     * 获取位置传感器管理器实例（如果已初始化）
     */
    fun getLocationSensorManagerOrNull(): LocationSensorManager? {
        return if (::locationSensorManager.isInitialized) locationSensorManager else null
    }
    
    /**
     * 获取权限管理器实例（如果已初始化）
     */
    fun getPermissionManagerOrNull(): PermissionManager? {
        return if (::permissionManager.isInitialized) permissionManager else null
    }
    
    /**
     * 获取网络管理器实例（如果已初始化）
     */
    fun getNetworkManagerOrNull(): NetworkManager? {
        return if (::networkManager.isInitialized) networkManager else null
    }
    
    /**
     * 获取设备管理器实例（如果已初始化）
     */
    fun getDeviceManagerOrNull(): DeviceManager? {
        return if (::deviceManager.isInitialized) deviceManager else null
    }

    /**
     * 停止内存监控
     */
    fun stopMemoryMonitoring() {
        memoryMonitorTimer?.cancel()
        memoryMonitorTimer = null
        Log.i(TAG, "📊 内存监控已停止")
    }
    
    /**
     * 清理协程作用域
     */
    fun cleanupCoroutineScope() {
        try {
            coreScope.cancel()
            Log.i(TAG, "🧹 协程作用域已清理")
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ 清理协程作用域失败: ${e.message}")
        }
    }
    
    /**
     * 清理所有管理器资源
     */
    fun cleanupManagers() {
        selectedCameraHost.value = null
        com.jixiexiaoge.drivingassist.data.DashboardStore.clear()
        try {
            // 7711 世界量通道（Tesla 红绿灯 / 停止线）
            xiaogeBridge?.close()
            xiaogeBridge = null
            // 清理 WebSocket 客户端
            carrotWsClient?.disconnect()
            carrotWsClient = null
            Log.i(TAG, "🧹 WebSocket 客户端已清理")

            // 清理自动超车管理器
            if (::autoOvertakeManager.isInitialized) {
                autoOvertakeManager.cleanup()
                Log.i(TAG, "🧹 自动超车管理器已清理")
            }

            // 停止内存监控
            stopMemoryMonitoring()
            
            // 清理协程作用域
            cleanupCoroutineScope()
            
            Log.i(TAG, "✅ 所有管理器资源已清理")
        } catch (e: Exception) {
            Log.e(TAG, "❌ 清理管理器资源失败: ${e.message}", e)
        }
    }

    /**
     * 执行内存清理
     */
    private fun performMemoryCleanup() {
        try {
            // 清理广播数据列表
            if (::amapBroadcastManager.isInitialized) {
                amapBroadcastManager.clearBroadcastData()
                Log.i(TAG, "🧹 已清理广播数据列表")
            }
            
            } catch (e: Exception) {
            Log.e(TAG, "❌ 内存清理失败: ${e.message}", e)
        }
    }

    // ===============================
    // 辅助方法
    // ===============================
    
    /**
     * 更新UI消息
     */
    fun updateUIMessage(message: String) {
        Log.i(TAG, "📱 UI更新: $message")
        // 这里可以添加实际的UI更新逻辑，比如显示Toast或更新状态栏
    }

    /**
     * 处理从静态接收器启动的Intent
     */
    fun handleIntentFromStaticReceiver(intent: Intent?) {
        if (::amapBroadcastManager.isInitialized) {
            amapBroadcastManager.handleIntentFromStaticReceiver(intent)
        } else {
            Log.w(TAG, "⚠️ 广播管理器未初始化，无法处理静态接收器Intent")
        }
    }
}
