package com.jixiexiaoge.drivingassist.bydprobe

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.concurrent.thread

/**
 * 比亚迪高德路口放大图探针。
 * 高德将渲染好的路口底图缓存在外部存储 `cross_cache_new.dat`（多张 JPEG 首尾相接）。
 * 按 SOI (FF D8 FF) / EOI (FF D9) 切分落盘到 `filesDir/byd_cross/`，供 8888 看板展示。
 */
internal object BydCrossImageProbe {
    private const val TAG = "BydCrossImageProbe"

    private val CANDIDATES = arrayOf(
        "/sdcard/amapauto9/crosscache/crosscache/cross_cache_new.dat",
        "/storage/emulated/0/amapauto9/crosscache/crosscache/cross_cache_new.dat",
        "/sdcard/Android/data/io.dushu.car/files/BydAutoMap/crosscache/cross_cache_new.dat",
    )
    private const val LOCAL_NAME = "cross_src.dat"

    @Volatile private var appCtx: Context? = null
    private val imgs = ArrayList<File>()
    @Volatile private var sourcePath: String = ""
    @Volatile private var lastScanMs: Long = 0L

    fun start(context: Context) {
        appCtx = context.applicationContext
        thread(name = "byd-cross-scan") { scan() }
    }

    @Synchronized
    fun scan(): Int {
        val ctx = appCtx ?: return 0
        val dir = File(ctx.filesDir, "byd_cross")
        if (!dir.exists() && !dir.mkdirs()) return 0
        imgs.clear()
        dir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".jpg")) f.delete()
        }
        lastScanMs = System.currentTimeMillis()

        val cands = ArrayList<File>()
        for (p in CANDIDATES) {
            val f = File(p)
            if (f.exists() && f.length() > 1024L) cands.add(f)
        }
        ctx.getExternalFilesDir(null)?.let { ext ->
            val f = File(ext, LOCAL_NAME)
            if (f.exists() && f.length() > 1024L) cands.add(f)
        }
        val f0 = File(ctx.filesDir, LOCAL_NAME)
        if (f0.exists() && f0.length() > 1024L) cands.add(f0)

        var data: ByteArray? = null
        var src: File? = null
        val errors = ArrayList<String>()
        for (f in cands) {
            try {
                data = readAll(f)
                src = f
                break
            } catch (t: Throwable) {
                errors.add("${f.absolutePath} -> ${t.javaClass.simpleName}")
            }
        }
        if (data == null || src == null) {
            BydDataHub.add(
                source = "路口图",
                category = "路口图",
                topic = "",
                title = "未找到可读的路口缓存",
                detail = "已试 ${cands.size} 个路径：$errors；兜底：adb push cross_cache_new.dat 到 " +
                    "/sdcard/Android/data/${ctx.packageName}/files/$LOCAL_NAME 后点「重扫路口图」",
                rawHex = "",
            )
            return 0
        }
        sourcePath = src.absolutePath

        val ranges = splitJpeg(data)
        var idx = 0
        for (r in ranges) {
            val len = r[1] - r[0]
            if (len < 2048) continue
            try {
                val out = File(dir, "cross_$idx.jpg")
                FileOutputStream(out).use { fos -> fos.write(data, r[0], len) }
                imgs.add(out)
                idx++
            } catch (t: Throwable) {
                Log.e(TAG, "write cross_$idx", t)
            }
        }
        BydDataHub.add(
            source = "路口图",
            category = "路口图",
            topic = "",
            title = "路口大图已载入",
            detail = "source=$sourcePath 共 ${imgs.size} 张 / ${data.size} 字节",
            rawHex = "",
        )
        return imgs.size
    }

    private fun readAll(f: File): ByteArray = RandomAccessFile(f, "r").use { raf ->
        val len = raf.length()
        require(len in 1L..32L * 1024L * 1024L) { "cross cache size invalid: $len" }
        ByteArray(len.toInt()).also { raf.readFully(it) }
    }

    private fun splitJpeg(d: ByteArray): List<IntArray> {
        val soi = ArrayList<Int>()
        var i = 0
        while (i + 2 < d.size) {
            if ((d[i].toInt() and 0xFF) == 0xFF &&
                (d[i + 1].toInt() and 0xFF) == 0xD8 &&
                (d[i + 2].toInt() and 0xFF) == 0xFF
            ) {
                soi.add(i)
                i += 2
            }
            i++
        }
        val out = ArrayList<IntArray>()
        for (k in soi.indices) {
            val start = soi[k]
            val limit = if (k + 1 < soi.size) soi[k + 1] else d.size
            var end = -1
            var j = limit - 2
            while (j > start) {
                if ((d[j].toInt() and 0xFF) == 0xFF && (d[j + 1].toInt() and 0xFF) == 0xD9) {
                    end = j + 2
                    break
                }
                j--
            }
            if (end > start) out.add(intArrayOf(start, end))
        }
        return out
    }

    @Synchronized
    fun get(i: Int): File? = if (i in 0 until imgs.size) imgs[i] else null

    @Synchronized
    fun list(): JSONObject {
        val o = JSONObject()
        runCatching {
            val arr = JSONArray()
            for (i in imgs.indices) {
                arr.put(JSONObject().apply {
                    put("i", i)
                    put("bytes", imgs[i].length())
                })
            }
            o.put("count", imgs.size)
            o.put("source", sourcePath)
            o.put("scannedAt", lastScanMs)
            o.put("items", arr)
        }
        return o
    }
}
