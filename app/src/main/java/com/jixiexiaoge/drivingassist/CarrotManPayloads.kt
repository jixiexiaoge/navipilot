package com.jixiexiaoge.drivingassist

import android.content.Context
import android.media.MediaPlayer
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.IOException
import java.net.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ConcurrentHashMap
import kotlin.collections.HashMap
import androidx.compose.runtime.MutableState

/**
 * 构建 rgdata JSON（从 CarrotManFields 提取导航数据）
 */
internal fun buildRgdataJson(fields: CarrotManFields): String {
    val json = JSONObject()
    val rgdata = JSONObject().apply {
        put("nRoadLimitSpeed", fields.nRoadLimitSpeed)
        put("roadcate", fields.roadcate)
        put("nSdiType", fields.nSdiType)
        put("nSdiSpeedLimit", fields.nSdiSpeedLimit)
        put("nSdiDist", fields.nSdiDist)
        put("nSdiSection", fields.nSdiSection)
        put("nSdiBlockType", fields.nSdiBlockType)
        put("nSdiBlockSpeed", fields.nSdiBlockSpeed)
        put("nSdiBlockDist", fields.nSdiBlockDist)
        put("nSdiPlusType", fields.nSdiPlusType)
        put("nSdiPlusSpeedLimit", fields.nSdiPlusSpeedLimit)
        put("nSdiPlusDist", fields.nSdiPlusDist)
        put("nSdiPlusBlockType", fields.nSdiPlusBlockType)
        put("nSdiPlusBlockSpeed", fields.nSdiPlusBlockSpeed)
        put("nSdiPlusBlockDist", fields.nSdiPlusBlockDist)
        put("nTBTDist", fields.nTBTDist)
        put("nTBTTurnType", fields.nTBTTurnType)
        put("szTBTMainText", fields.szTBTMainText)
        put("szNearDirName", fields.szNearDirName)
        put("szFarDirName", fields.szFarDirName)
        put("nTBTNextRoadWidth", fields.nTBTNextRoadWidth)
        put("nTBTDistNext", fields.nTBTDistNext)
        put("nTBTTurnTypeNext", fields.nTBTTurnTypeNext)
        put("szTBTMainTextNext", fields.szTBTMainTextNext)
        put("nLaneCount", if (fields.laneInfoFromCache) 0 else fields.nLaneCount)
        put("currentLane", -1)
        put("recommendedLaneNumbers", fields.laneInfoList.takeUnless { fields.laneInfoFromCache }.orEmpty().mapIndexedNotNull { index, lane ->
            if (lane.isRecommended) index + 1 else null
        }.joinToString(","))
        put("laneDirections", org.json.JSONArray().apply {
            fields.laneInfoList.takeUnless { fields.laneInfoFromCache }.orEmpty().forEach { lane ->
                put(org.json.JSONObject().apply {
                    put("index", lane.driveWayNumber)
                    put("icon", lane.id)
                    put("recommended", lane.isRecommended)
                    put("driveWayLaneExtended", lane.driveWayLaneExtended)
                    put("trafficLaneExtendedNew", lane.trafficLaneExtendedNew)
                    put("trafficLaneType", lane.trafficLaneType)
                })
            }
        })
        put("nGoPosDist", fields.nGoPosDist)
        put("nGoPosTime", fields.nGoPosTime)
        put("szPosRoadName", fields.szPosRoadName)
        put("vpPosPointLat", fields.vpPosPointLat)
        put("vpPosPointLon", fields.vpPosPointLon)
        put("nPosAngle", fields.nPosAngle)
        put("nPosSpeed", fields.nPosSpeed)
        put("goalPosX", fields.goalPosX)
        put("goalPosY", fields.goalPosY)
        put("szGoalName", fields.szGoalName)
        put("timestamp_ms", System.currentTimeMillis())
    }
    json.put("rgdata", rgdata)
    return json.toString()
}

/**
 * 构建 vrtx JSON（路线点数组）
 */
internal fun buildVrtxJson(points: List<Pair<Double, Double>>): String {
    val json = JSONObject()
    val vrtxArray = org.json.JSONArray()
    for ((lon, lat) in points) {
        val point = JSONObject().apply {
            put("x", lon)
            put("y", lat)
            put("valid", true)
        }
        vrtxArray.put(point)
    }
    json.put("vrtx", vrtxArray)
    return json.toString()
}

/**
 * 构建 sinf JSON（交通灯数据）
 */
internal fun buildSinfJson(fields: CarrotManFields): String {
    val json = JSONObject()
    val sinf = JSONObject().apply {
        when (fields.trafficLightState) {
            1 -> {  // 红灯
                put("redLightOn", true)
                put("redLightRemainTime", fields.trafficLightCountdown)
            }
            /*
             * 绿灯 / 左转绿灯。
             *
             * 3 是 `mapTrafficLightStatus` 给「左转绿灯」的码（高德 direction ∈ {1,3} 时 2→3）。
             * 7706 的 sinf 只有 red/green 两路，没有方向维度 —— 左转绿灯在这里必须落到绿灯分支，
             * 否则会被 else 当成「无灯」，车端在可左转的路口拿不到任何相位。
             * 方向信息不丢：它仍在 `amap_traffic_light_dir`，并由 7714 的 `traffic_signal.direction` 承载。
             */
            2, 3 -> {
                put("greenLightOn", true)
                put("greenLightRemainTime", fields.trafficLightCountdown)
            }
            else -> {
                put("redLightOn", false)
                put("greenLightOn", false)
            }
        }
        // 添加GPS位置（可选）
        if (fields.latitude != 0.0 && fields.longitude != 0.0) {
            val location = JSONObject().apply {
                put("latitude", fields.latitude)
                put("longitude", fields.longitude)
            }
            put("location", location)
        }
    }
    json.put("sinf", sinf)
    return json.toString()
}
