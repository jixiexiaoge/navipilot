package com.navipilot.amap2tesla.projection

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.navipilot.amap2tesla.ConnectionMode
import com.navipilot.amap2tesla.DualNavigationCoordinator
import com.navipilot.amap2tesla.ProjectionLayout
import com.navipilot.amap2tesla.ProjectionState
import com.navipilot.amap2tesla.network.TeslaVirtualIpService
import com.navipilot.amap2tesla.privileged.IPrivilegedDisplayService
import com.navipilot.amap2tesla.privileged.PrivilegedContract
import com.navipilot.amap2tesla.privileged.PrivilegedDisplayService
import com.navipilot.amap2tesla.privileged.parseInterfaceVersion
import com.jixiexiaoge.drivingassist.BuildConfig
import com.jixiexiaoge.drivingassist.MainActivity
import com.navipilot.amap2tesla.server.ControlSink
import com.navipilot.amap2tesla.server.LocalProjectionServer
import com.navipilot.amap2tesla.server.LocalProjectionServer.Companion.SLOT_PRIMARY
import com.navipilot.amap2tesla.server.LocalProjectionServer.Companion.SLOT_SECONDARY
import com.navipilot.amap2tesla.video.LatestFrameStore
import com.navipilot.amap2tesla.video.MjpegEncoder
import com.navipilot.amap2tesla.video.choosePrimaryProfile
import com.navipilot.amap2tesla.video.chooseSecondaryProfile
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** 腾讯品牌蓝（约 `#1E7BFF`）的判定，容忍 JPEG 压缩误差。 */
internal fun isNavButtonBlue(color: Int): Boolean {
    val r = (color shr 16) and 0xFF
    val g = (color shr 8) and 0xFF
    val b = color and 0xFF
    return r <= 90 && g in 90..180 && b >= 200 && b - r >= 110 && b - g >= 55
}

internal fun alignTo16(value: Int): Int {
    val atLeast = value.coerceAtLeast(16)
    return (atLeast + 15) / 16 * 16
}

/**
 * 腾讯地图画中画的开关状态。放独立对象而不是塞进 ConnectionMode，
 * 因为它跟连接方式无关，且需要在服务启动前就能读到（决定要不要建第二块屏）。
 */
internal object SecondaryPrefs {
private const val PREFS = "amap2tesla_secondary"
private const val KEY_ENABLED = "secondary_enabled"

fun load(context: Context): Boolean =
    context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getBoolean(KEY_ENABLED, false)

fun save(context: Context, enabled: Boolean) {
    context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_ENABLED, enabled)
        .apply()
}
}

internal object KeepAlivePrefs {
    private const val PREFS = "amap2tesla_keep_alive"
    private const val KEY_ENABLED = "keep_alive_on_task_removed"

    fun load(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun save(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }
}

internal data class DisplaySize(val width: Int, val height: Int, val densityDpi: Int)

internal fun Throwable.rootMessage(): String {
var current: Throwable = this
while (current.cause != null) current = current.cause!!
return current.message ?: current.javaClass.simpleName
}
