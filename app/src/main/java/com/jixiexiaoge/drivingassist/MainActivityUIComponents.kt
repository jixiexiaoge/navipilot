package com.jixiexiaoge.drivingassist

import androidx.compose.ui.res.stringResource

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.media.MediaPlayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import com.jixiexiaoge.drivingassist.CustomIcons
import kotlinx.coroutines.launch
import com.jixiexiaoge.drivingassist.ui.utils.localized
import com.jixiexiaoge.drivingassist.ui.theme.*
import androidx.compose.runtime.*
import com.jixiexiaoge.drivingassist.ui.components.LongPressHint

/** 九宫格列数：增删功能只改 [HomeControlGrid]，行数由 chunked 自动推导，不再用 size / cols 整数除法。 */
internal const val HOME_CONTROL_COLUMNS = 3

/**
 * 盲打反馈：35ms 短震（2026-11-29）。
 *
 * 驾驶中"打上了没有"必须不靠眼睛确认。声音可能被静音/音乐盖住，震动是第二道保险；
 * 部分车机没有马达或系统禁用了震动，所以整段 runCatching 兜住，绝不能因为反馈失败
 * 把书签丢在那里（顺序：先 capture 再反馈，反馈失败不影响数据）。
 */
private fun hapticTick(context: Context) {
    runCatching {
        val vibrator = context.getSystemService(android.os.Vibrator::class.java)
        if (vibrator == null || !vibrator.hasVibrator()) return@runCatching
        vibrator.vibrate(
            android.os.VibrationEffect.createOneShot(35L, android.os.VibrationEffect.DEFAULT_AMPLITUDE),
        )
    }
}

/**
 * 九宫格格子标识：when 穷尽枚举，写错名字编译期就报错，不再有魔法数字与静默留空的 else。
 *
 * ## [testTag] 为什么是语义串而不是编号（2026-11-27）
 *
 * 旧实现用 `home-control-3 / 4 / 6 / 11 / 12 / 13 / 9 / 14 / 15` —— 那是 8.1.42 时代的
 * 功能编号，和**视觉顺序完全不对应**（第 7 格偏偏叫 `home-control-9`）。
 * 结果是：源码、布局测试、改版式的人三者各按各的理解，谁也不敢动。
 *
 * 现在 tag 由枚举自己给出，测试从 `HomeControlGrid.cells` 推导顺序，增删格子只需改列表 ——
 * 编号错位这类问题从"靠人记"变成"不可能发生"。
 */
internal enum class HomeControlCell(val testTag: String) {
    OVERTAKE("home-control-overtake"),
    LANE_CHANGE("home-control-lane"),
    NAVIGATE_HOME("home-control-home"),
    SPEED_PRESET("home-control-speed"),

    /**
     * 当前运行模式（腾讯/高德）。
     *
     * 12.0.0 撤下了原来的"巡航开关"功能，这一格改为**模式指示灯**：
     * 点按切换车道预览、长按呼出 DashPilot 驾驶卡。
     * （长按在 2026-11-27 从"目的地格"迁到这里 —— 目的地格 11-25 已按用户要求
     * 收回长按，不能再挂第二个手势。）
     */
    MODE("home-control-mode"),

    DESTINATION("home-control-dest"),

    /**
     * 7 号格：**路测标定**（2026-11-29）。
     *
     * 手势史：10.2.x 是「实验」入口 → 2026-11-28 条件实验模式整体移除，本格变成
     * 不可点的「待定」占位 → 现在挂「路测标定」，位置不动（挪格会让所有"第 N 格"
     * 的肌肉记忆与文档失效）。
     *
     * 两个手势分工：
     * - **单击** = 盲打一枪：零跳转、不挡投屏，冻结这一毫秒的全通道原始字段；
     * - **长按** = 打开标定工作台（`MapCardPanel.CALIBRATION`）补真值。
     */
    CALIBRATION("home-control-calibration"),

    PROJECTION("home-control-cast"),

    /** 9 号格：点击进入会员页面 */
    MEMBERSHIP("home-control-membership"),
}

/** 纯 Kotlin 数据，不依赖 Compose / Android，方便 JVM 单测覆盖任意格子数的分行行为。 */
internal object HomeControlGrid {
    /** 顺序即视觉顺序；8.1.42 的 3/46/6/11/12/13/9/14/会员 与此一一对应。 */
    val cells: List<HomeControlCell> = listOf(
        HomeControlCell.OVERTAKE,
        HomeControlCell.LANE_CHANGE,
        HomeControlCell.NAVIGATE_HOME,
        HomeControlCell.SPEED_PRESET,
        HomeControlCell.MODE,
        HomeControlCell.DESTINATION,
        HomeControlCell.CALIBRATION,
        HomeControlCell.PROJECTION,
        HomeControlCell.MEMBERSHIP,
    )

    /** 末行可以不足 [HOME_CONTROL_COLUMNS] 个：调用方补等宽占位即可，绝不丢格、绝不越界。 */
    fun rows(source: List<HomeControlCell> = cells): List<List<HomeControlCell>> =
        source.chunked(HOME_CONTROL_COLUMNS)
}

/**
 * MainActivity UI组件 - 辅助组件和工具函数
 * 包含车辆控制按钮、高阶功能弹窗、导航相关函数等
 */
object MainActivityUIComponents {

    private const val AMAP_AUTO_PKG = "com.autonavi.amapauto"

    // 常用地点的两个固定 key（SAVED_KEY_HOME / SAVED_KEY_COMPANY）随 2026-11-25
    // 「6 号格长按保存」一并移除：写入口没有了，key 常量也就没有消费方。

    // ===== 九宫格统一尺寸：数值与 8.1.42 完全一致，只是集中管理，调版式时改这里 =====
    private val GridSpacing = 8.dp
    private val GridPadding = 8.dp
    private val GridCellMinHeight = 76.dp
    private val GridCellElevation = 2.dp
    private val GridCellShape = RoundedCornerShape(16.dp)

    // ── 九宫格统一外观（2026-11-23）：深色哑光底 + 细边框，颜色只放在图标/文字上 ──
    private val GridBg = Color(0xFF172334)
    private val GridBorder = Color(0xFF2C3A50)
    private val GridTitle = Color(0xFFF1F5F9)
    private val GridSub = Color(0xFFA6B5C8)
    private val AccentDrive = Color(0xFF3B82F6)
    private val AccentNavi = Color(0xFF2DD4BF)
    private val AccentTool = Color(0xFFA78BFA)
    private val AccentWarn = Color(0xFFF59E0B)

    /*
     * 三档视觉权重（2026-11-29）。
     *
     * 之前 9 个格子各自传一个**彩色 1dp 描边**（青/蓝/金/橙/紫轮着来），意图是"分类"，
     * 实际效果是九宫格像九宫格灯：隔一米看不出哪个是"要按的"，只看到一圈杂色。
     * 深色底上的细彩色描边本来就脏（抗锯齿一糊就变灰边），所以这次改成：
     *
     * - 主驾驶操作（变道 / 回家）：微纵向渐变深蓝底 + 极淡蓝边，一眼看出"这是操作"
     * - 状态切换（超车 / 模式 / 投屏）：中性底，**激活时**才用语义色铺底（[gridCell] 传 accent）
     * - 工具入口（预调 / 标定 / AI）：中性底、中性边，颜色只在图标与文字上
     *
     * 也就是说：**未激活时不出现任何彩色描边**。颜色只在"有状态"或"是操作"时出现。
     */
    private val GridPrimaryTop = Color(0xFF1D3050)
    private val GridPrimaryBottom = Color(0xFF15233A)

    /** 中性格 / 激活态格；[accent] 为 null 表示"无状态"，此时用中性底与中性边 */
    private fun Modifier.gridCell(accent: Color? = null): Modifier =
        this.shadow(GridCellElevation, GridCellShape)
            .clip(GridCellShape)
            .background(if (accent == null) GridBg else accent.copy(alpha = 0.16f))
            .border(
                1.dp,
                if (accent == null) GridBorder else accent.copy(alpha = 0.5f),
                GridCellShape,
            )

    /** 主驾驶操作格：微渐变深蓝底，比工具格更"实" */
    private fun Modifier.gridCellPrimary(): Modifier =
        this.shadow(GridCellElevation, GridCellShape)
            .clip(GridCellShape)
            .background(Brush.verticalGradient(listOf(GridPrimaryTop, GridPrimaryBottom)))
            .border(1.dp, AccentDrive.copy(alpha = 0.30f), GridCellShape)
    private val GridCellContentPadding = PaddingValues(8.dp)
    /** 13 号「发送目的地」三行文字更挤，单独用 6dp；不要 unify 掉，否则会改变视觉。 */
    private val GridCellTightContentPadding = PaddingValues(6.dp)

    // 实时页展开屏的紧凑九宫格：控制行只有约 170dp，控制页不受影响。
    private val DenseCellMinHeight = 44.dp
    private val DenseCellContentPadding = PaddingValues(2.dp)

    /** 冷启动后车机进程需要时间注册广播接收器，略延迟再发导航广播 */
    private const val AMAP_AUTO_BROADCAST_DELAY_MS = 320L

    /**
     * 拉起高德地图车机版主界面（与 [MainActivityCore.launchAmapAuto] 策略一致），便于未运行时仍能收到后续标准广播。
     */
    private fun tryLaunchAmapAutoApp(context: Context): Boolean {
        val appCtx = context.applicationContext
        try {
            val explicit = Intent().apply {
                setComponent(
                    ComponentName(AMAP_AUTO_PKG, "com.autonavi.auto.MainMapActivity")
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (explicit.resolveActivity(appCtx.packageManager) != null) {
                appCtx.startActivity(explicit)
                android.util.Log.i("MainActivity", "已拉起高德车机版 (MainMapActivity)")
                return true
            }
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "显式启动高德车机版失败: ${e.message}")
        }
        return try {
            val li = appCtx.packageManager.getLaunchIntentForPackage(AMAP_AUTO_PKG) ?: return false
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appCtx.startActivity(li)
            android.util.Log.i("MainActivity", "已拉起高德车机版 (getLaunchIntentForPackage)")
            true
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "隐式启动高德车机版失败: ${e.message}")
            false
        }
    }

    private fun sendAmapAutoBroadcastAfterLaunch(
        context: Context,
        launchedAmap: Boolean,
        broadcast: Intent,
        successLog: String
    ) {
        val appCtx = context.applicationContext
        fun sendNow() {
            try {
                appCtx.sendBroadcast(broadcast)
                android.util.Log.i("MainActivity", successLog)
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "❌ 高德车机广播发送失败: ${e.message}", e)
            }
        }
        if (launchedAmap) {
            Handler(Looper.getMainLooper()).postDelayed({ sendNow() }, AMAP_AUTO_BROADCAST_DELAY_MS)
        } else {
            sendNow()
        }
    }
    
    /**
     * 高级功能内容（九宫格 + 超车参数）— 可同时用于弹窗和主页卡片
     */
    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Composable
    fun AdvancedFunctionsContent(
        onSendCommand: (String, String) -> Unit,
        /** 把当前高德目的地写到车端 7000 `/api/navigation/destination` */
        onSendDestination: () -> Unit,
        /**
         * 6 号格点按：把一个**已保存地点**按运行模式发送（12.0.0）。
         *
         * 高德/腾讯的标准广播只接受「回家 / 去公司」，所以这个回调目前只对
         * `home` / `company` 真正触发广播；自定义地点由 core 提示"只能发车机"。
         */
        onSendSavedPlace: (String) -> Unit = {},
        /**
         * 5 号格**长按**：隐藏整块九宫格（11.0.0）。
         *
         * 原来是「打开车机控制台」，但那个入口已经能从 4 号格「预调」面板进（同一套内嵌 WebView），
         * 所以把这个高频手势让给「把屏幕完整让给地图」——
         * 开车时真正想要的是看全地图，而不是在九宫格里点第二次。
         */
        onHideControlGrid: () -> Unit = {},
        onCloseFloatingGrid: (() -> Unit)? = null,
        /**
         * 3 号格在**腾讯模式**下的一键导航（10.4.0）。
         *
         * 高德模式走原生广播（回家/回公司），腾讯模式没有这类入口，
         * 只能用 6 号格存下来的坐标发 URI —— 所以这里传 key，由调用方查仓库。
         */
        onNavigateSavedPlace: (String) -> Unit = {},
        /** 一键回家 / 回公司：向高德车机版发广播，不依赖 comma 车机在线 */
        onNavigateHome: () -> Unit = {},
        onNavigateCompany: () -> Unit = {},
        onPageChange: (Page) -> Unit,
        carrotManFields: CarrotManFields,
        networkManager: NetworkManager? = null,
        context: android.content.Context,
        onDismiss: (() -> Unit)? = null,
        /** 自动超车的最新决策状态（来自 7000 compact 的实时评估），用于按钮上的实时副标题 */
        overtakeStatus: OvertakeStatusData? = null,
        automationObservation: com.jixiexiaoge.drivingassist.data.AutomationObservation =
            com.jixiexiaoge.drivingassist.data.AutomationObservation.Disconnected,
        /** 内嵌浏览器或面板恢复成 8080 投屏地图 */
        onRestoreMapProjection: () -> Unit = {},
        /**
         * 4/7/8 号格点按：在**地图卡片里内嵌显示**对应面板（9.1.2）。
         *
         * 长按同一格一律走 [onRestoreMapProjection] 回到 8080 投屏，
         * 这样「点按进入 / 长按退出」的手势和「巡航」格完全一致，不用记第二套。
         */
        onOpenMapPanel: (MapCardPanel) -> Unit = {},
        /**
         * 5 号格显示的**当前运行模式**（高德车机版 / 腾讯车道级）。
         *
         * 10.2.0：这一格从「点按即时切源」改成「只读显示 + 引导去投屏页改」。
         * 运行模式决定虚拟屏里跑哪个 app，切换必须走「保存 → 重启 App」的路径，
         * 在九宫格上点一下只换发布指针会造成「屏里是高德、数据是腾讯」的错位。
         */
        runMode: com.navipilot.amap2tesla.projection.RunMode =
            com.navipilot.amap2tesla.projection.RunMode.AMAP,
        /**
         * true = 控制页完整内容（九宫格 + 自动超车状态卡 + 参数区）；
         * false = 只出九宫格，供实时页展开屏复用同一套按钮与回调，不重复实现逻辑。
         */
        showExtras: Boolean = true,
        modifier: Modifier = Modifier,
    ) {
        fun playCalibrationBeep() {
            runCatching {
                val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 70)
                tg.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 90)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    { runCatching { tg.release() } },
                    200L,
                )
            }
        }

        fun playSound(resourceId: Int, soundName: String) {
            try {
                MediaPlayer.create(context, resourceId)?.apply {
                    setOnCompletionListener { release() }
                    setOnErrorListener { _, what, extra ->
                        android.util.Log.e("MainActivity", "❌ 音频播放错误($soundName): what=$what, extra=$extra")
                        release()
                        true
                    }
                    start()
                    android.util.Log.d("MainActivity", "🔊 开始播放${soundName}提示音")
                } ?: android.util.Log.w("MainActivity", "⚠️ 无法创建音频播放器($soundName)")
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "❌ 播放${soundName}提示音失败: ${e.message}", e)
            }
        }

        var speedControlMode by remember {
            mutableStateOf(
                context.getSharedPreferences("CarrotAmap", android.content.Context.MODE_PRIVATE)
                    .getInt("speed_from_pcm_mode", 0)
            )
        }
        var isSpeedModeLoading by remember { mutableStateOf(false) }

        val overtakePrefs = remember(context) {
            context.getSharedPreferences("CarrotAmap", android.content.Context.MODE_PRIVATE)
        }
        var overtakeMode by remember(overtakePrefs) {
            mutableStateOf(
                overtakePrefs.getInt("overtake_mode", 1)
                    // 旧版本/备份恢复可能写入越界值，索引 Names/Colors 前必须夹紧，否则组合期直接崩
                    .coerceIn(0, 2)
            )
        }
        val leftGuidanceKey = com.jixiexiaoge.drivingassist.navigation.LeftGuidancePolicy.PREFERENCE_KEY
        var filterLeftGuidance by remember(overtakePrefs) {
            mutableStateOf(overtakePrefs.getBoolean(leftGuidanceKey, true))
        }
        DisposableEffect(overtakePrefs) {
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
                if (key == "overtake_mode") overtakeMode = prefs.getInt(key, 1).coerceIn(0, 2)
                if (key == leftGuidanceKey) filterLeftGuidance = prefs.getBoolean(key, true)
            }
            overtakePrefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose { overtakePrefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        var isOvertakeModeLoading by remember { mutableStateOf(false) }
        // 超车参数是低频设置：默认收起，避免它把控制页正文挤到屏幕外。
        // 状态卡 + 九宫格始终可见，需要调参时再点开。
        var overtakeParamsExpanded by remember { mutableStateOf(false) }

        val coroutineScope = rememberCoroutineScope()

        /*
         * 5 号格（中心，12.0.0 起是「只读模式显示、待定」）现在挂一个**独立**功能：
         * 点按弹出矩形车道实时卡片。它不发送任何命令、不改运行模式，
         * 也不会影响其余 8 格（卡片是 Dialog，不参与九宫格布局测量）。
         */
        var lanePreviewVisible by remember { mutableStateOf(false) }

        // showExtras=false（实时页展开屏）时九宫格要塞进与驾驶卡等高的控制行，
        // 用紧凑尺寸 + 精简副标题；控制页走原尺寸，视觉零变化。
        val dense = !showExtras
        val cellMinHeight = if (dense) DenseCellMinHeight else GridCellMinHeight
        val cellContentPadding = if (dense) DenseCellContentPadding else GridCellContentPadding
        val cellTightPadding = if (dense) DenseCellContentPadding else GridCellTightContentPadding
        val cellPadding = if (dense) 4.dp else GridPadding
        val cellSpacing = if (dense) 4.dp else GridSpacing
        val cellIconSize = if (dense) 17.dp else 24.dp
        val cellEmojiSize = if (dense) 14.sp else 18.sp
        val cellNumberSize = if (dense) 15.sp else 20.sp

        if (lanePreviewVisible) {
            /*
             * 返回键先关卡片，不要穿透到 Activity（2026-11-27，A6）。
             *
             * Popup 是 `focusable = false`，系统的返回事件根本不会分发给它 ——
             * 没有这个 BackHandler 的话，驾驶中误触返回会直接退到桌面/上一页，
             * 而卡片还挂在那里，属于"看得见却按不掉"的隐患。
             * 用 BackHandler 而不是把 Popup 改成 focusable：后者会抢走触摸与
             * 九宫格的焦点，副作用比收益大。
             */
            androidx.activity.compose.BackHandler { lanePreviewVisible = false }
        }
        if (lanePreviewVisible) {
            /*
             * 用 **Popup 而不是 Dialog**：
             * - Dialog 会加一层 scrim，把九宫格整片压暗并拦住点击，等于"影响其他按钮"；
             * - Popup（focusable=false / 不拦截外部点击）只是盖一块画面，其余格子照常可点。
             * 关闭靠卡片上的按钮（或再次点 5 号格）。
             */
            /*
             * 靠**屏幕左侧**显示（地图区），不压九宫格。
             *
             * 注意：Popup 的 `alignment` 是相对**父布局**（这里就是右列的九宫格）算的，
             * 用 CenterStart 会正好落在格子上。所以这里给一个按窗口尺寸定位的 provider。
             */
            val popupMarginPx = with(androidx.compose.ui.platform.LocalDensity.current) { 24.dp.roundToPx() }
            val popupPosition = remember(popupMarginPx) {
                object : androidx.compose.ui.window.PopupPositionProvider {
                    override fun calculatePosition(
                        anchorBounds: androidx.compose.ui.unit.IntRect,
                        windowSize: androidx.compose.ui.unit.IntSize,
                        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
                        popupContentSize: androidx.compose.ui.unit.IntSize,
                    ): androidx.compose.ui.unit.IntOffset {
                        val y = ((windowSize.height - popupContentSize.height) / 2)
                            .coerceAtLeast(popupMarginPx)
                        return androidx.compose.ui.unit.IntOffset(popupMarginPx, y)
                    }
                }
            }
            androidx.compose.ui.window.Popup(
                popupPositionProvider = popupPosition,
                properties = androidx.compose.ui.window.PopupProperties(
                    focusable = false,
                    dismissOnClickOutside = false,
                    dismissOnBackPress = false,
                ),
            ) {
                com.jixiexiaoge.drivingassist.ui.components.LanePreviewCard(
                    onClose = { lanePreviewVisible = false },
                    runMode = runMode,
                )
            }
        }

        Column(modifier) {
            Card(
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = Surface800.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth()
                    // 实时页把九宫格塞进固定高度的一行；控制页仍由内容决定高度。
                    .then(if (!showExtras) Modifier.fillMaxHeight() else Modifier)
            ) {
                // 分行交给 HomeControlGrid.rows()（chunked）：格子数不是 3 的倍数时末行照常渲染，
                // 多于 9 个也不丢格；旧实现 size/cols 整数除法会越界崩溃或吞掉最后一格。
                // 顺序见 HomeControlGrid.cells（视觉序 = 列表序）：
                // 超车 → 变道 → 回家/公司 → 限速预调 → 当前模式 → 目的地 → 标定 → 投屏 → 待定。
                val gridRows = HomeControlGrid.rows()
                Column(
                    modifier = Modifier.padding(cellPadding)
                        .then(if (dense) Modifier.fillMaxHeight() else Modifier),
                    verticalArrangement = Arrangement.spacedBy(cellSpacing)
                ) {
                    gridRows.forEach { rowCells ->
                        Row(
                            // 紧凑模式：行高由外层固定高度 + weight 均分决定，绝不能再叠 IntrinsicSize.Min，
                            // 否则 intrinsic 测量和 weight 抢高度容易触发运行期内建尺寸异常。
                            modifier = Modifier.fillMaxWidth().then(
                                if (dense) Modifier.weight(1f) else Modifier.height(IntrinsicSize.Min),
                            ),
                            horizontalArrangement = Arrangement.spacedBy(cellSpacing)
                        ) {
                            rowCells.forEach { cell ->
                                when (cell) {
                            HomeControlCell.OVERTAKE -> {
                                // 10.1.2：紧凑模式（横屏右侧只有 240dp，每格约 75dp 宽）下
                                // 「超车：仅提示」6 个字放不进一行，Compose 会按字符硬断成
                                // 「超车：仅提 / 示」。这里改成**显式两行**，断在词边界上。
                                val denseOvertakeNames = arrayOf(
                                    localized("超车\n关闭", "Overtake\noff"),
                                    localized("超车\n仅提示", "Overtake\nprompt"),
                                    localized("自动\n已暂停", "Auto\npaused"),
                                )
                                Button(
                                    onClick = {
                                        if (!isOvertakeModeLoading) {
                                            isOvertakeModeLoading = true
                                            coroutineScope.launch {
                                                val nextMode = (overtakeMode + 1) % 3
                                                overtakePrefs.edit().putInt("overtake_mode", nextMode).apply()
                                                kotlinx.coroutines.delay(300)
                                                isOvertakeModeLoading = false
                                                android.widget.Toast.makeText(
                                                    context,
                                                    when (nextMode) {
                                                        0 -> localized("自动超车已关闭", "Auto overtake off")
                                                        1 -> localized(
                                                            "仅提示模式：条件满足时只播报，不下发变道指令",
                                                            "Prompt only: announces, never sends a lane change",
                                                        )
                                                        else -> localized(
                                                            "自动配置已保存，缺少驾驶员接管数据，自动请求暂停",
                                                            "Auto saved; requests paused without driver override data",
                                                        )
                                                    },
                                                    android.widget.Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = cellMinHeight)
                                        .testTag(HomeControlCell.OVERTAKE.testTag).shadow(GridCellElevation, GridCellShape),
                                    colors = ButtonDefaults.buttonColors(
                                        // 统一哑光底，状态只体现在文字与边框，不再整格刷高饱和色
                                        containerColor = GridBg,
                                        disabledContainerColor = GridBg.copy(alpha = 0.7f),
                                        contentColor = GridTitle,
                                        disabledContentColor = GridSub,
                                    ),
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp,
                                        when {
                                            isOvertakeModeLoading -> GridBorder
                                            overtakeMode == 0 -> GridBorder
                                            overtakeMode == 1 -> AccentDrive.copy(alpha = 0.55f)
                                            else -> AccentTool.copy(alpha = 0.55f)
                                        },
                                    ),
                                    contentPadding = cellContentPadding, shape = GridCellShape,
                                    enabled = !isOvertakeModeLoading
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        if (!dense) {
                                            Icon(
                                                Icons.Default.KeyboardArrowUp, "超车",
                                                Modifier.size(cellIconSize), tint = AccentDrive,
                                            )
                                        }
                                        Text(
                                            if (dense) denseOvertakeNames[overtakeMode]
                                            else when (overtakeMode) {
                                                0 -> localized("超车", "Overtake")
                                                1 -> localized("超车", "Overtake")
                                                else -> localized("超车", "Overtake")
                                            },
                                            fontSize = if (dense) 11.sp else 13.sp,
                                            fontWeight = FontWeight.SemiBold, color = GridTitle,
                                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                            lineHeight = 15.sp,
                                        )
                                        if (!dense) {
                                            Text(
                                                when {
                                                    isOvertakeModeLoading -> localized("保存中…", "Saving…")
                                                    overtakeMode == 0 -> localized("已关闭", "Off")
                                                    overtakeMode == 1 -> localized("仅提示", "Prompt")
                                                    else -> localized("自动已暂停", "Auto paused")
                                                },
                                                fontSize = 11.sp,
                                                color = when {
                                                    overtakeMode == 1 -> AccentDrive
                                                    overtakeMode == 2 -> AccentTool
                                                    else -> GridSub
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                            HomeControlCell.LANE_CHANGE -> {
                                // ◀ 变道 ▶：原左右变道两格合并成一格，左右各半等分。
                                // 两半分别发 LANECHANGE LEFT / RIGHT，命令内容与原来完全一致，
                                // 只是热区从"整格"变成"半格" —— 盲操时按左右方向即可。
                                Row(
                                    // 深色底 + 细边框，左右半格仍是独立热区（中线即分隔）
                                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = cellMinHeight)
                                        .gridCellPrimary()
                                        .testTag(HomeControlCell.LANE_CHANGE.testTag),
                                ) {
                                    Box(
                                        modifier = Modifier.weight(1f).fillMaxHeight()
                                            .clickable {
                                                playSound(R.raw.left, "左变道")
                                                onSendCommand("LANECHANGE", "LEFT")
                                                onDismiss?.invoke()
                                            }
                                            .testTag("lane-left"),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Icon(Icons.Default.KeyboardArrowLeft, "左变道", Modifier.size(if (dense) 16.dp else 20.dp), tint = AccentDrive)
                                            Text(localized("变道", "Lane"), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = GridTitle)
                                        }
                                    }
                                    Box(Modifier.width(1.dp).fillMaxHeight().background(GridBorder))
                                    Box(
                                        modifier = Modifier.weight(1f).fillMaxHeight()
                                            .clickable {
                                                playSound(R.raw.right, "右变道")
                                                onSendCommand("LANECHANGE", "RIGHT")
                                                onDismiss?.invoke()
                                            }
                                            .testTag("lane-right"),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Icon(Icons.Default.KeyboardArrowRight, "右变道", Modifier.size(if (dense) 16.dp else 20.dp), tint = AccentDrive)
                                            Text(localized("变道", "Lane"), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = GridTitle)
                                        }
                                    }
                                }
                            }
                            HomeControlCell.NAVIGATE_HOME -> {
                                // 🏠 短按回家 / 🏢 长按回公司（8.1.42 起）：两个目的地共用一格。
                                // 都走高德广播 KEY_TYPE=10040 / DEST=0|1，不依赖 comma 车机在线。
                                // 用 Box + combinedClickable 而不是 Button：Button 自带 onClick，
                                // 与 onLongClick 叠用时长按松手可能再触发一次短按（双触发）。
                                // 注意 IS_START_NAVI=0 = 直接开始导航，正在导航时会被打断。
                                /*
                                 * 10.4.0：按运行模式分发。
                                 *
                                 * 高德模式沿用原生广播（KEY_TYPE=10040，车机版直接算路并开始导航）；
                                 * 腾讯模式没有「回家/回公司」这种系统入口，只能读 6 号格保存的坐标
                                 * 再发 `qqmap://map/routeplan` —— 所以腾讯模式下必须先存过一次。
                                 */
                                fun launchNavigation(toCompany: Boolean) {
                                    // 12.0.0：高德/腾讯的通道差异挪到 core 里
                                    // （高德 10040 + DEST；腾讯 WECARNAVIAUTO... + 1004 + EXTRA_OPERA）。
                                    // 这里只负责触发，不再判断模式，避免两处各写一套分支后走岔。
                                    if (toCompany) onNavigateCompany() else onNavigateHome()
                                    // 腾讯的 Toast 由 core 发（要带上"导航中需先退出"的提示），
                                    // 这里只给高德补一条，否则腾讯模式会连弹两条。
                                    if (!runMode.isTencent) {
                                        android.widget.Toast.makeText(
                                            context,
                                            if (toCompany) {
                                                localized("回公司请求已发送，请查看高德导航画面", "Work route requested")
                                            } else {
                                                localized("回家请求已发送，请查看高德导航画面", "Home route requested")
                                            },
                                            android.widget.Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                    onDismiss?.invoke()
                                }
                                Box(
                                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = cellMinHeight)
                                        .gridCellPrimary()
                                        .combinedClickable(
                                            // 与其余 8 个 Material Button 对齐：角色、短按/长按朗读标签。
                                            // ripple 由主题的 LocalIndication 提供，颜色尺寸不变。
                                            role = Role.Button,
                                            onClickLabel = localized("一键导航回家", "Navigate home"),
                                            onLongClickLabel = localized("一键导航去公司", "Navigate to work"),
                                            onClick = { launchNavigation(toCompany = false) },
                                            onLongClick = { launchNavigation(toCompany = true) },
                                        )
                                        .semantics(mergeDescendants = true) {}
                                        .testTag(HomeControlCell.NAVIGATE_HOME.testTag),
                                    contentAlignment = Alignment.Center,
                                ) {
LongPressHint(
                                            Modifier.align(Alignment.TopEnd).padding(4.dp),
                                        )
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Home, "回家",
                                            Modifier.size(cellIconSize), tint = AccentNavi,
                                        )
                                        Text(
                                            if (dense) localized("回家 / 公司", "Home / Work")
                                            else localized("回家", "Home"),
                                            fontSize = if (dense) 11.sp else 13.sp,
                                            fontWeight = FontWeight.SemiBold, color = GridTitle,
                                        )
                                        if (!dense) {
                                            Text(
                                                localized("长按：回公司", "Hold: work"),
                                                fontSize = 11.sp, color = GridSub,
                                            )
                                        }
                                    }
                                }
                            }
                            HomeControlCell.CALIBRATION -> {
                                /*
                                 * 路测标定（2026-11-29）。
                                 *
                                 * 单击 = **盲打一枪**：不跳转、不挡投屏、不弹任何东西，
                                 * 只冻结这一毫秒的全通道原始字段（道路等级 / 车道四串 /
                                 * 电子眼 / 转向 / 灯态 / 航向），并给声+震反馈。
                                 * 长按 = 进标定工作台补真值（停车时用）。
                                 *
                                 * 为什么单击必须零跳转：这一格的使用场景是"驾驶员正看着路面，
                                 * 遇到无法解释的一帧时按一下"。任何页面切换都会让投屏消失，
                                 * 那一下就白打了 —— 所以反馈只能是声/震/格子上的计数。
                                 */
                                val marks by
                                    com.jixiexiaoge.drivingassist.tencentcar.CalibrationBookmarkStore
                                        .listFlow.collectAsState()
                                Box(
                                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = cellMinHeight)
                                        .gridCell()
                                        .combinedClickable(
                                            role = Role.Button,
                                            onClickLabel = localized("抓取标定帧", "Capture calibration frame"),
                                            onLongClickLabel = localized("打开标定工作台", "Open calibration workbench"),
                                            onClick = {
                                                val id = com.jixiexiaoge.drivingassist.tencentcar
                                                    .CalibrationBookmarkStore.capture(
                                                        mode = runMode.storageKey,
                                                        fields = carrotManFields,
                                                    )
                                                playCalibrationBeep()
                                                hapticTick(context)
                                                android.util.Log.i(
                                                    "MainActivity",
                                                    "📌 标定书签 #$id 已抓取",
                                                )
                                            },
                                            onLongClick = {
                                                onOpenMapPanel(MapCardPanel.CALIBRATION)
                                                onDismiss?.invoke()
                                            },
                                        )
                                        .semantics(mergeDescendants = true) {}
                                        .testTag(HomeControlCell.CALIBRATION.testTag),
                                    contentAlignment = Alignment.Center,
                                ) {
LongPressHint(
                                            Modifier.align(Alignment.TopEnd).padding(4.dp),
                                        )
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                        modifier = Modifier.padding(cellContentPadding),
                                    ) {
                                        Text(
                                            localized("标定", "Calib"),
                                            fontSize = if (dense) 11.sp else 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = GridTitle,
                                        )
                                        Text(
                                            if (marks.isEmpty()) localized("单击抓帧", "tap to mark")
                                            else localized("已标 ${marks.size}", "marked ${marks.size}"),
                                            fontSize = 11.sp,
                                            color = GridSub,
                                        )
                                    }
                                }
                            }
                            HomeControlCell.SPEED_PRESET -> {
                                // ⛔ NOA 路线速度预调（9.1.2 改）：点按 = 地图卡片内嵌，长按 = 回投屏
                                val limit = carrotManFields.nRoadLimitSpeed
                                Box(
                                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = cellMinHeight)
                                        .gridCell()
                                        .combinedClickable(
                                            role = Role.Button,
                                            onClickLabel = localized("在地图卡片打开智能调速", "Open smart speed in the map card"),
                                            onLongClickLabel = localized("恢复地图投屏", "Restore map projection"),
                                            onClick = { onOpenMapPanel(MapCardPanel.SMART_SPEED); onDismiss?.invoke() },
                                            onLongClick = { onRestoreMapProjection() },
                                        )
                                        .semantics(mergeDescendants = true) {}
                                        .testTag(HomeControlCell.SPEED_PRESET.testTag),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                        modifier = Modifier.padding(cellContentPadding),
                                    ) {
                                        Text(
                                            if (limit > 0) "$limit" else "--",
                                            fontSize = cellNumberSize, fontWeight = FontWeight.Bold, color = GridTitle,
                                        )
                                        Text(localized("预调", "Prep"), fontSize = if (dense) 10.sp else 11.sp, color = GridSub)
                                    }
                                }
                            }
                            HomeControlCell.MODE -> {
                                /*
                                 * 5 号格（正中）：**运行模式指示灯** + 两个手势。
                                 *
                                 * 12.0.0 撤下了原来的「巡航开关」，这一格改为只读显示腾讯/高德模式 ——
                                 * 它在九宫格正中，是最容易被扫到的位置。
                                 *
                                 * 长按的手势史（别再轻易易主，每次都要留痕）：
                                 * - 11.0.0 长按 = 隐藏整块九宫格；
                                 * - 2026-11-27 长按 = 呼出/收起 DashPilot 悬浮驾驶卡；
                                 * - 2026-11-29 长按 = **打开车机实时导航地图**（`MapCardPanel.CARROT_MAP`）。
                                 *
                                 * 为什么把 DashPilot 悬浮卡换掉：它盖在 8080 投屏画面上挡操作，
                                 * 且横屏时还要把投屏压成全透明给它让位。走 MapCardPanel 体系后
                                 * 与投屏天然互斥、自带 Return 键与统一页头，收起即恢复投屏。
                                 * 竖屏那张**固定**贴顶的驾驶卡不受影响（走 `portraitDashpilot`，
                                 * 与本格手势无关）。
                                 *
                                 * - 点按 = 切换车道预览（与驾驶卡同属"看数据"，语义连贯）
                                 * - 长按 = 打开车机地图面板
                                 */
                                Box(
                                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = cellMinHeight)
                                        .clip(GridCellShape)
                                        .background(GridBg)
                                        .border(1.dp, GridBorder, GridCellShape)
                                        .combinedClickable(
                                            role = Role.Button,
                                            onClickLabel = localized("切换车道预览", "Toggle lane preview"),
                                            onLongClickLabel = localized(
                                                "打开车机实时地图", "Open device nav map"),
                                            onClick = { lanePreviewVisible = !lanePreviewVisible },
                                            onLongClick = {
                                                onOpenMapPanel(MapCardPanel.CARROT_MAP)
                                                onDismiss?.invoke()
                                            },
                                        )
                                        .semantics(mergeDescendants = true) {}
                                        .testTag(HomeControlCell.MODE.testTag),
                                    contentAlignment = Alignment.Center,
                                ) {
LongPressHint(
                                            Modifier.align(Alignment.TopEnd).padding(4.dp),
                                        )
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Icon(
                                            CustomIcons.Navigation, "当前模式",
                                            Modifier.size(cellIconSize),
                                            tint = if (runMode.isTencent) AccentNavi else AccentDrive,
                                        )
                                        Text(
                                            when (runMode) {
                                                com.navipilot.amap2tesla.projection.RunMode.TENCENT ->
                                                    localized("腾讯模式", "Tencent")
                                                com.navipilot.amap2tesla.projection.RunMode.BYD_AMAP ->
                                                    localized("比亚迪高德", "BYD AMap")
                                                com.navipilot.amap2tesla.projection.RunMode.AMAP ->
                                                    localized("高德模式", "AMap")
                                            },
                                            fontSize = if (dense) 11.sp else 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = GridTitle,
                                            maxLines = 1,
                                        )
                                        if (!dense) {
                                            Text(
                                                localized("点按车道 · 长按地图", "Tap: lanes / Hold: map"),
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                color = GridSub,
                                            )
                                        }
                                    }
                                }
                            }
                            HomeControlCell.DESTINATION -> {
                                // 🧭 发送目的地给车机（8.1.27 起占用 13 号格）。
                                // 车端 `server/features/navigation.py::set_destination` 只做参数校验
                                // 就写 `/dev/shm/params::NavDestinationTemporary`，随后 `navd` 用
                                // Mapbox 自己算路 —— 所以不需要先调搜索接口，一次 POST 即可。
                                // 坐标取 goalPosX/goalPosY：那是 AmapBroadcastHandlers 已从高德
                                // GCJ-02 转好的 WGS-84，正是 Mapbox 要的，这里绝不能再转一次。
                                //
                                // 10.2.0：**长按的「切换投屏布局」已移除**。原来轮换
                                // 全屏车机版 → 全屏腾讯地图 → 左右双屏，前提是两块虚拟屏同时在跑；
                                // 现在一次只建一块屏，布局只有「铺满」一种，再留这个手势只会让人
                                // 以为画面没切成功。这一格回归单一动作：发送目的地。
                                // 10.2.1：长按改为**显示/隐藏 DashPilot 悬浮窗**。
                                // 驾驶卡默认隐藏（横屏左栏整块给地图），需要看车速/车道/灯时
                                // 长按这一格把它以浮层盖在地图上，再长按收回。
                                // 用 combinedClickable：点按仍是「发送目的地」，两个动作不冲突。
                                val goalName = carrotManFields.szGoalName
                                // 只要求坐标有效：车端 place_name 本来就是可选的，
                                // 高德偶尔只有坐标没名字，不该因此禁用按钮。
                                val hasGoal = com.jixiexiaoge.drivingassist.navigation.NaviPositionSample
                                    .validCoordinates(carrotManFields.goalPosY, carrotManFields.goalPosX)
                                val goalLabel = goalName.ifBlank { localized("目的地", "Destination") }
                                Box(
                                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = cellMinHeight)
                                        .gridCell(if (hasGoal) AccentNavi else null)
                                        /*
                                         * 2026-11-25：**长按「保存为常用地点」已移除**（用户要求）。
                                         *
                                         * 这一格回归单一动作「点按发送」。`combinedClickable` 一并退回
                                         * `clickable`：留着不带长按的 combinedClickable 会让 Compose
                                         * 仍按"有第二个手势"处理（长按被吞掉且无反馈），不如显式去掉。
                                         *
                                         * ## 遗留缺口（**未修复，待决**）
                                         *
                                         * `SavedDestinations` 的**写入口**随长按一起消失了：
                                         * 已存的地点仍能读、能按模式发送，但**没法新增**。
                                         * 也就是说，一个都没存过的用户，这一格永远走"发当前广播目的地"的 fallback。
                                         *
                                         * 为什么没在 2026-11-27 补回来：这是产品决策而不是 bug ——
                                         * 恢复"长按保存"等于推翻 11-25 的明确要求。
                                         * 备选入口：设置页「常用地点」增删、或目的地面板里加"存为常用"。
                                         */
                                        /*
                                         * 2026-11-27：长按**重新启用**，指向行程中心。
                                         *
                                         * 这一格的手势第四次易主（布局切换 → DashPilot → 移除 → 行程中心），
                                         * 所以把决策链写在这里：
                                         * - 10.2.0 长按切投屏布局 —— 布局只剩「铺满」一种后失效，删；
                                         * - 10.2.1 长按开 DashPilot 悬浮窗 —— 该功能 11-27 已迁到 5 号「模式」格；
                                         * - 11-25 按用户要求移除长按（当时长按是"保存常用地点"）；
                                         * - 11-27 长按 = 行程中心（本次）。
                                         *
                                         * 用 `combinedClickable` 而不是 Button 叠 onClick/onLongClick：
                                         * Button 的长按松手会再触发一次短按（8.1.42 踩过）。
                                         * 点按：先判空，再按运行模式发送（11-29 改，见下方 onClick 注释）。
                                         */
                                        .combinedClickable(
                                            role = Role.Button,
                                            onClickLabel = localized(
                                                "按运行模式发送已保存地点并导航",
                                                "Send a saved place by run mode",
                                            ),
                                            onLongClickLabel = localized("打开行程中心", "Open trip center"),
                                            onLongClick = {
                                                onOpenMapPanel(MapCardPanel.TRIP_CENTER)
                                                onDismiss?.invoke()
                                            },
                                            /*
                                             * 12.0.0：点按优先"已保存地点"。
                                             * - 存过：直接按模式发送（广播 + 7000），家优先、否则第一条；
                                             * - 一个都没存：退回旧行为（把当前广播目的地发车机 7000），
                                             *   不让这一格变哑。
                                             *
                                             * 2026-11-29 修闪退：原先写成
                                             *   val preferred = saved.firstOrNull { 家 } ?: saved.first()
                                             *   when { saved.isEmpty() -> ... }
                                             * ——`first()` 排在 `isEmpty()` 判断**之前**，新装设备
                                             * （`saveCurrentDestination()` 零调用，`saved` 恒为空）一点就抛
                                             * `NoSuchElementException: List is empty`。
                                             * 现在先判空，选取交给 `pickForQuickSend()` 这个纯函数，
                                             * 空列表这条路由 JVM 单测直接钉住，不再依赖仪器测试。
                                             */
                                            onClick = {
                                                val saved =
                                                    com.jixiexiaoge.drivingassist.navigation.SavedDestinations
                                                        .load(context)
                                                val target =
                                                    com.jixiexiaoge.drivingassist.navigation.SavedDestinations
                                                        .pickForQuickSend(saved)
                                                if (target == null) {
                                                    onSendDestination()
                                                } else {
                                                    onSendSavedPlace(target.key)
                                                }
                                            },
                                        )
                                        .semantics(mergeDescendants = true) {}
                                        .testTag(HomeControlCell.DESTINATION.testTag),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(
                                        modifier = Modifier.padding(cellTightPadding),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Place, "目的地", Modifier.size(18.dp),
                                            tint = if (hasGoal) AccentNavi else GridSub,
                                        )
                                        Text(
                                            if (hasGoal) goalLabel else localized("目的地", "Destination"),
                                            fontSize = if (dense) 11.sp else 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                            color = if (hasGoal) GridTitle else GridSub,
                                        )
                                        if (!dense) {
                                            /*
                                             * 副标题必须与**真实手势**一致（10.5.6 的老教训）：
                                             * 长按既然移除了，原来的「长按存为常用」就是错提示 ——
                                             * 用户会去按，结果什么都没发生。这里改成点按语义。
                                             */
                                            Text(
                                                if (hasGoal) {
                                                    localized("点按发送", "Tap: send")
                                                } else {
                                                    localized("暂无", "None")
                                                },
                                                fontSize = 11.sp,
                                                color = GridSub,
                                            )
                                        }
                                    }
                                }
                            }
                            HomeControlCell.PROJECTION -> {
                                // 📺 投屏（9.1.2 改）：点按 = 地图卡片内嵌投屏状态/起停面板，长按 = 回投屏。
                                // 整页跳转没了，开车时不用离开地图也能看投屏状态、手动起停。
                                Box(
                                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = cellMinHeight)
                                        .gridCell()
                                        .combinedClickable(
                                            role = Role.Button,
                                            onClickLabel = localized("在地图卡片打开投屏面板", "Open cast panel in the map card"),
                                            onLongClickLabel = localized("恢复地图投屏", "Restore map projection"),
                                            onClick = { onOpenMapPanel(MapCardPanel.PROJECTION); onDismiss?.invoke() },
                                            onLongClick = { onRestoreMapProjection() },
                                        )
                                        .semantics(mergeDescendants = true) {}
                                        .testTag(HomeControlCell.PROJECTION.testTag),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                        modifier = Modifier.padding(cellContentPadding),
                                    ) {
                                        Icon(
                                            CustomIcons.Cast, "投屏",
                                            Modifier.size(cellIconSize), tint = AccentDrive,
                                        )
                                        Text(
                                            localized("投屏", "Cast"),
                                            fontSize = if (dense) 11.sp else 13.sp,
                                            fontWeight = FontWeight.SemiBold, color = GridTitle,
                                        )
                                    }
                                }
                            }
                            HomeControlCell.MEMBERSHIP -> {
                                Box(
                                    modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = cellMinHeight)
                                        .gridCell()
                                        .combinedClickable(
                                            role = Role.Button,
                                            onClickLabel = localized("打开会员页面", "Open membership page"),
                                            onClick = { onPageChange(Page.Membership); onDismiss?.invoke() },
                                            onLongClickLabel = onCloseFloatingGrid?.let {
                                                localized("关闭悬浮九宫格", "Close floating controls")
                                            },
                                            onLongClick = onCloseFloatingGrid,
                                        )
                                        .semantics(mergeDescendants = true) {}
                                        .testTag(HomeControlCell.MEMBERSHIP.testTag),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                        modifier = Modifier.padding(cellContentPadding),
                                    ) {
                                        Icon(
                                            Icons.Default.Star,
                                            localized("会员", "VIP"),
                                            Modifier.size(cellIconSize),
                                            tint = AccentDrive,
                                        )
                                        Text(
                                            localized("会员", "VIP"),
                                            fontSize = if (dense) 11.sp else 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = GridTitle,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    repeat(HOME_CONTROL_COLUMNS - rowCells.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
                } // Column
            } // Card

            if (showExtras) {
            com.jixiexiaoge.drivingassist.ui.components.overtakeConfigurationStatus(
                overtakeMode, automationObservation, overtakeStatus,
            )

            // 超车参数调节区域（默认收起：标题即开关）
            Column(Modifier.testTag("overtake-parameters")) {
                Spacer(Modifier.height(2.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = Surface900.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(14.dp)
                ) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .clickable { overtakeParamsExpanded = !overtakeParamsExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            localized("超车参数 · 仅高速/高架/快速路生效", "Overtake settings · highway and expressway only"),
                            color = TextSecondary,
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            if (overtakeParamsExpanded) localized("收起", "Hide")
                            else localized("展开", "Show"),
                            color = TextSecondary,
                            fontSize = 12.sp,
                        )
                    }
                    if (overtakeParamsExpanded) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(localized("高速/快速路：过滤左侧分岔引导", "Highway: filter left-fork guidance"),
                                color = Color.White, fontSize = 14.sp)
                            Text(localized(
                                "默认开启；真实左出口也不传车辆。道路未知时继续拦截；手机提示与手动变道保留，不判断本车第几车道。",
                                "Also blocks real left exits and unknown-road left forks. Phone guidance and manual requests remain; no ego-lane assumption.",
                            ), color = TextSecondary, fontSize = 12.sp)
                        }
                        Switch(
                            checked = filterLeftGuidance,
                            onCheckedChange = { value ->
                                overtakePrefs.edit().putBoolean(leftGuidanceKey, value).apply()
                                filterLeftGuidance = value
                            },
                            modifier = Modifier.testTag("left-guidance-filter"),
                        )
                    }
                    OvertakeParameterRow(localized("最小超车速度", "Min Overtake Speed"), "", 70f, 50f, 120f, 5f, "overtake_param_min_speed_kph", context)
                    OvertakeParameterRow(localized("速度差阈值", "Speed Diff Threshold"), "", 10f, 5f, 30f, 1f, "overtake_param_speed_diff_kph", context)
                    OvertakeParameterRow(localized("连续确认帧数", "Confirm frames"), "", 3f, 2f, 6f, 1f, AutoOvertakeManager.KEY_DEBOUNCE_FRAMES, context)
                    OvertakeParameterRow(localized("动作冷却(秒)", "Action cooldown (s)"), "", 20f, 10f, 40f, 2f, AutoOvertakeManager.KEY_ACTION_COOLDOWN_S, context)
                    OvertakeStyleRow(context, overtakePrefs)
                    }
                }
                }
            }
            }
        }

    }

    @Composable
    fun AboutDialog(
        context: Context,
        aboutOpenTrigger: Int,
        /** 投屏页备用入口：投屏成功时实时页内嵌地图不再有可点提示，
         *  除了九宫格 14 号，这里再留一条到「自动投屏」开关与投屏状态页的路径。 */
        onOpenProjection: () -> Unit = {},
    ) {
        val aboutPrefs = remember { context.getSharedPreferences("CarrotAmap", Context.MODE_PRIVATE) }
        val aboutAutoShownKey = "about_cp5_auto_shown"
        var showAboutDialog by androidx.compose.runtime.saveable.rememberSaveable {
            mutableStateOf(!aboutPrefs.getBoolean(aboutAutoShownKey, false))
        }
        fun closeAboutDialog() {
            aboutPrefs.edit().putBoolean(aboutAutoShownKey, true).apply()
            showAboutDialog = false
        }
        LaunchedEffect(aboutOpenTrigger) {
            if (aboutOpenTrigger > 0) showAboutDialog = true
        }
        if (showAboutDialog) {
            Dialog(onDismissRequest = { closeAboutDialog() }) {
                Card(
                    modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 520.dp).heightIn(max = 680.dp),
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = DialogBackground),
                    elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(color = Color(0xFF0F766E), shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("🚗 ${stringResource(R.string.app_name)}", fontSize = 24.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                Text("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                                    modifier = Modifier.testTag("about-app-version"),
                                    fontSize = 14.sp, color = Color.White)
                                Text(localized("免费给所有 CP 用户使用", "Free for all CP users"), fontSize = 14.sp, color = Color(0xFFCCFBF1), fontWeight = FontWeight.SemiBold)
                                Text(localized("支持已经适配的 SP / openpilot 分支", "Supports adapted SP / openpilot forks"), fontSize = 12.sp, color = Color.White.copy(alpha = 0.82f))
                            }
                        }
                        Box(modifier = Modifier.fillMaxWidth().clickable { closeAboutDialog() }.padding(vertical = 2.dp), contentAlignment = Alignment.Center) {
                            Image(painter = painterResource(id = R.drawable.sponsor), contentDescription = localized("赞助图片", "Sponsor image"),
                                modifier = Modifier.fillMaxWidth(0.88f).heightIn(max = 150.dp), contentScale = ContentScale.Fit)
                        }
                        HorizontalDivider(color = Surface600)
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.fillMaxWidth()) {
                            AboutFeatureItem("🗺️", localized("高德车机版导航联动", "AMap Auto Integration"))
                            AboutFeatureItem("🚦", localized("NOA 路线速度预调：高速/高架匝道平滑加减速", "NOA route speed preconditioning for highway/elevated ramps"))
                            AboutFeatureItem("📺", localized("高德车机版投屏到浏览器 / 特斯拉", "AMap Auto projection to browser / Tesla"))
                            AboutFeatureItem("🚗", localized("openpilot 驾驶辅助", "openpilot Driving Assist"))
                            AboutFeatureItem("📊", localized("车道感知与盲区监测", "Lane Awareness & Blindspot"))
                            AboutFeatureItem("🔄", localized("缺少接管数据时暂停自动变道，手动请求独立", "Auto lane changes paused without override data; manual requests are separate"))
                            AboutFeatureItem("📤", localized("数据分享与分发", "Data Sharing & Distribution"))
                        }
                        Surface(color = Surface800.copy(alpha = 0.85f), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Text(
                                localized(
                                    "亮点：CP搭子把高德车机导航、comma3 数据、投屏和 NOA 路线速度预调整合到一个驾驶辅助面板。路线预调只提供地图先验，最终速度与制动仍由 CP 决定。",
                                    "Highlights: CP Buddy combines AMap Auto navigation, comma3 data, projection, and NOA route speed preconditioning in one driving-assist panel. Route preconditioning is map context; CP remains responsible for final speed and braking."
                                ),
                                color = TextSecondary,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        // 7.9.53：「导出设置 / 恢复设置」两个入口已从关于页移除（功能与代码一并删除）
                        // 两个按钮并排：对话框有 680dp 高度上限且内容可滚动，再加一整行会把
                        // 「知道了」挤出首屏，用户反而找不到关闭按钮。
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { closeAboutDialog(); onOpenProjection() },
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp),
                                modifier = Modifier.weight(1.2f).height(44.dp)
                                    .testTag("about-open-projection"),
                            ) {
                                Text(localized("投屏设置", "Projection"), fontSize = 12.sp)
                            }
                            Button(
                                onClick = { closeAboutDialog() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F766E)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(0.8f).height(44.dp),
                            ) {
                                Text(localized("知道了", "Got it"), fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun AboutFeatureItem(icon: String, text: String) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(icon, fontSize = 16.sp)
            Text(text, fontSize = 13.sp, color = TextSecondary)
        }
    }
    
    /**
     * 🆕 超车参数调节行组件
     * 显示参数名称、当前值，并提供加减按钮
     */
    @Composable
    private fun OvertakeParameterRow(
        label: String,
        unit: String,
        defaultValue: Float,
        minValue: Float,
        maxValue: Float,
        step: Float,
        prefKey: String,
        context: android.content.Context,
        displayMultiplier: Float = 1f  // 显示倍数（用于百分比等）
    ) {
        val prefs = remember { context.getSharedPreferences("CarrotAmap", android.content.Context.MODE_PRIVATE) }
        var currentValue by remember { 
            mutableStateOf(prefs.getFloat(prefKey, defaultValue).coerceIn(minValue, maxValue))
        }
        
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp),
            color = Surface800.copy(alpha = 0.82f),
            shape = RoundedCornerShape(12.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = label,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    Text(
                        text = localized("点击两侧调整，立即生效", "Tap sides to adjust"),
                        fontSize = 11.sp,
                        color = TextSecondary,
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = {
                            val newValue = (currentValue - step).coerceAtLeast(minValue)
                            currentValue = newValue
                            prefs.edit().putFloat(prefKey, newValue).apply()
                            android.util.Log.d("MainActivity", "🔧 调整参数 $label: $newValue")
                        },
                        modifier = Modifier.size(48.dp),
                        enabled = currentValue > minValue,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (currentValue > minValue) Color(0xFF334155) else Surface400,
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(0.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("−", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }

                    Surface(
                        modifier = Modifier.width(58.dp).height(48.dp),
                        color = Color(0xFF0F766E).copy(alpha = 0.88f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "${(currentValue * displayMultiplier).toInt()}${if (unit.isNotEmpty()) " $unit" else ""}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Clip
                            )
                        }
                    }

                    FilledTonalButton(
                        onClick = {
                            val newValue = (currentValue + step).coerceAtMost(maxValue)
                            currentValue = newValue
                            prefs.edit().putFloat(prefKey, newValue).apply()
                            android.util.Log.d("MainActivity", "🔧 调整参数 $label: $newValue")
                        },
                        modifier = Modifier.size(48.dp),
                        enabled = currentValue < maxValue,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (currentValue < maxValue) Color(0xFF0EA5E9) else Surface400,
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(0.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text("+", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }

    /**
     * 驾驶风格三档（保守 / 标准 / 激进）。
     *
     * `overtake_driving_style` 之前**只有读、没有写**：`AutoOvertakeManager` 里那套
     * 「保守 ×1.5 / 激进 ×0.7」的系数永远是标准值，等于死配置。这里补上入口，
     * 让系数真正作用于：转向点余量、速度差门槛、变道冷却、前车距离上限。
     */
    @Composable
    private fun OvertakeStyleRow(
        context: android.content.Context,
        prefs: android.content.SharedPreferences,
    ) {
        var style by remember {
            mutableStateOf(prefs.getInt("overtake_driving_style", 1).coerceIn(0, 2))
        }
        val names = arrayOf(
            localized("保守", "Relaxed"),
            localized("标准", "Standard"),
            localized("激进", "Aggressive"),
        )
        Surface(
            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
            color = Surface800.copy(alpha = 0.82f),
            shape = RoundedCornerShape(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        localized("驾驶风格", "Driving style"),
                        fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                    )
                    Text(
                        localized(
                            "影响转向点余量、速度差门槛、变道冷却",
                            "Affects turn margin, speed-diff gate, cooldown",
                        ),
                        fontSize = 11.sp, color = TextSecondary,
                    )
                }
                names.forEachIndexed { index, name ->
                    val selected = style == index
                    FilledTonalButton(
                        onClick = {
                            style = index
                            prefs.edit().putInt("overtake_driving_style", index).apply()
                        },
                        modifier = Modifier
                            .height(40.dp)
                            .testTag("overtake-style-$index"),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (selected) Color(0xFF0EA5E9) else Surface400,
                            contentColor = Color.White,
                        ),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
    
    /**
     * 发送回家导航指令给高德地图
     */
    fun sendHomeNavigationToAmap(context: android.content.Context) {
        try {
            android.util.Log.i("MainActivity", "🏠 发送一键回家指令给高德地图")
            val launched = tryLaunchAmapAutoApp(context)
            val homeIntent = android.content.Intent("AUTONAVI_STANDARD_BROADCAST_RECV").apply {
                putExtra("KEY_TYPE", 10040)
                putExtra("SOURCE_APP", "Navipilot")
                putExtra("DEST", 0)
                putExtra("IS_START_NAVI", 0)
                setPackage(AMAP_AUTO_PKG)
                flags = android.content.Intent.FLAG_INCLUDE_STOPPED_PACKAGES
            }
            sendAmapAutoBroadcastAfterLaunch(
                context,
                launched,
                homeIntent,
                "✅ 一键回家导航广播已发送"
            )
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "❌ 发送一键回家指令失败: ${e.message}", e)
        }
    }
    
    /**
     * 发送导航到公司指令给高德地图
     */
    fun sendCompanyNavigationToAmap(context: android.content.Context) {
        try {
            android.util.Log.i("MainActivity", "🏢 发送导航到公司指令给高德地图")
            val launched = tryLaunchAmapAutoApp(context)
            val companyIntent = android.content.Intent("AUTONAVI_STANDARD_BROADCAST_RECV").apply {
                putExtra("KEY_TYPE", 10040)
                putExtra("SOURCE_APP", "Navipilot")
                putExtra("DEST", 1)
                putExtra("IS_START_NAVI", 0)
                setPackage(AMAP_AUTO_PKG)
                flags = android.content.Intent.FLAG_INCLUDE_STOPPED_PACKAGES
            }
            sendAmapAutoBroadcastAfterLaunch(
                context,
                launched,
                companyIntent,
                "✅ 导航到公司广播已发送"
            )
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "❌ 发送导航到公司指令失败: ${e.message}", e)
        }
    }

    /**
     * 启动模拟导航功能
     */
    fun startSimulatedNavigation(context: android.content.Context, carrotManFields: CarrotManFields) {
        try {
            android.util.Log.i("MainActivity", "🔧 启动模拟导航功能")
            
            val currentLat = when {
                carrotManFields.vpPosPointLat != 0.0 -> {
                    android.util.Log.i("MainActivity", "✅ 使用实时GPS坐标（vpPosPointLat）: ${carrotManFields.vpPosPointLat}")
                    carrotManFields.vpPosPointLat
                }
                carrotManFields.latitude != 0.0 -> {
                    android.util.Log.i("MainActivity", "✅ 使用备用GPS坐标（latitude）: ${carrotManFields.latitude}")
                    carrotManFields.latitude
                }
                else -> {
                    val fallbackLat = getCurrentLocationLatitude(context)
                    android.util.Log.w("MainActivity", "⚠️ GPS坐标不可用，使用SharedPreferences坐标: $fallbackLat")
                    fallbackLat
                }
            }
            
            val currentLon = when {
                carrotManFields.vpPosPointLon != 0.0 -> {
                    android.util.Log.i("MainActivity", "✅ 使用实时GPS坐标（vpPosPointLon）: ${carrotManFields.vpPosPointLon}")
                    carrotManFields.vpPosPointLon
                }
                carrotManFields.longitude != 0.0 -> {
                    android.util.Log.i("MainActivity", "✅ 使用备用GPS坐标（longitude）: ${carrotManFields.longitude}")
                    carrotManFields.longitude
                }
                else -> {
                    val fallbackLon = getCurrentLocationLongitude(context)
                    android.util.Log.w("MainActivity", "⚠️ GPS坐标不可用，使用SharedPreferences坐标: $fallbackLon")
                    fallbackLon
                }
            }
            
            if (currentLat == 0.0 || currentLon == 0.0) {
                android.util.Log.w("MainActivity", "⚠️ GPS坐标无效，使用默认起点坐标（北京）")
                // 目的地：无锡硕放国际机场 (31.4944°N, 120.4290°E)
                sendSimulatedNavigationIntent(context, 39.9042, 116.4074, 31.4944, 120.4290)
                return
            }
            
            // 目的地：无锡硕放国际机场
            val destLat = 31.4944
            val destLon = 120.4290
            
            if (kotlin.math.abs(currentLat - destLat) < 0.001 && kotlin.math.abs(currentLon - destLon) < 0.001) {
                android.util.Log.w("MainActivity", "⚠️ 起点和终点坐标过于接近，调整目的地位置（使用苏州）")
                // 备用目的地：苏州市中心
                sendSimulatedNavigationIntent(context, currentLat, currentLon, 31.2989, 120.5853)
            } else {
                sendSimulatedNavigationIntent(context, currentLat, currentLon, destLat, destLon)
            }
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "❌ 启动模拟导航失败: ${e.message}", e)
        }
    }
    
    /**
     * 发送模拟导航Intent
     */
    private fun sendSimulatedNavigationIntent(
        context: android.content.Context,
        startLat: Double, 
        startLon: Double, 
        destLat: Double, 
        destLon: Double
    ) {
        try {
            val launched = tryLaunchAmapAutoApp(context)
            val intent = android.content.Intent("AUTONAVI_STANDARD_BROADCAST_RECV").apply {
                putExtra("KEY_TYPE", 10076)
                putExtra("SOURCE_APP", "Navipilot")
                putExtra("EXTRA_SLAT", startLat)
                putExtra("EXTRA_SLON", startLon)
                putExtra("EXTRA_SNAME", localized("当前位置", "Current Location"))
                putExtra("EXTRA_DLAT", destLat)
                putExtra("EXTRA_DLON", destLon)
                putExtra("EXTRA_DNAME", localized("无锡硕放国际机场", "Wuxi Shuofang Intl Airport"))
                putExtra("EXTRA_DEV", 0)
                putExtra("EXTRA_M", 0)
                putExtra("KEY_RECYLE_SIMUNAVI", true)
                setPackage(AMAP_AUTO_PKG)
                flags = android.content.Intent.FLAG_INCLUDE_STOPPED_PACKAGES
            }
            sendAmapAutoBroadcastAfterLaunch(
                context,
                launched,
                intent,
                "✅ 模拟导航广播已发送给高德地图车机版"
            )
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "❌ 发送模拟导航广播失败: ${e.message}", e)
        }
    }
    
    /**
     * 获取当前位置纬度
     */
    private fun getCurrentLocationLatitude(context: android.content.Context): Double {
        return try {
            val carrotPrefs = context.getSharedPreferences("CarrotAmap", android.content.Context.MODE_PRIVATE)
            val devicePrefs = context.getSharedPreferences("device_prefs", android.content.Context.MODE_PRIVATE)
            // 🔧 修复：使用CoordinatePreferences读取坐标，避免Float精度损失
            var lat = com.jixiexiaoge.drivingassist.utils.CoordinatePreferences.getCoordinate(carrotPrefs, "vpPosPointLat", 0.0)
            if (lat == 0.0) {
                lat = com.jixiexiaoge.drivingassist.utils.CoordinatePreferences.getCoordinate(devicePrefs, "vpPosPointLat", 0.0)
            }
            if (lat != 0.0) {
                android.util.Log.i("MainActivity", "✅ 获取到当前位置纬度: $lat")
                lat
            } else {
                android.util.Log.w("MainActivity", "⚠️ 未找到当前位置，使用默认起点坐标（北京）")
                39.9042
            }
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "❌ 获取当前位置纬度失败: ${e.message}", e)
            39.9042
        }
    }
    
    /**
     * 获取当前位置经度
     */
    private fun getCurrentLocationLongitude(context: android.content.Context): Double {
        return try {
            val carrotPrefs = context.getSharedPreferences("CarrotAmap", android.content.Context.MODE_PRIVATE)
            val devicePrefs = context.getSharedPreferences("device_prefs", android.content.Context.MODE_PRIVATE)
            // 🔧 修复：使用CoordinatePreferences读取坐标，避免Float精度损失
            var lon = com.jixiexiaoge.drivingassist.utils.CoordinatePreferences.getCoordinate(carrotPrefs, "vpPosPointLon", 0.0)
            if (lon == 0.0) {
                lon = com.jixiexiaoge.drivingassist.utils.CoordinatePreferences.getCoordinate(devicePrefs, "vpPosPointLon", 0.0)
            }
            if (lon != 0.0) {
                android.util.Log.i("MainActivity", "✅ 获取到当前位置经度: $lon")
                lon
            } else {
                android.util.Log.w("MainActivity", "⚠️ 未找到当前位置，使用默认起点坐标（北京）")
                116.4074
            }
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "❌ 获取当前位置经度失败: ${e.message}", e)
            116.4074
        }
    }
}

