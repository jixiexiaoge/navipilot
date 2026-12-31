package com.jixiexiaoge.drivingassist.bydprobe

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.util.Log
import com.navipilot.amap2tesla.projection.RunMode
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** 纯 Binder 探针：绑定比亚迪高德 `SDService`，将 TBT / 车道图标码 / 诱导箭头图写入 [BydDataHub] */
internal object BydSdProbe {
    private const val TAG = "BydSdProbe"
    private const val SD_ACTION = "action.com.autosdk.sr.SDService"
    private val SD_PKG = RunMode.BYD_AMAP.packageName
    private const val DESCRIPTOR_SD = "com.autosdk.sr.ISDAidlInterface"
    private const val DESCRIPTOR_CB = "com.autosdk.sr.listener.ISDRouteCallBack"
    private const val TX_REGISTER = 3
    private const val TX_REQUEST_TBT = 4

    @Volatile private var sdBinder: IBinder? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var running = false
    @Volatile private var retrying = false

    private val handler = Handler(Looper.getMainLooper())

    private val pollTask = object : Runnable {
        override fun run() {
            if (!running) return
            sdBinder?.let { binder ->
                val p = Parcel.obtain()
                val r = Parcel.obtain()
                try {
                    p.writeInterfaceToken(DESCRIPTOR_SD)
                    binder.transact(TX_REQUEST_TBT, p, r, 0)
                    r.readException()
                } catch (t: Throwable) {
                    add("状态", "SD 轮询异常", t.toString())
                } finally {
                    r.recycle()
                    p.recycle()
                }
            }
            if (running) handler.postDelayed(this, 1000L)
        }
    }

    fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        if (running) return
        running = true
        bindOnce()
    }

    fun stop() {
        running = false
        retrying = false
        handler.removeCallbacksAndMessages(null)
        val ctx = appCtx
        if (ctx != null && sdBinder != null) {
            runCatching { ctx.unbindService(conn) }
        }
        sdBinder = null
        BydDataHub.sdBound = false
    }

    private fun bindOnce() {
        val ctx = appCtx ?: return
        if (!running) return
        try {
            val intent = Intent(SD_ACTION).setPackage(SD_PKG)
            val ok = ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
            add("状态", "绑定 SDService", "bindService=$ok pkg=$SD_PKG")
            if (!ok) scheduleReconnect()
        } catch (t: Throwable) {
            add("状态", "绑定 SDService 失败", t.toString())
            scheduleReconnect()
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!running || service == null) return
            sdBinder = service
            BydDataHub.sdBound = true
            add("状态", "SDService 已连接", name?.toString().orEmpty())
            try {
                val p = Parcel.obtain()
                val r = Parcel.obtain()
                try {
                    p.writeInterfaceToken(DESCRIPTOR_SD)
                    p.writeStrongBinder(cb)
                    service.transact(TX_REGISTER, p, r, 0)
                    r.readException()
                } finally {
                    r.recycle()
                    p.recycle()
                }
                add("状态", "回调注册成功", "ISDRouteCallBack")
            } catch (t: Throwable) {
                add("状态", "回调注册失败", t.toString())
            }
            handler.removeCallbacks(pollTask)
            handler.post(pollTask)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            sdBinder = null
            BydDataHub.sdBound = false
            add("状态", "SDService 断开", name?.toString().orEmpty())
            scheduleReconnect()
        }

        override fun onBindingDied(name: ComponentName?) {
            sdBinder = null
            BydDataHub.sdBound = false
            add("状态", "SDService binding died", name?.toString().orEmpty())
            scheduleReconnect()
        }
    }

    private val cb = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return try {
                data.enforceInterface(DESCRIPTOR_CB)
                when (code) {
                    1 -> add("状态", "onNavState", "state=${data.readInt()}")
                    2 -> add("状态", "onDriveSpeed", "speed=${data.readFloat()}")
                    3 -> add("状态", "onLimitSpeed", "limit=${data.readInt()}")
                    4 -> add("状态", "onDayNight", "mode=${data.readInt()}")
                    5 -> add("状态", "onSdActivity", "activity=${data.readInt()}")
                    6 -> add("车道", "onHideLaneInfo", "")
                    7 -> add("引导", "onDirBitmap", "bitmap=${data.readInt() != 0}")
                    8 -> add("引导", "onNextDirBitmap", "bitmap=${data.readInt() != 0}")
                    9 -> parseTbt(data)
                    10 -> add("状态", "onGpsState", "state=${data.readInt()}")
                    11 -> add("状态", "onNavView", "value=${data.readInt()}")
                    12 -> add("状态", "onSdFloatWindow", "value=${data.readInt()}")
                    13 -> add("状态", "onSdFloatPos", "${data.readFloat()},${data.readFloat()}")
                    14 -> parseCruiseContent(data)
                    15 -> add("引导", "onCruiseRoadName", data.readString().orEmpty())
                    16 -> parseCruiseLaneInfo(data)
                    17 -> add("车道", "onCruiseHideLaneInfo", "")
                    18 -> parseTrafficLight(data)
                    19 -> {
                        val lanes = data.createIntArray()
                        add("车道", "onSdLaneArray", lanes?.contentToString().orEmpty())
                    }
                    20 -> parseDirBitmap(data, "byd_dir.png", "onDirBitmapAndMode")
                    21 -> parseDirBitmap(data, "byd_next_dir.png", "onNextDirBitmapAndMode")
                    else -> add("其它", "未知事务 code=$code", "dataSize=${data.dataSize()}")
                }
                reply?.writeNoException()
                true
            } catch (t: Throwable) {
                Log.w(TAG, "onTransact code=$code err=${t.message}")
                reply?.writeNoException()
                true
            }
        }
    }

    private fun parseDirBitmap(data: Parcel, fileName: String, callback: String) {
        val has = data.readInt()
        var bmp: Bitmap? = null
        if (has != 0) {
            bmp = runCatching { Bitmap.CREATOR.createFromParcel(data) }.getOrNull()
        }
        val mode = data.readInt()
        var info = "bitmap=${if (bmp == null) "null" else "${bmp.width}x${bmp.height}"} mode=${mode != 0}"
        val ctx = appCtx
        if (bmp != null && ctx != null) {
            runCatching {
                FileOutputStream(File(ctx.filesDir, fileName)).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                }
                info += " saved=$fileName"
            }
        }
        add("引导", callback, info)
    }

    fun requestTbtNow(): Boolean {
        val b = sdBinder ?: return false
        val p = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            p.writeInterfaceToken(DESCRIPTOR_SD)
            b.transact(TX_REQUEST_TBT, p, r, 0)
            r.readException()
            add("状态", "主动请求 TBT", "ok")
            true
        } catch (t: Throwable) {
            add("状态", "主动请求 TBT 失败", t.toString())
            false
        } finally {
            r.recycle()
            p.recycle()
        }
    }

    private fun parseCruiseContent(p: Parcel) {
        try {
            val o = JSONObject().apply {
                put("speedLimit", p.readInt())
                put("leftDogCamera", p.readInt())
                put("rightDogCamera", p.readInt())
                put("remainDistance", p.readInt())
            }
            add("巡航", "巡航内容", o.toString())
        } catch (t: Throwable) {
            add("巡航", "巡航内容解析异常", t.toString())
        }
    }

    @Suppress("DEPRECATION")
    private fun parseCruiseLaneInfo(p: Parcel) {
        try {
            val cl = BydSdProbe::class.java.classLoader
            val back = p.readArrayList(cl) as? ArrayList<*>
            val front = p.readArrayList(cl) as? ArrayList<*>
            val backExt = p.readArrayList(cl) as? ArrayList<*>
            val frontExt = p.readArrayList(cl) as? ArrayList<*>
            val o = JSONObject().apply {
                put("backLane", toJsonArr(back))
                put("frontLane", toJsonArr(front))
                put("backExtenLane", toJsonArr(backExt))
                put("frontExtenLane", toJsonArr(frontExt))
            }
            add("车道", "巡航车道", o.toString())
        } catch (t: Throwable) {
            add("车道", "巡航车道解析异常", t.toString())
        }
    }

    private fun parseTrafficLight(p: Parcel) {
        try {
            val o = JSONObject().apply {
                put("pathID", p.readLong())
                put("status", p.readInt())
                put("linkID", p.readLong())
                put("segmentIndex", p.readLong())
                put("linkIndex", p.readLong())
                put("lon", p.readDouble())
                put("lat", p.readDouble())
            }
            val li = JSONObject().apply {
                put("waitNum", p.readLong())
                put("dir", p.readInt())
            }
            val states = org.json.JSONArray()
            val n = p.readInt()
            val now = System.currentTimeMillis()
            for (i in 0 until n) {
                if (p.readInt() == 0) continue
                val lightType = p.readInt()
                val stime = p.readLong()
                val etime = p.readLong()
                val s = JSONObject().apply {
                    put("lightType", lightType)
                    put("stime", stime)
                    put("etime", etime)
                    val leftMs = etime - now
                    if (leftMs in 1..599_999) put("leftSec", leftMs / 1000L)
                }
                states.put(s)
            }
            li.put("lightStates", states)
            li.put("desc", p.readString().toString())
            li.put("showType", p.readInt())
            li.put("phase", p.readInt())
            li.put("standardType", p.readInt())
            o.put("lightInfo", li)
            add("红绿灯", "红绿灯倒计时", o.toString())
        } catch (t: Throwable) {
            add("红绿灯", "红绿灯解析异常", t.toString())
        }
    }

    private fun toJsonArr(list: ArrayList<*>?): org.json.JSONArray {
        val a = org.json.JSONArray()
        if (list != null) {
            for (v in list) a.put((v as? Number)?.toInt() ?: -1)
        }
        return a
    }

    private fun parseTbt(p: Parcel) {
        val has = p.readInt()
        if (has == 0) {
            add("引导", "onSdTBTInfo", "null")
            return
        }
        try {
            val o = JSONObject().apply {
                put("distance", p.readInt())
                put("nextRoute", p.readString())
                put("dist", p.readString())
                put("etaTime", p.readString())
                put("etaArrival", p.readInt())
                put("trafficLight", p.readInt())
                put("hasNext", p.readByte().toInt() != 0)
                put("nextRoad", p.readString())
                put("hasExit", p.readByte().toInt() != 0)
                put("exitName", p.readString())
                put("exitDir", p.readString())
            }
            add("引导", "onSdTBTInfo", o.toString())
        } catch (t: Throwable) {
            add("引导", "onSdTBTInfo 解析异常", t.toString())
        }
    }

    private fun scheduleReconnect() {
        if (!running || retrying) return
        retrying = true
        handler.postDelayed({
            retrying = false
            if (running && sdBinder == null) bindOnce()
        }, 2500L)
    }

    private fun add(cat: String, title: String, detail: String) {
        BydDataHub.add("AIDL", cat, "", title, detail, "")
    }
}
