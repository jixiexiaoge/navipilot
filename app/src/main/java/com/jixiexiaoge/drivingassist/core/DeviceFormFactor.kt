package com.jixiexiaoge.drivingassist.core

import android.content.Context
import android.content.pm.PackageManager

/**
 * 设备形态判定（10.4.0）。
 *
 * 只有一处定义，是因为「直板机 / 折叠屏」这两个判断决定了三件互相牵连的事：
 * 1. 窗口方向（`MainActivity.applyDeviceOrientation`：直板机强制横屏，折叠屏交给系统）；
 * 2. DashPilot 要不要让地图让位（只给直板机横屏，折叠屏上下布局不需要）；
 * 3. 后续凡是「大屏形态」相关的适配都应走这里。
 *
 * 判定用「铰链传感器 **或** 短边 ≥600dp」取或：
 * - 只看短边会把**合上的折叠屏**误判成直板机（合盖时短边只有 400dp 出头）；
 * - 只看铰链传感器会把平板漏掉。
 */
object DeviceFormFactor {
    /** 短边达到这个 dp 就算大屏（与 Android 自己的 sw600dp 分界一致）。 */
    private const val LARGE_SCREEN_MIN_SHORT_DP = 600

    /** 折叠屏 / 平板等「大屏形态」设备。 */
    fun isLargeScreen(context: Context): Boolean {
        val shortestDp = context.resources.configuration.smallestScreenWidthDp
        val hasHinge = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE)
        }.getOrDefault(false)
        return hasHinge || shortestDp >= LARGE_SCREEN_MIN_SHORT_DP
    }

    /** 普通直板手机。 */
    fun isHandset(context: Context): Boolean = !isLargeScreen(context)
}
