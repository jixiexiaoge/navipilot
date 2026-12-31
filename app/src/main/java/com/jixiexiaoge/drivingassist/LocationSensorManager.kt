package com.jixiexiaoge.drivingassist

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.util.Log
import androidx.compose.runtime.MutableState
import androidx.core.app.ActivityCompat
import com.jixiexiaoge.drivingassist.navigation.NaviPositionSample
import com.jixiexiaoge.drivingassist.navigation.NaviSourceTracker
import com.jixiexiaoge.drivingassist.navigation.NaviV2Constants
import java.util.Locale
import kotlin.math.atan2

/**
 * 位置和传感器管理器
 * 负责 GPS 位置更新、传感器监听
 */
class LocationSensorManager(
    private val context: Context,
    private val carrotManFields: MutableState<CarrotManFields>,
    private val naviSources: NaviSourceTracker = NaviSourceTracker()
) : SensorEventListener {

    companion object {
        private const val TAG = "LocationSensorManager"

        /**
         * 精度差于这个值的样本直接丢弃（米）。
         *
         * 手机网络定位典型 hAcc 是 100m，GPS 是 5~25m。车端 7706 兜底只接受 ≤30m，
         * 7714 的 vehicle 流没有这道闸，所以必须在**采集端**统一拦一道。
         */
        private const val COARSE_ACCURACY_LIMIT_M = 50f
    }

    private lateinit var locationManager: LocationManager
    private lateinit var sensorManager: SensorManager
    private var rotationVectorSensor: Sensor? = null
    private var accelerometer: Sensor? = null
    private var magnetometer: Sensor? = null

    private val accelerometerReading = FloatArray(3)
    private val magnetometerReading = FloatArray(3)
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    private var isLocationUpdatesStarted = false

    /** 手机 GPS 日志节流（5 秒一条），只用于现场确认链路通没通。 */
    private var lastGpsLogMs = 0L

    /**
     * 初始化传感器
     */
    fun initializeSensors() {
        sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        rotationVectorSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        magnetometer = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

        accelerometer?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        magnetometer?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        rotationVectorSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }

        Log.i(TAG, "✅ 传感器已初始化")
    }

    /**
     * 启动位置更新
     */
    fun startLocationUpdates() {
        if (isLocationUpdatesStarted) return

        locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "❌ 缺少定位权限")
            return
        }

        try {
            // 优先使用 GPS 提供者
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    500L,  // 500ms
                    0f,    // 0米
                    locationListener
                )
            }

            // 回退到网络提供者
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    1000L,
                    0f,
                    locationListener
                )
            }

            isLocationUpdatesStarted = true
            Log.i(TAG, "✅ 位置更新已启动")
        } catch (e: Exception) {
            Log.e(TAG, "❌ 位置更新启动失败: ${e.message}")
        }
    }

    /**
     * GPS 状态检查
     */
    @Suppress("DEPRECATION")
    fun checkGpsStatus(): Map<String, Any> {
        val gpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        val satellites = try {
            val gpsStatus = locationManager.getGpsStatus(null)
            gpsStatus?.let {
                val sb = StringBuilder()
                sb.append("卫星数: ${it.maxSatellites}")
                mapOf(
                    "enabled" to gpsEnabled,
                    "satellites" to it.maxSatellites,
                    "info" to sb.toString()
                )
            } ?: mapOf("enabled" to gpsEnabled, "satellites" to 0, "info" to "无")
        } catch (e: Exception) {
            mapOf("enabled" to gpsEnabled, "satellites" to 0, "info" to "错误: ${e.message}")
        }
        @Suppress("UNCHECKED_CAST")
        return satellites as Map<String, Any>
    }

    /**
     * 获取 GPS 实时报告
     */
    fun getGpsRealtimeReport(): String {
        val fields = carrotManFields.value
        return buildString {
            append("位置: ${fields.vpPosPointLat}, ${fields.vpPosPointLon}\n")
            append("速度: ${fields.vEgoKph} km/h\n")
            append("角度: ${fields.nPosAngle}°\n")
        }
    }

    /**
     * 清理资源
     */
    fun cleanup() {
        try {
            locationManager.removeUpdates(locationListener)
            sensorManager.unregisterListener(this)
            isLocationUpdatesStarted = false
            Log.i(TAG, "✅ 位置管理器已清理")
        } catch (e: Exception) {
            Log.e(TAG, "清理失败: ${e.message}")
        }
    }

    /**
     * 获取位置状态
     */
    fun getLocationStatus(): Map<String, Any?> {
        val fields = carrotManFields.value
        return mapOf(
            "latitude" to fields.vpPosPointLat,
            "longitude" to fields.vpPosPointLon,
            "speed" to fields.vEgoKph,
            "bearing" to fields.nPosAngle,
            "accuracy" to fields.accuracy
        )
    }

    /**
     * 重置错误状态
     */
    fun resetErrorState() {
        // 重新启动位置更新
        cleanup()
        startLocationUpdates()
    }

    /**
     * 刷新GPS位置
     */
    fun refreshGpsLocation() {
        if (!isLocationUpdatesStarted) {
            startLocationUpdates()
        }
    }

    // 位置监听器
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            updateLocation(location)
        }

        override fun onProviderEnabled(provider: String) {
            Log.d(TAG, "Provider enabled: $provider")
        }

        override fun onProviderDisabled(provider: String) {
            Log.d(TAG, "Provider disabled: $provider")
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    /**
     * 更新位置到 CarrotManFields
     */
    private fun updateLocation(location: Location) {
        val lat = location.latitude
        val lon = location.longitude
        if (!NaviPositionSample.validCoordinates(lat, lon)) {
            Log.w(TAG, "手机定位坐标无效")
            return
        }
        val sampleAgeMs = (android.os.SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000
        if (sampleAgeMs !in 0..NaviV2Constants.STALE_TIMEOUT_MS) {
            Log.w(TAG, "手机定位已过期: ${sampleAgeMs}ms")
            return
        }
        val speed = if (location.hasSpeed()) location.speed else 0f
        val bearing = if (location.hasBearing()) location.bearing else 0f
        val accuracy = if (location.hasAccuracy()) location.accuracy else 0f
        val nowMs = System.currentTimeMillis()

        // 粗定位直接丢。GPS 与 NETWORK 两个 provider 共用这一个回调，
        // 而网络定位的 hAcc 动辄 100m：让它写进 carrotManFields，会把 GPS 刚写进去的
        // 好值顶掉，车端看到的就是「位置忽好忽坏」。7706 兜底本来也只收 ≤30m，
        // 所以这里宁缺勿滥 —— 没有 GPS 时车端用自己的定位，比吃一个 100m 的偏移更好。
        if (!accuracy.isFinite() || accuracy > COARSE_ACCURACY_LIMIT_M) {
            if (nowMs - lastGpsLogMs >= 5_000) {
                lastGpsLogMs = nowMs
                Log.d(TAG, "粗定位已丢弃: acc=" + String.format(Locale.US, "%.0fm", accuracy) +
                    "（provider=${location.provider}）")
            }
            return
        }

        // 计算方向（基于加速度计和磁力计）
        var compassAngle = orientationAngles[0]
        if (compassAngle.isNaN()) compassAngle = bearing
        val headingDeg = if (location.hasBearing()) bearing.toDouble() else compassAngle.toDouble()
        val normalizedHeading = (headingDeg % 360 + 360) % 360

        // 现场排障：每 5 秒一条，够确认「手机 GPS 真的在往 carrotManFields 里写」，
        // 又不会把 logcat 刷爆（这个 app 的日志本来就密）。
        // 顺带把 7706 的准入条件判一次：车端只接受 0.1..30m 的精度，
        // 精度不够时**整块 GPS 不发**，这一行能直接看出是「没定位」还是「精度不够被丢」。
        if (nowMs - lastGpsLogMs >= 5_000) {
            lastGpsLogMs = nowMs
            val gate = if (accuracy.isFinite() && accuracy in 0.1f..30f) "可下发7706" else "精度不足，不发GPS"
            Log.i(
                TAG,
                "📍 手机GPS: " + String.format(Locale.US, "%.5f,%.5f", lat, lon) +
                    String.format(Locale.US, " acc=%.1fm v=%.0fkm/h", accuracy, speed * 3.6) +
                    " → $gate",
            )
        }

        carrotManFields.value = carrotManFields.value.copy(
            // 🌍 主 GPS 坐标（build7706Payload 发送的字段）
            latitude = lat,
            longitude = lon,
            heading = normalizedHeading,
            accuracy = accuracy.toDouble(),
            gps_speed = speed.toDouble(),
            vEgoKph = (speed * 3.6).toInt()
        )
        naviSources.updatePosition(NaviPositionSample(
            lat, lon,
            (speed * 3.6).takeIf { location.hasSpeed() && it.isFinite() && it in 0.0..300.0 },
            normalizedHeading.takeIf { location.hasBearing() && it.isFinite() },
            System.currentTimeMillis() - sampleAgeMs,
        ), mapMatched = false)

        //Log.d(TAG, "📍 位置更新: lat=$lat, lon=$lon, speed=${speed * 3.6}km/h")
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                System.arraycopy(event.values, 0, accelerometerReading, 0, 3)
                updateOrientation()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                System.arraycopy(event.values, 0, magnetometerReading, 0, 3)
                updateOrientation()
            }
            Sensor.TYPE_ROTATION_VECTOR -> {
                val rotationMatrix = FloatArray(9)
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                val orientation = FloatArray(3)
                SensorManager.getOrientation(rotationMatrix, orientation)
                orientationAngles[0] = Math.toDegrees(orientation[0].toDouble()).toFloat()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun updateOrientation() {
        if (SensorManager.getRotationMatrix(rotationMatrix, null, accelerometerReading, magnetometerReading)) {
            SensorManager.getOrientation(rotationMatrix, orientationAngles)
            orientationAngles[0] = Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
        }
    }
}