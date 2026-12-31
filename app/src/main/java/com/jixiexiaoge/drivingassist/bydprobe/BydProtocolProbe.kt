package com.jixiexiaoge.drivingassist.bydprobe

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import com.navipilot.amap2tesla.projection.RunMode

/**
 * ProtocolService 探针：绑定比亚迪高德 `ProtocolService`，
 * 轮询 `getMapState(type)` / `getNaviState()` 并接收 `IProtocolCallback` JSON 推送。
 */
internal object BydProtocolProbe {
    private const val ACTION = "action.com.autosdk.protocol.ProtocolService"
    private val PKG = RunMode.BYD_AMAP.packageName
    private const val DESC = "com.autosdk.protocol.IProtocolAidlInterface"
    private const val CB_DESC = "com.autosdk.protocol.listener.IProtocolCallback"
    private const val TX_REG_CB = 2
    private const val TX_GET_NAVI_STATE = 4
    private const val TX_GET_MAP_STATE = 7

    private val MAP_TYPES = intArrayOf(0, 1, 2, 4, 21, 23, 24)
    private val MAP_NAMES = arrayOf("路线页", "导航中", "前台", "途经点", "地图状态", "页面信息", "导航播报")

    @Volatile private var svc: IBinder? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var running = false
    @Volatile private var retrying = false

    private val handler = Handler(Looper.getMainLooper())

    private val pollTask = object : Runnable {
        override fun run() {
            if (!running) return
            svc?.let { binder ->
                for (i in MAP_TYPES.indices) {
                    val json = getMapState(binder, MAP_TYPES[i])
                    if (!json.isNullOrEmpty()) {
                        add("状态 ${MAP_TYPES[i]} · ${MAP_NAMES[i]}", json)
                    }
                }
                add("导航状态", getNaviState(binder).toString())
            }
            if (running) handler.postDelayed(this, 2500L)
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
        if (ctx != null && svc != null) {
            runCatching { ctx.unbindService(conn) }
        }
        svc = null
        BydDataHub.protocolBound = false
    }

    private fun bindOnce() {
        val ctx = appCtx ?: return
        if (!running) return
        try {
            val intent = Intent(ACTION).setPackage(PKG)
            val ok = ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
            add("绑定", "bindService=$ok")
            if (!ok) reconnect()
        } catch (t: Throwable) {
            add("绑定失败", t.toString())
            reconnect()
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (!running || binder == null) return
            svc = binder
            BydDataHub.protocolBound = true
            add("连接", name?.toString().orEmpty())
            try {
                val p = Parcel.obtain()
                val r = Parcel.obtain()
                try {
                    p.writeInterfaceToken(DESC)
                    p.writeStrongBinder(cb)
                    binder.transact(TX_REG_CB, p, r, 0)
                    r.readException()
                    add("回调注册", "IProtocolCallback")
                } finally {
                    r.recycle()
                    p.recycle()
                }
            } catch (t: Throwable) {
                add("回调注册失败", t.toString())
            }
            handler.removeCallbacks(pollTask)
            handler.postDelayed(pollTask, 300L)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            svc = null
            BydDataHub.protocolBound = false
            add("断开", name?.toString().orEmpty())
            reconnect()
        }

        override fun onBindingDied(name: ComponentName?) {
            svc = null
            BydDataHub.protocolBound = false
            add("bindingDied", name?.toString().orEmpty())
            reconnect()
        }
    }

    private val cb = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return try {
                data.enforceInterface(CB_DESC)
                when (code) {
                    2 -> add("JSON 推送", data.readString().orEmpty())
                    3 -> add("Success 推送", data.readString().orEmpty())
                }
                reply?.writeNoException()
                true
            } catch (_: Throwable) {
                reply?.writeNoException()
                true
            }
        }
    }

    fun activeQuery(what: String, arg: Int): String {
        val b = svc ?: return """{"error":"ProtocolService 未绑定"}"""
        if (what == "navi") {
            val on = getNaviState(b)
            add("主动查询 导航状态", "navigating=$on")
            return """{"navigating":$on}"""
        }
        val json = getMapState(b, arg)
        add("主动查询 地图状态[$arg]", json.orEmpty())
        return json?.takeIf { it.isNotBlank() } ?: "{}"
    }

    private fun getMapState(b: IBinder, type: Int): String? {
        val p = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            p.writeInterfaceToken(DESC)
            p.writeInt(type)
            b.transact(TX_GET_MAP_STATE, p, r, 0)
            r.readException()
            r.readString()
        } catch (_: Throwable) {
            null
        } finally {
            r.recycle()
            p.recycle()
        }
    }

    private fun getNaviState(b: IBinder): Boolean {
        val p = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            p.writeInterfaceToken(DESC)
            b.transact(TX_GET_NAVI_STATE, p, r, 0)
            r.readException()
            r.readInt() != 0
        } catch (_: Throwable) {
            false
        } finally {
            r.recycle()
            p.recycle()
        }
    }

    private fun reconnect() {
        if (!running || retrying) return
        retrying = true
        handler.postDelayed({
            retrying = false
            if (running && svc == null) bindOnce()
        }, 2500L)
    }

    private fun add(title: String, detail: String) {
        BydDataHub.add("Protocol", "Protocol", "", title, detail, "")
    }
}
