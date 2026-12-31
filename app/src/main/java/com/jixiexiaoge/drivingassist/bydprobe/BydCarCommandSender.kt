package com.jixiexiaoge.drivingassist.bydprobe

import android.content.Context
import android.content.Intent
import android.util.Log
import com.navipilot.amap2tesla.projection.RunMode
import org.json.JSONObject

/**
 * 模拟车机向比亚迪高德（`io.dushu.car`）发送控制与导航广播指令。
 * 同时供 App UI 与 8888 网页看板 `/api/cmd` 调用。
 */
internal object BydCarCommandSender {
    private const val TAG = "BydCarCmd"
    private const val ACTION_CUSTOM_RECV = "CUSTOM_NAVI_STANDARD_BROADCAST_RECV"
    private const val ACTION_STD_RECV = "AUTONAVI_STANDARD_BROADCAST_RECV"
    private val PKG_BYD = RunMode.BYD_AMAP.packageName

    fun startNaviByCoord(
        context: Context,
        latGcj: Double,
        lonGcj: Double,
        poiName: String,
    ): Boolean {
        return sendCustom(
            context = context,
            title = "模拟导航：$poiName",
            detail = JSONObject().apply {
                put("KEY_TYPE", 10007)
                put("LAT", latGcj)
                put("LON", lonGcj)
                put("POINAME", poiName)
            },
        ) {
            putExtra("KEY_TYPE", 10007)
            putExtra("LAT", latGcj.toFloat())
            putExtra("LON", lonGcj.toFloat())
            putExtra("POINAME", poiName)
        }
    }

    fun goHomeOrCompany(context: Context, toCompany: Boolean): Boolean {
        val dest = if (toCompany) 1 else 0
        val label = if (toCompany) "一键回公司" else "一键回家"
        return try {
            val intent = Intent(ACTION_STD_RECV).apply {
                setPackage(PKG_BYD)
                putExtra("KEY_TYPE", 10040)
                putExtra("SOURCE_APP", "Navipilot")
                putExtra("DEST", dest)
                putExtra("IS_START_NAVI", 0)
                flags = Intent.FLAG_INCLUDE_STOPPED_PACKAGES
            }
            context.sendBroadcast(intent)
            BydDataHub.add("Command", "指令", "", label, "KEY_TYPE=10040 DEST=$dest", "")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "$label 失败: ${t.message}")
            false
        }
    }

    fun stopNavi(context: Context): Boolean = sendCustom(
        context = context,
        title = "退出导航",
        detail = JSONObject().put("KEY_TYPE", 10010),
    ) {
        putExtra("KEY_TYPE", 10010)
    }

    fun launchMapApp(context: Context): Boolean = try {
        val intent = context.packageManager.getLaunchIntentForPackage(PKG_BYD)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        if (intent != null) {
            context.startActivity(intent)
            BydDataHub.add("Command", "指令", "", "拉起比亚迪高德", PKG_BYD, "")
            true
        } else {
            false
        }
    } catch (t: Throwable) {
        Log.w(TAG, "拉起比亚迪高德失败: ${t.message}")
        false
    }

    fun sendCustomKeyType(context: Context, keyType: Int, extraOpera: Int? = null): Boolean =
        sendCustom(
            context = context,
            title = "模拟广播 KEY_TYPE=$keyType",
            detail = JSONObject().apply {
                put("KEY_TYPE", keyType)
                if (extraOpera != null) put("EXTRA_OPERA", extraOpera)
            },
        ) {
            putExtra("KEY_TYPE", keyType)
            if (extraOpera != null) putExtra("EXTRA_OPERA", extraOpera)
        }

    private inline fun sendCustom(
        context: Context,
        title: String,
        detail: JSONObject,
        fillExtras: Intent.() -> Unit,
    ): Boolean = try {
        val intent = Intent(ACTION_CUSTOM_RECV).apply {
            setPackage(PKG_BYD)
            putExtra("SOURCE_APP", "Navipilot")
            fillExtras()
            flags = Intent.FLAG_INCLUDE_STOPPED_PACKAGES
        }
        context.sendBroadcast(intent)
        BydDataHub.add("Command", "指令", "", title, detail.toString(), "")
        true
    } catch (t: Throwable) {
        Log.w(TAG, "$title 失败: ${t.message}")
        false
    }
}
