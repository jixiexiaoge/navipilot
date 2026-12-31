package com.jixiexiaoge.drivingassist.navigation

import kotlin.math.roundToInt

/**
 * `guidance_*.time_sec` 的**派生**换算：到动作点距离 / 车端车速。
 *
 * 腾讯源没有 `guideExtras`（那是高德广播写的），所以这两跳的 `time_sec` 一直是空。
 * 这里只做纯计算，调用方负责前置条件（流是否新鲜、有没有高德原生值）。
 *
 * 边界一律返回 null（宁可不给，也不给荒谬倒计时）：
 * - 距离 ≤ 0（已到路口）：`0 m` 不等于 `0 s`
 * - 距离 > 5000 m：已经不是"下一个动作点"
 * - 车速 < 1 km/h（红灯/堵停）：除以近零会给出巨值
 * - 车速 > 150 km/h 或非有限值：明显不是本车
 */
internal object GuidanceTimeDerivation {

    fun of(distanceM: Int?, speedKph: Double?): Int? {
        val d = distanceM?.toDouble()?.takeIf { it in 1.0..5_000.0 } ?: return null
        val v = speedKph?.takeIf { it.isFinite() && it in 1.0..150.0 } ?: return null
        val seconds = d / (v / 3.6)
        if (!seconds.isFinite()) return null
        return seconds.roundToInt().takeIf { it in 0..604_800 }
    }
}
