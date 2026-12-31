package com.jixiexiaoge.drivingassist.bydprobe

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 比亚迪高德 8888 探针统一数据总线：
 * 接收 SOME/IP、SDService AIDL、ProtocolService、MagSpaceContentProvider、广播与指令记录。
 */
internal object BydDataHub {
    private const val TAG = "BydDataHub"
    private const val MAX_EVENTS = 8000

    private val events = ArrayDeque<JSONObject>()
    private val topicCounts = LinkedHashMap<String, Int>()
    private val categoryCounts = LinkedHashMap<String, Int>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var seq = 0L

    @Volatile var startMs: Long = System.currentTimeMillis()
    @Volatile var lastEventMs: Long = 0L
    @Volatile var someIpBound: Boolean = false
    @Volatile var someIpClientBound: Boolean = false
    @Volatile var sdBound: Boolean = false
    @Volatile var protocolBound: Boolean = false
    @Volatile var someIpEventTotal: Int = 0
    @Volatile var aidlEventTotal: Int = 0
    @Volatile var deviceIp: String = ""

    fun add(
        source: String,
        category: String,
        topic: String,
        title: String,
        detail: String,
        rawHex: String,
    ) {
        var added = false
        synchronized(this) {
            try {
                val e = JSONObject().apply {
                    put("id", ++seq)
                    put("time", timeFmt.format(Date()))
                    put("source", source)
                    put("category", category.ifEmpty { "其它" })
                    put("topic", topic)
                    put("title", title)
                    put("detail", detail)
                    put("raw", rawHex)
                }
                events.addLast(e)
                while (events.size > MAX_EVENTS) events.removeFirst()

                if (topic.isNotEmpty()) {
                    topicCounts[topic] = (topicCounts[topic] ?: 0) + 1
                }
                val cat = e.getString("category")
                categoryCounts[cat] = (categoryCounts[cat] ?: 0) + 1
                lastEventMs = System.currentTimeMillis()
                if (source == "SOME/IP") {
                    someIpEventTotal++
                } else if (source == "AIDL") {
                    aidlEventTotal++
                }
                added = true
            } catch (t: Throwable) {
                Log.e(TAG, "add fail", t)
            }
        }
        if (added) {
            runCatching {
                BydNaviBridge.onDataEvent(source, topic, title, detail)
            }.onFailure { t ->
                Log.e(TAG, "onDataEvent fail", t)
            }
        }
    }

    @Synchronized
    fun clear() {
        events.clear()
        topicCounts.clear()
        categoryCounts.clear()
        someIpEventTotal = 0
        aidlEventTotal = 0
        startMs = System.currentTimeMillis()
    }

    @Synchronized
    fun snapshot(since: Long): JSONObject {
        val out = JSONObject()
        try {
            val picked = ArrayList<JSONObject>()
            for (e in events) {
                if (e.optLong("id") > since) picked.add(e)
            }
            val from = (picked.size - 400).coerceAtLeast(0)
            val arr = JSONArray()
            for (i in from until picked.size) arr.put(picked[i])

            out.put("events", arr)
            out.put("lastId", seq)
            out.put("buffered", events.size)
            out.put("someIpBound", someIpBound)
            out.put("sdBound", sdBound)
            out.put("protocolBound", protocolBound)
            out.put("someIpEvents", someIpEventTotal)
            out.put("aidlEvents", aidlEventTotal)
            out.put("uptimeMs", System.currentTimeMillis() - startMs)
            out.put("lastEventMs", lastEventMs)
            out.put("deviceIp", deviceIp)

            val topics = JSONArray()
            for ((k, v) in topicCounts) {
                topics.put(JSONObject().apply {
                    put("id", k)
                    put("count", v)
                })
            }
            out.put("topics", topics)

            val cats = JSONArray()
            for ((k, v) in categoryCounts) {
                cats.put(JSONObject().apply {
                    put("name", k)
                    put("count", v)
                })
            }
            out.put("categories", cats)
        } catch (t: Throwable) {
            Log.e(TAG, "snapshot fail", t)
        }
        return out
    }

    @Synchronized
    fun latestByTopic(topic: String): JSONObject? {
        var found: JSONObject? = null
        for (e in events) {
            if (e.optString("topic") == topic) found = e
        }
        return found
    }

    @Synchronized
    fun exportAll(): JSONArray {
        val arr = JSONArray()
        for (e in events) arr.put(e)
        return arr
    }

    fun dashboard(): JSONObject {
        val v2Snapshot = runCatching { BydNaviBridge.statusSnapshot() }.getOrElse { JSONObject() }
        val out = JSONObject()
        synchronized(this) {
            try {
                val topics = LinkedHashMap<String, JSONObject>()
                val aidl = LinkedHashMap<String, JSONObject>()
                val provider = LinkedHashMap<String, JSONObject>()
                val protocol = LinkedHashMap<String, JSONObject>()
                val broadcast = LinkedHashMap<String, JSONObject>()
                val cmd = LinkedHashMap<String, JSONObject>()
                for (e in events) {
                    val src = e.optString("source")
                    val topic = e.optString("topic")
                    when {
                        src == "SOME/IP" && topic.isNotEmpty() -> topics[topic] = e
                        src == "AIDL" -> aidl[e.optString("title")] = e
                        src == "Provider" -> provider[e.optString("title")] = e
                        src == "Protocol" -> protocol[e.optString("title")] = e
                        src == "Broadcast" -> broadcast[e.optString("title")] = e
                        src == "主动指令" || src == "路口图" -> cmd["$src·${e.optString("title")}"] = e
                    }
                }
                out.put("topics", JSONObject(topics))
                out.put("aidl", JSONObject(aidl))
                out.put("provider", JSONObject(provider))
                out.put("protocol", JSONObject(protocol))
                out.put("broadcast", JSONObject(broadcast))
                out.put("cmd", JSONObject(cmd))
                out.put("cross", BydCrossImageProbe.list())
                out.put("v2", v2Snapshot)
            out.put("feed", JSONObject().apply {
                put("direct", true)
                put("connected", someIpBound)
            })
            BydSomeIpClientService.INSTANCE?.let { cs ->
                out.put("client", cs.statusJson())
            }
            out.put("inject", BydInjectProbe.statusJson())
            out.put("someIpBound", someIpBound)
            out.put("someIpClientBound", someIpClientBound)
            out.put("sdBound", sdBound)
            out.put("protocolBound", protocolBound)
            out.put("someIpEvents", someIpEventTotal)
            out.put("aidlEvents", aidlEventTotal)
            out.put("uptimeMs", System.currentTimeMillis() - startMs)
            out.put("lastEventMs", lastEventMs)
            out.put("deviceIp", deviceIp)
            } catch (t: Throwable) {
                Log.e(TAG, "dashboard fail", t)
            }
        }
        return out
    }
}
