@file:Suppress("FunctionNaming", "MagicNumber", "TooManyFunctions", "LongMethod")

package com.jixiexiaoge.drivingassist.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jixiexiaoge.drivingassist.data.DrivingDisplay
import com.jixiexiaoge.drivingassist.data.DashboardRoad
import com.jixiexiaoge.drivingassist.data.DashboardRoadCurve
import com.jixiexiaoge.drivingassist.data.DashboardSnapshot
import com.jixiexiaoge.drivingassist.data.DeviceVitals
import com.jixiexiaoge.drivingassist.data.AtcMode
import com.jixiexiaoge.drivingassist.data.atcModeLabel
import com.jixiexiaoge.drivingassist.data.LaneGeometry
import com.jixiexiaoge.drivingassist.data.laneBand
import com.jixiexiaoge.drivingassist.data.window
import com.jixiexiaoge.drivingassist.data.CommaConnectionDisplay
import com.jixiexiaoge.drivingassist.navigation.DrivingMode
import com.jixiexiaoge.drivingassist.ui.utils.localized
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.min

/**
 * Dashpilot Vanilla 风格的原生驾驶卡；绘图独立实现。
 *
 * ## 为什么坐标是这些数字
 * preview.jpg 是 **2280×1080** 的实机截图（不是设计稿），所以所有版式参数都按
 * 「占卡片宽/高的比例」从截图像素直接量出来，再换算到 [DESIGN_W]×[DESIGN_H] 的设计网格上。
 * 原版 HTML 里的 CSS px 与截图对不上（`#speedUnit` 写 18px，实测是速度字的 39%），
 * 所以以像素测量为准，CSS 只用来理解元素层级与语义。
 *
 * | 元素 | preview 像素 | 换算后的设计值 |
 * |---|---|---|
 * | 速度数字 | x 224 / top 235 / 字高 154 | left 98 / top 103 / 字号 94 |
 * | km/h | left 530 / baseline 389 | left 232 / 字号 37 |
 * | 挡位块 | 168×73 @ (210,411) | 52×28 @ (182,224)（10.0.11 从 74×32 @ (334,351) 搬到方向盘右侧） |
 * | 方向盘 | 183×183 @ (210,596) | 80×80 @ (92,262) |
 * | 限速牌 | ⌀209 @ 右 106 / top 131 | ⌀92 / 右 47 / top 72（9.9.13 从 57 下移） |
 * | ATC 圆牌 | — | ⌀92 / 右 153 / top 72（限速牌左侧 14u，同排同尺寸；短按设 2、长按设 3） |
 * | 设备指标 | — | 右 47 / top 178，两枚 pill（CPU / MEM），限速牌下方 14u |
 * | 自车 | 174×184，底部 713 | 76×81，底部 0.660H |
 * | 车道带 | top 295 → bottom 790 | 0.273H → 0.731H |
 * | 灭点 | y≈101 | 0.0935H |
 * | 模式角标 | — | 右 47 / top 18（限速牌正上方，共用同一条右对齐线；只有字母） |
 * | 转向灯 | — | 居中 / top 18（10.0.11 从 24 提到顶线，与左右两角标平齐） |
 * | ATC 状态胶囊 | — | 左 47 / top 52（10.0.11 从顶部居中搬到 Jetlink 角标正下方） |
 * | 车道宽度 | — | 居中 +105（自车正下方，原「左盲区提示」文字的位置） |
 * | 车速字号 | — | 7.9.51 从 95 收到 82（占卡高从 20% 降到 17%），km/h 26→23，间距 34→30 |
 *
 * 数值直接消费独立 TTL 过滤后的 [DashboardSnapshot.driving]，不反解析本地化展示文本。
 * CAN 灯色/停止线和高德导航灯分别展示，不做跨源灯组关联。
 *
 * 7.9.41 起：卡上的高德红绿灯 pill 删除（灯色只由 CAN 停止线/立杆表达）。
 * 7.9.45 起：**卡左上角的分区按钮删除**——进控制页只点方向盘（见 [onEnterControls]），
 * 左上角让给场景本身，不再与右上角的 Auto 角标成对出现。
 * 7.9.46 起：**外框改成三态**——默认灰 / 横向控制蓝 / 纵向控制绿（见 [CardEdgeIdle] 一带），
 * 并删掉左下角的「CAN 红灯」pill（灯色只由场景里的停止线与立杆表达）。
 * 车道方向条只由投屏地图展示，驾驶卡不重复渲染。
 * 9.9.13 起：**卡右侧的高德红绿灯胶囊整颗移除**（灯色只由场景里的停止线/立杆表达），
 * 右侧只留定速 + 限速牌，并整体下移 15u，避免贴着卡顶。
 * 9.9.17 起：限速牌下方补两枚设备指标 pill（CPU 温度 / 内存占用百分比），
 * 数据来自 7000 `deviceState`，超过 80°C / 85% 变红。
 */
@Composable
internal fun DriveViewCard(
    snapshot: DashboardSnapshot,
    modifier: Modifier = Modifier,
    /** 驾驶模式（只读建议）：Auto / EAP / NOA / NOO，显示在卡片右上角 */
    drivingMode: DrivingMode? = null,
    bydBadge: String? = null,
    /** 车道宽度：`左 | 本 | 右`（米），显示在自车正下方（原盲区提示文字的位置） */
    laneGeometry: LaneGeometry? = null,
    /**
     * 点方向盘进入控制页（9.3.0 起：控制页内嵌到地图卡片，不再整页跳转）；
     * null 时方向盘只作指示、不可点。
     * 高德车道方向条不在驾驶卡重复显示：投屏地图已承载该信息。
     */
    onEnterControls: (() -> Unit)? = null,
    /** 长按方向盘：恢复 8080 地图投屏（等价于九宫格 4/7/8 号格的长按）。null = 不支持长按 */
    onEnterControlsLongPress: (() -> Unit)? = null,
    /** 右下角设备 IP / 7000 连接状态角标 */
    deviceBadge: DeviceBadgeInfo? = null,
    onConnectionClick: (() -> Unit)? = null,
    jetlink: com.jixiexiaoge.drivingassist.data.JetlinkStatus? = null,
    onGearClick: (() -> Unit)? = null,
    gearClickLabel: String? = null,
    /**
     * 8.1.47：纵向撑满父容器（展开屏控制行）。默认仍按 2.11 设计比例。
     * 画面与 HUD 仍按 2.11 比例居中绘制，多出来的高度是卡片同色留白，不拉伸。
     */
    fillHeight: Boolean = false,
    /** 8.1.47：点自车 → 打开「导航与车辆数据」详情页 */
    onCarClick: (() -> Unit)? = null,
    /**
     * 10.0：点右上角导航模式角标 → 打开独立的「高德车道数据」观察页。
     * 默认 null，其它调用点（纯看板 / 测试）行为完全不变。
     */
    /**
     * 车端 ATC（Auto Turn Control）状态原文，来自 7000 `carState.atcType`。
     *
     * 取值形如 `turn left prepare` / `atc left` / `turn left` / `fork right canceled`，
     * 由车端 `carrot_serv.py::update_auto_turn()` 按 TBT 距离分三段生成。
     * null / `none` / 空串时顶部中间保持空白（不占位、不显示 "--"）。
     */
    atcType: String? = null,
    /** 距该转弯点的米数（7000 `carState.xDistToTurn`），与 [atcType] 同行展示。 */
    atcDistanceM: Int? = null,
    /**
     * 车端 `AutoTurnControl` 当前档位（0 关 / 1 只提示 / 2 变道+控速 / 3 只控速）。
     *
     * 与 [atcType] 是两件事：`atcType` 是「此刻车正在做什么」，这里是「车被设成什么模式」。
     * null = 还没读到（车机没连 / 参数请求还没回来），圆牌显示 `?`。
     */
    atcMode: Int? = null,
    /** 短按 ATC 圆牌：把 `AutoTurnControl` 写成 2。null = 圆牌不可点 */
    onAtcModeClick: (() -> Unit)? = null,
    /** 长按 ATC 圆牌：写成 3。null = 不支持长按 */
    onAtcModeLongPress: (() -> Unit)? = null,
) {
    val driving = snapshot.driving
    val speed = driving.speedKph?.toInt()
    val gear = driving.gear.gearLetter()
    val steerDeg = driving.steeringDeg
    val cruise = driving.cruiseKph?.toInt()
    val suggested = driving.suggestedKph
    val limit = driving.adoptedLimitKph
    val braking = driving.brakeLights == true
    val leftBlind = driving.leftBlindspot == true
    val rightBlind = driving.rightBlindspot == true
    val curves = snapshot.road.curves
    val lamp = resolveLamp(snapshot.road.trafficLightState, null)
    val stopLineM = snapshot.road.stopLineM
    // 原版按挡位切 3D 相机；挡位未知时保持后视，避免画面无故跳动
    val camera = CameraView.of(driving.gear)
    // 外框：纵向 > 横向 > 默认灰；两者都为 null（未知）时也算未激活，不冒充开启
    val edgeColor = when {
        driving.longitudinalActive == true -> CardEdgeLongitudinal
        driving.lateralActive == true -> CardEdgeLateral
        else -> CardEdgeIdle
    }
    /*
     * 「等车」态（2026-11-29）。
     *
     * 没连车机时这张卡会画出一副**看起来像有数据**的画面：半透明道路、几根车道线、
     * 甚至一段来路不明的白色曲线（曲线点来自上一段路的残留），再加上两块空圆牌。
     * 那是"像调试原型"的主要来源 —— 用户分不清"没有数据"和"数据很怪"。
     *
     * 判据取保守的一侧：**未连接 + 车速/挡位/巡航全无**才进等车态。
     * 这样连接正常但偶尔掉一拍数据时不会闪成空白。
     */
    /*
     * 判据不能用"未连接"：设备角标在 `Searching`/`Waiting` 时 state 也是 0，
     * 而 7711 偶尔还能推来半帧数据，连接状态与"有没有可画的东西"不是一回事。
     * 直接看**有没有可显示的量**：车速 / 挡位 / 定速三者全无，且 CP 横纵都没接管，
     * 这张卡就没有任何真实信息可画 —— 此时画出来的道路与曲线只可能是残留。
     */
    /*
     * 注意这三项都可能是"看起来有值、其实是哨兵"：
     * - `gear` 是已经译过的字母，未知时是 `"-"` 而不是 null（7711 会给字符串 "unknown"）；
     * - `cruise` 在没设定时可能是 0f 而不是 null；
     * - `speed` 只有真没有才是 null。
     * 所以判据按"语义上有没有值"写，而不是按 `!= null` 写。
     */
    val awaitingLink = speed == null &&
        (gear == null || gear == "-") &&
        (cruise == null || cruise <= 0)

    BoxWithConstraints(
        modifier.fillMaxWidth()
            .then(if (fillHeight) Modifier.fillMaxHeight() else Modifier.aspectRatio(DRIVE_VIEW_ASPECT))
            .testTag("drive-view-card"),
    ) {
        // u = 1 个设计像素对应多少 dp（按宽度定标，画面比例不会变）
        val u = maxWidth.value / DESIGN_W
        Box(
            Modifier.fillMaxSize()
                .background(PageBg, RoundedCornerShape((14 * u).dp))
                .border(max(2f, 9 * u).dp, edgeColor, RoundedCornerShape((14 * u).dp))
                .clip(RoundedCornerShape((14 * u).dp)),
        ) {
        // 卡框撑满行高；内容按 2.11 设计比例垂直居中，多出的高度是同色留白
        Box(Modifier.fillMaxWidth().height((DESIGN_H * u).dp).align(Alignment.Center)) {
            Canvas(Modifier.fillMaxSize().testTag("drive-view-scene-${camera.kind.name.lowercase()}")) {
                if (!awaitingLink) {
                    drawLaneScene(snapshot.road, braking, camera, stopLineM, lamp, steerDeg)
                }
            }
            // 等车态：不摆空圆牌、不画残影，只给一句明确的说明
            if (awaitingLink) {
                AwaitingLinkHint(Modifier.align(Alignment.Center), u)
            }
            if (leftBlind || rightBlind) {
                val pulseTransition = rememberInfiniteTransition(label = "blindspotPulse")
                val blindAlpha by pulseTransition.animateFloat(
                    initialValue = 0.24f,
                    targetValue = 0.62f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 700),
                        repeatMode = RepeatMode.Reverse,
                    ),
                    label = "blindspotAlpha",
                )
                if (leftBlind) BlindWash(left = true, alpha = blindAlpha)
                if (rightBlind) BlindWash(left = false, alpha = blindAlpha)
            }
            // ── 自车正下方：三条车道宽度 `左 | 本 | 右` ──
            // 这里原来是「左 / 右盲区提示」文字的位置。盲区改由左右两侧的红色渐变条表达
            // （哪一侧亮就是哪一侧有车），腾出的位置给车道宽度，读数就在车尾下方、抬头即见。
            laneGeometry?.let {
                LaneWidthStrip(
                    geometry = it,
                    modifier = Modifier.align(Alignment.Center).offset(y = (105 * u).dp),
                    fontSize = scaled(20f, u, 8f),
                    unitFontSize = scaled(17f, u, 7f),
                    accent = LaneWidthAccent,
                    muted = Muted,
                )
            }
            // ── 左侧 HUD：车速面板贴近原 cluster 版位（左下），并使用原版 speed_bg 素材 ──
            SpeedBlock(speed, cruise, Modifier.offset(x = (18 * u).dp, y = (295 * u).dp), u)
            jetlink?.let {
                /*
                 * `scale` 传 `u / fontScale`，与 `scaled()` 同口径：
                 * JetlinkBadge 内部是 `(21 * scale).sp`，会被系统 fontScale **再放大一次**；
                 * 而卡片其它文字都已除回 fontScale。大字模式（≥1.3）下 badge 会比周围大 30%，
                 * 横向变宽、纵向吃掉下方 ATC 胶囊那 34u 间隙。
                 *
                 * 只改调用处、不动 JetlinkBadge 本体 —— 它还被别的地方复用。
                 */
                val badgeScale = u / LocalDensity.current.fontScale.coerceAtLeast(1f)
                JetlinkBadge(
                    it,
                    Modifier.align(Alignment.TopStart)
                        .offset(x = (SIDE_INSET * u).dp, y = (TOP_LINE * u).dp)
                        .widthIn(max = (DESIGN_W * u * 0.28f).dp),
                    badgeScale,
                )
            }
            // 挡位：10.0.11 从「中下 (334,351)」搬到方向盘右侧 (182,224)，
            // 与 80u 的方向盘垂直居中对齐；字号同时收小一档（22 → 18）。
            GearBadge(gear, Modifier.offset(x = (GEAR_X * u).dp, y = (GEAR_Y * u).dp), u, onGearClick, gearClickLabel)
            // 方向盘同时是「进入控制页」的入口（内嵌到地图卡片），长按恢复投屏
            SteeringWheel(steerDeg, driving.lateralActive == true,
                Modifier.offset(x = (92 * u).dp, y = (198 * u).dp), u,
                onEnterControls, onEnterControlsLongPress)
            // 8.1.47：点自车 → 「导航与车辆数据」详情页。
            // 自车画在卡高 49%~66%、水平居中，这里用一枚透明圆形热区盖住它；
            // 热区（x≈250~430）避开方向盘 92~172 与挡位 182~234，不会抢点击。
            //
            // 11.0.9：热区 180u→160u、中心 35u→25u。原下缘 125u 已经压到
            // 「车道宽度条」（Center + 105u）上，两者触摸区重叠；现在下缘正好 105u。
            if (onCarClick != null) {
                Box(
                    Modifier.align(Alignment.Center)
                        .offset(y = (CAR_HIT_CENTER_Y * u).dp)
                        .size((CAR_HIT_SIZE * u).dp)
                        .clip(CircleShape)
                        .clickable(onClick = onCarClick)
                        .testTag("drive-view-car"),
                )
            }

            // ── 右上：定速 + 限速牌（原版 #speedSignRow）──
            // 9.9.13：右侧红绿灯胶囊已移除，限速牌单独占右列，整体下移 15u（57 → 72），
            // 与上方的模式角标拉开一点距离，不再贴着卡顶。
            if (!driving.parked) SpeedSignRow(
                cruise = null,
                limit = limit,
                adasOn = driving.longitudinalActive == true,
                modifier = Modifier.align(Alignment.TopEnd)
                    .offset(x = (-SIDE_INSET * u).dp, y = (LIMIT_TOP * u).dp),
                u = u,
            )

            // ── 右上：ATC 档位圆牌（限速牌左侧、同一排）──
            // 复用限速牌那套「白底 + 粗环 + 中心数字」的道路标志元素，只是环色按档位变；
            // 位置**固定**在限速牌左边，不随限速牌有没有数据而横向跳动（开车时的点按目标不能动）。
            AtcModeSign(
                mode = atcMode,
                modifier = Modifier.align(Alignment.TopEnd)
                    .offset(x = (ATC_SIGN_X * u).dp, y = (ATC_TOP * u).dp),
                u = u,
                onClick = onAtcModeClick,
                onLongClick = onAtcModeLongPress,
            )

            // ── 右上：设备指标（限速牌下方 14u，与之共用右 47u 对齐线）──
            // 限速牌占 72~164u，两枚 pill 从 178u 起排到约 240u；
            // 上方模式角标在 18u、右下设备角标在卡底，均不重叠。
            val throttledVitals = rememberThrottled(
                value = snapshot.device,
                minIntervalMs = 1_000L,
            ) { prev, next ->
                (prev.cpuTempC == null) != (next.cpuTempC == null) ||
                    (prev.memoryUsagePercent == null) != (next.memoryUsagePercent == null)
            }
            DeviceVitalsRow(
                vitals = throttledVitals,
                modifier = Modifier.align(Alignment.TopEnd)
                    .offset(x = (-SIDE_INSET * u).dp, y = (VITALS_TOP * u).dp),
                u = u,
            )

            // ── 右上角：驾驶模式角标（Auto / EAP / NOA / NOO），在定速行上方一行 ──
            // 与限速牌右对齐（同为 47u 内缩），不压绿框、也不和定速/限速牌重叠。
            ModePill(
                drivingMode,
                Modifier.align(Alignment.TopEnd).offset(x = (-SIDE_INSET * u).dp, y = (TOP_LINE * u).dp),
                u,
                detail = bydBadge,
                onClick = onCarClick.takeIf { bydBadge != null },
            )

            // ── 顶部中间：转向灯（原版 #blinkerRow）──
            BlinkerRow(
                leftOn = driving.leftBlinker == true,
                rightOn = driving.rightBlinker == true,
                modifier = Modifier.align(Alignment.TopCenter)
                    .offset(y = (BLINKER_TOP * u).dp),
                u = u,
            )

            // ── 左上：ATC 转弯状态（Jetlink 角标正下方，左对齐 47u）──
            // 10.0.11 从「顶部居中」搬到左上：原来转向灯 / ATC 胶囊 / 驾驶员提示
            // 三层都压在中间，实车几乎看不到。现在左上角两行：车机状态 + 转弯状态。
            atcTypeLabel(atcType)?.let { label ->
                AtcPill(
                    label = label,
                    distanceM = atcDistanceM,
                    modifier = Modifier.align(Alignment.TopStart)
                        .offset(x = (ATC_PILL_X * u).dp, y = (ATC_PILL_TOP * u).dp),
                    u = u,
                )
            }

            // ── 左下：建议速度 / 制动 ──
            // 7.9.41 删掉了高德投屏「直行 12s」pill；7.9.46 又删掉「CAN 红灯」pill：
            // 灯色已经由场景里的停止线 + 立杆表达，卡上不再重复一条文字。
            Row(
                Modifier.align(Alignment.BottomStart).offset(x = (92 * u).dp, y = (-20 * u).dp),
                horizontalArrangement = Arrangement.spacedBy((22 * u).dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Footnote(suggested = suggested, braking = braking, u = u)
            }
            val throttledNoticeDriving = rememberThrottled(
                value = driving,
                minIntervalMs = 250L,
            ) { prev, next ->
                (prev.alert != null) != (next.alert != null) ||
                    prev.alert != next.alert ||
                    prev.laneChange?.state != next.laneChange?.state
            }
            DriverNotice(throttledNoticeDriving, Modifier.align(Alignment.TopCenter).offset(y = (130 * u).dp)
                .fillMaxWidth(0.4f), u)

            // ── 右下角：设备连接状态 ──
            deviceBadge?.let {
                DeviceBadge(
                    it,
                    Modifier.align(Alignment.BottomEnd)
                        .offset(x = (-SIDE_INSET * u).dp, y = (BOTTOM_INSET * u).dp),
                    u,
                    onConnectionClick,
                )
            }
        }

        }
    }
}

/**
 * 驾驶卡右下角状态角标的数据，只保留设备 IP 与 7000 连接状态。
 */
internal data class DeviceBadgeInfo(
    val deviceIp: String?,
    val connection: CommaConnectionDisplay,
)

/** 高德投屏红绿灯（状态码与 CarrotManFields.trafficLightState 一致：1 红 / 2 绿 / 3 左转绿） */
internal data class TrafficHint(val state: Int, val remainSec: Int, val direction: Int)

/**
 * 路口灯色的统一表示。
 *
 * 两个来源语义不同，必须分开映射，不能共用同一套数字：
 * - 车端 7711（Tesla `DAS_road.trafficLightColor`，dashpilot `TL_COLOR_MAP`）：**1 红 / 2 绿 / 3 黄**
 * - 高德投屏广播（[TrafficHint.state]）：**1 红 / 2 绿 / 3 左转绿**
 *
 * 仅转换编码；调用方必须将 CAN 和导航分开绘制，不借用另一来源的秒数或距离。
 */
internal enum class TrafficLamp { NONE, RED, GREEN, YELLOW }

internal fun resolveLamp(worldState: Int, hint: TrafficHint?): TrafficLamp = when {
    worldState == 1 -> TrafficLamp.RED
    worldState == 2 -> TrafficLamp.GREEN
    worldState == 3 -> TrafficLamp.YELLOW
    hint?.state == 1 -> TrafficLamp.RED
    hint != null && hint.state in 2..3 -> TrafficLamp.GREEN
    else -> TrafficLamp.NONE
}

// ---------------------------------------------------------------------------
// 设计网格：preview.jpg 2280×1080 → 1000×474（等比，保证所有百分比与截图像素一致）
// ---------------------------------------------------------------------------

private const val DESIGN_W = 1000f
private const val DESIGN_H = 474f
internal const val DRIVE_VIEW_ASPECT = DESIGN_W / DESIGN_H

/** 灭点（占卡片高度），由车道带上下边反解：半宽 ∝ (y - 灭点) */
private const val Y_VP = 0.0935f
/** 相机到自车的距离（米），由「自车 0.6602H、50 米处 0.2731H」两点反解 */
private const val Z0 = 22.9f
/** yFrac - Y_VP = Y_K / (Z0 + 前向距离) */
private const val Y_K = 0.5713f * Z0
/** 每米对应像素（占卡片宽度）= A * yFrac - B */
private const val PXM_A = 0.0554f
private const val PXM_B = 0.00518f
private const val VIEW_RANGE_M = 50f
/** 自车所在位置的归一化 y（= yFrac(0)），作为 [CameraView.zoom] 的缩放锚点 */
private const val EGO_BOTTOM = 0.6648f


/*
 * 2026-11-29：0x05080B → 0x0F1726。
 *
 * 原来这块几乎纯黑，旁边九宫格是 #172334 —— 同一屏两块"黑得不一样"的材质，
 * 中间那条分界线就显得像拼上去的。抬一档后与卡片体系同一个家族，
 * 仍远暗于车道线（纯白），对比度不受影响。
 */
private val PageBg = Color(0xFF0F1726)
private val Ink = Color(0xFFEEF2F7)
private val Muted = Color(0xFF96A0AC)
private val GearBg = Color(0xFF12171D)
private val WheelTint = Color(0xFF768A9E)
private val CarBody = Color(0xFF2059B3)
private val CarBodyLight = Color(0xFF2E77D0)
/** 车道带填充色。 */
private val LaneGreen = Color(0xFF6BDF97)
private val LaneLine = Color(0xFFE8EEF6)
/** 最外侧两条线是路缘（curb），用褐色和中间的车道线区分开 */
private val CurbBrown = Color(0xFF8C5A3C)
/** 模型预测路径：原色偏青，线宽是普通线的 6 倍（7.9.41 用户要求「加粗到看着舒服」） */
private val PredictedPath = Color(0xFF3E8FA0)
private const val PREDICTED_PATH = "模型预测路径"
private const val PREDICTED_PATH_WIDTH = 6f
private val LimitRed = Color(0xFFE8112D)
/**
 * 外框三态（7.9.46）：
 * - 默认 **灰**：没有任何控制激活
 * - **横向**控制开启 → 蓝
 * - **纵向**控制开启 → 绿（与原版 `showBorder` 的 #5cbd68 一致）
 *
 * 两者同时开启时取绿：纵向（ACC/定速）代表车在主动跟车，比横向更该被一眼看到。
 */
private val CardEdgeIdle = Color(0xFFAEB6C2)
private val CardEdgeLateral = Color(0xFF2F6FEB)
private val CardEdgeLongitudinal = Color(0xFF5BBD68)
private val BlindRed = Color(0xFFFF3B30)
private val BlindAmber = Color(0xFFFF9628)
private val AccActive = Color(0xFF5CBD68)
private val AccIdle = Color(0xFFD3D3D3)
/** 驾驶模式角标色：深色驾驶场景上的高对比色。 */
private val ModeEap = Color(0xFF2563EB)
private val ModeNoa = Color(0xFF7C3AED)
private val ModeNoo = Color(0xFFEA580C)
/** 深色背景上的车道宽度强调色。 */
private val LaneWidthAccent = Color(0xFF22D3EE)
/** 设备指标超温 / 超内存时的告警色（比限速牌红圈更亮，深底上才看得清） */
private val VitalsHot = Color(0xFFFF5A4E)

// ATC 档位圆牌的环色。圆牌是**白底**（沿用限速牌），所以这里不能用卡上的亮色，
// 一律取深一档的同色系，白底上才有足够对比。
// 10.0.11：2 = 绿、3 = 蓝（用户口径）；0/1 保留中性灰与琥珀，方便区分「没设过」和「只提示」
/** 未读到数据时的圆牌：暗底 / 灰环 / 灰字，三件套一起降下来 */
private val SignEmptyBg = Color(0xFF1A2436)
private val SignEmptyRing = Color(0xFF2C3A50)
private val SignEmptyInk = Color(0xFF7D93AD)

private val AtcRingOff = Color(0xFF64748B)
private val AtcRingPrompt = Color(0xFFD97706)
private val AtcRingTurn = Color(0xFF16A34A)
private val AtcRingSpeed = Color(0xFF2563EB)

/**
 * 转向灯的原位（top，设计单位）。
 *
 * 10.0.11：从 24 提到 18，与左上 Jetlink 角标、右上模式角标**同一条顶线**。
 * 之前压在 24 且下方紧跟 ATC 胶囊，两块挤在中间那一小块，实车基本看不到。
 */
private const val BLINKER_TOP = 18f

/**
 * ATC 转弯状态胶囊的位置：左上角，**Jetlink 角标正下方**（左对齐 47u、top 52u）。
 *
 * 原来它占顶部居中（top 72），和转向灯、驾驶员提示三层叠在中间，实际很少能看到。
 * Jetlink 角标约 18~47u 高，52 起步留 5u 间隙，不会互相遮挡。
 */
/**
 * 卡片左右两端统一的水平内缩（设计单位）。
 *
 * 原来 `47u` 在 5 处各写一遍（左侧 Jetlink / ATC 胶囊、右侧限速牌 / 设备指标 /
 * 模式角标 / 设备角标），改动要同步 5 个地方，漏一个就错位。
 * 现在只在这里改，其余全部引用它。
 */
private const val SIDE_INSET = 47f

/** 道路标志牌直径（限速牌与 ATC 圆牌同尺寸，设计值 92u）。 */
private const val SIGN_DIAMETER = 92f

private const val ATC_PILL_X = SIDE_INSET

/**
 * 右列/顶部的纵向锚点（设计单位）。
 *
 * `TOP_LINE` 是模式角标与转向灯共用的顶线；`LIMIT_TOP` 是限速牌与 ATC 圆牌那一排；
 * `VITALS_TOP` 是设备指标（限速牌下方 14u）；`BOTTOM_INSET` 是右下设备角标的贴底量。
 * 这四个值原来散在 4 处匿名数字里，现在与 [SIDE_INSET] 一起构成右列的完整坐标系。
 */
private const val TOP_LINE = 18f
private const val LIMIT_TOP = 72f
private const val VITALS_TOP = 178f
private const val BOTTOM_INSET = -20f

/** 自车点击热区：直径与中心偏移（设计单位）。下缘 = 25 + 160/2 = 105u，正好止于车道宽度条。 */
private const val CAR_HIT_SIZE = 160f
private const val CAR_HIT_CENTER_Y = 25f
private const val ATC_PILL_TOP = 52f

/** 挡位块：方向盘 (92,198) 80u 见方，块放在它右侧 10u、垂直居中（中心 238u）。 */
private const val GEAR_X = 182f
/** 中心对齐方向盘中心 238u：238 - GEAR_H/2。高度一改这里跟着改。 */
private const val GEAR_Y = 221f

/**
 * 挡位块尺寸（设计单位）。
 *
 * 11.0.10：原来 52×28 / 字号 18，实测字形上下被切（固定高度小于行盒），
 * 用户反馈"文字放进去没显示全"。现在 58×34 / 字号 22 + 显式行高 26，
 * 行盒四周各留 4u，任何挡位字母（含 - 与 B/E/M）都完整可见。
 */
private const val GEAR_W = 58f
private const val GEAR_H = 34f

/**
 * ATC **档位圆牌**的 top（设计单位，右上角右列）。
 *
 * 与限速牌同排（72u），一是两者都按「道路标志」读，二是这一列从上到下是
 * 模式角标 18 → 圆牌 72 → 设备指标 178，互不重叠。
 */
private const val ATC_TOP = 72f

/**
 * ATC 档位圆牌左移量（设计单位，相对右边缘）。
 *
 * 右列对齐线是 [SIDE_INSET]，限速牌 ⌀[SIGN_DIAMETER] 占 47~139，再留 14u 间隙
 * → 圆牌右缘 153u。**由三个常量推导**，不再手写 -153：改了内缩或牌径，这里自动跟着变。
 */
private const val ATC_SIGN_X = -(SIDE_INSET + SIGN_DIAMETER + 14f)

internal fun String?.gearLetter(): String = when (this) {
    "park" -> "P"; "reverse" -> "R"; "neutral" -> "N"; "drive" -> "D"
    "sport" -> "S"; "low" -> "L"; "brake" -> "B"; "eco" -> "E"; "manumatic" -> "M"
    else -> "-"
}

/**
 * 按设计稿缩放字号，同时兜底可读下限（原版是给大屏做的，小屏要抬高次要文字）。
 *
 * ⚠️ `u` 是「1 设计像素 = 多少 dp」的比例，直接拿去当 `.sp` 会被系统 `fontScale`
 * **再放大一次**；而本卡片是 `aspectRatio` 固定高度、且刻意不裁剪，fontScale ≥ 1.3 时
 * 速度/挡位/限速牌就会互相压盖。这里预先除回 fontScale，让版式尺寸恒定
 * （代价是本卡不跟随系统字号 —— 它是图像式版式，版式优先于字号偏好）。
 */
@Composable
private fun scaled(designPx: Float, u: Float, floor: Float): TextUnit {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    return (max(designPx * u, floor) / fontScale).sp
}

// ---------------------------------------------------------------------------
// 左列覆盖层
// ---------------------------------------------------------------------------

@Composable
private fun SpeedBlock(speed: Int?, cruise: Int?, modifier: Modifier, u: Float) {
    val speedBackground = rememberDriveViewSpeedBackground()
    Box(
        modifier.width((304 * u).dp).height((114 * u).dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            if (speedBackground != null) {
                drawDriveViewTexture(speedBackground, 0f, 0f, size.width, size.height)
            } else {
                drawRoundRect(
                    Color(0xFF12171D),
                    Offset.Zero,
                    size,
                    CornerRadius(size.height * 0.13f),
                )
            }
        }
        Text(
            speed?.toString() ?: "-",
            Modifier.align(Alignment.CenterStart)
                .offset(x = (28 * u).dp)
                .testTag("drive-view-speed"),
            color = Ink,
            fontSize = scaled(78f, u, 30f),
            fontWeight = FontWeight.Medium,
            lineHeight = scaled(78f, u, 30f),
            maxLines = 1,
        )
        cruise?.takeIf { it > 0 }?.let {
            Text(
                it.toString(),
                Modifier.align(Alignment.CenterEnd)
                    .offset(x = (-38 * u).dp, y = (-10 * u).dp)
                    .testTag("drive-view-acc"),
                color = AccActive,
                fontSize = scaled(40f, u, 14f),
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun GearBadge(gear: String, modifier: Modifier, u: Float, onClick: (() -> Unit)?, clickLabel: String?) {
    Box(
        modifier.widthIn(min = (GEAR_W * u).dp).height((GEAR_H * u).dp)
            .background(GearBg, RoundedCornerShape((6 * u).dp))
            // 10.0.11：GearBg(#12171D) 压在 PageBg(#05080B) 上几乎看不见，
            // 加一圈极淡描边把「这是一块可点的挡位」勾出来
            .border(max(0.5f, 1f * u).dp, Muted.copy(alpha = 0.30f), RoundedCornerShape((6 * u).dp))
            .testTag("drive-view-gear")
            .clickable(enabled = onClick != null,
                onClickLabel = clickLabel ?: localized("全屏地图", "Full-screen map")) { onClick?.invoke() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            gear,
            color = Ink,
            /*
             * 11.0.10：18 → 22，并给**显式行高**。
             *
             * 只放大字号不给行高时，默认行盒（约 1.2×字号）在固定高度的 Box 里
             * 上下都会被裁；显式 26u 行高 + 34u 容器保证字形永远完整。
             * 最小字号 7 → 10：小屏上原来会缩到几乎看不清。
             */
            fontSize = scaled(22f, u, 10f),
            lineHeight = scaled(26f, u, 12f),
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

/**
 * 方向盘：外圈 + 三幅 + 中心，按实际转向角旋转（原版 55px，实测 80 设计单位）。
 * ADAS 激活时给图标刷色。
 */
/**
 * 方向盘：角度随 [angleDeg] 旋转，横向激活时变绿。
 *
 * 它同时是**进入控制页的入口**（[onClick]，控制页内嵌到地图卡片）：
 * 触控区就是 80u 见方的整个圆（约 80dp，够指头点）；
 * 长按（[onLongClick]）恢复 8080 地图投屏，与九宫格 4/7/8 号格的长按语义一致。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SteeringWheel(
    angleDeg: Float?,
    adasOn: Boolean,
    modifier: Modifier,
    u: Float,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val tint = if (adasOn) AccActive else WheelTint
    val wheelModifier = if (onClick == null && onLongClick == null) {
        modifier.size((80 * u).dp).testTag("drive-view-wheel")
    } else {
        modifier.size((80 * u).dp)
            .clip(CircleShape)
            .combinedClickable(
                role = Role.Button,
                onClick = { onClick?.invoke() },
                onLongClick = onLongClick,
            )
            .semantics { contentDescription = localized("进入控制页", "Open controls") }
            .testTag("drive-view-wheel")
    }
    Canvas(wheelModifier) {
        val r = size.minDimension / 2f
        val stroke = size.minDimension * 0.10f
        rotate(angleDeg ?: 0f) {
            drawCircle(tint, radius = r - stroke / 2, style = Stroke(stroke))
            drawCircle(tint, radius = r * 0.20f, style = Stroke(stroke * 0.85f))
            // 三幅：左上、右上、正下
            drawLine(
                tint, Offset(center.x - r * 0.20f, center.y - r * 0.10f),
                Offset(center.x - r + stroke, center.y - r * 0.42f),
                strokeWidth = stroke, cap = StrokeCap.Round,
            )
            drawLine(
                tint, Offset(center.x + r * 0.20f, center.y - r * 0.10f),
                Offset(center.x + r - stroke, center.y - r * 0.42f),
                strokeWidth = stroke, cap = StrokeCap.Round,
            )
            drawLine(
                tint, Offset(center.x, center.y + r * 0.20f),
                Offset(center.x, center.y + r - stroke),
                strokeWidth = stroke, cap = StrokeCap.Round,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 右上：定速 + 限速牌
// ---------------------------------------------------------------------------

/**
 * 原版 `#speedSignRow`：`[ACC 定速(max)] [限速红圈]`，两者水平排列、垂直居中、间距 16。
 * 定速只在「行驶中且已设定」时出现，颜色随 ACC 激活状态变化（原版 `car.adasOn`）。
 */
@Composable
private fun SpeedSignRow(cruise: Int?, limit: Int?, adasOn: Boolean, modifier: Modifier, u: Float) {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy((20 * u).dp),
    ) {
        if (cruise != null && cruise > 0) {
            Row(Modifier.testTag("drive-view-acc")) {
                Text(
                    cruise.toString(),
                    Modifier.alignByBaseline(),
                    color = if (adasOn) AccActive else AccIdle,
                    fontSize = scaled(41f, u, 10f),
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                )
                Text(
                    localized("定速", "max"),
                    Modifier.padding(start = (6 * u).dp).alignByBaseline(),
                    color = (if (adasOn) AccActive else AccIdle).copy(alpha = 0.85f),
                    fontSize = scaled(15f, u, 7f),
                    maxLines = 1,
                )
            }
        }
        // 限速牌**始终画**：没数据时显示 "-"，与 ATC 圆牌组成固定的一对。
        // 以前 `limit == null` 就整块不画，现在右边多了一颗固定位置的 ATC 圆牌，
        // 限速牌一消失就会在它右侧留一个空洞，看起来像布局错位。
        // 用 "-" 占位和卡上 CPU/MEM 的 "--" 是同一套「没数据就说没数据」的约定。
        LimitSign(limit, u)
    }
}

/** 限速牌：白底红圈黑字，实测 ⌀209、环宽 26（设计值 ⌀92 / 环 11） */
@Composable
private fun LimitSign(limit: Int?, u: Float) {
    /*
     * 未读到限速时**不要**画成"白底红环" —— 那是"限速 60"的样式，
     * 用户扫一眼会以为真的有限速值。无数据就用暗底灰环，和"有数据"在亮度上直接分开。
     */
    val known = limit != null
    Box(
        Modifier.size((SIGN_DIAMETER * u).dp)
            .background(if (known) Ink else SignEmptyBg, CircleShape)
            .border((11 * u).dp, if (known) LimitRed else SignEmptyRing, CircleShape)
            .testTag("drive-view-limit"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            limit?.toString() ?: "–",
            color = if (known) Color.Black else SignEmptyInk,
            fontSize = scaled(if (known) 42f else 30f, u, 10f),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/**
 * 等车态占位（2026-11-29）。
 *
 * 只有一句说明 + 一个淡淡的底，不画任何图形：**"什么都不画"本身就是信息** ——
 * 之前那张半透明道路 + 残影曲线让人以为"有数据但很怪"，比空白更糟。
 */
@Composable
private fun AwaitingLinkHint(modifier: Modifier, u: Float) {
    Column(
        modifier
            .clip(RoundedCornerShape((10 * u).dp))
            .background(Color(0x55111827))
            .padding(horizontal = (18 * u).dp, vertical = (10 * u).dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy((4 * u).dp),
    ) {
        Text(
            "等待车机连接",
            color = Color(0xFFA6B5C8),
            fontSize = scaled(16f, u, 9f),
            fontWeight = FontWeight.Medium,
        )
        Text(
            "连上后这里显示车速 · 挡位 · 车道",
            color = Color(0xFF7D93AD),
            fontSize = scaled(12f, u, 8f),
        )
    }
}

/**
 * ATC 档位圆牌：**复用限速牌那套道路标志元素**（白底 / 粗环 / 中心数字）。
 *
 * 10.0.11 起：
 * - 圆里**只放数字**（2 / 3），去掉 "ATC" 小字 —— 40dp 的圆塞两行字只会都看不清，
 *   而这块牌子就在限速牌左边，位置本身已经说明了它是什么；
 * - 环色语义收敛成两档：**2 = 绿**（变道+控速，功能全开）、**3 = 蓝**（只控速）。
 *   0/1 仍用中性灰/琥珀，但用户只需要按出来的是 2 或 3。
 *
 * 交互（与九宫格一致的手势语义）：
 * - **短按** → 写 2（变道/转弯 + 控速）
 * - **长按** → 写 3（只控速）
 *
 * 改动是否生效见调用方：车端只在 `carrot_serv.__init__` 读这个参数，**必须重启才生效**，
 * 所以这里不做「已生效」的假象，只如实把写入的值显示出来。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AtcModeSign(
    mode: Int?,
    modifier: Modifier,
    u: Float,
    onClick: (() -> Unit)?,
    onLongClick: (() -> Unit)?,
) {
    val ring = atcModeRingColor(mode)
    val interactive = onClick != null || onLongClick != null
    val boxModifier = modifier
        .size((SIGN_DIAMETER * u).dp)
        .clip(CircleShape)
        .then(
            if (!interactive) {
                Modifier
            } else {
                Modifier.combinedClickable(
                    role = Role.Button,
                    onClickLabel = localized("设为变道加控速", "Set to turn and speed"),
                    onLongClickLabel = localized("设为只控速", "Set to speed only"),
                    onClick = { onClick?.invoke() },
                    onLongClick = onLongClick,
                ).semantics {
                    contentDescription = localized(
                        "自动转向变控速 当前 " + (mode?.toString() ?: "未知") +
                            "（" + atcModeLabel(mode) + "），点按设为 2，长按设为 3",
                        "Auto turn control " + (mode?.toString() ?: "unknown") +
                            ", tap for 2, hold for 3",
                    )
                }
            },
        )
        .testTag("drive-view-atc-mode")
    // 与限速牌同一条规则：没读到就不摆出"这是一块有效路牌"的样子
    val known = mode != null
    Box(
        boxModifier
            .background(if (known) Ink else SignEmptyBg, CircleShape)
            .border((11 * u).dp, if (known) ring else SignEmptyRing, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        // 只有数字：字号与限速牌一致（42），两块牌子并排时视觉重量相同
        Text(
            mode?.toString() ?: "–",
            color = if (known) Color.Black else SignEmptyInk,
            fontSize = scaled(if (known) 42f else 30f, u, 10f),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/** 档位 → 环色；未知（还没读到）与关闭共用中性灰，避免闪烁时颜色乱跳。 */
private fun atcModeRingColor(mode: Int?): Color = when (mode) {
    AtcMode.PROMPT -> AtcRingPrompt
    AtcMode.TURN -> AtcRingTurn
    AtcMode.SPEED_ONLY -> AtcRingSpeed
    else -> AtcRingOff
}

// ---------------------------------------------------------------------------
// 右上：设备指标（CPU 温度 / 内存占用）
// ---------------------------------------------------------------------------

/**
 * 两枚 pill 垂直码在限速牌下方。`deviceState` 缺帧或过期时显示 `--`，
 * 这样现场一眼能分清「车端没推数据」和「数值正常」。
 */
@Composable
private fun DeviceVitalsRow(vitals: DeviceVitals, modifier: Modifier, u: Float) {
    Column(
        modifier.testTag("drive-view-device-vitals"),
        verticalArrangement = Arrangement.spacedBy((7 * u).dp),
        horizontalAlignment = Alignment.End,
    ) {
        VitalsPill(
            label = "CPU",
            value = vitals.cpuTempC?.let { "${it.roundToInt()}°" } ?: "--",
            alert = vitals.cpuHot,
            tag = "drive-view-cpu-temp",
            u = u,
        )
        VitalsPill(
            label = "MEM",
            value = vitals.memoryUsagePercent?.let { "$it%" } ?: "--",
            alert = vitals.memoryHot,
            tag = "drive-view-memory",
            u = u,
        )
    }
}

/** 单枚指标：淡底 + 半透明描边 + 色点 + 文字，沿用卡内 ModePill 的视觉语言。 */
@Composable
private fun VitalsPill(label: String, value: String, alert: Boolean, tag: String, u: Float) {
    val color = if (alert) VitalsHot else LaneWidthAccent
    Row(
        Modifier
            .background(color.copy(alpha = if (alert) 0.20f else 0.10f), RoundedCornerShape(50))
            .border(
                max(1f, 1.5f * u).dp,
                color.copy(alpha = if (alert) 0.90f else 0.45f),
                RoundedCornerShape(50),
            )
            .padding(horizontal = (11 * u).dp, vertical = (4 * u).dp)
            .testTag(tag)
            .semantics { contentDescription = "$label $value" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy((6 * u).dp),
    ) {
        Box(Modifier.size((7 * u).dp).background(color, CircleShape))
        Text(
            "$label $value",
            color = color,
            fontSize = scaled(19f, u, 8f),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

// ---------------------------------------------------------------------------
// 右上角：驾驶模式角标
// ---------------------------------------------------------------------------

/**
 * 驾驶模式角标（**只读**，不可点击），放在驾驶卡右上角。
 *
 * 四个取值：`Auto`（还没识别出场景）/ `EAP`（高速，道路类型 0）/
 * `NOA`（高架快速路，类型 6）/ `NOO`（常规道路，类型 1-5、7-9）。
 * 形态沿用卡内 pill 语言（淡底 + 半透明描边 + 色点/图标 + 文字）。
 *
 * 模式只影响本机「推荐车道」的取法，不代表车端已进入该模式。
 */
@Composable
private fun ModePill(mode: DrivingMode?, modifier: Modifier, u: Float, detail: String?, onClick: (() -> Unit)?) {
    val label = when (mode) {
        DrivingMode.HIGHWAY_EAP -> "EAP"
        DrivingMode.ELEVATED_NOA -> "NOA"
        DrivingMode.REGULAR_NOO -> "NOO"
        null -> "Auto"
    }
    val color = when (mode) {
        DrivingMode.HIGHWAY_EAP -> ModeEap
        DrivingMode.ELEVATED_NOA -> ModeNoa
        DrivingMode.REGULAR_NOO -> ModeNoo
        null -> Muted
    }
    Row(
        modifier.then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .background(color.copy(alpha = 0.10f), RoundedCornerShape(50))
            .border(max(1f, 1.5f * u).dp, color.copy(alpha = 0.45f), RoundedCornerShape(50))
            .padding(horizontal = (11 * u).dp, vertical = (4 * u).dp)
            .testTag("drive-view-mode"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 10.0.11：去掉左侧的倍速图标，只留字母。图标和 "Auto/NOA" 表达的是同一件事，
        // 挤在一起反而让这个小角标变宽、贴近右侧圆牌。
        Text(
            if (detail == null) label else "$label · $detail ›",
            color = color,
            fontSize = scaled(if (detail == null) 21f else 18f, u, 8f),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

// ---------------------------------------------------------------------------
// 顶部转向灯 / 左下文本
// ---------------------------------------------------------------------------

@Composable
private fun BlinkerRow(leftOn: Boolean, rightOn: Boolean, modifier: Modifier, u: Float) {
    if (!leftOn && !rightOn) return
    val transition = rememberInfiniteTransition(label = "turn-signals")
    val phase by transition.animateFloat(
        initialValue = 1f, targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(500), RepeatMode.Reverse),
        label = "turn-phase",
    )
    Row(modifier, horizontalArrangement = Arrangement.spacedBy((23 * u).dp)) {
        BlinkerArrow(left = true, alpha = if (leftOn && phase >= 0.5f) 1f else 0f,
            tag = "drive-view-left-turn", u = u)
        BlinkerArrow(left = false, alpha = if (rightOn && phase >= 0.5f) 1f else 0f,
            tag = "drive-view-right-turn", u = u)
    }
}

/**
 * ATC 状态胶囊：`ATC 左转 · 准备 300 m`。
 *
 * 用 [LaneWidthAccent] 而不是告警红：ATC 是正常功能状态，不是异常；
 * 红色留给限速牌与盲区，避免"一切都在报警"的视觉噪音。
 */
@Composable
private fun AtcPill(label: String, distanceM: Int?, modifier: Modifier, u: Float) {
    Row(
        modifier
            .clip(RoundedCornerShape((9 * u).dp))
            .background(Color(0xCC0B1220))
            .border(
                max(1f, 1.4f * u).dp,
                LaneWidthAccent.copy(alpha = 0.85f),
                RoundedCornerShape((9 * u).dp),
            )
            .padding(horizontal = (11 * u).dp, vertical = (3 * u).dp)
            .testTag("drive-view-atc"),
        horizontalArrangement = Arrangement.spacedBy((7 * u).dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "ATC",
            color = LaneWidthAccent,
            fontSize = scaled(13f, u, 7f),
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
        Text(
            label,
            color = Ink,
            fontSize = scaled(14f, u, 8f),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        distanceM?.takeIf { it >= 0 }?.let {
            Text(
                formatAtcDistance(it),
                color = Muted,
                fontSize = scaled(13f, u, 7f),
                maxLines = 1,
            )
        }
    }
}

private fun formatAtcDistance(m: Int): String =
    if (m >= 1000) String.format(Locale.US, "%.1f km", m / 1000f) else "$m m"

/**
 * 车端 `atcType` → 一句人话；返回 null 表示不该显示。
 *
 * 车端原文来自 `carrot_serv.py::update_auto_turn()`：
 * - `turn left` / `turn right`：真正转弯阶段（`x_dist <= start_turn_dist`）
 * - `atc left` / `atc right`：变道阶段（`start_turn_dist < x_dist <= atc_start_dist`）
 * - `fork left` / `fork right`：分岔（无 atc 中间段）
 * - `straight`：环岛 / 匝道
 * - `none`：无有效导航转向
 *
 * 后缀 ` prepare`（还在预备距离外）与 ` canceled`（方向盘反打已取消）。
 * ⚠️ 车端是**无条件**给所有类型加 `prepare`，所以 `none prepare`、`straight prepare`
 * 这类"只是有个下一段"的状态也会出现；`none` 必须过滤，否则顶部会常驻一条无意义胶囊。
 */
internal fun atcTypeLabel(raw: String?): String? {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return null
    val canceled = text.endsWith(" canceled")
    val prepare = text.endsWith(" prepare")
    val base = text.removeSuffix(" canceled").removeSuffix(" prepare").trim()
    val name = when (base) {
        "turn left" -> localized("左转", "Left turn")
        "turn right" -> localized("右转", "Right turn")
        "atc left" -> localized("左变道", "Change left")
        "atc right" -> localized("右变道", "Change right")
        "fork left" -> localized("左分岔", "Fork left")
        "fork right" -> localized("右分岔", "Fork right")
        "straight" -> localized("直行", "Straight")
        else -> return null
    }
    val stage = when {
        canceled -> localized("已取消", "canceled")
        prepare -> localized("准备", "prepare")
        else -> localized("执行", "active")
    }
    return "$name · $stage"
}

@Composable
private fun BlinkerArrow(left: Boolean, alpha: Float, tag: String, u: Float) {
    val tint = AccActive
    Canvas(Modifier.size((39 * u).dp).testTag(tag)) {
        val w = this.size.width
        val h = this.size.height
        val path = Path()
        if (left) {
            path.moveTo(w * 0.10f, h * 0.5f)
            path.lineTo(w * 0.47f, h * 0.14f)
            path.lineTo(w * 0.47f, h * 0.35f)
            path.lineTo(w * 0.90f, h * 0.35f)
            path.lineTo(w * 0.90f, h * 0.65f)
            path.lineTo(w * 0.47f, h * 0.65f)
            path.lineTo(w * 0.47f, h * 0.86f)
        } else {
            path.moveTo(w * 0.90f, h * 0.5f)
            path.lineTo(w * 0.53f, h * 0.14f)
            path.lineTo(w * 0.53f, h * 0.35f)
            path.lineTo(w * 0.10f, h * 0.35f)
            path.lineTo(w * 0.10f, h * 0.65f)
            path.lineTo(w * 0.53f, h * 0.65f)
            path.lineTo(w * 0.53f, h * 0.86f)
        }
        path.close()
        drawPath(path, tint.copy(alpha = alpha))
    }
}

/** 原版 `#bottomLeft`：次要文本区（原版放里程），这里放「建议速度」 */
@Composable
private fun Footnote(suggested: Int?, braking: Boolean, u: Float) {
    Row(horizontalArrangement = Arrangement.spacedBy((14 * u).dp)) {
        if (suggested != null) Text(
            localized("建议 ", "Tgt ") + suggested + " km/h",
            Modifier.testTag("drive-view-suggested"),
            color = Muted,
            fontSize = scaled(18f, u, 7.5f),
            maxLines = 1,
        )
        if (braking) {
            Text(
                localized("制动", "Brake"),
                Modifier.testTag("drive-view-brake"),
                color = LimitRed,
                fontSize = scaled(18f, u, 7.5f),
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

/**
 * 驾驶卡右下角的设备状态角标。
 */
@Composable
private fun DeviceBadge(info: DeviceBadgeInfo, modifier: Modifier, u: Float, onClick: (() -> Unit)?) {
    val dot = info.connection.color()
    Column(
        modifier.testTag("drive-view-device")
            .clickable(enabled = onClick != null, onClick = { onClick?.invoke() }),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy((1 * u).dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy((7 * u).dp),
        ) {
            Box(
                Modifier.size((11 * u).dp).clip(CircleShape).background(dot),
            )
            Text(
                info.deviceIp ?: localized("未发现设备", "No device"),
                color = Muted,
                fontSize = scaled(18f, u, 8f),
                maxLines = 1,
                modifier = Modifier.testTag("drive-view-device-ip"),
            )
            Text(
                info.connection.localizedLabel(),
                color = Muted.copy(alpha = 0.72f),
                fontSize = scaled(17f, u, 8f),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun DriverNotice(driving: DrivingDisplay, modifier: Modifier, u: Float) {
    val alert = driving.alert
    val phase = driving.laneChange?.state
    val text = when {
        alert != null -> listOfNotNull(alert.first, alert.second).filter { it.isNotBlank() }.joinToString("\n")
            .ifBlank {
                if (alert.status == "critical") localized("车端严重告警", "Vehicle critical alert")
                else localized("车端请求提示", "Vehicle prompt")
            }
        phase in setOf("preLaneChange", "laneChangeStarting", "laneChangeFinishing") -> {
            val label = when (phase) {
                "preLaneChange" -> localized("准备变道", "Preparing lane change")
                "laneChangeStarting" -> localized("正在变道", "Changing lane")
                else -> localized("变道收尾", "Finishing lane change")
            }
            val side = when (driving.laneChange?.direction) {
                "left" -> localized("左", "Left")
                "right" -> localized("右", "Right")
                else -> ""
            }
            "$side $label"
        }
        driving.speedEvent != null ->
            localized("前方测速提醒", "Speed camera ahead") + " ${driving.speedEvent.distanceM}m"
        else -> return
    }
    /*
     * 两行上限 + 省略号。
     *
     * 文案本来就是「首行 + 次行」（alert.first / second），但可见宽度只有卡片的 40%，
     * 中文长告警会折成 3~4 行，向下压到自车与车道宽度条。
     * 限死两行：告警语义仍在（首行完整可见），版式不再被文案撑破。
     */
    Text(
        text, modifier.testTag("drive-view-notice"),
        color = if (alert != null) LimitRed else Muted,
        fontSize = scaled(21f, u, 10f),
        lineHeight = scaled(24f, u, 11f),
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}
/** 盲区：左右橙红脉冲渐变光晕，宽度占卡片 17%（仅盲区触发时动画） */
@Composable
private fun BoxScope.BlindWash(left: Boolean, alpha: Float) {
    val edgeGlow = BlindAmber.copy(alpha = alpha)
    val midGlow = BlindRed.copy(alpha = alpha * 0.65f)
    val colors = if (left) {
        listOf(edgeGlow, midGlow, Color.Transparent)
    } else {
        listOf(Color.Transparent, midGlow, edgeGlow)
    }
    Box(
        Modifier.fillMaxHeight().fillMaxWidth(0.17f)
            .align(if (left) Alignment.CenterStart else Alignment.CenterEnd)
            .background(Brush.horizontalGradient(colors))
            .testTag(if (left) "drive-view-blind-left" else "drive-view-blind-right"),
    )
}

@Composable
private fun <T> rememberThrottled(
    value: T,
    minIntervalMs: Long,
    immediateChange: (T, T) -> Boolean,
): T {
    var committed by remember { mutableStateOf(value) }
    var lastCommitMs by remember { mutableLongStateOf(0L) }
    val nowMs = System.nanoTime() / 1_000_000L
    if (value != committed &&
        (lastCommitMs == 0L || nowMs - lastCommitMs >= minIntervalMs || immediateChange(committed, value))
    ) {
        committed = value
        lastCommitMs = nowMs
    }
    return committed
}

// ---------------------------------------------------------------------------
// 车道（透视与 preview 实测一致：半宽 ∝ 距灭点距离）
// ---------------------------------------------------------------------------

/**
 * 相机视角 —— 原版 3D 场景按挡位切 `camera_view`：
 * `D` → back / 1.0、`P` → left_side / 0.9、`R` → top / 0.9、其它 → back / 0.9。
 *
 * 卡片是 2D 透视绘制，没有真正的 3D 相机，所以用同一套参数近似：
 * - [perspective] 1 = 原透视（后视），0 = 完全正交（俯视时车道线趋于平行）
 * - [vpY] 灭点高度占卡片比例（俯视抬高、侧视略降）
 * - [vpX] 灭点横向位置（侧视右移，车身因此偏左）
 * - [zoom] 视野倍率（<1 看得更远）
 */
private data class CameraView(
    val kind: DrivingCamera = DrivingCamera.REAR,
    val vpY: Float = Y_VP,
    val vpX: Float = 0.5f,
    val perspective: Float = 1f,
    val zoom: Float = 1f,
    /** 自车横向跟随灭点偏移（占卡片宽比例），否则车身会脱出车道 */
    val egoShiftX: Float = 0f,
    /** 自车下移量（占卡片高比例） */
    val egoDrop: Float = 0f,
    val egoScale: Float = 1f,
) {
    companion object {
        val BACK = CameraView()
        /** 俯视：灭点抬到 1/3 高、透视几乎取消、车身下移放大、车道铺到画面底 */
        val TOP = CameraView(
            kind = DrivingCamera.TOP,
            vpY = 0.30f, perspective = 0.12f, zoom = 0.9f,
            egoDrop = 0.245f, egoScale = 0.8f,
        )
        /** 左侧视：灭点右移一点、地平线略降，车身跟着右移保持居中 */
        val LEFT_SIDE = CameraView(
            kind = DrivingCamera.LEFT,
            vpY = Y_VP * 0.86f, vpX = 0.5f + 0.055f, perspective = 0.72f, zoom = 0.9f,
            egoShiftX = 0.055f,
        )

        /** 挡位 → 视角（原版 `gearMap`：1=P 2=R 3=N 4=D，这里直接用已译好的字母） */
        fun of(gear: String?): CameraView = when (drivingCamera(gear)) {
            DrivingCamera.LEFT -> LEFT_SIDE
            DrivingCamera.TOP -> TOP
            DrivingCamera.REAR -> if (gear == "drive") BACK else BACK.copy(zoom = 0.9f)
        }

    }
}

internal enum class DrivingCamera { REAR, LEFT, TOP }

internal fun drivingCamera(gear: String?): DrivingCamera = when (gear) {
    "park" -> DrivingCamera.LEFT
    "reverse" -> DrivingCamera.TOP
    else -> DrivingCamera.REAR
}

private class Projection(val w: Float, val h: Float, val view: CameraView = CameraView.BACK) {
    val cx = w * view.vpX

    /** 前向距离 → 归一化 y（原式是 `y - 灭点 ∝ 1/距离`，这就是地面平面透视的精确解） */
    fun yFrac(forwardM: Float): Float {
        val f = forwardM.coerceIn(-4f, 400f)
        val nonLinear = view.vpY + Y_K / (Z0 + f)
        // 正交近似：同样的起止点之间做线性插值，车道线于是保持等宽
        val linear = yFracAt0() + (f / VIEW_RANGE_M) * (yFracAt50() - yFracAt0())
        return nonLinear * view.perspective + linear * (1f - view.perspective)
    }

    /** 前向距离 → 屏幕 y；[zoom] < 1 时把近处压低、远处抬高，相当于相机后拉 */
    fun y(forwardM: Float): Float {
        val fraction = yFrac(forwardM)
        val anchored = EGO_BOTTOM + (fraction - EGO_BOTTOM) / view.zoom
        return h * anchored
    }

    /** 每米像素：透视下与「距灭点距离」成正比；正交近似下取中间尺度保持等宽 */
    fun pxPerM(forwardM: Float): Float {
        val perspectiveScale = PXM_A * yFrac(forwardM) - PXM_B
        val flatScale = PXM_A * ((yFracAt0() + yFracAt50()) / 2f) - PXM_B
        return w * (perspectiveScale * view.perspective + flatScale * (1f - view.perspective))
    }

    fun x(forwardM: Float, rightM: Float): Float = cx + rightM * pxPerM(forwardM)

    private fun yFracAt0() = view.vpY + Y_K / Z0

    private fun yFracAt50() = view.vpY + Y_K / (Z0 + VIEW_RANGE_M)
}

private fun DrawScope.drawLaneScene(
    road: DashboardRoad,
    braking: Boolean,
    view: CameraView,
    stopLineM: Float?,
    lamp: TrafficLamp,
    steeringDeg: Float?,
) {
    val proj = Projection(size.width, size.height, view)
    drawRoad(proj, road)
    drawStopLine(proj, stopLineM, lamp)
    drawSignalObject(proj, stopLineM, lamp)
    when (view.kind) {
        DrivingCamera.REAR -> drawEgoCar(braking, view)
        DrivingCamera.TOP -> drawTopCar(braking, view, steeringDeg)
        DrivingCamera.LEFT -> drawSideCar(braking, view, steeringDeg)
    }
}

/**
 * 停止线（原版 3D 场景的 `stop_line_dist`）。
 * 车端只在 `0 < dist < 127` 时给值，超过就不画——那是「超出感知范围」的哨兵。
 * 线的颜色跟灯色一致，让「红灯 + 停止线」在视觉上是一件事。
 */
private fun DrawScope.drawStopLine(proj: Projection, stopLineM: Float?, lamp: TrafficLamp) {
    if (stopLineM == null || stopLineM <= 0f || stopLineM >= 127f) return
    val y = proj.y(stopLineM)
    if (y < 0f || y > size.height) return
    val halfWidth = proj.pxPerM(stopLineM) * 2.2f
    val color = when (lamp) {
        TrafficLamp.RED -> LimitRed
        TrafficLamp.GREEN -> AccActive
        TrafficLamp.YELLOW -> Color(0xFFE8B21A)
        TrafficLamp.NONE -> Color(0xFFB9BEC3)
    }
    drawLine(
        color.copy(alpha = 0.9f),
        Offset(proj.cx - halfWidth, y),
        Offset(proj.cx + halfWidth, y),
        strokeWidth = max(3f, size.width * 0.0045f),
        cap = StrokeCap.Round,
    )
}

private fun DrawScope.drawSignalObject(proj: Projection, distance: Float?, lamp: TrafficLamp) {
    if (distance == null || lamp == TrafficLamp.NONE) return
    val x = proj.x(distance, -3f)
    val y = proj.y(distance)
    val unit = (proj.pxPerM(distance) * 0.35f).coerceIn(size.width * 0.005f, size.width * 0.012f)
    val color = when (lamp) {
        TrafficLamp.RED -> LimitRed
        TrafficLamp.GREEN -> AccActive
        TrafficLamp.YELLOW -> Color(0xFFE8B21A)
        TrafficLamp.NONE -> return
    }
    drawLine(Muted, Offset(x, y), Offset(x, y - unit * 7f), strokeWidth = unit * 0.4f)
    drawRoundRect(Ink, Offset(x - unit, y - unit * 10f), Size(unit * 2f, unit * 6f),
        CornerRadius(unit * 0.4f))
    listOf(TrafficLamp.RED, TrafficLamp.YELLOW, TrafficLamp.GREEN).forEachIndexed { index, state ->
        drawCircle(if (state == lamp) color else WheelTint, radius = unit * 0.65f,
            center = Offset(x, y - unit * (9f - index * 2f)))
    }
}

/*
 * 曲线合理性闸（2026-11-29）。
 *
 * 高德模式下 `DashboardRoad.curves` 与车端 CAN 的口径并不一致：偶尔会塞进一两条
 * 前向距离回退、或横向偏移明显超出车道范围的曲线。它们画出来就是画面左下角那条
 * 白色乱线 —— 看起来像"数据很脏"，其实只是我们照单全收。
 *
 * 判据取宽口径（前向单调不减、横向 ±30m、无 NaN），真实车道线全部落在范围内，
 * 只挡掉明显不可能是路面的点。
 */
private fun DashboardRoadCurve.isDrawable(): Boolean {
    if (points.size < 2) return false
    var last = Float.NEGATIVE_INFINITY
    for (p in points) {
        if (!p.forwardM.isFinite() || !p.rightM.isFinite()) return false
        if (p.forwardM < last - 0.5f) return false
        if (kotlin.math.abs(p.rightM) > 30f) return false
        last = p.forwardM
    }
    return true
}

private fun DrawScope.drawRoad(proj: Projection, road: DashboardRoad) {
    drawRoadBackdrop(proj)
    val curves = road.curves.filter { it.isDrawable() }
    val band = road.laneBand()
    if (band != null) drawLaneBand(proj, band.first, band.second)
    curves.filter { it.label !in LANE_LABELS }.forEach { curve ->
        // 模型预测路径：6 倍线宽（好认得多），其它辅助曲线保持原来的细线
        val predicted = curve.label == PREDICTED_PATH
        drawSolidCurve(
            curve, proj,
            if (predicted) PredictedPath.copy(alpha = 0.5f) else Muted.copy(alpha = 0.35f),
            widthScale = if (predicted) PREDICTED_PATH_WIDTH else 1f,
        )
    }
    curves.filter { it.label in LANE_LABELS }.forEach { curve ->
        val probability = curve.probability?.takeIf { it > 0f } ?: return@forEach
        val outer = curve.label == LEFT_OUTER || curve.label == RIGHT_OUTER
        val code = when (curve.label) {
            LEFT_INNER -> road.leftLineCode
            RIGHT_INNER -> road.rightLineCode
            else -> null
        }
        // 最外侧两条是**路缘**，用褐色区分于中间的车道线；内边界仍按线型着色
        val color = if (outer) CurbBrown.copy(alpha = probability * 0.95f)
        else laneColor(code).copy(alpha = probability)
        if (code != null && code % 10 == 0) drawDashed(curve, proj, color)
        else drawSolidCurve(curve, proj, color)
    }
}

private fun DrawScope.drawRoadBackdrop(proj: Projection) {
    val horizonY = proj.y(VIEW_RANGE_M)
    drawRect(
        brush = Brush.verticalGradient(
            0f to Color(0xFF05080B),
            1f to Color(0xFF12181F),
            startY = 0f,
            endY = horizonY,
        ),
        topLeft = Offset.Zero,
        size = Size(size.width, horizonY),
    )
    val road = Path().apply {
        moveTo(size.width * 0.32f, horizonY)
        lineTo(size.width * 0.68f, horizonY)
        lineTo(size.width, size.height)
        lineTo(0f, size.height)
        close()
    }
    drawPath(
        road,
        Brush.verticalGradient(
            0f to Color(0xFF2A333D),
            1f to Color(0xFF12171D),
            startY = horizonY,
            endY = size.height,
        ),
    )
    val edge = LaneLine.copy(alpha = 0.28f)
    drawLine(edge, Offset(size.width * 0.32f, horizonY), Offset(0f, size.height), size.width * 0.0025f)
    drawLine(edge, Offset(size.width * 0.68f, horizonY), Offset(size.width, size.height), size.width * 0.0025f)
}

private fun laneColor(code: Int?): Color = when (code?.div(10)) {
    2 -> Color(0xFFD3AD37)
    3 -> Color(0xFF4B9AC1)
    else -> LaneLine
}

private val LANE_LABELS = setOf(LEFT_OUTER, LEFT_INNER, RIGHT_INNER, RIGHT_OUTER)
private const val LEFT_OUTER = "左外侧线"
private const val LEFT_INNER = "左内边界"
private const val RIGHT_INNER = "右内边界"
private const val RIGHT_OUTER = "右外侧线"

/** Fill only the overlapping, noncrossing, high-confidence model boundaries. */
private fun DrawScope.drawLaneBand(
    proj: Projection,
    left: DashboardRoadCurve,
    right: DashboardRoadCurve,
) {
    val bottomY = proj.y(max(left.points.first().forwardM, right.points.first().forwardM))
    val path = Path()
    left.points.forEachIndexed { index, point ->
        val x = proj.x(point.forwardM, point.rightM)
        val y = proj.y(point.forwardM)
        if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    right.points.asReversed().forEach { point ->
        path.lineTo(proj.x(point.forwardM, point.rightM), proj.y(point.forwardM))
    }
    path.close()

    val topY = proj.y(min(left.points.last().forwardM, right.points.last().forwardM))
    drawPath(
        path,
        brush = Brush.verticalGradient(
            colors = listOf(LaneGreen.copy(alpha = 0.26f), LaneGreen.copy(alpha = 0.10f)),
            startY = bottomY,
            endY = topY,
        ),
    )
}

private fun DrawScope.drawSolidCurve(
    curve: DashboardRoadCurve,
    proj: Projection,
    color: Color,
    widthScale: Float = 1f,
) {
    val visible = curve.window() ?: return
    val path = Path()
    visible.points.forEachIndexed { index, point ->
        val x = proj.x(point.forwardM, point.rightM)
        val y = proj.y(point.forwardM)
        if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(
        path,
        color,
        style = Stroke(max(1f, size.width * 0.002f * widthScale), cap = StrokeCap.Round),
    )
}

/**
 * 车道线：**按世界坐标切段**，不是屏幕空间 dashPathEffect。
 * 这样近处的段更长更粗、远处自动变短变细，和原版 3D 渲染的观感一致。
 */
private fun DrawScope.drawDashed(
    curve: DashboardRoadCurve,
    proj: Projection,
    color: Color,
) {
    if (curve.points.size < 2) return
    val maxF = min(curve.points.last().forwardM, VIEW_RANGE_M)
    val minF = max(curve.points.first().forwardM, 0f)
    if (maxF <= minF) return

    var start: Offset? = null
    var end: Offset? = null
    var f = minF
    while (f <= maxF) {
        val phase = ((f % DASH_PERIOD_M) + DASH_PERIOD_M) % DASH_PERIOD_M
        if (phase < DASH_ON_M) {
            val offset = Offset(xAt(curve, proj, f), proj.y(f))
            if (start == null) start = offset
            end = offset
        } else if (start != null && end != null) {
            strokeSegment(start, end, proj, color)
            start = null
            end = null
        }
        f += DASH_STEP_M
    }
    if (start != null && end != null) strokeSegment(start, end, proj, color)
}

/**
 * 取前向 [f] 处车道线的屏幕 x。`f` 小于曲线起点时按「直线车道 x 与 (y-灭点) 成正比」外推，
 * 这样自车后方那一小段也能接上，不会在车尾处断掉。
 */
private fun xAt(curve: DashboardRoadCurve, proj: Projection, f: Float): Float {
    return proj.x(f, rightAt(curve, f))
}

/** 线宽按世界坐标 0.15 米换算，近处粗、远处细（原版 3D 线宽是等宽的） */
private fun DrawScope.strokeSegment(start: Offset, end: Offset, proj: Projection, color: Color) {
    val yFrac = ((start.y + end.y) / 2f) / proj.h
    val pxPerM = proj.w * (PXM_A * yFrac - PXM_B)
    val width = (pxPerM * 0.15f).coerceIn(proj.w * 0.0011f, proj.w * 0.0055f)
    drawLine(color, start, end, strokeWidth = width, cap = StrokeCap.Round)
}

/** 在曲线上插值取前向 [f] 处的横向偏移 */
private fun rightAt(curve: DashboardRoadCurve, f: Float): Float {
    val points = curve.points
    val bounded = f.coerceIn(points.first().forwardM, points.last().forwardM)
    val upper = points.indexOfFirst { it.forwardM >= bounded }.coerceAtLeast(1)
    val a = points[upper - 1]
    val b = points[upper]
    val fraction = (bounded - a.forwardM) / (b.forwardM - a.forwardM)
    return a.rightM + (b.rightM - a.rightM) * fraction
}

private const val DASH_ON_M = 1.3f
private const val DASH_GAP_M = 0.9f
private const val DASH_PERIOD_M = DASH_ON_M + DASH_GAP_M
private const val DASH_STEP_M = 0.4f

private fun DrawScope.drawTopCar(braking: Boolean, view: CameraView, steeringDeg: Float?) {
    val w = size.width * 0.063f
    val h = size.height * 0.23f
    val cx = size.width * (0.5f + view.egoShiftX)
    val bottom = size.height * (0.6602f + view.egoDrop)
    val top = bottom - h
    val turn = ((steeringDeg ?: 0f) / 12f).coerceIn(-30f, 30f)
    for (side in listOf(-1f, 1f)) {
        val x = cx + side * w * 0.49f
        rotate(turn, pivot = Offset(x, top + h * 0.23f)) {
            drawRoundRect(CarBody, Offset(x - w * 0.055f, top + h * 0.16f),
                Size(w * 0.11f, h * 0.16f), CornerRadius(w * 0.02f))
        }
        drawRoundRect(CarBody, Offset(x - w * 0.055f, top + h * 0.7f),
            Size(w * 0.11f, h * 0.16f), CornerRadius(w * 0.02f))
    }
    drawRoundRect(
        Brush.horizontalGradient(listOf(CarBody, CarBodyLight, CarBody), cx - w / 2f, cx + w / 2f),
        Offset(cx - w / 2f, top), Size(w, h), CornerRadius(w * 0.22f),
    )
    drawRoundRect(Color(0xFF87929A), Offset(cx - w * 0.37f, top + h * 0.26f),
        Size(w * 0.74f, h * 0.2f), CornerRadius(w * 0.06f))
    drawRoundRect(Color(0xFF333B42), Offset(cx - w * 0.34f, top + h * 0.49f),
        Size(w * 0.68f, h * 0.26f), CornerRadius(w * 0.06f))
    val tail = if (braking) LimitRed else Color(0xFF7A3A36)
    for (side in listOf(-1f, 1f)) {
        drawLine(tail, Offset(cx + side * w * 0.16f, bottom - h * 0.04f),
            Offset(cx + side * w * 0.41f, bottom - h * 0.04f), strokeWidth = h * 0.035f)
    }
}

private fun DrawScope.drawSideCar(braking: Boolean, view: CameraView, steeringDeg: Float?) {
    val w = size.width * 0.14f
    val h = size.height * 0.12f
    val cx = size.width * (0.5f + view.egoShiftX)
    val bottom = size.height * 0.66f
    val top = bottom - h
    val left = cx - w / 2f
    val body = Path().apply {
        moveTo(left, bottom - h * 0.18f)
        lineTo(left + w * 0.04f, top + h * 0.46f)
        lineTo(left + w * 0.2f, top + h * 0.4f)
        lineTo(left + w * 0.32f, top + h * 0.04f)
        quadraticTo(left + w * 0.5f, top - h * 0.08f, left + w * 0.67f, top + h * 0.09f)
        lineTo(left + w * 0.81f, top + h * 0.45f)
        lineTo(left + w, top + h * 0.57f)
        lineTo(left + w, bottom - h * 0.13f)
        close()
    }
    drawPath(body, Brush.verticalGradient(listOf(CarBodyLight, CarBody), top, bottom))
    val windows = Path().apply {
        moveTo(left + w * 0.25f, top + h * 0.42f)
        lineTo(left + w * 0.34f, top + h * 0.11f)
        lineTo(left + w * 0.64f, top + h * 0.15f)
        lineTo(left + w * 0.75f, top + h * 0.44f)
        close()
    }
    drawPath(windows, Color(0xFF89959C))
    drawLine(Ink, Offset(cx, top + h * 0.13f), Offset(cx, top + h * 0.44f), strokeWidth = w * 0.02f)
    for (fraction in listOf(0.2f, 0.8f)) {
        val center = Offset(left + w * fraction, bottom - h * 0.13f)
        drawCircle(Ink, h * 0.22f, center)
        drawCircle(LaneLine, h * 0.12f, center)
        if (fraction == 0.8f) rotate(((steeringDeg ?: 0f) / 12f).coerceIn(-30f, 30f), center) {
            drawLine(WheelTint, center - Offset(0f, h * 0.1f), center + Offset(0f, h * 0.1f),
                strokeWidth = h * 0.05f)
        }
    }
    drawLine(if (braking) LimitRed else Color(0xFF7A3A36),
        Offset(left + w * 0.025f, top + h * 0.55f), Offset(left + w * 0.07f, top + h * 0.55f),
        strokeWidth = h * 0.12f)
}

// ---------------------------------------------------------------------------
// 自车（原版是 Bevy 3D 渲染的 Tesla 尾部视角，这里按截图形状重画）
// ---------------------------------------------------------------------------

/**
 * 自车：按 preview 里那台 Tesla 的「略微俯视车尾」重画。
 *
 * 尺寸取自截图像素：车宽（含外后视镜）7.6% 卡片宽、车高 17.0% 卡片高，底部落在 0.660H。
 * 层次从下往上：地面投影 → 车身（五档横向渐变做体积）→ 车顶面 → 后风挡（含边条与反光）
 * → 尾箱折线 → 贯穿尾灯 → 牌照 → 后保险杠（含散热鳍与反光条）→ 外后视镜。
 * 7.9.41 重画：加了轮廓描边、玻璃反光、牌照槽与散热鳍。
 */
private fun DrawScope.drawEgoCar(braking: Boolean, view: CameraView = CameraView.BACK) {
    val cw = size.width * 0.0605f * view.egoScale
    val ch = size.height * 0.1704f * view.egoScale
    val cx = size.width * (0.5f + view.egoShiftX)
    val bottom = size.height * (0.6602f + view.egoDrop)
    val top = bottom - ch
    val rim = Color(0xFF15171A)
    val bodyDark = Color(0xFF23262A)
    val bodyMid = Color(0xFF34383D)
    val bodyLight = Color(0xFF4A5057)
    val glassTop = Color(0xFF808993)
    val glassBottom = Color(0xFF343941)
    val tail = if (braking) Color(0xFFF2564C) else Color(0xFF8E3A33)

    // 地面投影：外圈淡、内圈实，比单层椭圆更像真的影子
    drawOval(
        Color.Black.copy(alpha = 0.055f),
        Offset(cx - cw * 0.74f, bottom - ch * 0.075f), Size(cw * 1.48f, ch * 0.15f),
    )
    drawOval(
        Color.Black.copy(alpha = 0.10f),
        Offset(cx - cw * 0.52f, bottom - ch * 0.055f), Size(cw * 1.04f, ch * 0.105f),
    )

    // 车身：车顶窄 0.27，肩线在 0.16 高度就到位（0.50），侧面近乎垂直，尾端收到 0.43。
    // 肩线早到位是关键——慢慢鼓起来会像个面包车，先宽后直才像轿车/SUV 的尾部。
    val body = Path().apply {
        moveTo(cx - cw * 0.27f, top + ch * 0.028f)
        cubicTo(
            cx - cw * 0.43f, top + ch * 0.048f,
            cx - cw * 0.50f, top + ch * 0.115f,
            cx - cw * 0.50f, top + ch * 0.24f,
        )
        cubicTo(
            cx - cw * 0.505f, top + ch * 0.52f,
            cx - cw * 0.495f, top + ch * 0.78f,
            cx - cw * 0.43f, bottom,
        )
        lineTo(cx + cw * 0.43f, bottom)
        cubicTo(
            cx + cw * 0.495f, top + ch * 0.78f,
            cx + cw * 0.505f, top + ch * 0.52f,
            cx + cw * 0.50f, top + ch * 0.24f,
        )
        cubicTo(
            cx + cw * 0.50f, top + ch * 0.115f,
            cx + cw * 0.43f, top + ch * 0.048f,
            cx + cw * 0.27f, top + ch * 0.028f,
        )
        close()
    }
    drawPath(
        body,
        brush = Brush.horizontalGradient(
            listOf(bodyDark, bodyMid, bodyLight, bodyMid, bodyDark),
            startX = cx - cw * 0.5f, endX = cx + cw * 0.5f,
        ),
    )
    // 轮廓描边：将车形从深色场景中分离。
    drawPath(body, rim, style = Stroke(max(0.6f, cw * 0.016f)))


    // 车顶面（俯视看到的一小片）
    drawRoundRect(
        brush = Brush.verticalGradient(
            listOf(bodyLight, bodyMid),
            startY = top + ch * 0.02f, endY = top + ch * 0.12f,
        ),
        topLeft = Offset(cx - cw * 0.275f, top + ch * 0.02f),
        size = Size(cw * 0.55f, ch * 0.10f),
        cornerRadius = CornerRadius(cw * 0.15f),
    )

    // 后风挡：上窄下宽，玻璃比车身亮（反天空）
    val glass = Path().apply {
        moveTo(cx - cw * 0.235f, top + ch * 0.135f)
        quadraticTo(cx, top + ch * 0.115f, cx + cw * 0.235f, top + ch * 0.135f)
        quadraticTo(cx + cw * 0.33f, top + ch * 0.30f, cx + cw * 0.355f, top + ch * 0.50f)
        quadraticTo(cx, top + ch * 0.545f, cx - cw * 0.355f, top + ch * 0.50f)
        quadraticTo(cx - cw * 0.33f, top + ch * 0.30f, cx - cw * 0.235f, top + ch * 0.135f)
        close()
    }
    drawPath(
        glass,
        brush = Brush.verticalGradient(
            listOf(glassTop, glassBottom),
            startY = top + ch * 0.12f, endY = top + ch * 0.55f,
        ),
    )
    drawPath(glass, Color(0xFF1B1E22).copy(alpha = 0.75f), style = Stroke(max(0.5f, cw * 0.012f)))
    // 玻璃反光：左上角一道斜亮面
    drawPath(
        Path().apply {
            moveTo(cx - cw * 0.20f, top + ch * 0.155f)
            lineTo(cx - cw * 0.02f, top + ch * 0.145f)
            lineTo(cx - cw * 0.26f, top + ch * 0.40f)
            lineTo(cx - cw * 0.31f, top + ch * 0.40f)
            close()
        },
        Color.White.copy(alpha = 0.09f),
    )

    // 尾箱盖折线（一条横向钣金缝）
    drawLine(
        Color.Black.copy(alpha = 0.35f),
        Offset(cx - cw * 0.36f, top + ch * 0.555f),
        Offset(cx + cw * 0.36f, top + ch * 0.555f),
        strokeWidth = max(0.5f, cw * 0.012f),
    )

    // 贯穿式尾灯：左右两段，中间留车标
    val tailTop = top + ch * 0.60f
    val tailH = ch * 0.052f
    for (side in listOf(-1f, 1f)) {
        val x0 = if (side < 0) cx - cw * 0.46f else cx + cw * 0.10f
        val barWidth = cw * 0.36f
        drawRoundRect(tail, Offset(x0, tailTop), Size(barWidth, tailH), CornerRadius(tailH * 0.45f))
        drawRoundRect(
            (if (braking) Color(0xFFFFB3AE) else Color(0xFFC97A72))
                .copy(alpha = if (braking) 0.9f else 0.55f),
            Offset(x0 + barWidth * 0.06f, tailTop + tailH * 0.30f),
            Size(barWidth * 0.88f, tailH * 0.40f),
            CornerRadius(tailH * 0.2f),
        )
    }
    drawCircle(
        Color(0xFF9AA1A8).copy(alpha = 0.55f),
        radius = cw * 0.022f,
        center = Offset(cx, tailTop + tailH * 0.5f),
    )

    // 牌照：深色底槽 + 白牌
    drawRoundRect(
        Color(0xFF1A1D21),
        Offset(cx - cw * 0.19f, top + ch * 0.690f),
        Size(cw * 0.38f, ch * 0.095f),
        CornerRadius(cw * 0.015f),
    )
    drawRoundRect(
        Color(0xFFD9DEE3),
        Offset(cx - cw * 0.165f, top + ch * 0.703f),
        Size(cw * 0.33f, ch * 0.070f),
        CornerRadius(cw * 0.010f),
    )

    // 后保险杠：中间收窄的梯形，带下护板
    drawRoundRect(
        brush = Brush.verticalGradient(
            listOf(Color(0xFF3C4147), Color(0xFF202327)),
            startY = bottom - ch * 0.17f, endY = bottom,
        ),
        topLeft = Offset(cx - cw * 0.40f, bottom - ch * 0.17f),
        size = Size(cw * 0.80f, ch * 0.155f),
        cornerRadius = CornerRadius(cw * 0.055f),
    )
    // 下护板散热鳍
    for (index in 0..3) {
        val y = bottom - ch * 0.075f + index * ch * 0.016f
        drawLine(
            Color(0xFF121417).copy(alpha = 0.75f),
            Offset(cx - cw * 0.16f, y), Offset(cx + cw * 0.16f, y),
            strokeWidth = max(0.5f, ch * 0.006f),
        )
    }
    // 反光条
    val reflex = if (braking) Color(0xFFD2483E) else Color(0xFF7A3A34)
    for (side in listOf(-1f, 1f)) {
        drawRoundRect(
            reflex,
            Offset(if (side < 0) cx - cw * 0.37f else cx + cw * 0.29f, bottom - ch * 0.052f),
            Size(cw * 0.08f, ch * 0.020f),
            CornerRadius(cw * 0.009f),
        )
    }

    // 外后视镜：壳体 + 一点镜面
    for (side in listOf(-1f, 1f)) {
        val x = if (side < 0) cx - cw * 0.615f else cx + cw * 0.505f
        drawRoundRect(
            bodyMid,
            Offset(x, top + ch * 0.225f),
            Size(cw * 0.11f, ch * 0.055f),
            CornerRadius(cw * 0.032f),
        )
        drawRoundRect(
            Color(0xFF6C757D).copy(alpha = 0.5f),
            Offset(x + cw * 0.015f, top + ch * 0.238f),
            Size(cw * 0.075f, ch * 0.022f),
            CornerRadius(cw * 0.012f),
        )
    }
}
