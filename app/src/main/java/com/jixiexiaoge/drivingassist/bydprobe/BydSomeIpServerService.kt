package com.jixiexiaoge.drivingassist.bydprobe

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.util.Log
import ts.car.someip.sdk.ISomeIpCallback
import ts.car.someip.sdk.ISomeIpServerInterface
import ts.car.someip.sdk.common.SSLConfig
import ts.car.someip.sdk.common.SomeIpData

/**
 * 比亚迪高德直连 SOME/IP 服务端（内置于 CP 搭子，取代独立探针 `com.ts.car.someip.service`）。
 *
 * 修改后的比亚迪高德 `SomeIpServerProxyImpl` 直接 bind 本服务，
 * 将所有 SOME/IP topic 原始 protobuf payload 零中转送入 [BydDataHub] → [BydNaviBridge]。
 */
class BydSomeIpServerService : Service() {

    companion object {
        private const val TAG = "BydSomeIpServer"
        private const val ALLOWED_PKG = "io.dushu.car"
    }

    private fun isAllowedCaller(): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val pkgs = runCatching { packageManager.getPackagesForUid(uid) }.getOrNull() ?: return false
        return ALLOWED_PKG in pkgs
    }

    @Volatile
    private var callback: ISomeIpCallback? = null

    private val deathRecipient = IBinder.DeathRecipient {
        Log.w(TAG, "高德 Server callback binderDied，清理连接态")
        clearCallback()
        BydDataHub.someIpBound = false
    }

    private fun clearCallback() {
        val old = callback
        callback = null
        if (old != null) {
            runCatching { old.asBinder().unlinkToDeath(deathRecipient, 0) }
        }
    }

    @Volatile
    private var eventCount: Int = 0

    private val binder = object : ISomeIpServerInterface.Stub() {
        override fun isServiceReady(): Boolean = true

        override fun startSomeIpService(serviceId: Long): Int {
            Log.i(TAG, "startSomeIpService serviceId=$serviceId")
            BydDataHub.someIpBound = true
            return 0
        }

        override fun stopSomeIpService(serviceId: Long): Int {
            Log.i(TAG, "stopSomeIpService serviceId=$serviceId")
            return 0
        }

        override fun fireEvent(data: SomeIpData?): Int {
            if (!isAllowedCaller()) return -1
            if (data == null) return -1
            val topic = data.topic
            val payload = data.payload ?: ByteArray(0)
            eventCount++
            runCatching {
                val detail = BydPbDecoder.decode(payload).toString()
                BydDataHub.add(
                    source = "SOME/IP",
                    category = BydTopicMap.category(topic),
                    topic = topic.toString(),
                    title = "${BydTopicMap.name(topic)} (${payload.size}B)",
                    detail = detail,
                    rawHex = BydPbDecoder.hex(payload),
                )
            }.onFailure { t ->
                Log.w(TAG, "fireEvent decode/add fail topic=$topic: ${t.message}")
            }
            return 0
        }

        override fun registerCallback(cb: ISomeIpCallback?) {
            if (!isAllowedCaller()) return
            clearCallback()
            callback = cb
            if (cb != null) {
                runCatching { cb.asBinder().linkToDeath(deathRecipient, 0) }
            }
            BydDataHub.someIpBound = cb != null
            Log.i(TAG, "registerCallback -> $cb")
            try {
                cb?.onHalServiceStatus(true)
            } catch (_: RemoteException) {
            }
        }

        override fun unregisterCallback(cb: ISomeIpCallback?) {
            if (!isAllowedCaller()) return
            if (cb == null || callback === cb || callback?.asBinder() === cb.asBinder()) {
                clearCallback()
                Log.i(TAG, "unregisterCallback")
            }
        }

        override fun getAttribute(j: Long, data: SomeIpData?): Int = 0

        override fun setAttribute(data: SomeIpData?): Int = 0

        override fun setSslConfig(config: SSLConfig?): Int = 0
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.i(TAG, "onBind intent=$intent type=${intent?.type}")
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearCallback()
        BydDataHub.someIpBound = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearCallback()
        BydDataHub.someIpBound = false
        super.onDestroy()
    }
}
