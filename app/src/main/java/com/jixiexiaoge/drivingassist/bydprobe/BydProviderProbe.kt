package com.jixiexiaoge.drivingassist.bydprobe

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/**
 * MagSpaceContentProvider 探针：读取比亚迪高德暴露的 8 张导航摘要表。
 */
internal object BydProviderProbe {
    private const val TAG = "BydProviderProbe"
    private const val BASE = "content://com.byd.naviauto.mapprovider/"
    private val TARGETS = arrayOf(
        "naviresult/" to "导航结果",
        "navipoi/" to "起终点 POI",
        "viapoi/" to "途经点",
        "tunnelresult/" to "隧道",
        "naviroutefeatures/" to "道路特征",
        "walkpoi/" to "步行终点",
        "favoritepoi/" to "家 / 公司",
        "mapsupportedfunction/" to "能力声明",
    )

    @Volatile private var appCtx: Context? = null
    @Volatile private var running = false
    private val handler = Handler(Looper.getMainLooper())

    private val pollTask = object : Runnable {
        override fun run() {
            if (!running) return
            for ((path, label) in TARGETS) read(path, label)
            if (running) handler.postDelayed(this, 3000L)
        }
    }

    fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        if (running) return
        running = true
        handler.post(pollTask)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(pollTask)
    }

    private fun read(path: String, label: String) {
        val ctx = appCtx ?: return
        try {
            ctx.contentResolver.query(Uri.parse(BASE + path), null, null, null, null)?.use { c ->
                val out = JSONObject().apply { put("_rows", c.count) }
                if (c.moveToFirst()) {
                    val first = JSONObject()
                    for (i in 0 until c.columnCount) {
                        val k = c.getColumnName(i)
                        val v = runCatching { c.getString(i) }.getOrDefault("(blob)")
                        first.put(k, v ?: "")
                    }
                    out.put("first", first)
                }
                add(label, out.toString())
            } ?: add(label, "{\"cursor\":null}")
        } catch (t: Throwable) {
            add(label, "{\"error\":\"${t.javaClass.simpleName}\"}")
            Log.w(TAG, "$path fail: ${t.message}")
        }
    }

    private fun add(title: String, detail: String) {
        BydDataHub.add("Provider", "Provider", "", title, detail, "")
    }
}
