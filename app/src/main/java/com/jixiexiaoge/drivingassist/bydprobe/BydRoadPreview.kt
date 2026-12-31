package com.jixiexiaoge.drivingassist.bydprobe

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

internal data class BydRoadPreview(
    val generation: Long,
    val navigating: Boolean,
    val offRoute: Boolean,
    val confirming: Boolean,
    val roadType: Int? = null,
    val roadReceipt: Long? = null,
    val current: String? = null,
    val next: String? = null,
    val limitKph: Int? = null,
    val junctions: List<List<String>> = emptyList(),
    val horizon: BydHorizon? = null,
) {
    val scene: String
        get() = when {
            offRoute -> "已偏航"
            confirming -> "路线确认中"
            !navigating -> "未导航"
            horizon?.ramp == true -> "疑似匝道"
            roadType == 0 -> "高速公路"
            roadType == 6 && horizon?.overhead == true -> "高架快速路"
            roadType == 6 -> "快速路"
            roadType != null -> "普通道路"
            else -> "道路待确认"
        }

    val badge: String
        get() = when {
            offRoute || confirming || !navigating -> scene
            horizon?.rampAheadM != null -> "匝道约${horizon.rampAheadM}m"
            horizon?.forkAhead == true -> "复杂岔路"
            horizon?.limitAheadM != null -> "约${horizon.limitAheadM}m 限${horizon.nextLimitKph}"
            horizon?.bendAheadM != null -> "转折约${horizon.bendAheadM}m"
            else -> scene
        }
}

internal data class BydHorizon(
    val receipt: Long,
    val overhead: Boolean,
    val ramp: Boolean,
    val rampAheadM: Int?,
    val limitAheadM: Int?,
    val nextLimitKph: Int?,
    val forkAhead: Boolean,
    val parallel: Boolean,
    val bendAheadM: Int?,
)

/** 只在 0024 明确匹配的 link 内投影，不从整条路线寻找“最近”平行道路。 */
internal fun projectLink(
    points: List<Pair<Double, Double>>,
    start: Int,
    count: Int,
    length: Int,
    lat: Double,
    lon: Double,
): LinkProjection? {
    if (length <= 0 || count !in 2..points.size || start !in 0..points.size - count) return null
    val scale = 111_320.0 * cos(Math.toRadians(lat))
    var best = Double.POSITIVE_INFINITY
    var along = 0.0
    var nextIndex = start
    var projected = lat to lon
    var total = 0.0
    for (i in start until start + count - 1) {
        val a = points[i]
        val b = points[i + 1]
        val x = (a.second - lon) * scale
        val y = (a.first - lat) * 111_320.0
        val dx = (b.second - a.second) * scale
        val dy = (b.first - a.first) * 111_320.0
        val d = hypot(dx, dy)
        if (d < 0.01) continue
        val t = (-(x * dx + y * dy) / (d * d)).coerceIn(0.0, 1.0)
        val gap = hypot(x + dx * t, y + dy * t)
        if (gap < best) {
            best = gap
            along = total + t * d
            nextIndex = i + 1
            projected = (a.first + (b.first - a.first) * t) to (a.second + (b.second - a.second) * t)
        }
        total += d
    }
    if (best > 20.0 || total !in length * 0.7..length * 1.3) return null
    return LinkProjection((length * (1.0 - along / total)).roundToInt().coerceIn(0, length), projected, nextIndex)
}

internal data class LinkProjection(val remainingM: Int, val position: Pair<Double, Double>, val nextIndex: Int)

/** 折线走向变化，仅作地图提示，非车辆曲率或安全速度。 */
internal fun firstRouteBend(points: List<Pair<Double, Double>>): Int? {
    var anchor = points.firstOrNull() ?: return null
    var bearing: Double? = null
    var distance = 0.0
    for (point in points) {
        val dx = (point.second - anchor.second) * 111_320.0 * cos(Math.toRadians(anchor.first))
        val dy = (point.first - anchor.first) * 111_320.0
        val step = hypot(dx, dy)
        if (step < 15) continue
        if (step > 120 || distance + step > 2_000) break
        val angle = Math.toDegrees(atan2(dy, dx))
        val previous = bearing
        if (previous != null && abs((angle - previous + 540) % 360 - 180) >= 30) {
            return distance.roundToInt()
        }
        bearing = angle
        distance += step
        anchor = point
    }
    return null
}
