package com.jixiexiaoge.drivingassist.tripcenter

import android.util.Log
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 车端 7000 的 `/api/dashcam/…` 只读客户端（2026-11-27）。
 *
 * 沿用 [com.jixiexiaoge.drivingassist.data.CarrotOpsClient] 的三条约定：
 * 1. **解析全部是 [Companion] 里的纯函数**（String → 数据类），不起网络就能 JVM 单测；
 * 2. 失败统一 `Result.failure(TripError)`，消息带 HTTP 码与车端原文前 120 字；
 * 3. 只读不确认（行程中心全只读，没有写入负担）。
 *
 * ## 关于"接口未验证"
 *
 * 本机没有 carrot 源码，7 个接口的**字段名一个都没核对过**（报告 §5 阶段 0）。
 * 因此这里的解析对键名做了多候选兜底（`route` / `routeId` / `id`），
 * 真机第一次跑通后，应该把冗余候选删到只剩实际那一个 —— 现在留宽是刻意的，
 * 目的不是"猜"，而是让第一次连线不会因为一个键名差异整页空白。
 * 需要校准时**只看一个地方**：本文件的 `parseXxx` 系列。
 */
internal class TripCenterClient(
    private val baseUrl: String,
    private val client: OkHttpClient = defaultClient(),
) {

    /**
     * 探活专用客户端：在默认客户端上只加一个总时限。
     *
     * 单独 newBuilder 而不是改 [client]：这个实例还要拿去跑列表/报告，
     * 4 秒总时限会把"车端报告生成慢"变成永远的失败。
     */
    private val probeClient: OkHttpClient by lazy {
        client.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()
    }

    /**
     * 报告专用客户端：车端 `build_route_report` 会实时流式解压整条行程的 rlog.zst
     * （100Hz capnp），中长途在 comma3 上要 10~30 秒。用共享连接池的 `newBuilder()`
     * 只放大读超时，不新建线程池。
     */
    private val reportClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(50, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 回放日志专用客户端（2026-11-29）：qlog 通常 150~500KB，但 rlog 兜底可达数 MB，
     * 车端还要现场解压，所以租 20s 读、30s 总时限；同样复用共享连接池。
     */
    private val hudClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    // ── 7 个接口 ────────────────────────────────────────────────────────

    /** 行程列表。`segmentLimit` 让车端顺带返回最近 N 段，列表页只要缩略图/段数。 */
    suspend fun routes(offset: Int = 0, limit: Int = 20, segmentLimit: Int = 1): Result<List<TripRoute>> =
        get("/api/dashcam/routes?offset=$offset&limit=$limit&segment_limit=$segmentLimit") {
            Companion.parseRoutes(it)
        }

    /** 某条行程的分段列表。返回 `(分段, 是否还有更多)`。 */
    suspend fun segments(
        routeId: String,
        offset: Int = 0,
        limit: Int = 50,
        sort: String = "asc",
    ): Result<Pair<List<TripSegment>, Boolean>> =
        get(
            "/api/dashcam/segments/${encodePathSegment(routeId)}" +
                "?offset=$offset&limit=$limit&sort=$sort",
        ) {
            Companion.parseSegments(it, routeId, limit)
        }

    /**
     * 报告。`quickFirst=true` → 先 `source=rlog`；失败且**不是"数据不存在"**时自动降级 `qlog`。
     *
     * qlog 体积比 rlog 小一个数量级、秒出结果，代价是字段可能少几个 —— 有数据看
     * 永远比一个"超时"好。404（这条行程没日志 / 接口不存在）不降级：换源不会有数据。
     *
     * `force=true` 绕过进程内缓存（用户点「重新读取」时用）。
     *
     * 返回 **(解析结果, 原始 JSON, 实际请求路径)**：原始串要给本地档案缓存用。
     */
    suspend fun report(
        routeId: String,
        quickFirst: Boolean = true,
        force: Boolean = false,
    ): Result<Triple<TripReport, String, String>> {
        /*
         * 进程内缓存：车端生成一次报告要 10~30 秒（实时解压整条 rlog.zst），
         * 而【报告】和【事件】两个 Tab 都要它。不缓存就是同一份数据在车机上算两遍。
         * 按 baseUrl 隔离，换车/换 IP 不会串。
         */
        val cacheKey = "$baseUrl|$routeId|${if (quickFirst) "rlog" else "qlog"}"
        if (!force) {
            reportCache[cacheKey]
                ?.takeIf { System.currentTimeMillis() - it.atMs < REPORT_CACHE_TTL_MS }
                ?.let { return Result.success(it.triple) }
        }
        val result = loadReport(routeId, quickFirst)
        result.getOrNull()?.let { triple ->
            cacheReport(cacheKey, CachedReport(triple, System.currentTimeMillis()))
        }
        return result
    }

    /**
     * 写入报告缓存，并守住容量上限（2026-11-29，模块四）。
     *
     * 以前只有 10 分钟 TTL、没有容量上限：一份报告动辄几十上百 KB 的 `rawJson`，
     * 连续翻几条长途行程就会把整条路线留在内存里（`companion` 常驻，进程不退出不释放）。
     * 现在按 [pickEvictionVictim] 先清过期、再淘汰最旧的一条。
     */
    private fun cacheReport(key: String, entry: CachedReport) {
        if (reportCache.size >= REPORT_CACHE_MAX) {
            val ages = reportCache.mapValues { (_, v) -> v.atMs }
            pickEvictionVictim(ages, entry.atMs)?.let { reportCache.remove(it) }
        }
        reportCache[key] = entry
    }

    private suspend fun loadReport(
        routeId: String,
        quickFirst: Boolean,
    ): Result<Triple<TripReport, String, String>> {
        val first = if (quickFirst) "rlog" else "qlog"
        val primary = reportOnce(routeId, first)
        if (primary.isSuccess || first == "qlog") return primary
        val error = primary.exceptionOrNull()
        // 这两类是"这条数据就是没有"，换源也白搭
        if (error is TripError.DataMissing || error is TripError.EndpointMissing) return primary
        Log.w(TAG, "report($routeId, source=$first) 失败：${error?.message}；降级 source=qlog 重试")
        val fallback = reportOnce(routeId, "qlog")
        if (fallback.isSuccess) return fallback
        Log.w(TAG, "report($routeId, source=qlog) 也失败：${fallback.exceptionOrNull()?.message}")
        // 两条路都挂：把**主路径**的错误交给上层，它通常更接近用户看到的现象（超时）
        return primary
    }

    private suspend fun reportOnce(
        routeId: String,
        source: String,
    ): Result<Triple<TripReport, String, String>> {
        val path = "/api/dashcam/report/${encodePathSegment(routeId)}?source=$source"
        return get(path, http = reportClient) { raw ->
            Triple(ReportAdapter.parseReport(raw, routeId, source), raw, path)
        }
    }

    /** 事件索引（replay）。新固件已下线该接口，保留给旧车机；调用方必须容忍 404。 */
    suspend fun replay(segmentId: String): Result<List<TripEvent>> =
        get("/api/dashcam/replay/${encodePathSegment(segmentId)}") { Companion.parseEvents(it) }

    // ── 连接探活 ────────────────────────────────────────────────────────

    /**
     * 判断"这个地址是不是一台能给行程数据的车机"。
     *
     * 复用 [routes] 的列表级接口而不是打首页：首页 200 只能证明 7000 有 HTTP 服务，
     * 而这里要判断的正是"行程接口在不在"。三种结果分开返回（见 [TripProbe]），
     * **只有 [TripProbe.Unreachable] 才该让用户去改地址** —— 固件旧是另一回事。
     *
     * 超时压到 4 秒（`callTimeout`）：连接页停在转圈上超过 5 秒，用户会以为卡死。
     */
    suspend fun probe(): TripProbe = withContext(Dispatchers.IO) {
        val host = hostOf(baseUrl)
        try {
            val request = Request.Builder()
                .url("$baseUrl/api/dashcam/routes?offset=0&limit=1")
                .get()
                .build()
            probeClient.newCall(request).execute().use { response ->
                when {
                    response.code == 404 -> TripProbe.FirmwareTooOld("/api/dashcam/routes")
                    !response.isSuccessful -> TripProbe.Reachable("HTTP ${response.code}")
                    else -> {
                        val text = response.body?.string().orEmpty()
                        val parsed = runCatching { Companion.parseRoutes(text) }.getOrNull()
                        if (parsed == null) {
                            TripProbe.Reachable("接口有响应，但返回格式不认识")
                        } else {
                            TripProbe.Ok(parsed.size)
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 用户点了别的地址：不要把取消当成"连不上"
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "probe $host 失败: ${e.message}")
            TripProbe.Unreachable(host, describeConnectFailure(e, host))
        }
    }

    // ── URL（交给播放器 / 下载器，不自己发请求） ────────────────────────

    /** 在线播放：车端把 TS 封装成浏览器的单文件流。 */
    fun videoUrl(segmentId: String): String =
        "$baseUrl/api/dashcam/video/${encodePathSegment(segmentId)}"

    /**
     * 下载：走 `video/{id}?download=1`。
     *
     * 不用 `download/{id}/qcamera`：那条返回的是**原始 qcamera.ts**（MPEG-TS），
     * 而归档固定按 `.mp4` 落盘 —— 存下来后缀与内容不符，多数播放器直接打不开。
     * `?download=1` 是车端经 `browser_video` 转封装后的标准 MP4。
     */
    fun downloadUrl(segmentId: String): String =
        "$baseUrl/api/dashcam/video/${encodePathSegment(segmentId)}?download=1"

    /** 缩略图：首次请求车端可能要现生成，调用方必须给超时 + 占位。 */
    fun thumbnailUrl(segmentId: String): String =
        "$baseUrl/api/dashcam/thumbnail/${encodePathSegment(segmentId)}"

    // ── 回放 HUD（2026-11-29） ─────────────────────────────────────────

    /**
     * 拉取分段的车辆状态日志并解码成 [TripHudTrack]（10Hz）。
     *
     * 三条候选路径按"轻→重"排：
     * 1. `replay-source/{id}/qlog`：车端给回放准备的 10Hz 精简日志，150~500KB；
     * 2. `download/{id}/qlog`：另一种车端路由（不同固件版本路径不一样）；
     * 3. `replay-source/{id}/rlog`：完整 100Hz 日志，几 MB —— 只在前面都没有时兜底。
     *
     * 404 分两种（与报告 §3.1 同口径）：**接口不存在**（`EndpointMissing`）继续试下一条，
     * **这条没有日志**（`DataMissing`）直接放弃 —— 换路径不会有数据。
     */
    suspend fun fetchHudTrack(
        segmentId: String,
        expectedSegmentIndex: Int? = null,
    ): Result<TripHudTrack> = withContext(Dispatchers.IO) {
        val encoded = encodePathSegment(segmentId)
        val paths = listOf(
            "/api/dashcam/replay-source/$encoded/qlog",
            "/api/dashcam/download/$encoded/qlog",
            "/api/dashcam/replay-source/$encoded/rlog",
        )
        var lastError: TripError = TripError.DataMissing("hud/$segmentId")
        for (path in paths) {
            val attempt = runCatching {
                val request = Request.Builder().url("$baseUrl$path").get().build()
                hudClient.newCall(request).execute().use { response ->
                    when {
                        response.code == 404 -> throw classify404(path)
                        !response.isSuccessful ->
                            throw TripError.Network(IllegalStateException("HTTP ${response.code}"))
                        else -> {
                            val body = response.body ?: throw TripError.ParseFailed(path, "空响应体")
                            /*
                             * 直接吃响应流（2026-11-29）：不再"先读成 24MB ByteArray 再解压"。
                             * 那条路径在 rlog 兜底时瞬时峰值可到 90~120MB（压缩包 + 解压缓冲倍增 + 最终拷贝），
                             * 连续切段必 OOM；流式只保留解压结果一份。
                             */
                            TripReplayHudDecoder.decode(body.byteStream(), segmentId, expectedSegmentIndex)
                        }
                    }
                }
            }
            val track = attempt.getOrNull()
            if (track != null && track.samples.isNotEmpty()) return@withContext Result.success(track)
            val error = attempt.exceptionOrNull() ?: TripError.DataMissing(path)
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (error is TripError) lastError = error
            // 接口不存在 → 换下一条；这条没日志/解析失败 → 不必再试
            if (error !is TripError.EndpointMissing) break
        }
        Log.w(TAG, "fetchHudTrack($segmentId) 未取到状态轨：${lastError.message}")
        Result.failure(lastError)
    }

    // ── HTTP ───────────────────────────────────────────────────────────

    private suspend fun <T> get(
        path: String,
        http: OkHttpClient = client,
        parse: (String) -> T,
    ): Result<T> =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder().url("$baseUrl$path").get().build()
                http.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    when {
                        response.code == 404 -> throw classify404(path)
                        !response.isSuccessful ->
                            throw TripError.Network(IllegalStateException("HTTP ${response.code}：${text.take(120)}"))
                        else -> {
                            // 车端失败也可能是 200 + {"ok":false,"error":...}
                            val error = runCatching { errorOf(text) }.getOrNull()
                            if (error != null) throw TripError.ParseFailed(path, error)
                            parse(text)
                        }
                    }
                }
            }.onFailure { Log.w(TAG, "$path 失败: ${it.message}") }
        }


    companion object {
        private const val TAG = "TripCenterClient"

        /** 车端分段时长固定 60 秒（`DASHCAM_SEGMENT_SECONDS`）：segmentTimes 缺失时的量级兜底。 */
        internal const val DEFAULT_SEGMENT_MS = 60_000L

        /**
         * 车机冷启动没授时（GPS 未锁/未联网）时会给出 1970 或出厂默认时间。
         * 2020-01-01 之前的时间戳一律当"没有时间"，绝不显示成 1970-01-01。
         */
        internal const val MIN_VALID_EPOCH_MS = 1_577_836_800_000L

        /*
         * java.time 的 DateTimeFormatter 不可变、线程安全；换成它之前这里是一个
         * static 的 SimpleDateFormat —— 它不是线程安全的，而解析跑在 Dispatchers.IO 上，
         * 并发时会抛 ArrayIndexOutOfBounds / 产出串改错乱的日期。
         * minSdk 31，java.time 原生可用。
         */
        private val WALL_SECOND_FMT: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)

        private val TIME_ONLY_FMT: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss", java.util.Locale.US)

        /** 秒/毫秒 → 合法毫秒时间戳；null 或"未授时"的假时间返回 null。 */
        internal fun validEpochMs(value: Long?, isSeconds: Boolean): Long? {
            val ms = value?.let { if (isSeconds) it * 1000L else it } ?: return null
            return ms.takeIf { it >= MIN_VALID_EPOCH_MS }
        }

        /** `2026-11-28 20:15:04` */
        internal fun formatFullDateTime(
            epochMs: Long,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
        ): String = java.time.Instant.ofEpochMilli(epochMs).atZone(zone).format(WALL_SECOND_FMT)

        /** `20:15:04`（只取时刻，日期由调用方另行展示） */
        internal fun formatTimeOfDay(
            epochMs: Long,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
        ): String = java.time.Instant.ofEpochMilli(epochMs).atZone(zone).format(TIME_ONLY_FMT)

        /**
         * 分段起止区间。
         *
         * - 同一天：`2026-11-28 20:15:04 ~ 20:16:04`
         * - 跨天：`2026-11-28 23:59:30 ~ 2026-11-29 00:00:30`
         * - 只有起点 / 结束缺失或早于起点：返回起点
         * - 起点本身不合法（1970）：返回 null，UI 退回只显示段号
         */
        internal fun formatSegmentWindow(
            startAtMs: Long?,
            endAtMs: Long?,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
        ): String? {
            val start = startAtMs?.takeIf { it >= MIN_VALID_EPOCH_MS } ?: return null
            val startZdt = java.time.Instant.ofEpochMilli(start).atZone(zone)
            val startText = startZdt.format(WALL_SECOND_FMT)
            val end = endAtMs?.takeIf { it >= start } ?: return startText
            val endZdt = java.time.Instant.ofEpochMilli(end).atZone(zone)
            val endText = if (startZdt.toLocalDate() == endZdt.toLocalDate()) {
                endZdt.format(TIME_ONLY_FMT)
            } else {
                endZdt.format(WALL_SECOND_FMT)
            }
            return "$startText ~ $endText"
        }

        /**
         * 把事件的 `HH:mm:ss` 定位到某一段，并给出段内偏移（提前 5 秒作为观察窗口）。
         *
         * 不做帧级同步：每段 60 秒，用"落在哪段"已经足够，匹配不到就返回 null
         * （UI 不显示「回放」按钮，绝不乱跳）。
         */
        internal fun locateEventInSegments(
            eventClock: String?,
            segments: List<TripSegment>,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
        ): Pair<TripSegment, Long>? {
            val parts = eventClock?.trim()?.split(':') ?: return null
            if (parts.size != 3) return null
            val (h, m, s) = parts.map { it.toIntOrNull() ?: return null }
            val eventTime = runCatching { java.time.LocalTime.of(h, m, s) }.getOrNull() ?: return null
            for (segment in segments) {
                val startMs = segment.startAtMs?.takeIf { it >= MIN_VALID_EPOCH_MS } ?: continue
                val endMs = segment.endAtMs ?: (startMs + (segment.durationMs ?: DEFAULT_SEGMENT_MS))
                val startZdt = java.time.Instant.ofEpochMilli(startMs).atZone(zone)
                val endZdt = java.time.Instant.ofEpochMilli(endMs).atZone(zone)
                // 跨午夜：段首/段尾两个日期各试一次
                for (date in setOf(startZdt.toLocalDate(), endZdt.toLocalDate())) {
                    val candidate = date.atTime(eventTime).atZone(zone).toInstant().toEpochMilli()
                    if (candidate in startMs..endMs) {
                        val offset = (candidate - startMs - 5_000L).coerceAtLeast(0L)
                        return segment to offset
                    }
                }
            }
            return null
        }

        /** 报告进程内缓存：车端算一次很贵，两个 Tab 共用一份。 */
        private const val REPORT_CACHE_TTL_MS = 10 * 60_000L

        /**
         * 缓存条目上限（2026-11-29）。
         *
         * 8 条 ≈ 8 份报告（含原始 JSON），量级在 1~2MB；再多就该按需重取了 ——
         * 车端生成一次 10~30s，但这个代价换"进程常驻内存不释放"不划算。
         */
        private const val REPORT_CACHE_MAX = 8

        private data class CachedReport(
            val triple: Triple<TripReport, String, String>,
            val atMs: Long,
        )

        private val reportCache = java.util.concurrent.ConcurrentHashMap<String, CachedReport>()

        /**
         * 该淘汰哪一条（纯函数，便于 JVM 单测）。
         *
         * ① 有已过期的（`atMs` 早于 TTL 窗口）→ 淘汰最旧的那条过期项；
         * ② 全都没过期 → 淘汰 `atMs` 最小（最久没写入）的一条。
         *
         * 为什么要先挑过期：8 条满载时，如果只按"最旧"淘汰，一条 9 分钟前写入、
         * 但仍在 TTL 内的报告，和一条 11 分钟前（已失效）的按顺序可能选错对象；
         * 先清失效项才能让还热的条目多活一会儿。
         */
        internal fun pickEvictionVictim(ages: Map<String, Long>, newEntryAtMs: Long): String? {
            if (ages.isEmpty()) return null
            val deadline = newEntryAtMs - REPORT_CACHE_TTL_MS
            val expired = ages.entries.filter { it.value < deadline }
            val pool = expired.ifEmpty { ages.entries }
            return pool.minByOrNull { it.value }?.key
        }

        /**
         * 404 分两类 —— 这是报告 §3.1 的硬要求。
         *
         * 判据是"路径层级"而不是"重试"：`routes` 这种**列表级**接口 404，
         * 说明整个 dashcam 模块不存在（固件旧）；`segments/{id}`、`video/{id}`
         * 这种**带具体 ID** 的 404，说明这条数据没有，模块本身是好的。
         *
         * 放 companion 而不是实例方法：它是纯函数（只看路径字符串），
         * 这样单测不用造 HttpClient 就能覆盖。
         */
        internal fun classify404(path: String): TripError {
            val idScoped = path.contains("/segments/") || path.contains("/video/") ||
                path.contains("/download/") || path.contains("/thumbnail/") ||
                path.contains("/replay/") || path.contains("/report/")
            return if (idScoped) {
                TripError.DataMissing(path.substringBefore('?'))
            } else {
                TripError.EndpointMissing(path)
            }
        }

        internal fun defaultClient(): OkHttpClient = SharedHttp.client

        /**
         * 全 App 共享一套连接池与调度线程。
         *
         * 之前每次 `TripCenterClient(...)` 都 `OkHttpClient.Builder().build()`：
         * 换 IP、重进面板、每个 Tab 各建一次，每个实例都带自己的 dispatcher 线程池和
         * connectionPool，用完不 shutdown —— 是实打实的线程/连接泄漏。
         */
        private object SharedHttp {
            val client: OkHttpClient by lazy {
                OkHttpClient.Builder()
                    // 车端在热点网段，连不上就别让用户等
                    .connectTimeout(4, TimeUnit.SECONDS)
                    // 列表/分段/缩略图都是小响应；报告走 reportClient 单独放大
                    .readTimeout(12, TimeUnit.SECONDS)
                    .callTimeout(18, TimeUnit.SECONDS)
                    .build()
            }
        }

        /**
         * 路径段编码。`routeId` / `segmentId` 里可能出现 `|`、空格、中文等，
         * 裸拼进 URL 会被 OkHttp 拒绝或让车端路由匹配失败。
         *
         * 只编码**路径段**，不要把 `/` 编成 `%2F`：那是另一条路径。
         */
        internal fun encodePathSegment(raw: String): String =
            java.net.URLEncoder.encode(raw, Charsets.UTF_8.name()).replace("+", "%20")

        /** `http://10.0.0.222:7000` → `10.0.0.222`（只用于展示与报错文案） */
        internal fun hostOf(baseUrl: String): String =
            baseUrl.substringAfter("://").substringBefore('/').substringBefore(':')

        // ── 纯解析（可离线单测） ──────────────────────────────────────────

        /** 车端 `{"ok":false,"error":"..."}` → 文案；正常返回 null。 */
        internal fun errorOf(json: String): String? {
            val root = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: return null
            val ok = root.get("ok") ?: return null
            if (!ok.isJsonPrimitive || ok.asBoolean) return null
            return root.get("error")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                ?: "车端返回 ok=false"
        }

        /**
         * 行程列表。
         *
         * 车端 `routes` 里**没有**格式化好的日期，只有 `routeStartEpoch / routeEndEpoch`（秒），
         * 也没有 `durationMs` —— 时长要由两端 epoch 相减得到。原来只读扁平字段，
         * 结果列表里时间与时长全是 `--`。
         */
        internal fun parseRoutes(json: String): List<TripRoute> {
            val list = locateArray(json, "routes", "items", "data")
                ?: throw TripError.ParseFailed("routes", "找不到数组字段（试过 routes/items/data）")
            return list.mapNotNull { element ->
                val item = element.asObjectOrNull() ?: return@mapNotNull null
                val routeId = item.firstString("route", "routeId", "id", "route_id") ?: return@mapNotNull null
                // 秒/毫秒两种候选都过一遍"是否已授时"，1970 假时间直接当没有
                val startAtMs = validEpochMs(
                    item.firstLong("startAtMs", "startMs", "startTimestamp"), isSeconds = false,
                ) ?: validEpochMs(item.firstLong("routeStartEpoch", "startEpoch"), isSeconds = true)
                val endAtMs = validEpochMs(
                    item.firstLong("endAtMs", "endMs", "endTimestamp"), isSeconds = false,
                ) ?: validEpochMs(
                    item.firstLong("routeEndEpoch", "endEpoch", "latestModifiedEpoch"), isSeconds = true,
                )
                val segmentCount = item.firstInt("segmentCount", "segment_count", "segments")
                val durationMs = item.firstLong("durationMs", "duration", "duration_ms")
                    ?: if (startAtMs != null && endAtMs != null && endAtMs >= startAtMs) {
                        endAtMs - startAtMs
                    } else {
                        // 车端分段固定 60 秒（DASHCAM_SEGMENT_SECONDS），段数 × 60s 只是量级兜底
                        segmentCount?.takeIf { it > 0 }?.times(60_000L)
                    }
                TripRoute(
                    routeId = routeId,
                    startAtLabel = item.firstString("startAt", "start_at", "startTime", "date", "start")
                        ?: startAtMs?.let { formatFullDateTime(it) },
                    startAtMs = startAtMs,
                    endAtMs = endAtMs,
                    durationMs = durationMs,
                    // 车端 distance 若是对象（{totalKm:…}），按 km→m 换算；扁平字段原样
                    distanceM = item.get("distance")?.asObjectOrNull()
                        ?.firstDouble("totalKm", "total")
                        ?.let { it * 1000.0 }
                        ?: item.firstDouble("distanceM", "distance_m", "totalDistance"),
                    segmentCount = segmentCount,
                    coverSegmentId = item.firstString("coverSegment", "cover", "thumbnailSegment", "segment"),
                )
            }
        }

        /**
         * 分段列表。
         *
         * 车端真实返回是**字符串数组 + `segmentTimes` 字典**：
         * ```json
         * {"segments":["route--0","route--1"],
         *  "segmentTimes":{"route--0":{"startEpoch":…,"endEpoch":…}}}
         * ```
         * 原来只认对象数组，字符串元素被 `asObjectOrNull() ?: return null` 全部丢掉 →
         * 界面上永远是「这条行程没有分段」。这里两种形状都收。
         */
        internal fun parseSegments(json: String, routeId: String, pageSize: Int = 50): Pair<List<TripSegment>, Boolean> {
            val rootElement = runCatching { JsonParser.parseString(json) }.getOrNull()
                ?: throw TripError.ParseFailed("segments", "不是合法 JSON")
            val rootObject = rootElement.asObjectOrNull()
            val array = if (rootElement.isJsonArray) {
                rootElement.asJsonArray.toList()
            } else {
                locateArray(json, "segments", "segmentFolders", "items", "data")
            } ?: throw TripError.ParseFailed(
                "segments", "找不到数组字段（试过 segments/segmentFolders/items/data）",
            )
            val times = rootObject?.get("segmentTimes")?.asObjectOrNull()

            val segments = array.mapNotNull { element ->
                // 情况 A（车端实际格式）：元素就是分段 id 字符串
                val primitive = element.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
                if (primitive != null && primitive.isString) {
                    val id = runCatching { primitive.asString }.getOrNull()?.trim().orEmpty()
                    if (id.isEmpty()) return@mapNotNull null
                    val time = times?.get(id)?.asObjectOrNull()
                    val startSec = time?.firstLong("startEpoch")
                    val endSec = time?.firstLong("endEpoch")
                    val startMs = validEpochMs(startSec, isSeconds = true)
                    val endMs = validEpochMs(endSec, isSeconds = true)
                    val durationMs = if (startSec != null && endSec != null && endSec >= startSec) {
                        (endSec - startSec) * 1000L
                    } else {
                        DEFAULT_SEGMENT_MS
                    }
                    return@mapNotNull TripSegment(
                        segmentId = id,
                        routeId = routeId,
                        startAtMs = startMs,
                        endAtMs = endMs,
                        durationMs = durationMs,
                        sizeBytes = null,
                        // 字符串数组里没有能力位；"可能有"交给请求结果说话
                        hasVideo = true,
                        hasLog = true,
                        index = indexOfSegment(id),
                    )
                }

                // 情况 B（其它固件/旧版）：对象数组
                val item = element.asObjectOrNull() ?: return@mapNotNull null
                val id = item.firstString("segment", "segmentId", "id", "segment_id", "name", "folder")
                    ?: return@mapNotNull null
                TripSegment(
                    segmentId = id,
                    routeId = item.firstString("route", "routeId", "route_id") ?: routeId,
                    startAtMs = validEpochMs(
                        item.firstLong("startAtMs", "startMs", "startTimestamp"), isSeconds = false,
                    ) ?: validEpochMs(item.firstLong("startEpoch", "start_epoch"), isSeconds = true),
                    endAtMs = validEpochMs(
                        item.firstLong("endAtMs", "endMs", "endTimestamp"), isSeconds = false,
                    ) ?: validEpochMs(item.firstLong("endEpoch", "end_epoch"), isSeconds = true),
                    durationMs = item.firstLong("durationMs", "duration", "duration_ms")
                        ?: DEFAULT_SEGMENT_MS,
                    sizeBytes = item.firstLong("sizeBytes", "size", "bytes"),
                    hasVideo = item.firstBool("hasVideo", "video") ?: true,
                    hasLog = item.firstBool("hasLog", "log", "hasRlog") ?: true,
                    index = item.firstInt("index", "idx", "segmentIndex", "number") ?: indexOfSegment(id),
                )
            }
            /*
             * 顶层可能是**裸数组**（`[{...},{...}]`），也可能是对象包着 hasMore。
             * 所以这里不能让 root() 的异常冒出来 —— 裸数组时退化成"按页大小猜"。
             */
            val hasMore = rootObject?.firstBool("hasMore", "has_more")
                ?: (segments.size >= pageSize)
            return segments to hasMore
        }

        /**
         * 事件数组。报告里的 `events` 和 replay 的 eventIndex 形状一致，
         * 所以两处共用一个解析（少一处口径分叉）。
         *
         * 旧固件 replay 的事件元素长这样：`{"timeMs":12345,"category":"…","type":"openpilot_enabled"}`，
         * **没有 at / sourceTitle** —— 原来只读两个字符串字段，于是 95% 的事件被当空条目丢掉。
         * 现在用 `timeMs` 造时刻、用 `type` 兜底成可读标题。
         */
        internal fun parseEvents(json: String): List<TripEvent> {
            val list = locateArray(json, "events", "eventIndex", "items", "data")
                ?: return emptyList()
            return list.mapNotNull { element ->
                val item = element.asObjectOrNull() ?: return@mapNotNull null
                val timeMs = item.firstLong("timeMs", "offsetMs")
                val at = item.firstString("at", "time", "timestamp", "clock", "atText", "timeLabel")
                    ?: timeMs?.let { formatOffsetClock(it) }
                val type = item.firstString("type", "eventType", "kind")
                val title = item.firstString("sourceTitle", "title", "name", "label", "message", "summary")
                    ?.takeIf { it.isNotBlank() }
                    ?: humanizeEventType(type)
                    // 未知类型保留原始码：显示一个英文 code 也比整条事件消失好
                    ?: type?.takeIf { it.isNotBlank() }
                val detail = item.firstString("sourceDetail", "detail", "description", "desc") ?: ""
                // 三样全无的条目没有展示价值，丢掉
                if (at == null && title == null && detail.isEmpty()) return@mapNotNull null
                TripEvent(
                    category = item.firstString("category", "cat", "group"),
                    type = type,
                    atText = at,
                    title = title,
                    detail = detail.takeIf { it.isNotBlank() },
                )
            }
        }

        /** 段序号：车端目录名是 `<route>--<n>`，取最后一段数字。 */
        internal fun indexOfSegment(segmentId: String): Int? =
            segmentId.substringAfterLast("--", "").toIntOrNull()

        /** 相对毫秒 → `MM:SS`；超过 1 小时给 `H:MM:SS`。 */
        internal fun formatOffsetClock(timeMs: Long): String {
            val totalSec = (timeMs / 1000L).coerceAtLeast(0L)
            val hours = totalSec / 3600
            val minutes = (totalSec % 3600) / 60
            val seconds = totalSec % 60
            return if (hours > 0) {
                "%d:%02d:%02d".format(hours, minutes, seconds)
            } else {
                "%02d:%02d".format(minutes, seconds)
            }
        }

        /**
         * 事件类型 → 可读标题。未知类型返回 null（调用方保留原 type）。
         *
         * 只覆盖 Carrot `eventIndex` 里实际出现过的几类；加新类型是显式动作。
         */
        internal fun humanizeEventType(type: String?): String? = when (type?.trim()?.lowercase()) {
            null, "" -> null
            "openpilot_enabled", "enabled", "engage" -> "辅助驾驶开启"
            "openpilot_disabled", "disabled", "disengage" -> "辅助驾驶关闭"
            "openpilot_override", "override", "steer_override" -> "驾驶员接管"
            "hard_accel", "hardaccel" -> "急加速"
            "over_accel", "overaccel" -> "猛踩电门"
            "hard_decel", "harddecel", "hard_brake" -> "急减速"
            "over_decel", "overdecel" -> "重刹减速"
            "stop", "standstill" -> "车辆停止"
            else -> null
        }

        // ── JSON 小工具（只在本文件用） ─────────────────────────────────

        /** 依次试几个键，返回第一个"是数组"的那个。 */
        private fun locateArray(json: String, vararg keys: String): List<JsonElement>? {
            val obj = runCatching { JsonParser.parseString(json) }.getOrNull() ?: return null
            if (obj.isJsonArray) return obj.asJsonArray.toList()
            if (!obj.isJsonObject) return null
            val root = obj.asJsonObject
            // 车端常见包装：{"ok":true,"data":{...}} —— 先钻一层 data
            val candidates = keys.toList() + listOf("result", "payload")
            for (key in candidates) {
                root.get(key)?.let { element ->
                    if (element.isJsonArray) return element.asJsonArray.toList()
                    element.asObjectOrNull()?.let { nested ->
                        for (inner in keys) {
                            nested.get(inner)?.takeIf { it.isJsonArray }?.let { return it.asJsonArray.toList() }
                        }
                    }
                }
            }
            return null
        }

        private fun JsonElement.asObjectOrNull(): JsonObject? =
            if (isJsonObject) asJsonObject else null

        internal fun JsonObject.firstString(vararg keys: String): String? {
            for (key in keys) {
                val element = get(key) ?: continue
                if (element.isJsonNull) continue
                if (element.isJsonPrimitive) {
                    val text = runCatching { element.asString }.getOrNull()
                    if (!text.isNullOrBlank()) return text
                }
            }
            return null
        }

        internal fun JsonObject.firstLong(vararg keys: String): Long? {
            for (key in keys) {
                val element = get(key) ?: continue
                if (!element.isJsonPrimitive) continue
                val primitive = element.asJsonPrimitive
                if (primitive.isNumber) return primitive.asLong
                if (primitive.isString) return primitive.asString.toLongOrNull()
            }
            return null
        }

        internal fun JsonObject.firstDouble(vararg keys: String): Double? {
            for (key in keys) {
                val element = get(key) ?: continue
                if (!element.isJsonPrimitive) continue
                val primitive = element.asJsonPrimitive
                if (primitive.isNumber) return primitive.asDouble
                if (primitive.isString) return primitive.asString.toDoubleOrNull()
            }
            return null
        }

        internal fun JsonObject.firstInt(vararg keys: String): Int? =
            firstLong(*keys)?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else null }

        internal fun JsonObject.firstBool(vararg keys: String): Boolean? {
            for (key in keys) {
                val element = get(key) ?: continue
                if (!element.isJsonPrimitive) continue
                val primitive = element.asJsonPrimitive
                if (primitive.isBoolean) return primitive.asBoolean
                // 车端也可能给 0/1
                if (primitive.isNumber) return primitive.asInt != 0
                if (primitive.isString) {
                    val text = primitive.asString.lowercase()
                    if (text == "true" || text == "1") return true
                    if (text == "false" || text == "0") return false
                }
            }
            return null
        }
    }
}
