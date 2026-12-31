package com.jixiexiaoge.drivingassist.bydprobe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import org.json.JSONObject

/**
 * 标准广播探针：监听高德发出的 AUTONAVI_STANDARD_BROADCAST_SEND（10002 / 10019 / 10113 等）。
 */
internal object BydBroadcastProbe {
    private const val TAG = "BydBroadcastProbe"
    private const val ACTION = "AUTONAVI_STANDARD_BROADCAST_SEND"

    @Volatile private var appCtx: Context? = null
    @Volatile private var registered = false

    private val recv = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            try {
                val key = intent.getIntExtra("KEY_TYPE", -1)
                val extras = intent.extras
                val o = JSONObject()
                if (extras != null) {
                    for (k in extras.keySet()) {
                        @Suppress("DEPRECATION")
                        val v = extras.get(k)
                        o.put(k, v?.toString().orEmpty())
                    }
                }
                BydDataHub.add("Broadcast", "广播", "", keyName(key), o.toString(), "")
            } catch (t: Throwable) {
                Log.w(TAG, "onReceive fail: ${t.message}")
            }
        }
    }

    fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        if (registered) return
        try {
            val filter = IntentFilter(ACTION)
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.applicationContext.registerReceiver(recv, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.applicationContext.registerReceiver(recv, filter)
            }
            registered = true
            BydDataHub.add("Broadcast", "广播", "", "监听器已注册", ACTION, "")
        } catch (t: Throwable) {
            Log.w(TAG, "register fail: ${t.message}")
        }
    }

    fun stop() {
        val ctx = appCtx
        if (registered && ctx != null) {
            runCatching { ctx.unregisterReceiver(recv) }
        }
        registered = false
    }

    private fun keyName(key: Int): String = when (key) {
        10001 -> "10001 诱导信息"
        10002 -> "10002 目的地信息"
        10003 -> "10003 路线变化"
        10019 -> "10019 地图状态"
        10113 -> "10113 隧道"
        12205 -> "12205 BYD定位状态"
        13011 -> "13011 TMC 信号灯"
        13012 -> "13012 车道线信息"
        13022 -> "13022 BYD心跳"
        60021 -> "60021 BYD当前路名"
        60031 -> "60031 BYD数字轨迹"
        else -> "KEY_TYPE $key"
    }
}
