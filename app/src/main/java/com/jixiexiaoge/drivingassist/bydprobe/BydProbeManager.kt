package com.jixiexiaoge.drivingassist.bydprobe

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 比亚迪高德探针总控（直连版）：
 * - 启动 SDService / ProtocolService / MagSpaceContentProvider / 广播采集；
 * - 启动内置 [BydSomeIpClientService] 与 [BydInjectProbe]。
 */
internal object BydProbeManager {
    private const val TAG = "BydProbeManager"

    @Volatile private var started = false

    @Synchronized
    fun start(context: Context) {
        val appCtx = context.applicationContext
        if (started) return
        started = true

        runCatching {
            appCtx.startService(Intent(appCtx, BydSomeIpClientService::class.java))
        }.onFailure {
            Log.w(TAG, "启动 BydSomeIpClientService 失败: ${it.message}")
        }
        BydInjectProbe.start(appCtx)
        BydCrossImageProbe.start(appCtx)
        BydSdProbe.start(appCtx)
        BydProtocolProbe.start(appCtx)
        BydProviderProbe.start(appCtx)
        BydBroadcastProbe.start(appCtx)
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        BydInjectProbe.stop()
        BydSdProbe.stop()
        BydProtocolProbe.stop()
        BydProviderProbe.stop()
        BydBroadcastProbe.stop()
    }

    fun isRunning(): Boolean = started
}
