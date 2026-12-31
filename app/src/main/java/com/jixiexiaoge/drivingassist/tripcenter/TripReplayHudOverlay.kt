@file:Suppress("MagicNumber")

package com.jixiexiaoge.drivingassist.tripcenter

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.roundToInt

private val CornerBg = Color(0xAD0B1220)
private val CornerBorder = Color(0x33FFFFFF)
private val HudText = Color(0xFFF8FAFC)
private val HudMuted = Color(0xFF94A3B8)
private val HudGreen = Color(0xFF22C55E)
private val HudBlue = Color(0xFF38BDF8)
private val HudAmber = Color(0xFFF59E0B)
private val HudRed = Color(0xFFEF4444)

/**
 * 回放画面的四角车辆状态叠层（2026-11-29）。
 *
 * ## 为什么是四角而不是顶部一条
 *
 * 中间是行车视野：车道线、前车、灯色全在那儿。任何压住中间的叠层都会让人
 * 看不到"当时到底看到了什么"，而回放 HUD 的意义恰恰是**对照画面看数据**。
 * 所以只占四个角，中央 100% 留空。
 *
 * ## 为什么整层不接手势
 *
 * 这一层铺满整个画面 Box，一旦挂 `clickable` 就会吃掉"点画面呼出/收起进度条"。
 * 这里只用 `clearAndSetSemantics` 报一个无障碍描述，**不声明任何点击语义**，
 * 触摸事件自然落到下面的 `PlayerView`。
 *
 * ## 下两角的避让
 *
 * PlayerView 的底部控制栏（进度条/时间）浮出时会盖住下两角，所以监听
 * `ControllerVisibilityListener`，显隐之间在 62dp ↔ 10dp 之间平滑过渡。
 */
@Composable
internal fun TripReplayCornerHud(
    sample: TripHudSample?,
    controllerVisible: Boolean,
    modifier: Modifier = Modifier,
) {
    if (sample == null) return

    val bottomInset by animateDpAsState(
        targetValue = if (controllerVisible) 62.dp else 10.dp,
        label = "hudBottomInset",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("trip-replay-corner-hud")
            .clearAndSetSemantics { contentDescription = "回放车辆状态叠层" },
    ) {
        TopStartSpeedCorner(sample, Modifier.align(Alignment.TopStart).padding(start = 10.dp, top = 10.dp))
        TopEndPilotCorner(sample, Modifier.align(Alignment.TopEnd).padding(end = 10.dp, top = 10.dp))
        BottomStartBlinkerCorner(
            sample,
            Modifier.align(Alignment.BottomStart).padding(start = 10.dp, bottom = bottomInset),
        )
        BottomEndPedalCorner(
            sample,
            Modifier.align(Alignment.BottomEnd).padding(end = 10.dp, bottom = bottomInset),
        )
    }
}

@Composable
private fun TopStartSpeedCorner(sample: TripHudSample, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(CornerBg)
            .border(1.dp, CornerBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val gearText = when {
                sample.gear == "D" && sample.gearStep != null -> "D${sample.gearStep}"
                sample.gear != null -> sample.gear
                else -> "—"
            }
            val gearColor = when (sample.gear) {
                "D", "S", "E" -> HudGreen
                "R" -> HudAmber
                else -> HudText
            }
            Box(
                Modifier
                    .clip(RoundedCornerShape(5.dp))
                    .background(gearColor.copy(alpha = 0.22f))
                    .border(1.dp, gearColor.copy(alpha = 0.65f), RoundedCornerShape(5.dp))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            ) {
                Text(
                    gearText,
                    color = gearColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            }
            if (sample.brakeHold) {
                Text(
                    "HOLD",
                    color = HudAmber,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Text(
                sample.cruiseKph?.let { "MAX ${it.roundToInt()}" } ?: "MAX --",
                color = if (sample.cruiseKph != null && sample.longActive) HudGreen else HudMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }

        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                sample.speedKph?.roundToInt()?.toString() ?: "--",
                color = HudText,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                "km/h",
                color = HudMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(bottom = 3.dp),
            )
            sample.aEgo?.let { accel ->
                Text(
                    String.format(Locale.US, "%+.1f m/s²", accel),
                    color = if (accel < -1.2f) HudAmber else HudMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(start = 4.dp, bottom = 3.dp),
                )
            }
        }
    }
}

@Composable
private fun TopEndPilotCorner(sample: TripHudSample, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.widthIn(max = 220.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(CornerBg)
                .border(1.dp, CornerBorder, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val (badge, badgeColor) = when {
                sample.pilotState == "overriding" -> "人工干预" to HudBlue
                sample.pilotState == "softDisabling" -> "即将退出" to HudRed
                sample.pilotState == "preEnabled" -> "预激活" to HudAmber
                sample.enabled && sample.active -> "CP 激活" to HudGreen
                sample.enabled -> "CP 待命" to HudAmber
                else -> "人工驾驶" to HudMuted
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(badgeColor))
                Text(badge, color = badgeColor, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                if (sample.experimentalMode) {
                    Text(
                        "EXP",
                        color = HudAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Text(
                    "横${if (sample.latActive) "✓" else "·"} 纵${if (sample.longActive) "✓" else "·"}",
                    color = HudMuted,
                    fontSize = 11.sp,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SteeringWheelMiniIcon(
                    angleDeg = sample.steeringAngleDeg ?: 0f,
                    tint = if (sample.latActive) HudGreen else HudText,
                )
                Text(
                    sample.steeringAngleDeg?.let { String.format(Locale.US, "%+.1f°", it) } ?: "--°",
                    color = HudText,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                if (sample.steeringPressed) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(HudAmber.copy(alpha = 0.22f))
                            .border(1.dp, HudAmber.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    ) {
                        Text("手扶", color = HudAmber, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // 告警优先于变道提示：同一时刻两者都有时，先看更危险的那条
        val banner = sample.alertText ?: sample.laneChangeText
        if (banner != null) {
            val accent = if (sample.alertText != null) HudAmber else HudBlue
            Box(
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(CornerBg)
                    .border(1.dp, accent.copy(alpha = 0.65f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(banner, color = accent, fontSize = 11.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun BottomStartBlinkerCorner(sample: TripHudSample, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(CornerBg)
            .border(1.dp, CornerBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BlinkerPill("◀ 左转", sample.leftBlinker)
            BlinkerPill("右转 ▶", sample.rightBlinker)
        }
        if (sample.leftBlindspot || sample.rightBlindspot) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (sample.leftBlindspot) {
                    // 打了灯 + 盲区有车 = 真要撞上，升级成红色；只亮灯不动方向盘时保持琥珀
                    val danger = sample.leftBlinker
                    Text(
                        if (danger) "● 左盲区危险" else "● 左盲区有车",
                        color = if (danger) HudRed else HudAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (sample.rightBlindspot) {
                    val danger = sample.rightBlinker
                    Text(
                        if (danger) "● 右盲区危险" else "● 右盲区有车",
                        color = if (danger) HudRed else HudAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun BlinkerPill(label: String, active: Boolean) {
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) HudGreen.copy(alpha = 0.28f) else Color(0x1FFFFFFF))
            .border(1.dp, if (active) HudGreen else Color(0x26FFFFFF), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp),
    ) {
        Text(
            label,
            color = if (active) HudGreen else HudMuted.copy(alpha = 0.65f),
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
private fun BottomEndPedalCorner(sample: TripHudSample, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(CornerBg)
            .border(1.dp, CornerBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        val gasActive = sample.gasPressed || (sample.gas != null && sample.gas > 0.01f)
        val gasLabel = when {
            sample.gas != null && sample.gas > 0.01f -> "电门 ${(sample.gas * 100f).roundToInt()}%"
            sample.gasPressed -> "电门 踩下"
            else -> "电门"
        }
        Box(
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(if (gasActive) HudGreen.copy(alpha = 0.26f) else Color(0x1FFFFFFF))
                .border(1.dp, if (gasActive) HudGreen else Color(0x26FFFFFF), RoundedCornerShape(6.dp))
                .padding(horizontal = 7.dp, vertical = 3.dp),
        ) {
            Text(
                gasLabel,
                color = if (gasActive) HudGreen else HudMuted.copy(alpha = 0.65f),
                fontSize = 11.sp,
                fontWeight = if (gasActive) FontWeight.Bold else FontWeight.Normal,
                fontFamily = FontFamily.Monospace,
            )
        }

        /*
         * 刹车双态必须分开：**人工踩刹**（驾驶员踏板）与**系统刹灯**（CP/AEB 主动减速）
         * 是完全不同的事实。合成一个"刹车"会让人无法复盘"到底是谁在刹"。
         */
        val brakeText: String
        val brakeBg: Color
        val brakeBorder: Color
        val brakeFg: Color
        when {
            sample.brakePressed -> {
                val pct = sample.brake?.takeIf { it > 0.01f }?.let { " ${(it * 100f).roundToInt()}%" }.orEmpty()
                brakeText = "人工踩刹$pct"
                brakeBg = HudRed.copy(alpha = 0.34f)
                brakeBorder = HudRed
                brakeFg = Color(0xFFFFE4E6)
            }
            sample.brakeLights -> {
                brakeText = "系统刹灯"
                brakeBg = HudAmber.copy(alpha = 0.18f)
                brakeBorder = HudAmber
                brakeFg = HudAmber
            }
            else -> {
                brakeText = "刹车"
                brakeBg = Color(0x1FFFFFFF)
                brakeBorder = Color(0x26FFFFFF)
                brakeFg = HudMuted.copy(alpha = 0.65f)
            }
        }
        Box(
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(brakeBg)
                .border(1.dp, brakeBorder, RoundedCornerShape(6.dp))
                .padding(horizontal = 7.dp, vertical = 3.dp),
        ) {
            Text(
                brakeText,
                color = brakeFg,
                fontSize = 11.sp,
                fontWeight = if (sample.brakePressed || sample.brakeLights) FontWeight.Bold else FontWeight.Normal,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

/**
 * 迷你方向盘：随实际转角旋转。
 *
 * 角度约定与 openpilot 一致（**左转为正**），屏幕上要顺时针转才是"方向盘往左打"，
 * 所以这里取负号。顶部小点是回正刻度 —— 没有它，光看三辐条很难判断偏了多少。
 */
@Composable
private fun SteeringWheelMiniIcon(angleDeg: Float, tint: Color) {
    Canvas(Modifier.size(16.dp)) {
        val stroke = 1.7.dp.toPx()
        val radius = (size.minDimension - stroke) / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        drawCircle(color = tint, radius = radius, center = center, style = Stroke(width = stroke))
        rotate(degrees = -angleDeg.coerceIn(-720f, 720f), pivot = center) {
            drawLine(
                color = tint,
                start = Offset(center.x - radius, center.y),
                end = Offset(center.x + radius, center.y),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = tint,
                start = center,
                end = Offset(center.x, center.y + radius),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = HudAmber,
                radius = stroke * 0.85f,
                center = Offset(center.x, center.y - radius + stroke * 0.3f),
            )
        }
    }
}
