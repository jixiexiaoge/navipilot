@file:Suppress("FunctionNaming")

package com.jixiexiaoge.drivingassist.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jixiexiaoge.drivingassist.data.CarrotDisplaySnapshot
import com.jixiexiaoge.drivingassist.navigation.AmapDisplayState
import com.jixiexiaoge.drivingassist.navigation.AmapNavigationDisplay
import com.jixiexiaoge.drivingassist.ui.theme.Accent
import com.jixiexiaoge.drivingassist.ui.theme.Surface800
import com.jixiexiaoge.drivingassist.ui.theme.TextSecondary
import com.jixiexiaoge.drivingassist.ui.utils.localized
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 高德行程信息（剩余距离 / 剩余时间 / 预计到达 / 进度）原来埋在三层折叠里：
 * 首屏看不到，开车时更不可能去展开。这里把它提到详情区最上面一行。
 *
 * 为什么只读高德：车端 7000 的 journey 与高德同源但更新更慢，
 * 两者差异用 [routeConsistency] 判断，不一致时才提示，不做双份显示。
 */
internal enum class RouteConsistency {
    /** 动作距离与推荐车道组都对得上 */
    Match,

    /** 至少一项对不上：动作距离超过容差，或推荐车道组不同 */
    Differ,

    /** 缺一侧数据，无法判断（不当作一致，也不报警） */
    Unknown,
}

/** 动作距离容差：两侧都是「到下一个动作点」的估计，几十米内属正常误差 */
internal const val ROUTE_DISTANCE_TOLERANCE_M = 80

/**
 * 高德 / 车端导航一致性判定。
 *
 * 只比**结构化且同义**的两项：到下一动作的距离、路口推荐车道组。
 * 动作文案不比——高德「左转」与车端「Turn left」措辞不同，比字串只会天天报警。
 */
internal fun routeConsistency(
    mapDistanceM: Int?,
    vehicleDistanceM: Int?,
    laneGroups: LaneGroupComparison,
): RouteConsistency {
    if (laneGroups == LaneGroupComparison.Different) return RouteConsistency.Differ
    if (mapDistanceM == null || vehicleDistanceM == null) return RouteConsistency.Unknown
    return if (abs(mapDistanceM - vehicleDistanceM) > ROUTE_DISTANCE_TOLERANCE_M) {
        RouteConsistency.Differ
    } else {
        RouteConsistency.Match
    }
}

/** 剩余时间：大于 1 小时用「1 小时 12 分」，避免「72 分钟」这种不好换算的读数 */
internal fun journeyTimeText(seconds: Int?): String {
    if (seconds == null || seconds < 0) return "—"
    if (seconds < 3600) return travelTime(seconds)
    val hours = seconds / 3600
    val minutes = (seconds % 3600 + 59) / 60
    return if (minutes == 0) localized("$hours 小时", "$hours h")
        else localized("$hours 小时 $minutes 分", "$hours h $minutes min")
}

/** 预计到达时刻：只到分钟，跨天时补「+1」 */
internal fun journeyEtaText(arrivalAtMs: Long?, nowMs: Long): String {
    if (arrivalAtMs == null || arrivalAtMs <= 0L) return "—"
    val text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(arrivalAtMs))
    val dayDelta = ((arrivalAtMs - nowMs) / 86_400_000L).toInt()
    return if (dayDelta >= 1) "$text +$dayDelta" else text
}

/** 进度：0..1，异常值一律回 null（宁可不画，也不画一条假的进度条） */
internal fun journeyProgress(progress: Float?): Float? =
    progress?.takeIf { it.isFinite() && it in 0f..1f }

@Composable
internal fun JourneyStrip(
    display: AmapNavigationDisplay,
    vehicle: CarrotDisplaySnapshot?,
    routeReady: Boolean,
    nowMs: Long = System.currentTimeMillis(),
) {
    if (display.state != AmapDisplayState.Fresh) return
    val remainingM = display.remainingM
    val progress = journeyProgress(display.progress)
    // 三项全空时整条不画：不占位置，也不给一串「—」
    if (remainingM == null && display.remainingSec == null && display.arrivalAtMs == null && progress == null) {
        return
    }
    val laneGroups = if (!routeReady) {
        LaneGroupComparison.Unavailable
    } else {
        vehicle?.let { compareRouteLaneGroups(display, it) } ?: LaneGroupComparison.Unavailable
    }
    val consistency = if (routeReady) {
        routeConsistency(display.current?.distanceM, vehicle?.currentGuidance?.distanceM, laneGroups)
    } else {
        RouteConsistency.Unknown
    }
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("journey-strip"),
        shape = RoundedCornerShape(12.dp),
        color = Surface800.copy(alpha = 0.68f),
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                JourneyCell(
                    localized("剩余", "Left"),
                    remainingM?.let { distance(it.toFloat()) } ?: "—",
                    Modifier.weight(1f),
                    "journey-remaining",
                )
                JourneyCell(
                    localized("预计", "ETA"),
                    journeyTimeText(display.remainingSec),
                    Modifier.weight(1f),
                    "journey-time",
                )
                JourneyCell(
                    localized("到达", "Arrive"),
                    journeyEtaText(display.arrivalAtMs, nowMs),
                    Modifier.weight(1f),
                    "journey-eta",
                )
            }
            if (progress != null) {
                Box(
                    Modifier.fillMaxWidth().height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color.White.copy(alpha = 0.12f))
                        .testTag("journey-progress"),
                ) {
                    Box(
                        Modifier.fillMaxWidth(progress).fillMaxHeight()
                            .background(Accent),
                    )
                }
                Text(
                    localized("已行驶 ${(progress * 100).roundToInt()}%", "${(progress * 100).roundToInt()}% done"),
                    color = TextSecondary,
                    fontSize = 11.sp,
                )
            }
            if (consistency == RouteConsistency.Differ) {
                Text(
                    consistencyText(display.current?.distanceM, vehicle?.currentGuidance?.distanceM, laneGroups),
                    color = Color(0xFFFFBB70),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.testTag("journey-consistency"),
                )
            }
        }
    }
}

/** 只报「哪一项不一致 + 差多少」，不讲原因：协议里没有采用/拒绝的原因字段 */
private fun consistencyText(
    mapDistanceM: Int?,
    vehicleDistanceM: Int?,
    laneGroups: LaneGroupComparison,
): String {
    val parts = buildList {
        if (laneGroups == LaneGroupComparison.Different) {
            add(localized("推荐车道组不同", "lane groups differ"))
        }
        if (mapDistanceM != null && vehicleDistanceM != null &&
            abs(mapDistanceM - vehicleDistanceM) > ROUTE_DISTANCE_TOLERANCE_M
        ) {
            add(localized("动作距离差 ${abs(mapDistanceM - vehicleDistanceM)} m",
                "maneuver distance differs by ${abs(mapDistanceM - vehicleDistanceM)} m"))
        }
    }
    val detail = if (parts.isEmpty()) localized("数据不一致", "sources disagree") else parts.joinToString(" · ")
    return localized("高德与车端 · $detail", "AMap vs vehicle · $detail")
}

@Composable
private fun JourneyCell(label: String, value: String, modifier: Modifier, tag: String) {
    Column(modifier.testTag(tag), verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(label, color = TextSecondary, fontSize = 11.sp)
        Text(value, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}
