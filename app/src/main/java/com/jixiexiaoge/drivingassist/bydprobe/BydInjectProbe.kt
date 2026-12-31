package com.jixiexiaoge.drivingassist.bydprobe

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 内置输入侧注入器：将真实传感器（IMU）与定位/0030 车道信息通过 [BydSomeIpClientService] 推回高德。
 */
internal object BydInjectProbe {
    private const val TAG = "BydInjectProbe"

    const val TOPIC_VEHICLE_POS = 1125942857203713L
    const val TOPIC_IMU = 1125947152236546L
    const val TOPIC_RTK = 1125947152236545L

    private var appCtx: Context? = null
    private var handler: Handler? = null
    private var lm: LocationManager? = null
    private var sm: SensorManager? = null
    private var sel: SensorEventListener? = null

    @Volatile private var acc = doubleArrayOf(0.0, 0.0, 0.0)
    @Volatile private var gyro = doubleArrayOf(0.0, 0.0, 0.0)
    @Volatile private var imuCounter = 0

    @Volatile var enabled: Boolean = false
        private set
    @Volatile var imuEnabled: Boolean = false
        private set
    @Volatile private var hz = 2
    @Volatile private var sent = 0
    @Volatile private var lastErr = ""
    @Volatile private var lastSpeedKph = 0.0
    @Volatile private var lastLat = 0.0
    @Volatile private var lastLon = 0.0
    @Volatile private var lastBearing = 0.0
    @Volatile private var lastLaneNum = 0

    @Synchronized
    fun start(c: Context) {
        if (appCtx != null) return
        appCtx = c.applicationContext
        handler = Handler(Looper.getMainLooper())
        lm = runCatching { appCtx?.getSystemService(Context.LOCATION_SERVICE) as? LocationManager }.getOrNull()
        startSensors()
    }

    @Synchronized
    fun stop() {
        enabled = false
        imuEnabled = false
        handler?.removeCallbacks(tick)
        handler?.removeCallbacks(imuTick)
        sel?.let { listener ->
            runCatching { sm?.unregisterListener(listener) }
        }
        sel = null
        appCtx = null
    }

    private fun startSensors() {
        runCatching {
            val mgr = appCtx?.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            sm = mgr
            val listener = object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) {
                    if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                        acc = doubleArrayOf(e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble())
                    } else if (e.sensor.type == Sensor.TYPE_GYROSCOPE) {
                        gyro = doubleArrayOf(e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble())
                    }
                }
                override fun onAccuracyChanged(s: Sensor?, a: Int) {}
            }
            sel = listener
            mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                mgr.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
            }
            mgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
                mgr.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }.onFailure {
            Log.w(TAG, "sensor fail: ${it.message}")
        }
    }

    fun pushImuOnce(): JSONObject {
        val o = JSONObject()
        val s = BydSomeIpClientService.INSTANCE
        if (s == null || !s.isConnected()) {
            o.put("ok", false)
            o.put("error", "高德未绑定输入侧")
            return o
        }
        imuCounter++
        val a = acc
        val g = gyro
        val p = BydSomeIpClientService.buildImu(g[0], g[1], g[2], a[0], a[1], a[2], imuCounter)
        val ok = s.push(TOPIC_IMU, p)
        o.put("ok", ok)
        o.put("topic", TOPIC_IMU)
        o.put("bytes", p.size)
        if (ok) {
            BydDataHub.add(
                "输入侧",
                "推送",
                "",
                "已推送 IMU #$imuCounter",
                String.format(Locale.US, "acc=%.2f,%.2f,%.2f bytes=%d", a[0], a[1], a[2], p.size),
                "",
            )
        }
        return o
    }

    fun setImuEnabled(on: Boolean) {
        imuEnabled = on
        handler?.removeCallbacks(imuTick)
        if (on) {
            BydDataHub.add("输入侧", "注入", "", "开始 2Hz IMU 推送", "topic $TOPIC_IMU", "")
            handler?.post(imuTick)
        } else {
            BydDataHub.add("输入侧", "注入", "", "停止 IMU 推送", "", "")
        }
    }

    private val imuTick = object : Runnable {
        override fun run() {
            if (!imuEnabled) return
            val s = BydSomeIpClientService.INSTANCE
            if (s != null && s.isConnected()) {
                imuCounter++
                val a = acc
                val g = gyro
                val p = BydSomeIpClientService.buildImu(g[0], g[1], g[2], a[0], a[1], a[2], imuCounter)
                s.push(TOPIC_IMU, p)
            }
            handler?.postDelayed(this, 500L)
        }
    }

    fun setEnabled(on: Boolean) {
        enabled = on
        handler?.removeCallbacks(tick)
        if (on) {
            BydDataHub.add("输入侧", "注入", "", "开始注入车辆位姿", "2Hz -> topic $TOPIC_VEHICLE_POS", "")
            handler?.post(tick)
        } else {
            BydDataHub.add("输入侧", "注入", "", "停止注入", "", "")
        }
    }

    fun pushOnce(): JSONObject {
        val ok = doPush()
        val s = BydSomeIpClientService.INSTANCE
        return JSONObject().apply {
            put("pushed", ok)
            put("sent", sent)
            put("speedKph", lastSpeedKph)
            put("lat", lastLat)
            put("lon", lastLon)
            put("laneNum", lastLaneNum)
            put("err", lastErr)
            put("clientConnected", s != null && s.isConnected())
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!enabled) return
            doPush()
            handler?.postDelayed(this, (1000L / hz.coerceAtLeast(1)).coerceAtLeast(200L))
        }
    }

    private fun doPush(): Boolean {
        val s = BydSomeIpClientService.INSTANCE
        if (s == null) {
            lastErr = "BydSomeIpClientService 未创建"
            return false
        }
        if (!s.isConnected()) {
            lastErr = "高德未绑定（clientCb=null）"
            return false
        }
        if (!s.wantVehiclePos()) {
            lastErr = "高德未订阅 VEHICLE_POSITION_INFO"
            return false
        }

        return try {
            var lat = 0.0
            var lon = 0.0
            var speedKph = 0.0
            var bearing = 0.0
            var best: Location? = null
            val mgr = lm
            if (mgr != null) {
                runCatching {
                    for (provider in arrayOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                        val l = mgr.getLastKnownLocation(provider)
                        if (l != null && (best == null || l.time > best!!.time)) best = l
                    }
                }.onFailure {
                    if (it is SecurityException) lastErr = "无定位权限"
                }
            }
            best?.let {
                lat = it.latitude
                lon = it.longitude
                speedKph = if (it.hasSpeed()) it.speed * 3.6 else 0.0
                bearing = if (it.hasBearing()) it.bearing.toDouble() else 0.0
            }

            var laneNum = 0
            val e30 = BydDataHub.latestByTopic("1268847189590030")
            if (e30 != null) {
                runCatching {
                    val d = JSONObject(e30.optString("detail"))
                    val v = d.opt("1")
                    if (v != null) {
                        val lanes = v as? JSONArray ?: JSONArray(v.toString())
                        if (lanes.length() > 0) {
                            val first = lanes.optJSONObject(0)
                            val bl = first?.optJSONArray("backLane")
                            if (bl != null) laneNum = bl.length()
                        }
                    }
                }
            }

            lastLat = lat
            lastLon = lon
            lastSpeedKph = speedKph
            lastBearing = bearing
            lastLaneNum = laneNum

            val payload = BydSomeIpClientService.buildVehiclePosition(
                lat, lon, bearing, speedKph, 0.0,
                0, laneNum, 0,
                0.0, 0.0, 0.0,
                0f, null,
            )
            val ok = s.push(TOPIC_VEHICLE_POS, payload)
            if (ok) sent++ else lastErr = "transact 失败"
            ok
        } catch (t: Throwable) {
            lastErr = t.toString()
            false
        }
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("imuEnabled", imuEnabled)
        put("imuCounter", imuCounter)
        put("sent", sent)
        put("lastErr", lastErr)
        put("speedKph", Math.round(lastSpeedKph * 10) / 10.0)
        put("lat", lastLat)
        put("lon", lastLon)
        put("laneNum", lastLaneNum)
        put("topic", TOPIC_VEHICLE_POS)
    }
}
