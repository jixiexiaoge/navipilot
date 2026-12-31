package com.jixiexiaoge.drivingassist

import android.content.Intent
import android.util.Log
import androidx.compose.runtime.MutableState
import com.jixiexiaoge.drivingassist.navigation.NaviPositionSample
import com.jixiexiaoge.drivingassist.navigation.NaviSourceTracker
import com.jixiexiaoge.drivingassist.navigation.NaviV2Constants
import com.jixiexiaoge.drivingassist.navigation.CoordinateConverter
import com.jixiexiaoge.drivingassist.navigation.parseAmapCruiseLamps
import com.jixiexiaoge.drivingassist.navigation.AmapCruiseRoad
import com.jixiexiaoge.drivingassist.navigation.AmapSectionDisplay
import java.util.Locale
import com.jixiexiaoge.drivingassist.navigation.AmapRouteSource
import com.jixiexiaoge.drivingassist.navigation.AmapSdiSource
import com.jixiexiaoge.drivingassist.navigation.amapSectionPhase
import org.json.JSONException
import org.json.JSONObject
import kotlin.math.max

/**
 * 验证目的地坐标和信息的有效性
 */
internal fun validateDestination(longitude: Double, latitude: Double, name: String): Boolean {
    val isValidLongitude = longitude in -180.0..180.0
    val isValidLatitude = latitude in -90.0..90.0
    val isValidName = name.isNotEmpty() && name.length <= 100
    val isNonZeroCoordinates = longitude != 0.0 && latitude != 0.0
    return isValidLongitude && isValidLatitude && isValidName && isNonZeroCoordinates
}

/**
 * 检查是否需要更新目的地信息
 */
internal fun shouldUpdateDestination(
    currentLon: Double, currentLat: Double, currentName: String,
    newLon: Double, newLat: Double, newName: String
): Boolean {
    val distance = haversineDistance(currentLat, currentLon, newLat, newLon)
    return currentName != newName || distance > 100.0 || (currentLon == 0.0 && currentLat == 0.0)
}

/**
 * 计算两点间距离（哈弗辛公式），单位：米
 */
internal fun haversineDistance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val R = 6371000.0 // 地球半径（米）
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val rawA = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
            kotlin.math.cos(Math.toRadians(lat1)) * kotlin.math.cos(Math.toRadians(lat2)) *
            kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
    // 浮点误差会让 a 略微超过 1，sqrt(1-a) 立刻变 NaN，进而 atan2 → NaN，
    // 使「距离 > 100」永远为 false（目的地判定静默失效）。夹紧到 [0,1]。
    val a = rawA.coerceIn(0.0, 1.0)
    val c = 2 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1 - a))
    return R * c
}

/**
 * 🎯 将高德地图的 ROAD_TYPE 映射到 CarrotMan 的 roadcate
 * 重要：roadcate 是道路类别，10,11 表示高速公路，其他值表示非高速公路
 * 基于逆向工程文档和Python代码的映射逻辑
 * 用户说明：roadcate is the width of the road, 10,11 is the highway
 */
internal fun mapRoadTypeToRoadcate(roadType: Int): Int {
    // 简化规则（不依赖车道数）：
    // - 高速(0) → roadcate=10
    // - 快速道(6) → roadcate=10
    // - 其他全部 → roadcate=6
    return when (roadType) {
        0 -> 10  // 高速公路
        6 -> 10  // 快速道
        else -> 6  // 其他所有道路类型
    }
}

/**
 * 🎯 获取道路类型描述
 * 用于日志记录和调试
 */
internal fun getRoadTypeDescription(roadType: Int): String {
    return when (roadType) {
        0 -> "高速公路"
        1 -> "国道"
        2 -> "省道"
        3 -> "县道"
        4 -> "乡公路"
        5 -> "县乡村内部道路"
        6 -> "快速道"
        7 -> "主要道路"
        8 -> "次要道路"
        9 -> "普通道路"
        10 -> "非导航道路"
        else -> "未知道路类型"
    }
}

/**
 * 🎯 获取 roadcate 含义描述
 * roadcate 是道路类别参数，10,11 表示高速公路，其他值表示非高速公路
 * 用户说明：roadcate is the width of the road, 10,11 is the highway
 */
internal fun getRoadcateDescription(roadcate: Int): String {
    return when (roadcate) {
        0 -> "默认/未知宽度"
        2 -> "窄道路（单车道）"
        6 -> "中等宽度（双车道）"
        8 -> "宽道路（三车道）"
        10, 11 -> "很宽道路（四车道及以上）"
        else -> "未知 roadcate 值: $roadcate"
    }
}

/**
 * 生成转弯指令文本
 */
internal fun generateTurnInstruction(turnType: Int, roadName: String, distance: Int): String {
    val action = when (turnType) {
        12 -> "左转"
        13 -> "右转"
        14 -> "掉头"
        202 -> "到达途经点"
        16 -> "急左转"
        19 -> "急右转"
        51 -> "直行"
        52 -> "直行"
        53 -> "直行进入"  // 高架入口
        206 -> "到达收费站"
        207 -> "进入隧道"
        54 -> "直行"  // 桥梁
        55 -> "直行"      // 其他通知
        101 -> "右前方"
        102 -> "靠左行驶" //手动纠正
        201 -> "到达目的地"
        1000 -> "轻微左转"
        1001 -> "轻微右转"
        1006 -> "靠左行驶"
        1007 -> "靠右行驶"
        // 分岔路口
        7, 17, 44, 75, 76, 118, 1002 -> "左侧分岔"
        6, 43, 73, 74, 117, 123, 124, 1003 -> "右侧分岔"
        // 环岛
        131, 132, 140, 141 -> "环岛轻微转弯"
        133, 139 -> "环岛转弯"
        134, 135, 136, 137, 138 -> "环岛急转弯"
        142 -> "环岛直行"
        else -> "继续行驶"
    }

    return when {
        turnType == 201 -> "到达目的地"
        roadName.isNotEmpty() && distance > 0 -> "${action}进入${roadName}，${formatDistance(distance)}"
        roadName.isNotEmpty() -> "${action}进入${roadName}"
        distance > 0 -> "${action}，${formatDistance(distance)}"
        else -> action
    }
}

/**
 * 格式化距离显示
 * 超过10公里显示公里，超过1公里显示几点几公里，1公里内显示米
 * @param distanceMeters 距离（米）
 * @return 格式化的距离字符串
 */
internal fun formatDistance(distanceMeters: Int): String {
    return when {
        distanceMeters >= 10000 -> {
            val kilometers = distanceMeters / 1000
            "${kilometers}公里"
        }
        distanceMeters >= 1000 -> {
            val kilometers = distanceMeters / 1000.0
            // 固定 Locale：某些地区（阿拉伯语/波斯语）会把 "1.5" 格式化成非 ASCII 数字，
            // 这段文本会进 TTS 与界面，不能跟着系统语言变形。
            "${String.format(Locale.US, "%.1f", kilometers)}公里"
        }
        else -> "${distanceMeters}米"
    }
}

/**
 * 🛠️ Intent 扩展方法：安全地获取各种数值类型的 Extra 数据，避免 ClassCastException 和系统日志警告
 */
internal fun Intent.getSafeLongExtra(name: String, defaultValue: Long): Long {
@Suppress("DEPRECATION")
val value = this.extras?.get(name)
return when (value) {
    is Long -> value
    is Int -> value.toLong()
    is Number -> value.toLong()
    is String -> value.toLongOrNull() ?: defaultValue
    else -> defaultValue
}
}

internal fun Intent.getSafeIntExtra(name: String, defaultValue: Int): Int {
@Suppress("DEPRECATION")
val value = this.extras?.get(name)
return when (value) {
    is Int -> value
    is Long -> value.toInt()
    is Number -> value.toInt()
    is String -> value.toIntOrNull() ?: defaultValue
    else -> defaultValue
}
}

internal fun Intent.getSafeDoubleExtra(name: String, defaultValue: Double): Double {
@Suppress("DEPRECATION")
val value = this.extras?.get(name)
return when (value) {
    is Double -> value
    is Float -> value.toDouble()
    is Number -> value.toDouble()
    is String -> value.toDoubleOrNull() ?: defaultValue
    else -> defaultValue
}
}

// ============================================================================
// 类型宽容、缺失返回 null 的字段读取层
//
// 为什么要有这一层：高德车机版同一字段的 extras 类型不稳定（Int / Long / Float /
// String 都出现过），而 `Intent.getIntExtra` / `getDoubleExtra` 在类型不符时会
// **静默返回默认值**。默认值一旦是 0，就会把「这一帧没带这个字段」误判成
// 「车速 0 / 航向正北 / 距离 0」，直接污染车端决策。
//
// 使用规则统一为：**拿到 null 就保留旧值**，不要把 null 折成 0 再写进字段。
// ============================================================================

@Suppress("DEPRECATION")
internal fun Intent.intOrNull(name: String): Int? =
    when (val v = extras?.get(name)) {
        null -> null
        is Int -> v
        is Long -> v.toInt()
        is Number -> v.toInt()
        is String -> v.toIntOrNull()
        else -> v.toString().toIntOrNull()
    }

@Suppress("DEPRECATION")
internal fun Intent.doubleOrNull(name: String): Double? =
    when (val v = extras?.get(name)) {
        null -> null
        is Double -> v
        is Float -> v.toDouble()
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull()
        else -> v.toString().toDoubleOrNull()
    }

@Suppress("DEPRECATION")
internal fun Intent.stringOrNull(name: String): String? =
    extras?.get(name)?.toString()?.takeIf { it.isNotBlank() }
