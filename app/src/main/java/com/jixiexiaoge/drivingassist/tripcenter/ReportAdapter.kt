package com.jixiexiaoge.drivingassist.tripcenter

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 行程报告 JSON → [TripReport] 的**唯一**适配层（2026-11-27，2026-11-28 按车端真实报文重写）。
 *
 * ## 车端的真实形状（`dashcam/report.py:build_route_report`）
 *
 * ```json
 * {"ok":true,"route":"…","source":"rlog","segments":12,"hasData":true,
 *  "time":{"totalSec":754.2,"autoRatioPct":63.7,"manualGasMs":"02:31","startClock":"08:10:00",…},
 *  "distance":{"totalKm":14.23,"autoKm":10.12,"avgSpeedKmh":67.9,…},
 *  "events":{"hardAccel":{"count":1,"items":[{"clock":"08:12:01","peak":2.61}]},…},
 *  "extras":{"disengageCount":2,"disengageCauses":{"brake":2},"warnCounts":{"fcw":0,…}}}
 * ```
 *
 * 上一版全部按**扁平键**读（`distanceM` / `durationMs` / `assistRatio` …），而车端是
 * **两层嵌套 + 不同单位**（km、秒、0..100 百分比），于是报告页核心数字全是 `--`。
 * 这一版按嵌套读，同时保留扁平键兜底（其它固件/旧版本仍在用）。
 *
 * ## 仍然坚持的两件事
 *
 * 1. **不造数**：取不到就是 null，UI 显示 `--`，绝不补 0；
 * 2. **不把 JSON 源码丢给用户**：`extras` 里的对象/数组要么展开成一层的可读键值，
 *    要么交给事件列表，绝不 `toString()` 一坨花括号。
 */
internal object ReportAdapter {

    /**
     * @param routeId 请求用的 route，车端响应里没有 route 字段时用它兜底
     * @param requestedSource 请求时指定的 source（rlog/qlog），响应里没有就用它
     */
    fun parseReport(json: String, routeId: String, requestedSource: String): TripReport {
        val root = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull()
            ?: throw TripError.ParseFailed("report", "顶层不是 JSON 对象")
        // 车端常见包装 {"ok":true,"data":{...}} / {"report":{...}}
        val body = root.get("data")?.asObjectOrNull()
            ?: root.get("report")?.asObjectOrNull()
            ?: root

        val time = body.get("time")?.asObjectOrNull()
        val distance = body.get("distance")?.asObjectOrNull()
        val extras = body.get("extras")?.asObjectOrNull()

        // 1. 总里程：distance.totalKm（km→m）优先，扁平米值兜底
        val distanceM = distance?.numberOrNull("totalKm", "total")
            ?.let { it * 1000.0 }
            ?: body.doubleOrNull("distanceM", "distance_m", "totalDistance")

        // 2. 总时长：time.totalSec（秒→毫秒）优先，扁平毫秒值兜底
        val durationMs = time?.numberOrNull("totalSec")
            ?.let { (it * 1000.0).toLong() }
            ?: body.longOrNull("durationMs", "duration_ms", "totalDuration")

        // 3. 人工接管：time.manualGasSec / manualGasMs（车端的 Ms 是 MM:SS 文本）
        val manualGasSec = time?.let { readManualGasSec(it) } ?: readManualGasSec(body)
        val manualGasText = time?.stringOrNull("manualGasMs", "manualGasText")
            ?: body.stringOrNull("manualGasMs", "manualGasSec", "manualGas")

        // 4. 辅助时间占比：time.autoRatioPct（0..100）→ 0..1
        val assistRatio = time?.let { readRatio(it) } ?: readRatio(body)

        // 5. 辅助里程：distance.autoKm（km→m）
        val assistDistM = distance?.numberOrNull("autoKm", "assistKm")
            ?.let { it * 1000.0 }
            ?: body.doubleOrNull("assistDistanceM", "assistDistance", "enabledDistance", "autoDistanceM")

        return TripReport(
            routeId = body.stringOrNull("route", "routeId", "route_id") ?: routeId,
            hasData = body.boolOrNull("hasData") ?: true,
            distanceM = distanceM,
            durationMs = durationMs,
            manualGasSec = manualGasSec,
            manualGasText = manualGasText,
            assistTimeRatio = assistRatio,
            assistDistanceM = assistDistM,
            // 报告里已经算好的事件，与【事件】Tab 共用同一份解析（见 parseReportEvents）
            events = parseReportEvents(body),
            extras = buildReadableExtras(body, time, distance, extras),
            source = body.stringOrNull("source") ?: requestedSource,
            // 车端若明确报了缺段/缺日志，就标 partial；不主动"推算"完整性
            partial = body.boolOrNull("partial", "incomplete", "hasMissing") == true ||
                body.stringOrNull("note")?.contains("缺") == true,
        )
    }

    // ── 陷阱 1：manualGasMs 可能是 MM:SS ──────────────────────────────

    /**
     * 人工接管时长（秒）。
     *
     * 三条路依次尝试，**顺序不能换**：
     * 1. `manualGasSec` 数值 —— 名字就叫秒，最可信；
     * 2. `manualGasMs` 若是字符串 → 按 `MM:SS` / `HH:MM:SS` 解析（车端就是这么给的）；
     * 3. `manualGasMs` 若是数字 → 才当毫秒除以 1000。
     */
    fun readManualGasSec(body: JsonObject): Long? = readDurationSec(body, "manualGasSec", "manualGasMs")

    /** 同一套"数字秒优先、文本 MM:SS、数字毫秒兜底"的口径，给刹车/方向盘接管等复用。 */
    private fun readDurationSec(body: JsonObject, numberKey: String, textKey: String): Long? {
        body.numberOrNull(numberKey)?.let { return it.toLong() }
        val raw = body.get(textKey) ?: return null
        if (raw.isJsonNull || !raw.isJsonPrimitive) return null
        val primitive = raw.asJsonPrimitive
        if (primitive.isString) return parseClockToSec(primitive.asString)
        if (primitive.isNumber) return (primitive.asDouble / 1000.0).toLong()
        return null
    }

    /**
     * `MM:SS` / `HH:MM:SS` / 纯秒数 → 秒。
     *
     * 非法输入返回 null 而不是 0：0 会被展示成"接管 0 秒"，那是编造事实。
     */
    fun parseClockToSec(text: String): Long? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.contains(':')) return trimmed.toDoubleOrNull()?.toLong()
        val parts = trimmed.split(':')
        if (parts.size !in 2..3) return null
        val numbers = parts.map { it.trim().toDoubleOrNull() ?: return null }
        return when (numbers.size) {
            2 -> (numbers[0] * 60 + numbers[1]).toLong()
            else -> (numbers[0] * 3600 + numbers[1] * 60 + numbers[2]).toLong()
        }
    }

    // ── 陷阱 2：时间占比 vs 里程 ──────────────────────────────────────

    /**
     * 辅助驾驶**时间**占比，归一成 0..1。
     *
     * 车端给的是 `autoRatioPct`（0..100，如 63.7）；旧口径可能给 0.62 的比例。
     * 超过 1.5 就按百分数处理 —— 真实占比不会超过 1，1.2 只可能是单位写错。
     */
    fun readRatio(body: JsonObject): Double? {
        val raw = body.numberOrNull(
            "autoRatioPct", "assistTimeRatio", "assistRatio", "enabledRatio", "autoTimeRatio",
        ) ?: return null
        val normalized = if (raw > 1.5) raw / 100.0 else raw
        return normalized.takeIf { it in 0.0..1.0 }
    }

    // ── 事件：车端 report.events 是分类字典，不是数组 ─────────────────

    /** 报告 `events` 里的四个驾驶动作分类；`peak` 单位是 m/s²。 */
    private data class EventKind(
        val key: String,
        val category: String,
        val title: String,
        val detailFormat: String,
    )

    private val EVENT_KINDS = listOf(
        EventKind("hardAccel", "accel", "急加速", "峰值 +%s m/s²"),
        EventKind("overAccel", "accel", "猛踩电门", "峰值 +%s m/s²"),
        EventKind("hardDecel", "brake", "急减速", "峰值 %s m/s²"),
        EventKind("overDecel", "brake", "重刹减速", "峰值 %s m/s²"),
    )

    /**
     * 从报告 body 里提取事件列表（报告页与事件页**共用**这一份）。
     *
     * - `events` 是数组 → 当成旧口径，交给 [TripCenterClient.parseEvents]；
     * - `events` 是对象 → 按 `hardAccel/overAccel/hardDecel/overDecel` 各自的 `items[]` 展开；
     * - `extras.disengageItems[]` → 退出辅助驾驶事件。
     *
     * 排序按 `atText`（零填充的 HH:MM:SS，字典序即时间序），无时刻的排最后。
     */
    fun parseReportEvents(body: JsonObject): List<TripEvent> {
        val eventsElement = body.get("events")
        if (eventsElement != null && eventsElement.isJsonArray) {
            return runCatching { TripCenterClient.parseEvents(body.toString()) }
                .getOrDefault(emptyList())
        }
        val out = mutableListOf<TripEvent>()
        val eventsObject = eventsElement?.asObjectOrNull()
        if (eventsObject != null) {
            for (kind in EVENT_KINDS) {
                val items = eventsObject.get(kind.key)?.asObjectOrNull()
                    ?.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?: continue
                items.forEach { element ->
                    val item = element.asObjectOrNull() ?: return@forEach
                    val clock = item.stringOrNull("clock", "at", "time", "atText")
                    val peak = item.numberOrNull("peak")
                    out += TripEvent(
                        category = kind.category,
                        type = kind.key,
                        atText = clock,
                        title = kind.title,
                        detail = peak?.let { kind.detailFormat.format(numberText(it)) },
                    )
                }
            }
        }
        // 退出辅助驾驶：报告 extras 里带时刻与原因，和上面四类一样是"发生过的事"
        val disengages = body.get("extras")?.asObjectOrNull()
            ?.get("disengageItems")?.takeIf { it.isJsonArray }?.asJsonArray
        disengages?.forEach { element ->
            val item = element.asObjectOrNull() ?: return@forEach
            val cause = item.stringOrNull("cause", "reason")
            out += TripEvent(
                category = "control",
                type = "disengage",
                atText = item.stringOrNull("clock", "at", "time"),
                title = "退出辅助驾驶",
                detail = cause?.let { "原因：${humanizeCause(it)}" },
            )
        }
        return out.sortedWith(compareBy({ it.atText == null }, { it.atText ?: "" }))
    }

    /** 退出原因码 → 中文。未知保留原文，不猜。 */
    private fun humanizeCause(raw: String): String = when (raw.trim().lowercase()) {
        "brake", "user_brake", "pedal" -> "刹车"
        "gas", "user_gas", "accelerator" -> "电门"
        "steer", "user_steer", "steering" -> "方向盘"
        "button", "cancel", "user_cancel" -> "手动取消"
        "blinker" -> "转向灯"
        "timeout" -> "超时"
        else -> raw.trim()
    }

    // ── extras：把车端算好的指标翻译成人话，绝不吐 JSON 源码 ──────────

    /**
     * 可读补充指标。
     *
     * 顺序 = 页面显示顺序：先起止/车速这类"看报告第一眼想知道"的，再是次数与告警。
     * 车端没给的键不出现（不是显示 `--`，因为 extras 本来就是补充项）。
     *
     * 未知键（包括老固件自己的键）仍按原样保留；嵌套对象只展开**一层**原始值，
     * 数组一律不进 extras（它们已经变成事件了）。
     */
    private fun buildReadableExtras(
        body: JsonObject,
        time: JsonObject?,
        distance: JsonObject?,
        extras: JsonObject?,
    ): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        fun add(label: String, value: String?) {
            if (!value.isNullOrBlank()) out += label to value
        }

        time?.let {
            val start = it.stringOrNull("startClock")
            val end = it.stringOrNull("endClock")
            if (start != null && end != null) add("起止时刻", "$start ~ $end")
            add(
                "辅助驾驶时长",
                it.stringOrNull("autoActiveHms", "autoEnabledHms")
                    ?: it.numberOrNull("autoSec")?.let { sec -> secToClock(sec.toLong()) },
            )
            add("人工驾驶时长", it.stringOrNull("manualHms"))
            add(
                "人工刹车时长",
                readDurationSec(it, "manualBrakeSec", "manualBrakeMs")?.let(::secToClock),
            )
            add(
                "方向盘接管时长",
                readDurationSec(it, "steerOverrideSec", "steerOverrideMs")?.let(::secToClock),
            )
            add("停车时长", readDurationSec(it, "stopSec", "stopMs")?.let(::secToClock))
        }
        distance?.let {
            add("平均车速", it.numberOrNull("avgSpeedKmh")?.let { v -> "${numberText(v)} km/h" })
            add("最高车速", it.numberOrNull("maxSpeedKmh")?.let { v -> "${numberText(v)} km/h" })
            add("人工里程", it.numberOrNull("manualKm")?.let { km -> "${numberText(km)} km" })
        }
        extras?.let {
            add("退出辅助次数", it.firstLong("disengageCount")?.toString())
            add("停车次数", it.firstLong("stopCount")?.toString())
            add("方向盘接管次数", it.firstLong("steerOverrideCount")?.toString())
            add("急弯次数", it.firstLong("cornerCount")?.toString())
            add(
                "最大横向加速度",
                it.numberOrNull("maxLatAccel")?.let { v -> "${numberText(v)} m/s²" },
            )
            it.get("disengageCauses")?.asObjectOrNull()?.let { causes ->
                val text = causes.entrySet()
                    .filter { (_, v) -> v.isJsonPrimitive && !v.isJsonNull }
                    .joinToString(" · ") { (k, v) -> "${humanizeCause(k)} ${v.asString}" }
                add("退出原因", text)
            }
            it.get("warnCounts")?.asObjectOrNull()?.let { warns ->
                fun count(key: String) = warns.firstLong(key) ?: 0L
                add(
                    "告警统计",
                    "前碰撞 ${count("fcw")} · 车道偏离 ${count("ldw")} · 分神 ${count("driverDistracted")}",
                )
            }
        }

        // 未知键兜底：primitive 原样；对象只展开一层 primitive；数组跳过
        val known = EVENT_KINDS.map { it.key }.toSet() + setOf(
            "disengageCount", "disengageCauses", "disengageItems", "stopCount",
            "steerOverrideCount", "cornerCount", "maxLatAccel", "warnCounts",
        )
        extras?.entrySet()?.forEach { (key, value) ->
            if (key in known || value.isJsonNull) return@forEach
            if (value.isJsonPrimitive) {
                val text = runCatching { value.asString }.getOrNull()
                if (!text.isNullOrBlank()) out += key to text
            } else if (value.isJsonObject) {
                // 嵌套只展开一层原始值；用 for 而不是嵌套 forEach，
                // 避免 `return@forEach` 指到外层
                for ((innerKey, innerValue) in value.asJsonObject.entrySet()) {
                    if (innerValue.isJsonNull || !innerValue.isJsonPrimitive) continue
                    val text = runCatching { innerValue.asString }.getOrNull()
                    if (!text.isNullOrBlank()) out += "$key.$innerKey" to text
                }
            }
        }

        // 报告顶层若还有自己的备注（老固件），保留
        body.stringOrNull("note")?.takeIf { it.isNotBlank() }?.let { out += "备注" to it }
        return out
    }

    // ── 小工具（Gson 宽松读取） ─────────────────────────────────────

    /** 秒 → `MM:SS` / `H:MM:SS`。 */
    private fun secToClock(sec: Long): String {
        val safe = sec.coerceAtLeast(0)
        val hours = safe / 3600
        val minutes = (safe % 3600) / 60
        val seconds = safe % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
        else "%02d:%02d".format(minutes, seconds)
    }

    /** 整数不带 `.0`，其余保留一位：`63.7` / `108` / `1.8`。 */
    private fun numberText(value: Double): String =
        if (value == value.toLong().toDouble()) value.toLong().toString()
        else String.format(java.util.Locale.US, "%.1f", value)

    private fun com.google.gson.JsonElement.asObjectOrNull(): JsonObject? =
        if (isJsonObject) asJsonObject else null

    private fun JsonObject.stringOrNull(vararg keys: String): String? {
        for (key in keys) {
            val element = get(key) ?: continue
            if (element.isJsonNull || !element.isJsonPrimitive) continue
            val text = runCatching { element.asString }.getOrNull()
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    private fun JsonObject.numberOrNull(vararg keys: String): Double? {
        for (key in keys) {
            val element = get(key) ?: continue
            if (element.isJsonNull || !element.isJsonPrimitive) continue
            val primitive = element.asJsonPrimitive
            if (primitive.isNumber) return primitive.asDouble
            if (primitive.isString) primitive.asString.toDoubleOrNull()?.let { return it }
        }
        return null
    }

    private fun JsonObject.longOrNull(vararg keys: String): Long? = numberOrNull(*keys)?.toLong()

    private fun JsonObject.doubleOrNull(vararg keys: String): Double? = numberOrNull(*keys)

    private fun JsonObject.boolOrNull(vararg keys: String): Boolean? {
        for (key in keys) {
            val element = get(key) ?: continue
            if (element.isJsonNull || !element.isJsonPrimitive) continue
            val primitive = element.asJsonPrimitive
            if (primitive.isBoolean) return primitive.asBoolean
            if (primitive.isNumber) return primitive.asInt != 0
            if (primitive.isString) {
                when (primitive.asString.lowercase()) {
                    "true", "1" -> return true
                    "false", "0" -> return false
                }
            }
        }
        return null
    }

    private fun JsonObject.firstLong(vararg keys: String): Long? = longOrNull(*keys)
}
