@file:Suppress("FunctionNaming", "MagicNumber")

package com.jixiexiaoge.drivingassist.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import com.jixiexiaoge.drivingassist.HOME_CONTROL_COLUMNS
import com.jixiexiaoge.drivingassist.MapCardPanel
import com.jixiexiaoge.drivingassist.data.CarrotDisplaySnapshot
import com.jixiexiaoge.drivingassist.data.CommaConnectionDisplay
import com.jixiexiaoge.drivingassist.data.DashboardSnapshot
import com.jixiexiaoge.drivingassist.data.LaneGeometry
import com.jixiexiaoge.drivingassist.navigation.AmapDisplayState
import com.jixiexiaoge.drivingassist.navigation.AmapNavigationDisplay
import com.jixiexiaoge.drivingassist.navigation.DrivingMode
import com.jixiexiaoge.drivingassist.navigation.NaviDeliverySnapshot
import com.jixiexiaoge.drivingassist.ui.theme.Surface800
import com.jixiexiaoge.drivingassist.ui.theme.AppColors
import com.jixiexiaoge.drivingassist.ui.theme.Surface900
import com.jixiexiaoge.drivingassist.ui.theme.TextSecondary
import com.jixiexiaoge.drivingassist.ui.utils.localized
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt
import androidx.compose.foundation.border
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation

/** 展开屏宽度权重：左侧 Dashpilot 驾驶卡、右侧九宫格（九宫格刻意压窄，不与驾驶卡平分） */
private const val EXPANDED_CARD_WEIGHT = 1.3f
private const val EXPANDED_CONTROLS_WEIGHT = 1.0f

/** 控制行下限，保证紧凑九宫格 3 行仍可点 */
private val EXPANDED_CONTROLS_MIN_HEIGHT = 160.dp

/**
 * 竖屏地图格的高度上限（与 8.1.47 以来的 320dp 一致）。
 *
 * 以前它写成 `mediaPaneHeight(..., 320.dp)` 直接当硬上限；现在还要再和
 * 「滚动视口剩余高度」取小，见 `RealTimePage` 里的 `mediaLimit`。
 */
internal val COMPACT_MAP_MAX_HEIGHT = 320.dp

/**
 * 竖屏直板机底部九宫格的固定高度。
 *
 * 九宫格从滚动区移出后必须拿到**确定高度**：`AdvancedFunctionsContent(dense=true)` 的
 * 三行是靠 `weight(1f)` 均分的，父级给 Infinity 约束时 weight 失效、整块会塌成 0 高。
 *
 * 按页面高度取比例再夹紧：小屏（<620dp）不至于挤掉地图，大屏也不会把按钮拉得过高。
 */
internal fun compactControlsHeight(pageHeight: Dp): Dp =
    (pageHeight * 0.30f).coerceIn(184.dp, 288.dp)

/**
 * 横屏分栏：右侧九宫格那一列的宽度（10.1.1，10.1.2 收窄）。
 *
 * 10.1.2 从 0.35/248dp 收到 0.30/224dp：横屏高度本来就紧，九宫格窄一点，
 * 左边地图就能宽一点。窄到 224dp 时每格约 69dp，「超车：仅提示」这种 6 字文案
 * 在 11sp 下约 66dp，刚好单行放得下（实测没有换行）。
 */
internal fun landscapeControlsWidth(pageWidth: Dp): Dp =
    (pageWidth * 0.30f).coerceIn(224.dp, 288.dp)

/**
 * 横屏九宫格的整体高度：**按每格宽度反推**，而不是把剩余高度平均分给三行。
 *
 * 直板机横屏时右栏只有 ~240dp 宽、~340dp 高。三行平分高度会让每格变成
 * 75×111dp——宽高比 0.68，视觉上就是「横向被压扁的一条条」（用户反馈的原话）。
 * 这里改成：格子高度 = 格宽 × [LANDSCAPE_CELL_ASPECT]，上限是不超出可用高度；
 * 多出来的高度由外层 `Arrangement.Center` 变成上下留白，不再塞进格子里。
 *
 * 左侧留白比右侧多不了多少：右栏宽度不变，只是不再把格子纵向拉长。
 */
internal fun landscapeGridHeight(paneWidth: Dp, availHeight: Dp): Dp {
    // 紧凑模式（dense）下卡片内边距 4dp、列间距 4dp：左右各一份内边距 + 两道列间距
    val insets = LANDSCAPE_CELL_INSET * 4
    val cellWidth = ((paneWidth - insets) / HOME_CONTROL_COLUMNS).coerceAtLeast(1.dp)
    val cellHeight = minOf(
        ((availHeight - insets) / HOME_CONTROL_ROWS).coerceAtLeast(1.dp),
        cellWidth * LANDSCAPE_CELL_ASPECT,
    )
    return (cellHeight * HOME_CONTROL_ROWS + insets).coerceAtMost(availHeight)
}

/** 紧凑模式下九宫格的单边内边距/列间距（与 `HomeControlGrid` 的 dense 取值一致） */
private val LANDSCAPE_CELL_INSET = 4.dp

/** 目标宽高比：略高于方形即可，再高就回到「细长」的观感 */
private const val LANDSCAPE_CELL_ASPECT = 1.1f

private const val HOME_CONTROL_ROWS = 3

/**
 * 横屏分栏：左侧地图的容器尺寸（10.1.2 改成**高度优先**）。
 *
 * 用户要求「地图在高度方向填满屏幕」，所以高度恒等于左栏可用高度、不再被比例压缩。
 * 宽度取 `高度 × 画面比例`，但**不超过左栏可用宽度**——超了的话容器会盖到右边九宫格上，
 * 而 WebView 是独立贴上去的（absoluteOffset），父级裁剪对它无效，只能在这里夹住。
 *
 * 比例与容器不完全一致时由 WebView 内部 `object-fit: contain` 居中：
 * - 画面比容器宽（左右双屏 1.33）→ 宽度顶满、上下留一点；
 * - 画面比容器窄（只投主屏 0.868）→ 高度顶满、左右留黑边。
 *
 * @return (宽, 高)，高恒为 [availHeight]
 */
internal fun landscapeMapSize(availWidth: Dp, availHeight: Dp, aspect: Float): Pair<Dp, Dp> {
    val safeAspect = aspect.takeIf { it.isFinite() && it > 0f } ?: (16f / 9f)
    val widthByHeight = availHeight * safeAspect
    return minOf(widthByHeight, availWidth) to availHeight
}

internal fun mediaPaneHeight(paneWidth: Dp, aspect: Float, maxHeight: Dp? = null): Dp {
    val safeAspect = aspect.takeIf { it.isFinite() && it > 0f } ?: 16f / 9f
    val height = paneWidth / safeAspect
    return if (maxHeight == null) height else minOf(height, maxHeight)
}

internal fun mediaRowHeight(width: Dp, mapAspect: Float, cardAspect: Float, maxHeight: Dp): Dp =
    minOf(width / (mapAspect + cardAspect), maxHeight)

/**
 * 展开屏地图容器尺寸：宽度严格铺满内容区，高度按投屏画面比例反推，
 * **不设高度上限、不裁切、不拉伸**（画面正好填满容器，不会有黑边）。
 * 代价是方形投屏时地图接近整屏高，所以展开屏内容区整体可滚动。
 * 返回 (高度, 宽度)。
 */
internal fun expandedMapMetrics(
    contentWidth: Dp,
    aspect: Float,
    maxHeight: Dp = Dp.Infinity,
): Pair<Dp, Dp> {
    val safeAspect = aspect.takeIf { it.isFinite() && it > 0f } ?: 16f / 9f
    val naturalHeight = contentWidth / safeAspect
    // 正常比例（16:9 / 4:3 / 本机 1.33）不会触顶；只有接近方形的投屏画面才会被裁到上限，
    // 此时宽度仍是整宽，画面由 WebView 的 object-fit: contain 居中留边，不拉伸。
    return minOf(naturalHeight, maxHeight) to contentWidth
}

/**
 * 控制行高度 = 左侧驾驶卡按自身宽度与 2.11 设计比例算出的高度。
 * 驾驶卡**严格保持原比例**，所以行高由卡宽反推，右侧九宫格跟着等高即可。
 */
internal fun expandedControlsHeight(contentWidth: Dp): Dp {
    val cardWidth = (contentWidth - 6.dp) *
        (EXPANDED_CARD_WEIGHT / (EXPANDED_CARD_WEIGHT + EXPANDED_CONTROLS_WEIGHT))
    return maxOf(EXPANDED_CONTROLS_MIN_HEIGHT, cardWidth / DRIVE_VIEW_ASPECT)
}

/**
 * 地图格是否出现：**有高德显示模型，或本机投屏服务正在运行**。
 *
 * 8.0.26：投屏模式不再依赖高德导航。原来只看高德显示模型（加上内嵌面板要求广播新鲜），
 * 导致「只开投屏、没开高德导航」时左格永远停在「请启动高德地图车机版」，
 * 用户明明把投屏开起来了却看不到地图。
 *
 * @param hasAmapDisplay 调用方是否传入了高德导航显示模型
 * @param projectionPort 本进程投屏服务发布的端口；非空即代表服务在跑
 */
internal fun mapPaneVisible(hasAmapDisplay: Boolean, projectionPort: Int?): Boolean =
    hasAmapDisplay || projectionPort != null

/**
 * 地图与驾驶卡并排行的最大高度，避免挤占详情滚动区。
 */
private val OnlineGreen = Color(0xFF22C55E)
private val TimeoutOrange = Color(0xFFF97316)

/** 设备连接状态的中文/英文标签（看板与画面区共用一套措辞） */
internal fun CommaConnectionDisplay.localizedLabel(): String = when (this) {
    CommaConnectionDisplay.Compact -> localized("已连接", "Connected")
    CommaConnectionDisplay.Searching -> localized("搜索中", "Searching")
    CommaConnectionDisplay.Connecting -> localized("连接中", "Connecting")
    CommaConnectionDisplay.Waiting -> localized("等待数据", "Waiting data")
    CommaConnectionDisplay.Timeout -> localized("数据超时", "Data timeout")
    CommaConnectionDisplay.Disconnected -> localized("未连接", "Offline")
}

internal fun CommaConnectionDisplay.color(): Color = when (this) {
    CommaConnectionDisplay.Compact -> OnlineGreen
    CommaConnectionDisplay.Timeout -> TimeoutOrange
    else -> TextSecondary
}

/**
 * 实时页 —— Dashpilot 驾驶卡占用原前视视频主位。
 *
 * 页面结构（顺序即视觉顺序）：
 * 展开屏（≥600dp，8.1.47）：地图整宽等比铺满在上（不封顶、无黑边），
 *   下方一行左侧 Dashpilot 驾驶卡（严格 2.11 原比例）、右侧九宫格（宽度压窄）。
 * 窄屏：驾驶卡固定在顶部，地图与九宫格在下方单滚动区。
 * 文字数据卡片 8.1.47 起搬到独立详情页，点驾驶卡上的自车进入。
 * 横屏矮屏（高 <480dp）：只留限宽的驾驶卡，隐藏内嵌地图。
 *
 * 7.9.44：原「导航」页整块并入本页滚动区（分区只剩 实时 / 控制）。
 * 主页顺序：**地图 → Dashpilot + 九宫格**（展开屏同排，窄屏上下）。
 * 详情页顺序：行程条 → 巡航灯组 → 高德巡航道路 → 导航对照 →
 * 折叠「数据与诊断」→ 告警与规划面板 → 关于。
 *
 * 原右侧侧栏删除后，设备搜索/发现信息并入驾驶卡状态角标：
 * - comma 连接 IP/状态留在驾驶卡内，点击仍打开 7706 只读调试面板
 *
 * 页面标题栏取消（7.9.40）：
 * - **分区按钮已从驾驶卡左上角删除**（7.9.45）：进控制页点方向盘，卡上不再有 pill
 * - 车道宽度保留 7000 modelV2 几何显示；AR 视觉/融合模块已移除
 * - 车道宽度画在**自车正下方**（原盲区提示文字的位置）
 * - 车道方向只由投屏地图展示，驾驶卡不重复显示方向条
 *
 * @param host 选中设备的 IP；为空时表示还没发现设备
 * @param snapshot 看板数据；为 null 时只显示非看板内容
 * @param drivingMode 驾驶模式（Auto/EAP/NOA/NOO），显示在驾驶卡右上角
 * @param laneGeometry 车道宽度（7000 modelV2 四线差分），显示在驾驶卡自车正下方
 * @param deviceIp 搜索/发现到的设备 IP（用于驾驶卡连接徽标）
 * @param connection 设备在线状态（来自 7000 数据链路）
 * @param onConnectionClick 点连接状态：查看车辆数据与导航通道状态
 * @param amap 高德导航显示模型（原导航页的导航总览 / 灯组 / 巡航道路 / 详细面板都取自它）
 * @param vehicle 7000 车端显示快照：导航总览的回退数据源 + 导航对照卡
 * @param delivery 7714 导航下发状态，透传给导航对照卡
 * @param routeReady 路线任务是否就绪；未就绪时导航对照会撤下旧动作
 */
@Composable
internal fun RealTimePage(
    host: String?,
    snapshot: DashboardSnapshot? = null,
    drivingMode: DrivingMode? = null,
    bydPreview: com.jixiexiaoge.drivingassist.bydprobe.BydRoadPreview? = null,
    laneGeometry: LaneGeometry? = null,
    /**
     * 车端 ATC 状态原文（7000 `carState.atcType`），显示在驾驶卡顶部中间。
     * null / `none` 时该位置保持空白，不做占位。
     */
    atcType: String? = null,
    /** ATC 距转弯点的米数（7000 `carState.xDistToTurn`），与 [atcType] 同行显示。 */
    atcDistanceM: Int? = null,
    /**
     * 车端 `AutoTurnControl` 当前档位（0 关 / 1 只提示 / 2 变道+控速 / 3 只控速），
     * 显示成驾驶卡右上角的圆牌；null = 还没读到。
     */
    atcMode: Int? = null,
    /** 短按 ATC 圆牌 → 写 2。null = 圆牌不可点（车机没连时） */
    onAtcModeClick: (() -> Unit)? = null,
    /** 长按 ATC 圆牌 → 写 3。null = 不支持长按 */
    onAtcModeLongPress: (() -> Unit)? = null,
    deviceIp: String? = host,
    connection: CommaConnectionDisplay = CommaConnectionDisplay.Disconnected,
    onConnectionClick: (() -> Unit)? = null,
    // ── 原「导航」页并入的数据（7.9.44）──
    amap: AmapNavigationDisplay? = null,
    vehicle: CarrotDisplaySnapshot? = null,
    delivery: NaviDeliverySnapshot = NaviDeliverySnapshot(),
    routeReady: Boolean = true,
    /** 「关于」入口：导航页删除后，原来点应用名打开关于的入口挪到本页最底部 */
    onAboutClick: () -> Unit = {},
    /** 左半屏内嵌浏览器在「没开高德 / 投屏未开启」时要跳去的投屏页（7.9.60） */
    onOpenProjection: () -> Unit = {},
    /**
     * 投屏视口（端口 + 画面比例）。默认读进程级 `ProjectionState`；
     * 抽成参数是为了让测试能注入「投屏服务在跑」的场景，
     * 验证「只开投屏、没开高德」时地图格也会出现（8.0.26）。
     */
    projection: MapProjectionViewport = rememberProjectionViewport(),
    /** 展开屏下方左侧复用的九宫格（与控制页同一套按钮和回调）；null = 不显示，测试调用点不用改 */
    controlGrid: (@Composable (Modifier, (() -> Unit)?) -> Unit)? = null,
    /**
     * 九宫格整块是否被隐藏（11.0.0：5 号格长按）。
     *
     * 隐藏的目的只有一个：**把屏幕完整让给地图**。所以这里不是把九宫格宽度压成 0，
     * 而是直接把 `controlGrid` 传成 null —— 横屏分栏的 `weight(1f)` 和竖屏的贴底行
     * 都会自动把空间还给地图，不需要在每个布局分支里各写一套「隐藏时怎么算尺寸」。
     */
    controlsHidden: Boolean = false,
    /** 5 号格长按：隐藏九宫格。 */
    onHideControls: () -> Unit = {},
    /** 右上角悬浮按钮：恢复九宫格。 */
    onShowControls: () -> Unit = {},
    /**
     * 内嵌地图浏览器临时指向的外部地址（车机 `http://<IP>:7000` 控制台）。
     *
     * 九宫格「巡航」格点按进入、长按恢复投屏（`MainActivityCore.mapBrowserExternalUrl`）。
     * 非空时地图卡片里的 WebView 直接加载它，本来只是换 URL，不重建 WebView。
     */
    mapExternalUrl: String? = null,
    /**
     * 地图卡片里内嵌的 Compose 面板（9.1.2）：4 号「预调」、7 号「实验」、8 号「投屏」点按进入、
     * 长按同一格恢复投屏。
     *
     * 与 [mapExternalUrl] 互斥，由 `MainActivityCore` 的三个入口方法保证。
     * 内嵌时 WebView **不从树上摘掉**（只把 alpha 压到 0）：摘掉要重新握手 8080 投屏流，
     * 长按恢复时会黑屏几秒。
     */
    mapPanel: MapCardPanel = MapCardPanel.NONE,
    /** 面板内容渲染；null = 不支持内嵌，卡片里只有地图 */
    mapPanelContent: (@Composable (MapCardPanel, Modifier) -> Unit)? = null,
    /** 面板右上角「×」：等价于长按进入它的那一格 */
    onCloseMapPanel: () -> Unit = {},
    /**
     * 点驾驶卡上的方向盘（9.3.0）：把控制页内嵌到地图卡片里，不整页跳转。
     * null 时退回旧行为（切到整页控制分区）。
     */
    onOpenControls: (() -> Unit)? = null,
    /** 长按方向盘：恢复 8080 投屏。null = 不支持长按 */
    onRestoreMapProjection: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
    /**
     * 极矮横屏（< 300dp 高，车机小屏/带鱼屏）：只留驾驶卡，地图与九宫格都让位给高度。
     *
     * 10.1.1 起这个判断被**收窄**了：以前是 `< 480.dp`，一口气把直板机横屏（360dp 高）
     * 也吞进来，结果横屏只剩一块 DashPilot 卡、左右各一大片空白。
     * 直板机横屏现在归 [landscapeSplit] 管，见下。
     */
    val hideInlineMedia = maxWidth > maxHeight && maxHeight < 300.dp

    /**
     * 横屏分栏（10.1.1，10.2.1 放宽门槛）：直板机横过来走「左地图 + 右九宫格」。
     *
     * 为什么不再复用 [hideInlineMedia]：那个布尔原来同时表达三件事——
     * 「是横屏」「藏地图」「藏九宫格」。横屏要显示地图了，三种语义必须拆开，
     * 否则改一处就会连带把别的分支带歪（`地图被缩成 0dp` 就是这么来的）。
     *
     * **门槛从 480dp 放宽到 600dp**：10.2.1 起直板机由 Activity 强制横屏，
     * 而 1080p 屏在低密度档（density 2.0）横屏高度是 540dp —— 按 480dp 判会漏进
     * 竖屏那套「顶部驾驶卡 + 下方地图」的布局，横屏下既浪费横向空间、
     * 又违背「默认不显示驾驶卡」的要求。折叠屏/平板横屏（短边 673dp 以上）
     * 仍然排除在外，它们的 `stacked` 布局本来就是对的。
     */
    val landscapeSplit = maxWidth > maxHeight && maxHeight < 600.dp
    // 横屏分栏要按页面宽度算右侧列宽。这里先存下来：进了 Column 之后
    // `maxWidth` 会被内层 BoxWithConstraints 的 receiver 遮蔽，直接取会编译不过。
    val pageWidthDp = maxWidth

    var mapFullscreen by rememberSaveable { mutableStateOf(false) }
    // 8.1.47：原来堆在地图下方的文字卡片搬到独立详情页，这里只记开/关
    var detailsOpen by rememberSaveable { mutableStateOf(false) }
    // 10.0：右上角导航模式角标 → 高德车道数据观察页（与 detailsOpen 同构的独立覆盖层）
    /*
     * 2026-11-27：删除了 `laneDataOpen` —— 它只服务于「高德车道数据」整页观察页
     * （`AmapLaneDataPage`），该页已按要求移除。
     * 车道数据的观测能力没丢：8088 引擎页的「车道匹配态」卡 + logcat 的
     * `hd_switch_lane` / `laneSymbols` 仍在，而且比那页更完整。
     */
    // 投屏服务在跑（本进程 ProjectionService 已绑屏并起了 HTTP 服务）→ 端口非空。
    // 这是一条**独立于高德导航**的链路：只要投屏开着，左格就该显示地图，
    // 不该再要求「高德广播新鲜」（原来只开投屏、没开高德时会一直停在
    // 「请启动高德地图车机版」的提示上，见 8.0.26）。
    val projectionRunning = projection.port != null

    val foldExpanded = minOf(maxWidth, maxHeight) >= 600.dp
    var floatingGrid by remember { mutableStateOf(false) }
    var floatingDashpilot by remember { mutableStateOf(false) }
    LaunchedEffect(foldExpanded) {
        floatingGrid = false
        floatingDashpilot = false
        if (foldExpanded) mapFullscreen = false
    }
    LaunchedEffect(mapPanel, mapExternalUrl) {
        if (mapPanel != MapCardPanel.NONE || mapExternalUrl != null) {
            floatingGrid = false
            floatingDashpilot = false
        }
    }
    val mapAvailable = foldExpanded || mapPaneVisible(amap != null, projection.port)
    val expanded = mapFullscreen && mapAvailable
    var mapBounds by remember { mutableStateOf(Rect.Zero) }
    // 10.1.4：竖屏不再滚动，中段就是地图格本身，viewport 直接取 mapBounds。
    var pageOrigin by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current
    val jetlink = rememberJetlinkStatus(host)
    // 分区切换作用域：老行为是点方向盘跳到整页控制页；9.3.0 起由外部传入
    // onOpenControls 改成「内嵌到地图卡片」，这里保留 fallback 给还没接的调用点。
    val sectionTabs = LocalSectionTabs.current
    val onEnterControls: (() -> Unit)? = onOpenControls ?: sectionTabs?.let { scope ->
        { scope.select(CONTROLS_SECTION) }
    }
    @Composable
    fun DrivingCard(
        cardModifier: Modifier = Modifier,
        fillHeight: Boolean = false,
        onOpenDetails: (() -> Unit)? = null,
        onGear: (() -> Unit)? = if (mapAvailable) ({ mapFullscreen = true }) else null,
        gearClickLabel: String? = null,
    ) {
        snapshot?.let {
            DriveViewCard(
                snapshot = it,
                modifier = cardModifier,
                fillHeight = fillHeight,
                onCarClick = onOpenDetails,
                drivingMode = drivingMode,
                bydBadge = bydPreview?.badge,
                laneGeometry = laneGeometry,
                atcType = atcType,
                atcDistanceM = atcDistanceM,
                atcMode = atcMode,
                onAtcModeClick = onAtcModeClick,
                onAtcModeLongPress = onAtcModeLongPress,
                onEnterControls = onEnterControls,
                onEnterControlsLongPress = onRestoreMapProjection,
                deviceBadge = DeviceBadgeInfo(deviceIp, connection),
                onConnectionClick = onConnectionClick,
                jetlink = jetlink,
                onGearClick = onGear,
                gearClickLabel = gearClickLabel,
            )
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().testTag("realtime-page").onGloballyPositioned {
        pageOrigin = it.positionInRoot()
    }) {
        val stacked = maxWidth / density.fontScale.coerceAtLeast(1f) < 600.dp
        val pageHeight = maxHeight
        val contentWidth = (maxWidth - 12.dp).coerceAtLeast(0.dp)
        /*
         * 直板机竖屏：DashPilot 驾驶卡固定贴在屏幕顶部（12.0.0-rc.10 恢复）。
         *
         * 10.2.8 把它改成「默认隐藏 → 长按调出浮层」，后来 5 号格按要求撤掉所有动作
         * （只显示当前模式）后，连浮层的入口也没了 —— 竖屏实际上再也看不到驾驶卡。
         * 用户要求恢复成「固定显示在顶部，并且可交互」：点自车 → 详情页、点车道角标 →
         * 车道数据页、方向盘 → 内嵌控制页（长按恢复投屏）、档位 → 地图全屏、
         * 设备角标 → 连接设置。这些都在 DrivingCard 里原样透传。
         *
         * 只作用于**直板机竖屏**：横屏走 LandscapeSplitLayout（左地图 + 右九宫格，
         * 高度本来就紧，不占这一行），展开屏由 ExpandedMediaLayout 自己把驾驶卡
         * 排在下半区，都不受影响。
         */
        val portraitDashpilot = stacked && !hideInlineMedia && snapshot != null
        /*
         * 隐藏九宫格时，在屏幕顶部让出一条给恢复按钮（11.0.1）。
         *
         * 为什么必须"让出空间"而不是简单地把按钮盖在地图上：
         * 地图是 AndroidView(WebView)，它是 Compose 视图树里的**子 View**，
         * 触摸分发会同时到 Compose 和它 —— 实测点恢复按钮会连带点中下面的
         * 腾讯地图搜索框（键盘弹出、地图跳搜索页）。给按钮 pointerInput 主动
         * consume 也挡不住（已试过），只有让 WebView 的矩形彻底避开按钮才干净。
         *
         * 竖屏顶部现在有驾驶卡，卡片也要一起下移同样的高度，否则恢复按钮会压在
         * 卡片右上角（那里正好是驾驶模式角标 / ATC 圆牌）。
         */
        val restoreBar = if (controlsHidden && controlGrid != null) 52.dp else 0.dp
        /*
         * 地图层还要不要再扣一次 restoreBar？
         *
         * 竖屏有固定驾驶卡时，卡片自己已经用 padding(top = restoreBar) 把这条件子让出来了，
         * 地图锚点本来就落在带子**下面**；这里再偏移一次会把 WebView 又往下推 52dp，
         * 卡片与画面之间凭空多一条空缝。所以只有「地图锚点直接贴页面顶部」的形态
         * （横屏分栏 / 极矮横屏）才需要地图层自己让位。
         */
        val mapRestoreInset = if (portraitDashpilot) 0.dp else restoreBar
        // 8.1.47：文字数据卡片搬去独立详情页，主页只剩「地图 + Dashpilot + 九宫格」。
        //
        // 10.1.4：竖屏直板机**不再滚动**。原实现把地图格放进 verticalScroll 的 Column 里、
        // 用 `Arrangement.CenterVertically` 居中，而地图格高度是按投屏画面比例反推的
        // （348dp 宽 16:9 只有 ~196dp），中间那块区域却有 ~450dp —— 多出来的高度上下均摊，
        // 表现就是「中间的窗口上下各一大片空白」。现在地图格改成 `weight(1f)` 吃满中段，
        // 上下与驾驶卡/九宫格紧贴。展开屏那条分支本来就由 ExpandedMediaLayout 自己算高度，
        // 不走滚动，所以这里不需要 scroll 状态了。
        Column(
            // 10.0：数据页打开时即使处于地图全屏态也要可见可点（覆盖层优先）
            Modifier.fillMaxSize().padding(6.dp).alpha(if (expanded) 0f else 1f)
                .then(if (expanded) Modifier.clearAndSetSemantics {}.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                        }
                    }
                } else Modifier),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (detailsOpen) {
                RealtimeDetailsPage(
                    amap = amap,
                    bydPreview = bydPreview,
                    vehicle = vehicle,
                    delivery = delivery,
                    routeReady = routeReady,
                    snapshot = snapshot,
                    onBack = { detailsOpen = false },
                    onAboutClick = onAboutClick,
                    modifier = Modifier.fillMaxSize().testTag("realtime-details-page"),
                )
            } else {
                // 竖屏直板机：九宫格**移出滚动区**、钉在页面最底部。
                //
                // 原来它排在滚动 Column 里紧跟着地图锚点，而地图锚点高度由投屏画面比例反推
                // （16:9 / 4:3 / 竖屏投屏各不相同），所以一换投屏布局整块内容就上下窜；
                // 地图 + 九宫格总高又常常不足一屏，多出来的空间留在最后 —— 表现就是
                // 「切换地图模式后整体上移、屏幕底部一条空黑」。
                // 现在中间只留地图（weight 吃满剩余），九宫格固定高度贴底，位置与画面比例无关。
                // 隐藏九宫格时直接不提供 grid：横屏/竖屏两条分支都会把空间还给地图
                val grid: (@Composable (Modifier) -> Unit)? = if (controlsHidden) null
                    else controlGrid?.let { render -> { modifier -> render(modifier, null) } }
                val pinGridAtBottom = stacked && !hideInlineMedia && grid != null

                if (foldExpanded) {
                    Box(Modifier.weight(1f).fillMaxWidth().testTag("fold-map-anchor"))
                } else if (landscapeSplit) {
                    // 横屏直板机（10.1.1）：**不显示 DashPilot**，左边整块给地图投屏、
                    // 右边一列放九宫格。12.0.0-rc.8 起底部「详情/车道/控制/全屏」工具条整条移除。
                    LandscapeSplitLayout(
                        pageWidth = pageWidthDp,
                        showMap = mapAvailable,
                        mapAspect = projection.cardAspect,
                        grid = grid,
                        onMapBounds = { mapBounds = it },
                        // 浮层不再由这里传：10.2.8 起统一在地图层渲染，
                        // 横竖屏共用一套，避免两份实现行为不一致。
                    )
                } else {
                // 非横屏分栏：三种形态
                //   · hideInlineMedia（极矮横屏）：只留驾驶卡
                //   · stacked（直板机竖屏）：**驾驶卡固定贴顶** + 地图吃满中段 + 九宫格贴底
                //   · 其余（展开屏）：ExpandedMediaLayout 自己排版
                // 竖屏在 10.2.8 曾改成「默认隐藏、浮层调出」，12.0.0-rc.10 按用户要求
                // 恢复成固定贴顶（浮层入口在 5 号格改造后已经没有了）。
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    // 中段可用高度（已扣掉驾驶卡与底部九宫格）——只作日志/兜底参考，
                    // 10.1.4 起地图格直接 weight(1f) 吃满，不再按比例算完再居中。
                    @Suppress("UNUSED_VARIABLE")
                    val mediaLimit = maxHeight
                    if (hideInlineMedia) {
                        // 横屏矮屏：只留驾驶卡，地图与九宫格让位给高度
                        Column(
                            Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (snapshot != null) {
                                DrivingCard(
                                    Modifier.widthIn(
                                        max = (pageHeight - 64.dp).coerceAtLeast(100.dp) * DRIVE_VIEW_ASPECT,
                                    ),
                                )
                            }
                        }
                    } else if (stacked) {
                        // 竖屏直板机（10.1.4）：地图格**吃满中段**，上下与驾驶卡 / 九宫格紧贴。
                        //
                        // 旧实现按投屏画面比例算高（348dp 宽 16:9 只有 ~196dp），再在 ~450dp 的
                        // 中段里 CenterVertically 居中 → 上下各留一大片空白，正是「中间窗口上下空太多」。
                        // 现在改成 weight(1f)：窗口边界由布局决定，画面在窗口内部 contain
                        // （WebView 自己留边，不会被拉伸变形）。
                        Column(
                            Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            /*
                             * 直板机竖屏：DashPilot 驾驶卡固定贴顶（12.0.0-rc.10）。
                             *
                             * 不 fillHeight：让卡片按自己的 2.11:1 原比例算高度，
                             * 铺满宽度即可。九宫格隐藏时整行再下移 restoreBar，
                             * 把顶部那条 52dp 让给右上角的恢复按钮。
                             */
                            if (portraitDashpilot) {
                                DrivingCard(
                                    Modifier.fillMaxWidth().padding(top = restoreBar),
                                    onOpenDetails = { detailsOpen = true },
                                )
                            }
                            if (mapAvailable) {
                                Box(
                                    Modifier.fillMaxWidth()
                                        .weight(1f)
                                        .testTag("compact-map-anchor")
                                        .onGloballyPositioned {
                                            mapBounds = Rect(
                                                it.positionInRoot(),
                                                Size(it.size.width.toFloat(), it.size.height.toFloat()),
                                            )
                                        },
                                )
                            }
                            if (snapshot == null) {
                                // 没有看板数据时驾驶卡不渲染，这里保留页面导航入口。
                                LocalSectionTabs.current?.let { tabs ->
                                    Row(Modifier.fillMaxWidth()) { tabs.OnPage() }
                                }
                            }
                        }
                    } else {
                        // 展开屏：地图整宽等比在上，下方一行「左 Dashpilot / 右九宫格」
                        ExpandedMediaLayout(
                            showMap = mapAvailable,
                            mapAspect = projection.cardAspect,
                            contentWidth = contentWidth,
                            onMapBounds = { mapBounds = it },
                            controls = grid,
                            drivingCard = { cardModifier ->
                                DrivingCard(
                                    cardModifier,
                                    onOpenDetails = { detailsOpen = true },
                                )
                            },
                        )
                    }
                }
                // 竖屏直板机：九宫格钉在页面最底部（滚动区之外），
                // 位置只由页面高度决定，与投屏画面比例 / 地图模式切换完全解耦。
                if (pinGridAtBottom && grid != null) {
                    Box(
                        Modifier.fillMaxWidth()
                            .height(compactControlsHeight(pageHeight))
                            .testTag("compact-controls-pane"),
                    ) {
                        grid(Modifier.fillMaxSize())
                    }
                }
                }
            }
        }

        if (mapAvailable) {
            // A stable parent avoids AndroidView/movable-content reparenting across subcompositions.
            val viewport = mapBounds
            val foldMapVisible = foldExpanded && !detailsOpen
            val mapPlacement = if (expanded || foldMapVisible) {
                Modifier.fillMaxSize()
                    .background(if (foldMapVisible) Color.Black else Surface900)
                    .testTag("map-fullscreen")
            } else if (detailsOpen) {
                // 详情页/车道数据页打开时把地图缩成 0 尺寸而不是从树上摘掉：WebView 不重建，
                // 回来立即有画面。
                //
                // 注意这里**不能**再带 `hideInlineMedia`（10.1.1 已去掉）：横屏分栏要显示地图，
                // 带上它会让左侧那块锚点底下永远是一个 0×0 的 WebView ——
                // 布局改了、看起来也占位了，但画面一片空白，排查时极容易被误判成「投屏没连上」。
                Modifier.size(0.dp).clearAndSetSemantics {}
            } else {
                Modifier.absoluteOffset {
                    IntOffset(
                        (viewport.left - pageOrigin.x).roundToInt(),
                        (viewport.top - pageOrigin.y).roundToInt() +
                            with(density) { mapRestoreInset.roundToPx() },
                    )
                }.size(
                    with(density) { viewport.width.toDp() },
                    (with(density) { viewport.height.toDp() } - mapRestoreInset).coerceAtLeast(0.dp),
                )
            }
            Box(mapPlacement.clipToBounds()) {
                val foldFitProjection = foldMapVisible &&
                    mapPanel == MapCardPanel.NONE && mapExternalUrl == null
                val inlineMap = if (foldFitProjection) {
                    Modifier.align(Alignment.Center).fillMaxWidth()
                        .aspectRatio(projection.cardAspect.takeIf { it.isFinite() && it > 0f } ?: 4f / 3f)
                } else if (expanded || foldMapVisible) Modifier.fillMaxSize() else Modifier.absoluteOffset {
                    IntOffset(
                        (mapBounds.left - viewport.left).roundToInt(),
                        (mapBounds.top - viewport.top).roundToInt(),
                    )
                }.size(
                    with(density) { mapBounds.width.toDp() },
                    (with(density) { mapBounds.height.toDp() } - mapRestoreInset).coerceAtLeast(0.dp),
                )
                // 内嵌面板激活时把 WebView 压成全透明：实例保留（不重建、不改尺寸，长按恢复零延迟），
                // 又不让它参与视觉和命中测试——避免点面板时点穿到下面还在跑的高德页面。
                val panelContent = mapPanelContent
                val panelVisible = mapPanel != MapCardPanel.NONE && panelContent != null &&
                    !hideInlineMedia && !detailsOpen
                // 横屏分栏同样要能弹内嵌面板（实验/预调/投屏/控制页都在里面）。
                // 以前这里没有 landscapeSplit 的概念，横屏点这几格是「点了没反应」——
                // 面板其实已经渲染，只是被 `!hideInlineMedia` 挡在门外。
                /*
                 * 13.24.3：原先这里有一段 `hideMapForDashpilot`（横屏时把投屏压成 alpha(0)
                 * 给 DashPilot 浮层让位）。悬浮卡与它的状态在 13.24.3 一并移除 ——
                 * 5 号格长按改为打开 `MapCardPanel.CARROT_MAP`，走面板体系与投屏天然互斥，
                 * 不再需要"同一块区域既放地图又放浮层"这种互相让位的编排。
                 * 竖屏那张固定贴顶的驾驶卡走 `portraitDashpilot`，不受影响。
                 */
                LocalMapBrowserPanel(
                    // 两个独立入口，任一成立就去连投屏服务（8.0.26）：
                    // ① 高德广播新鲜（导航中）；② 本机投屏服务已经在跑（只开了投屏模式）。
                    // 之前只认 ①，所以「开了投屏但没开高德导航」时永远停在启动提示上。
                    amapActive = amap?.state == AmapDisplayState.Fresh || projectionRunning,
                    onOpenProjection = onOpenProjection,
                    modifier = if (panelVisible) inlineMap.alpha(0f) else inlineMap,
                    serverPort = projection.port,
                    /*
                     * 10.6.0：卡片**恢复加载投屏画面**（`127.0.0.1:<serverPort>/?embedded=1`）。
                     *
                     * 10.5.3 曾把这里改成 `127.0.0.1:8888` 的实时数据页，用户反馈那不符合预期：
                     * 地图卡片就该显示地图。现在回到原本行为 —— 传 `mapExternalUrl`
                     * （常态为 null），让 [LocalMapBrowser] 自己拼
                     * `http://127.0.0.1:<实际端口>/?embedded=1`：
                     * - 端口统一 8080 后，两种模式的地址完全一致；
                     * - 返回的页面按模式不同（高德旧投屏页 / 腾讯独立页面），但都是**地图画面**，
                     *   不再是数据看板。
                     *
                     * 数据页仍可单独访问：高德模式 `http://手机IP:8888/`（本包探针），
                     * 腾讯模式用它自带的 8888（本包不接入、不改动）。
                     */
                    externalUrl = mapExternalUrl,
                    onRestore = onRestoreMapProjection ?: onCloseMapPanel,
                    clipCorners = !foldFitProjection,
                    // 面板打开时 WebView 必须不可聚焦，否则它会抢走面板里 TextField 的焦点，
                    // 导致手动 IP 等输入框输不进去（键盘弹不出来）
                    interactive = !panelVisible,
                )
                if (panelVisible && panelContent != null) {
                    /*
                     * 2026-11-29：外壳不再画"顶部居中半透明黑胶囊"。
                     *
                     * 那个胶囊与内嵌页自己的 `‹ 返回` 在同一水平线上打架，而且它浮在内容正上方、
                     * 遮住第一行内容，是"像调试工具"的主要来源。现在每个内嵌页都有自己的
                     * `AppPanelHeader`（左侧 `‹ 返回投屏`），外壳只负责底色与吃掉穿透点击。
                     * 返回键（BackHandler）仍然可用，长按九宫格恢复投屏也仍然可用。
                     */
                    MapCardPanelLayer(modifier = inlineMap) { contentModifier ->
                        panelContent(mapPanel, contentModifier)
                    }
                }
                /*
                 * 13.24.3：DashPilot 悬浮卡（tag `dashpilot-overlay`）整块移除。
                 *
                 * 它原本是横屏看驾驶卡的唯一途径，但代价是盖在 8080 投屏上挡操作、
                 * 且要让投屏压成全透明。5 号格长按现在打开 `MapCardPanel.CARROT_MAP`，
                 * 走内嵌面板体系（与投屏互斥、自带返回），不再需要这张浮层。
                 *
                 * 竖屏的固定驾驶卡（`portraitDashpilot`，见上方）**保留** —— 那是常驻形态，
                 * 与这个"浮起来又收起"的浮层是两回事。
                 */
            }
        }

        /*
         * 九宫格隐藏后的恢复入口（11.0.0）。
         *
         * 必须声明在**地图层之后**：地图是绝对定位的覆盖块，先声明的控件会被它压在下面
         * —— 视觉上可能还看得见，但点击全被地图吃掉（这正是「按钮点了没反应」的典型成因）。
         * 位置用根 Box 的 TopEnd（屏幕右上角），不跟地图矩形走：
         * 横屏分栏时地图可能只居中一条，跟着地图会飘到屏幕中间。
         */
        if (!foldExpanded && controlsHidden && controlGrid != null) {
            ControlsRestoreButton(
                onClick = onShowControls,
                // 居中落在 restoreBar 那条带子里（8dp 左右内缩），与 WebView 零重叠
                modifier = Modifier.align(Alignment.TopEnd).padding(end = 10.dp, top = 8.dp),
            )
        }
        if (foldExpanded && !detailsOpen) {
            Popup(alignment = Alignment.BottomEnd, properties = PopupProperties(focusable = false)) {
                FoldControlsButton(
                    onClick = { floatingDashpilot = false; floatingGrid = !floatingGrid },
                    onLongClick = { floatingGrid = false; floatingDashpilot = !floatingDashpilot },
                )
            }
            if (floatingGrid && controlGrid != null) {
                Popup(alignment = Alignment.Center, properties = PopupProperties(focusable = false)) {
                    Box(
                        Modifier.widthIn(max = 420.dp).fillMaxWidth(0.82f)
                            .height(300.dp).background(Surface900, RoundedCornerShape(16.dp))
                            .testTag("fold-floating-grid"),
                    ) {
                        controlGrid(Modifier.fillMaxSize(), { floatingGrid = false })
                    }
                }
            }
            if (floatingDashpilot && snapshot != null) {
                Popup(alignment = Alignment.TopEnd, properties = PopupProperties(focusable = false)) {
                    Box(
                        Modifier.padding(12.dp).width(pageWidthDp * (2f / 3f))
                            .testTag("fold-floating-dashpilot"),
                    ) {
                        DrivingCard(
                            Modifier.fillMaxWidth(),
                            onOpenDetails = { floatingDashpilot = false; detailsOpen = true },
                            onGear = { floatingDashpilot = false },
                            gearClickLabel = "关闭悬浮驾驶卡",
                        )
                    }
                }
            }
        }
    }
    BackHandler(enabled = expanded) { mapFullscreen = false }
    BackHandler(enabled = foldExpanded && (floatingGrid || floatingDashpilot)) {
        floatingGrid = false
        floatingDashpilot = false
    }
    // 详情页优先吃返回键：先回主页，再交给外层
    BackHandler(enabled = detailsOpen && !expanded) { detailsOpen = false }
    // 内嵌面板或 7000 网页外链也吃返回键，且优先级最高：后注册的 BackHandler 先响应。
    // 不加这条的话，用户在卡片内嵌页或 7000 控制台里按返回会直接退出 App。
    BackHandler(enabled = mapPanel != MapCardPanel.NONE || mapExternalUrl != null) { onCloseMapPanel() }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FoldControlsButton(onClick: () -> Unit, onLongClick: () -> Unit) {
    Box(
        Modifier.padding(12.dp).size(52.dp)
            .background(Color(0xE6102234), RoundedCornerShape(14.dp))
            .border(1.dp, Color(0x8867D4FF), RoundedCornerShape(14.dp))
            .combinedClickable(
                role = Role.Button,
                onClickLabel = "显示九宫格",
                onLongClickLabel = "显示驾驶卡",
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .testTag("fold-floating-button"),
        contentAlignment = Alignment.Center,
    ) { Text("▦", color = Color.White, fontSize = 23.sp) }
}

/**
 * 地图卡片里内嵌面板的统一外壳（9.1.2）。
 *
 * 只做三件事：不透明底、吃掉背景点击（防止点穿到下面那个全透明但仍在跑的 WebView）、
 * 中间偏上一枚「页名 · 长按怎么退出」+ × 的胶囊。
 *
 * 内容由各页面自己渲染（4/7/8 三个页**一行没改**直接复用），
 * 所以这里刻意不画标题栏、不加返回箭头——那会和各页自己的头部打架。
 *
 * 角标位置选 **顶部居中** 而不是右上角：右上角是各页放操作控件的地方
 * （「智能调速」的启用开关、「投屏」的帮助/会员），实测会被角标压住且点不到。
 * 顶部中间在三个页面里都是空白或副标题，遮住无副作用。
 *
 * 也刻意**不给内容加顶部 padding**：那会压缩滚动容器高度，实测「智能调速」
 * 打开后页头被滚出可视区。
 */
@Composable
private fun MapCardPanelLayer(
    modifier: Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    Box(
        modifier.background(AppColors.Bg)
            .testTag("map-card-panel")
            // 背景点击必须在这里被消费掉，否则会点穿到下面那个 alpha(0f)、但仍在跑的 WebView。
            //
            // 但**不能用 `Modifier.clickable`**：clickable 自带 focusable，点在 TextField
            // （AI 的 API Key、手动 IP）上时，它会在子级拿到焦点后立刻把焦点抢过去并自己聚焦，
            // 实测 `onFocusChanged` 打出 focus=true → 356ms 后 focus=false，键盘永远弹不出来。
            // `detectTapGestures` 只消费点击手势、不参与焦点系统，正好满足「吃掉点击但不抢焦点」。
            .pointerInput(Unit) {
                detectTapGestures(onTap = { /* 空白处点击什么都不做，只阻止穿透 */ })
            },
    ) {
        content(Modifier.fillMaxSize())
    }
}

/**
 * 横屏分栏布局（10.1.1）：**不显示 DashPilot**，左边地图、右边一列九宫格。
 *
 * 为什么把驾驶卡整个拿掉：横屏高度只有 360dp 左右，驾驶卡按 2.11 比例要占 165dp，
 * 再塞地图和九宫格三样都放不下。横屏的使用场景本来就是「开车时看地图 + 盲操按钮」，
 * 驾驶卡上的数字竖屏已经给过了。
 *
 * 12.0.0-rc.8：底部那条「详情 / 车道 / 控制 / 全屏」工具条已按用户要求整条移除——
 * 它在 348dp 的横屏里要吃掉 42dp（36 + 6 间距），而这几个入口在竖屏/展开屏都还有。
 * 空出来的高度不给格子平分（那会把格子拉成 75×111 的细长条），改为
 * 由 [landscapeGridHeight] 按格宽反推高度、整体垂直居中。
 *
 * 地图仍然只画锚点 Box，真正的 WebView 由外层 absoluteOffset 贴上去（和竖屏/展开屏同一套机制），
 * 不把 AndroidView 放进会重组的 Row，避免切横竖屏时 WebView 被重建。
 */
@Composable
private fun LandscapeSplitLayout(
    pageWidth: Dp,
    showMap: Boolean,
    mapAspect: Float,
    grid: (@Composable (Modifier) -> Unit)?,
    onMapBounds: (Rect) -> Unit,
) {
    Row(
        Modifier.fillMaxSize().testTag("landscape-split"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BoxWithConstraints(
            // clipToBounds 必须有：10.1.2 起地图高度铺满、宽度按比例反推，
            // 宽画面（左右双屏 1.33）会算出比左栏更宽的容器，不裁就会压到右边九宫格上。
            Modifier.weight(1f).fillMaxHeight().clipToBounds()
                .testTag("landscape-map-area"),
            contentAlignment = Alignment.Center,
        ) {
            if (showMap) {
                val (mapWidth, mapHeight) = landscapeMapSize(maxWidth, maxHeight, mapAspect)
                Box(
                    Modifier.width(mapWidth).height(mapHeight)
                        .testTag("landscape-map-anchor")
                        .onGloballyPositioned { onMapBounds(it.boundsInRoot()) },
                )
            }
        }
        if (grid != null) {
            Column(
                Modifier.width(landscapeControlsWidth(pageWidth)).fillMaxHeight(),
                // 九宫格按自身比例占高，不铺满整列；余量变成上下等距留白
                verticalArrangement = Arrangement.Center,
            ) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    grid(
                        Modifier.fillMaxWidth()
                            .height(landscapeGridHeight(maxWidth, maxHeight))
                            .testTag("landscape-controls-pane"),
                    )
                }
            }
        }
    }
}

/**
 * 九宫格隐藏后的悬浮恢复按钮（11.0.0）。
 *
 * 做得很小、半透明：隐藏九宫格的场景就是「想让屏幕只剩地图」，
 * 恢复入口不能反过来占掉一块视野。用 `▦` 这个字符而不是图标字体 ——
 * 项目没有引 material-icons-extended，为一个按钮加依赖不划算。
 *
 * 点击热区比视觉尺寸大（外层 padding）：开车时手指精度差，
 * 但按钮本身必须小，只能靠 padding 扩大命中范围。
 */
@Composable
private fun ControlsRestoreButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xCC0F172A))
            .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(12.dp))
            /*
             * 用 pointerInput 主动 consume，而不是 clickable：
             *
             * 实测（vivo 11.0.0 首版）点这个按钮会**同时点到底下的腾讯地图搜索框**，
             * 键盘被唤起、地图进搜索页 —— 因为地图是 AndroidView(WebView)，
             * 它与 Compose 内容在同一块视图树里，clickable 的「按下不消费」会让事件
             * 继续落到下面的 WebView。这里在 awaitFirstDown 就 consume，把事件钉死在按钮上。
             *
             * 顺带去掉 ripple 语义（本来也看不到，按钮很小、半透明）。
             */
            .pointerInput(onClick) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val up = waitForUpOrCancellation()
                    if (up != null) {
                        up.consume()
                        onClick()
                    }
                }
            }
            .semantics { contentDescription = "显示控制格" }
            .padding(horizontal = 11.dp, vertical = 9.dp)
            .testTag("controls-restore"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "▦",
            color = Color.White,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/**
 * 展开屏固定区（8.1.47）：
 * - 地图整宽等比在上，高度受 `可用高 − 控制行` 约束，一屏内不滚动
 * - 下方一行：**左侧 Dashpilot 驾驶卡、右侧九宫格**，行高用 `weight(1f)` 吃掉地图以外的
 *   全部高度（9.0.2 起页面底部不再留空条）；两块尺寸不变、垂直居中、上下边齐平
 *
 * 地图仍然只画锚点 Box，真正的 WebView 由外层用 absoluteOffset 贴到 [onMapBounds]，
 * 不把 AndroidView 放进会重组的 Column，避免全屏切换时 WebView 被重建。
 */
@Composable
private fun ExpandedMediaLayout(
    showMap: Boolean,
    mapAspect: Float,
    contentWidth: Dp,
    onMapBounds: (Rect) -> Unit,
    controls: (@Composable (Modifier) -> Unit)?,
    drivingCard: @Composable (Modifier) -> Unit,
) {
    val controlsHeight = expandedControlsHeight(contentWidth)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // 展开屏不滚动，这里能拿到确切可用高度：地图最多占「可用高 − 控制行 − 间距」，
        // 保证控制行一定放得下，页面四边不留空条。
        val mapHeightLimit = (maxHeight - controlsHeight - 6.dp).coerceAtLeast(120.dp)
        val (mapHeight, mapWidth) = expandedMapMetrics(contentWidth, mapAspect, mapHeightLimit)
    Column(
        Modifier.fillMaxSize().testTag("navi-map-row"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (showMap) {
            Box(
                Modifier.width(mapWidth).height(mapHeight)
                    .testTag("expanded-map-anchor")
                    .onGloballyPositioned { onMapBounds(it.boundsInRoot()) },
            )
        }
        // 9.0.2：控制行用 weight 吃掉「地图以外」的全部高度，页面底部不再留空条。
        // 两块**尺寸不变**（驾驶卡严格 2.11、九宫格 = 卡高，保持上下边齐平），
        // 只是整体在剩余高度里垂直居中，多出来的部分是同色背景。
        //
        // 9.9.3 试过改成「靠上」，想消掉地图与卡片之间那条缝 —— 实测更糟：
        // 多出来的 130dp 全堆到页面底部，看着像少画了一块。保持居中，让余量上下均摊。
        Row(
            Modifier.fillMaxWidth().weight(1f)
                .testTag("expanded-controls-row"),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier.weight(if (controls != null) EXPANDED_CARD_WEIGHT else 1f)
                    .fillMaxHeight()
                    .testTag("navi-driving-pane"),
                contentAlignment = Alignment.Center,
            ) { drivingCard(Modifier.fillMaxWidth()) }
            if (controls != null) {
                Box(
                    Modifier.weight(EXPANDED_CONTROLS_WEIGHT).fillMaxHeight()
                        .testTag("expanded-controls-pane"),
                    contentAlignment = Alignment.Center,
                ) {
                    controls(Modifier.fillMaxWidth().height(controlsHeight))
                }
            }
        }
    }
    }
}
