package com.jixiexiaoge.drivingassist.bydprobe

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 比亚迪高德直连 SOME/IP 输入侧服务（内置于 CP 搭子，取代独立探针 `SomeIpClientService`）。
 *
 * 修改后的比亚迪高德 `SomeIpClientProxyImpl` 直接 bind 本服务；
 * 高德订阅 topic 后，CP 搭子可通过 [push] / [BydInjectProbe] 将车速、位置、IMU 等推回高德。
 */
class BydSomeIpClientService : Service() {

    companion object {
        private const val TAG = "BydSomeIpClient"
        private const val DESC = "ts.car.someip.sdk.ISomeIpClientInterface"
        private const val CB_DESC = "ts.car.someip.sdk.ISomeIpCallback"

        private val AVAILABLE = longArrayOf(
            1125942857203713L, // VEHICLE_POSITION_INFO
            1125951447269377L, // OBSTACLE_INFO
            1125960037335041L, // PLANNING_LINE_INFO
            1125955742302210L, // PILOT_STATUS
            1125955742302211L, // PILOT_ALARM
        )

        private val AVAILABLE_DESC = arrayOf(
            "vehicle_position",
            "obstacle_info",
            "planning_line",
            "pilot_status",
            "pilot_alarm",
        )

        @Volatile
        var INSTANCE: BydSomeIpClientService? = null
            private set

        private fun varint(o: ByteArrayOutputStream, value: Long) {
            var v = value
            while ((v and 0x7FL.inv()) != 0L) {
                o.write(((v and 0x7FL) or 0x80L).toInt())
                v = v ushr 7
            }
            o.write(v.toInt())
        }

        private fun tag(o: ByteArrayOutputStream, field: Int, wire: Int) {
            varint(o, (field.toLong() shl 3) or wire.toLong())
        }

        private fun putDouble(o: ByteArrayOutputStream, field: Int, v: Double) {
            tag(o, field, 1)
            val bits = java.lang.Double.doubleToLongBits(v)
            for (i in 0 until 8) o.write(((bits ushr (8 * i)) and 0xFFL).toInt())
        }

        private fun putFloat(o: ByteArrayOutputStream, field: Int, v: Float) {
            tag(o, field, 5)
            val bits = java.lang.Float.floatToIntBits(v)
            for (i in 0 until 4) o.write((bits ushr (8 * i)) and 0xFF)
        }

        private fun putInt(o: ByteArrayOutputStream, field: Int, v: Long) {
            if (v == 0L) return
            tag(o, field, 0)
            varint(o, v)
        }

        private fun putPackedInt(o: ByteArrayOutputStream, field: Int, arr: IntArray?) {
            if (arr == null || arr.isEmpty()) return
            val inner = ByteArrayOutputStream()
            for (v in arr) varint(inner, v.toLong())
            tag(o, field, 2)
            varint(o, inner.size().toLong())
            val b = inner.toByteArray()
            o.write(b, 0, b.size)
        }

        fun buildVehiclePosition(
            lat: Double,
            lon: Double,
            heading: Double,
            speed: Double,
            accel: Double,
            laneId: Int,
            laneNum: Int,
            laneSeq: Int,
            onLaneOffset: Double,
            leftOffset: Double,
            rightOffset: Double,
            targetCruise: Float,
            targetLanes: IntArray?,
        ): ByteArray {
            val s = ByteArrayOutputStream(256)
            putDouble(s, 14, System.currentTimeMillis() / 1000.0)
            putDouble(s, 3, lon)
            putDouble(s, 4, lat)
            putDouble(s, 6, heading)
            putDouble(s, 9, speed)
            putDouble(s, 10, accel)
            putInt(s, 16, laneId.toLong())
            putInt(s, 17, 0)
            putDouble(s, 18, onLaneOffset)
            putInt(s, 19, laneSeq.toLong())
            putInt(s, 20, laneNum.toLong())
            putDouble(s, 21, leftOffset)
            putDouble(s, 22, rightOffset)
            putDouble(s, 23, 0.0)
            putDouble(s, 24, 0.0)
            putDouble(s, 28, 1.0)
            putFloat(s, 34, targetCruise)
            putPackedInt(s, 35, targetLanes)

            val struct = s.toByteArray()
            val out = ByteArrayOutputStream(struct.size + 16)
            tag(out, 1, 2)
            varint(out, struct.size.toLong())
            out.write(struct, 0, struct.size)
            return out.toByteArray()
        }

        fun buildImu(
            gx: Double,
            gy: Double,
            gz: Double,
            ax: Double,
            ay: Double,
            az: Double,
            counter: Int,
        ): ByteArray {
            val s = ByteArrayOutputStream(128)
            putInt(s, 1, 0)
            putInt(s, 2, (counter and 0xFFFF).toLong())
            putDouble(s, 3, gx)
            putDouble(s, 4, gy)
            putDouble(s, 5, gz)
            putDouble(s, 6, ax)
            putDouble(s, 7, ay)
            putDouble(s, 8, az)
            putInt(s, 9, 1)
            putDouble(s, 10, 35.0)
            putDouble(s, 11, System.currentTimeMillis() * 1000.0)
            tag(s, 12, 0)
            varint(s, 1)

            val struct = s.toByteArray()
            val out = ByteArrayOutputStream(struct.size + 8)
            tag(out, 1, 2)
            varint(out, struct.size.toLong())
            out.write(struct, 0, struct.size)
            return out.toByteArray()
        }
    }

    @Volatile
    private var clientCb: IBinder? = null

    private val deathRecipient = IBinder.DeathRecipient {
        Log.w(TAG, "高德 binderDied，清理 clientCb")
        clearClientCb()
    }

    private fun clearClientCb() {
        val old = clientCb
        clientCb = null
        if (old != null) {
            runCatching { old.unlinkToDeath(deathRecipient, 0) }
        }
        BydDataHub.someIpClientBound = false
    }

    private val subscribed = CopyOnWriteArrayList<Long>()

    @Volatile
    private var availCalls: Int = 0

    @Volatile
    private var pushCount: Int = 0

    @Volatile
    private var lastPushTopic: Long = 0L

    @Volatile
    private var lastNote: String = "未连接"

    override fun onCreate() {
        super.onCreate()
        INSTANCE = this
        Log.i(TAG, "BydSomeIpClientService created")
    }

    override fun onDestroy() {
        if (INSTANCE === this) INSTANCE = null
        clearClientCb()
        super.onDestroy()
    }

    fun wantVehiclePos(): Boolean =
        subscribed.contains(1125942857203713L) || subscribed.contains(3096267694145536L)

    fun isConnected(): Boolean = clientCb != null

    private fun isAllowedCaller(): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val pkgs = runCatching { packageManager.getPackagesForUid(uid) }.getOrNull() ?: return false
        return "io.dushu.car" in pkgs
    }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, d: Parcel, r: Parcel?, flags: Int): Boolean {
            if (!isAllowedCaller()) return false
            try {
                when (code) {
                    1 -> { // registerCallback
                        d.enforceInterface(DESC)
                        val newCb = d.readStrongBinder()
                        clearClientCb()
                        clientCb = newCb
                        runCatching { newCb?.linkToDeath(deathRecipient, 0) }
                        lastNote = "高德已注册回调"
                        Log.i(TAG, "registerCallback -> $newCb")
                        notifyServiceStatus(true)
                        BydDataHub.someIpClientBound = newCb != null
                        BydDataHub.add("输入侧", "连接", "", "高德已连接 BydSomeIpClientService", "", "")
                        r?.writeNoException()
                        return true
                    }
                    2 -> { // unregisterCallback
                        d.enforceInterface(DESC)
                        val cb = d.readStrongBinder()
                        if (cb == null || clientCb === cb) {
                            clearClientCb()
                            lastNote = "高德注销回调"
                        }
                        r?.writeNoException()
                        return true
                    }
                    3 -> { // isServiceReady
                        d.enforceInterface(DESC)
                        r?.writeNoException()
                        r?.writeInt(1)
                        return true
                    }
                    4, 8 -> { // startClient / subscribe
                        d.enforceInterface(DESC)
                        val id = d.readLong()
                        if (!subscribed.contains(id)) subscribed.add(id)
                        lastNote = (if (code == 4) "订阅服务 " else "订阅 topic ") + id
                        Log.i(TAG, lastNote)
                        BydDataHub.add(
                            "输入侧",
                            "订阅",
                            "",
                            if (code == 4) "startClient" else "subscribe",
                            id.toString(),
                            "",
                        )
                        r?.writeNoException()
                        r?.writeInt(0)
                        return true
                    }
                    5, 9 -> { // stopClient / unsubscribe
                        d.enforceInterface(DESC)
                        val id = d.readLong()
                        subscribed.remove(id)
                        r?.writeNoException()
                        r?.writeInt(0)
                        return true
                    }
                    6, 7 -> { // startClients / stopClients
                        d.enforceInterface(DESC)
                        if (code == 6) {
                            for (t in AVAILABLE) if (!subscribed.contains(t)) subscribed.add(t)
                            lastNote = "订阅全部"
                        } else {
                            subscribed.clear()
                            lastNote = "取消全部订阅"
                        }
                        r?.writeNoException()
                        r?.writeInt(0)
                        return true
                    }
                    14 -> { // getAvailableEvents
                        d.enforceInterface(DESC)
                        availCalls++
                        r?.writeNoException()
                        if (r != null) writeEventList(r)
                        lastNote = "已上报可用 event 列表"
                        return true
                    }
                    10, 11, 12, 13 -> { // request / requestNoResponse / setAttribute / getAttribute
                        d.enforceInterface(DESC)
                        r?.writeNoException()
                        r?.writeInt(0)
                        return true
                    }
                    else -> return super.onTransact(code, d, r, flags)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "onTransact $code fail: ${t.message}")
                return false
            }
        }
    }

    private fun writeEventList(r: Parcel) {
        r.writeInt(AVAILABLE.size)
        for (i in AVAILABLE.indices) {
            r.writeInt(1)
            r.writeLong(AVAILABLE[i])
            r.writeInt(1)
            r.writeString(AVAILABLE_DESC[i])
        }
    }

    private fun notifyServiceStatus(ready: Boolean) {
        val cb = clientCb ?: return
        val p = Parcel.obtain()
        val rp = Parcel.obtain()
        try {
            p.writeInterfaceToken(CB_DESC)
            p.writeInt(if (ready) 1 else 0)
            cb.transact(2, p, rp, 0)
            rp.readException()
        } catch (t: Throwable) {
            Log.w(TAG, "onHalServiceStatus fail: ${t.message}")
        } finally {
            p.recycle()
            rp.recycle()
        }
    }

    fun push(topic: Long, payload: ByteArray?): Boolean {
        val cb = clientCb ?: return false
        if (payload == null) return false
        val p = Parcel.obtain()
        val rp = Parcel.obtain()
        return try {
            p.writeInterfaceToken(CB_DESC)
            p.writeLong(topic)
            p.writeLong(System.currentTimeMillis())
            p.writeInt(payload.size)
            p.writeByteArray(payload)
            cb.transact(1, p, rp, 0)
            rp.readException()
            pushCount++
            lastPushTopic = topic
            true
        } catch (t: Throwable) {
            Log.w(TAG, "push fail topic=$topic: ${t.message}")
            false
        } finally {
            p.recycle()
            rp.recycle()
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.i(TAG, "onBind type=${intent?.type}")
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearClientCb()
        return super.onUnbind(intent)
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        put("connected", clientCb != null)
        put("availCalls", availCalls)
        put("subscribed", JSONArray(subscribed.toList()))
        put("pushCount", pushCount)
        put("lastTopic", lastPushTopic)
        put("note", lastNote)
    }
}
