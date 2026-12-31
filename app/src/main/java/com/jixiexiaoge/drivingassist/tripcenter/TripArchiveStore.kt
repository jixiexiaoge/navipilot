package com.jixiexiaoge.drivingassist.tripcenter

import android.content.Context
import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.InputStream

/**
 * 行程中心的本地档案（2026-11-27）。
 *
 * ## 为什么不用 Room
 *
 * 一条行程的档案是"一个目录 + 几段视频 + 两份 JSON"，天然是文件结构；
 * 数量级是几十条，不是几万条。项目里 `SavedDestinations` 也是 SharedPreferences + JSON
 * 的轻量做法，注释写得很清楚"数据量最多几条不用 Room"。这里沿用同一惯例，
 * 少一个编译期注解处理器和一次 schema 迁移负担。
 *
 * ## 目录结构
 *
 * ```
 * files/tripcenter/
 * ├── <deviceId>/<routeId>/
 * │   ├── manifest.json     本地记录（分段清单 + 每段播放位置 + 缓存状态）
 * │   ├── report.json       报告原始响应（离线可看的关键）
 * │   ├── events.json       事件索引缓存
 * │   └── seg_<n>.<ext>     已下载视频
 * ```
 *
 * ## 三个键规则（报告 §3.3 明确要求）
 *
 * 1. **本地键 = App 设备标识 + route + segment，绝不拿 IP 当身份** ——
 *    车机 IP 每次热点重连都可能变，用 IP 做目录名第二天就打不开自己的档案；
 * 2. **播放位置存这里，不读车端 `/read-state`** —— 车端那个只有"最近分段"、没有秒数；
 * 3. **只有真的存过的才认**：报告/事件没缓存就明确告诉用户"未缓存"，
 *    不能因为"在线能看"就假装离线可查。
 */
internal class TripArchiveStore(private val root: File) {

    /** 生产入口：`files/tripcenter/`。主构造器收 [File] 是为了单测能指向临时目录。 */
    constructor(context: Context) : this(File(context.filesDir, "tripcenter"))

    internal companion object {
        const val TAG = "TripArchiveStore"

        /**
         * 归档总配额（2026-11-28，S1-2）。
         *
         * `pruneToFit` 之前**没有任何调用方**：配额逻辑写好了却从不触发，
         * 每段行车视频都完整落盘，用一段时间就把 /data 撑满（表现为下载莫名失败、系统卡顿）。
         */
        const val ARCHIVE_QUOTA_BYTES = 2L * 1024 * 1024 * 1024

        /** 单段视频硬上限（R-3）：chunked 响应没有 Content-Length，只有边写边数才拦得住。 */
        const val MAX_VIDEO_BYTES = 512L * 1024 * 1024

        /** HUD 旁路 JSON 的 schema 版本；键名/语义变了就 +1，旧文件会被判为不可用。 */
        private const val HUD_SCHEMA = 4

        /** 写入前要求的剩余空间；留 200MB 给系统和其它模块。0（未知）时不拦。 */
        private const val MIN_FREE_BYTES = 200L * 1024 * 1024

        /** `..` / `.` / 空串统一落成这个名字，杜绝 File(root, "..") 跳出归档根目录。 */
        private const val INVALID_NAME = "_invalid_"
    }

    // ── 路径 ───────────────────────────────────────────────────────────

    private fun routeDir(deviceId: String, routeId: String): File =
        File(File(root, sanitize(deviceId)), sanitize(routeId))

    private fun manifestFile(deviceId: String, routeId: String): File =
        File(routeDir(deviceId, routeId), "manifest.json")

    private fun reportFile(deviceId: String, routeId: String): File =
        File(routeDir(deviceId, routeId), "report.json")

    private fun eventsFile(deviceId: String, routeId: String): File =
        File(routeDir(deviceId, routeId), "events.json")

    /**
     * 目录名只允许安全字符：route 里可能有 `/`、`:`，直接建目录会失败。
     *
     * R-3：点号本身合法（`route-2026.11.28` 这类是要留的），但**整个名字**不能是
     * `.` 或 `..` —— 否则 `File(root, "..")` 会跳出 `tripcenter/`，
     * 后面 `pruneToFit` 的 `deleteRecursively()` 就会误删上层目录。
     */
    private fun sanitize(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") INVALID_NAME else cleaned
    }

    // ── 分段视频 ───────────────────────────────────────────────────────

    /** 已下载的分段文件；没有就是 null。`.part` 是中断残留，不算已下载。 */
    fun videoFile(deviceId: String, routeId: String, segmentId: String): File? {
        val dir = routeDir(deviceId, routeId)
        if (!dir.isDirectory) return null
        // 扩展名不固定（可能是 .ts 也可能是 .mp4，取决于车端给什么）
        return dir.listFiles()?.firstOrNull {
            it.isFile && !it.name.endsWith(".part") &&
                it.name.startsWith("seg_${sanitize(segmentId)}.")
        }
    }

    fun isDownloaded(deviceId: String, routeId: String, segmentId: String): Boolean =
        videoFile(deviceId, routeId, segmentId) != null

    /**
     * 保存一段视频。写临时文件再改名：中途失败不会留下"看起来完整"的半个文件
     * （否则下次 `isDownloaded` 会误判为已下载，用户点开播放失败）。
     *
     * @param extension 由调用方按响应 `Content-Type` / 魔数决定，**不按 URL 猜**
     */
    fun saveVideo(
        deviceId: String,
        routeId: String,
        segmentId: String,
        input: InputStream,
        extension: String,
        maxBytes: Long = MAX_VIDEO_BYTES,
        onProgress: ((Long) -> Unit)? = null,
    ): File {
        val dir = routeDir(deviceId, routeId)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw java.io.IOException("无法创建目录：${dir.absolutePath}")
        }
        // 先看剩余空间：写一半再失败的体验比"提前拒绝"差得多（用户会以为视频坏了）
        val usable = root.usableSpace
        if (usable in 1 until MIN_FREE_BYTES) {
            throw java.io.IOException(
                "存储空间不足：剩余 ${usable / 1024 / 1024}MB，请先清理行程归档"
            )
        }
        val target = File(dir, "seg_${sanitize(segmentId)}.$extension")
        val temp = File(dir, "${target.name}.part")
        var total = 0L
        try {
            temp.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    // R-3：Transfer-Encoding: chunked 时 Content-Length 是 -1，
                    // 调用方的前置校验拦不住，只能在这里边写边数。
                    if (total > maxBytes) {
                        throw java.io.IOException(
                            "分段超过上限：已写 ${formatBytes(total)}，上限 ${formatBytes(maxBytes)}"
                        )
                    }
                    out.write(buffer, 0, read)
                    onProgress?.invoke(total)
                }
                out.flush()
            }
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                // rename 在某些存储上会失败，退化成复制
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            // 落盘成功后按配额清理。protectRouteId = 本条：刚下完的不能被自己清掉
            runCatching {
                pruneToFit(deviceId, ARCHIVE_QUOTA_BYTES, protectRouteId = sanitize(routeId))
            }
            return target
        } catch (error: Throwable) {
            temp.delete()
            throw error
        }
    }

    fun deleteVideo(deviceId: String, routeId: String, segmentId: String): Boolean {
        // 旁路 HUD 跟着视频走：视频删了、轨迹留着只会让离线目录越攒越多孤儿文件
        hudFile(deviceId, routeId, segmentId).delete()
        return videoFile(deviceId, routeId, segmentId)?.delete() ?: false
    }

    /** 这条行程已占用的字节数（含视频与 JSON）。 */
    fun routeSizeBytes(deviceId: String, routeId: String): Long {
        val dir = routeDir(deviceId, routeId)
        if (!dir.isDirectory) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    // ── 回放 HUD 轨迹（2026-11-29） ────────────────────────────────────

    /**
     * 旁路 HUD 轨迹文件：`hud_<segmentId>.json`。
     *
     * 为什么不塞进 manifest：manifest 是"几十条小记录的索引"，一次全量读写；
     * 一条 60s 轨迹有 600 个样本（约 70KB），塞进去会让每次保存播放位置都变慢。
     */
    fun hudFile(deviceId: String, routeId: String, segmentId: String): File =
        File(routeDir(deviceId, routeId), "hud_${sanitize(segmentId)}.json")

    /**
     * 落盘一条轨迹。
     *
     * **键名写死短串**（`t`/`v`/`g`…）而不是反射序列化：R8 会把数据类字段名混淆，
     * 用 Gson 直接序列化 `TripHudSample` 的话，混淆前后读出来的键不一样 —— 老档案就废了。
     */
    fun saveHudTrack(
        deviceId: String,
        routeId: String,
        segmentId: String,
        track: TripHudTrack,
    ): Boolean {
        if (track.samples.isEmpty()) return false
        val root = JsonObject().apply {
            addProperty("schema", HUD_SCHEMA)
            addProperty("segmentId", segmentId)
            val arr = JsonArray()
            track.samples.forEach { s ->
                arr.add(JsonObject().apply {
                    addProperty("t", s.timeMs)
                    s.speedKph?.let { addProperty("v", it) }
                    s.cruiseKph?.let { addProperty("vc", it) }
                    s.gear?.let { addProperty("g", it) }
                    s.gearStep?.let { addProperty("gs", it) }
                    s.aEgo?.let { addProperty("a", it) }
                    s.gas?.let { addProperty("gas", it) }
                    if (s.gasPressed) addProperty("gp", true)
                    s.brake?.let { addProperty("brk", it) }
                    if (s.brakePressed) addProperty("bp", true)
                    if (s.brakeLights) addProperty("bl", true)
                    if (s.brakeHold) addProperty("bh", true)
                    if (s.leftBlinker) addProperty("lb", true)
                    if (s.rightBlinker) addProperty("rb", true)
                    if (s.leftBlindspot) addProperty("lbs", true)
                    if (s.rightBlindspot) addProperty("rbs", true)
                    s.steeringAngleDeg?.let { addProperty("sa", it) }
                    if (s.steeringPressed) addProperty("sp", true)
                    addProperty("ps", s.pilotState)
                    if (s.enabled) addProperty("en", true)
                    if (s.active) addProperty("ac", true)
                    if (s.latActive) addProperty("lat", true)
                    if (s.longActive) addProperty("lng", true)
                    if (s.experimentalMode) addProperty("exp", true)
                    s.laneChangeText?.let { addProperty("lc", it) }
                    s.alertText?.let { addProperty("al", it) }
                })
            }
            add("samples", arr)
        }
        return runCatching {
            hudFile(deviceId, routeId, segmentId).writeTextSafely(root.toString())
            true
        }.getOrElse {
            Log.w(TAG, "保存 HUD 轨迹失败：${it.message}")
            false
        }
    }

    /** 读缓存；文件缺失/损坏一律返回 null（HUD 关掉，不影响播放）。 */
    fun readHudTrack(deviceId: String, routeId: String, segmentId: String): TripHudTrack? {
        val file = hudFile(deviceId, routeId, segmentId)
        if (!file.isFile) return null
        return runCatching {
            val root = JsonParser.parseString(file.readText()).asJsonObject
            if (root.get("schema")?.asInt != HUD_SCHEMA) return null
            val arr = root.getAsJsonArray("samples") ?: return null
            val list = ArrayList<TripHudSample>(arr.size())
            arr.forEach { element ->
                val o = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                val time = o.get("t")?.takeIf { !it.isJsonNull }?.asLong ?: return@forEach
                list.add(
                    TripHudSample(
                        timeMs = time,
                        speedKph = o.floatOrNull("v"),
                        cruiseKph = o.floatOrNull("vc"),
                        gear = o.strOrNull("g"),
                        gearStep = o.intOrNull("gs"),
                        aEgo = o.floatOrNull("a"),
                        gas = o.floatOrNull("gas"),
                        gasPressed = o.boolOrFalse("gp"),
                        brake = o.floatOrNull("brk"),
                        brakePressed = o.boolOrFalse("bp"),
                        brakeLights = o.boolOrFalse("bl"),
                        brakeHold = o.boolOrFalse("bh"),
                        leftBlinker = o.boolOrFalse("lb"),
                        rightBlinker = o.boolOrFalse("rb"),
                        leftBlindspot = o.boolOrFalse("lbs"),
                        rightBlindspot = o.boolOrFalse("rbs"),
                        steeringAngleDeg = o.floatOrNull("sa"),
                        steeringPressed = o.boolOrFalse("sp"),
                        pilotState = o.strOrNull("ps") ?: "disabled",
                        enabled = o.boolOrFalse("en"),
                        active = o.boolOrFalse("ac"),
                        latActive = o.boolOrFalse("lat"),
                        longActive = o.boolOrFalse("lng"),
                        experimentalMode = o.boolOrFalse("exp"),
                        laneChangeText = o.strOrNull("lc"),
                        alertText = o.strOrNull("al"),
                    ),
                )
            }
            if (list.isEmpty()) null else TripHudTrack(segmentId = segmentId, samples = list)
        }.getOrElse {
            Log.w(TAG, "读取 HUD 轨迹失败：${it.message}")
            null
        }
    }

    private fun JsonObject.floatOrNull(key: String): Float? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asFloat?.takeIf { it.isFinite() }

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asInt

    private fun JsonObject.strOrNull(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

    private fun JsonObject.boolOrFalse(key: String): Boolean =
        get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean == true

    // ── 报告 / 事件缓存 ────────────────────────────────────────────────

    fun cacheReport(deviceId: String, routeId: String, rawJson: String) {
        runCatching { reportFile(deviceId, routeId).writeTextSafely(rawJson) }
            .onFailure { Log.w(TAG, "缓存报告失败：${it.message}") }
    }

    /** 离线可看的报告原文；没缓存过返回 null（**不能拿在线结果冒充**）。 */
    fun cachedReport(deviceId: String, routeId: String): String? =
        reportFile(deviceId, routeId).takeIf { it.isFile }?.let {
            runCatching { it.readText() }.getOrNull()
        }

    fun cacheEvents(deviceId: String, routeId: String, rawJson: String) {
        runCatching { eventsFile(deviceId, routeId).writeTextSafely(rawJson) }
            .onFailure { Log.w(TAG, "缓存事件失败：${it.message}") }
    }

    fun cachedEvents(deviceId: String, routeId: String): String? =
        eventsFile(deviceId, routeId).takeIf { it.isFile }?.let {
            runCatching { it.readText() }.getOrNull()
        }

    // ── manifest：播放位置 + 分段清单 ─────────────────────────────────

    /**
     * 读 manifest；损坏（JSON 坏了 / 字段错位）时**返回空结构而不是抛异常**。
     *
     * 理由：manifest 只是"便利数据"，坏了不该让整个行程打不开 ——
     * 视频文件还在，用户仍然能看，只是从 0 开始播。
     */
    fun manifest(deviceId: String, routeId: String): JsonObject {
        val file = manifestFile(deviceId, routeId)
        if (!file.isFile) return JsonObject()
        return runCatching {
            JsonParser.parseString(file.readText()).asJsonObject
        }.getOrElse {
            Log.w(TAG, "manifest 损坏，按空处理：${it.message}")
            JsonObject()
        }
    }

    fun savePosition(deviceId: String, routeId: String, segmentId: String, positionMs: Long) {
        runCatching {
            val manifest = manifest(deviceId, routeId)
            val positions = manifest.get("positions")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: JsonObject().also { manifest.add("positions", it) }
            positions.addProperty(sanitize(segmentId), positionMs.coerceAtLeast(0))
            manifestFile(deviceId, routeId).writeTextSafely(manifest.toString())
        }.onFailure { Log.w(TAG, "保存播放位置失败：${it.message}") }
    }

    fun position(deviceId: String, routeId: String, segmentId: String): Long {
        val positions = manifest(deviceId, routeId).get("positions")
            ?.takeIf { it.isJsonObject }?.asJsonObject ?: return 0L
        return positions.get(sanitize(segmentId))
            ?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
    }

    /** 登记"这条行程已建档"，供离线列表使用。 */
    fun touchRoute(deviceId: String, routeId: String, startAtLabel: String?) {
        runCatching {
            val manifest = manifest(deviceId, routeId)
            manifest.addProperty("deviceId", deviceId)
            manifest.addProperty("routeId", routeId)
            manifest.addProperty("savedAtMs", System.currentTimeMillis())
            startAtLabel?.let { manifest.addProperty("startAtLabel", it) }
            manifestFile(deviceId, routeId).writeTextSafely(manifest.toString())
        }.onFailure { Log.w(TAG, "建档失败：${it.message}") }
    }

    /**
     * 把在线拉到的分段清单写进 manifest（时间 + 段号）。
     *
     * 目的：下车离开车机热点后，分段页仍能显示"哪一段、什么时候录的"，
     * 否则离线只能看到一串 `seg_xxx` 文件名。
     */
    fun saveSegments(deviceId: String, routeId: String, segments: List<TripSegment>) {
        runCatching {
            val manifest = manifest(deviceId, routeId)
            val array = JsonArray()
            segments.forEach { segment ->
                array.add(JsonObject().apply {
                    addProperty("id", segment.segmentId)
                    segment.index?.let { addProperty("index", it) }
                    segment.startAtMs?.let { addProperty("startAtMs", it) }
                    segment.endAtMs?.let { addProperty("endAtMs", it) }
                    segment.durationMs?.let { addProperty("durationMs", it) }
                })
            }
            manifest.add("segments", array)
            manifestFile(deviceId, routeId).writeTextSafely(manifest.toString())
        }.onFailure { Log.w(TAG, "缓存分段清单失败：${it.message}") }
    }

    /** 读回 manifest 里的分段清单；没有/损坏返回空列表（离线模式按文件兜底）。 */
    fun readSegments(deviceId: String, routeId: String): List<TripSegment> {
        val array = manifest(deviceId, routeId).get("segments")
            ?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val id = item.get("id")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            TripSegment(
                segmentId = id,
                routeId = routeId,
                startAtMs = item.longOrNull("startAtMs"),
                endAtMs = item.longOrNull("endAtMs"),
                durationMs = item.longOrNull("durationMs"),
                sizeBytes = null,
                hasVideo = true,
                hasLog = true,
                index = item.longOrNull("index")?.toInt() ?: TripCenterClient.indexOfSegment(id),
            )
        }
    }

    /**
     * 本机已下载的分段（离线模式）。
     *
     * 文件系统是**唯一可信来源**（manifest 可能过期），manifest 只用来补录制时间。
     * 注意：文件名是 `sanitize` 过的，`|` 之类会变成 `_`；本项目的段 id 是 `<route>--<n>`，
     * 不含需要替换的字符，所以能原样读回。
     */
    fun downloadedSegments(deviceId: String, routeId: String): List<TripSegment> {
        val dir = routeDir(deviceId, routeId)
        if (!dir.isDirectory) return emptyList()
        val meta = readSegments(deviceId, routeId).associateBy { it.segmentId }
        return dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("seg_") && !it.name.endsWith(".part") }
            .map { file ->
                val id = file.name.removePrefix("seg_").substringBeforeLast('.')
                val known = meta[id]
                TripSegment(
                    segmentId = id,
                    routeId = routeId,
                    startAtMs = known?.startAtMs,
                    endAtMs = known?.endAtMs,
                    durationMs = known?.durationMs,
                    sizeBytes = file.length(),
                    hasVideo = true,
                    hasLog = known?.hasLog ?: true,
                    index = known?.index ?: TripCenterClient.indexOfSegment(id),
                )
            }
            .sortedBy { it.index ?: Int.MAX_VALUE }
    }

    /** 本机已下载的分段 id 集合（一次目录遍历，供列表逐行判断用）。 */
    fun downloadedSegmentIds(deviceId: String, routeId: String): Set<String> {
        val dir = routeDir(deviceId, routeId)
        if (!dir.isDirectory) return emptySet()
        return dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("seg_") && !it.name.endsWith(".part") }
            .map { it.name.removePrefix("seg_").substringBeforeLast('.') }
            .toSet()
    }

    /** 离线列表：本机有哪些行程、各存了几段。数据全部来自 manifest。 */
    fun archivedRouteSummaries(deviceId: String): List<TripRoute> =
        archivedRoutes(deviceId).mapNotNull { routeId ->
            val manifest = manifest(deviceId, routeId)
            val savedAtMs = manifest.get("savedAtMs")?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asLong }.getOrNull() }
            val label = manifest.get("startAtLabel")?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asString }.getOrNull() }?.takeIf { it.isNotBlank() }
            val segments = readSegments(deviceId, routeId)
            TripRoute(
                routeId = routeId,
                startAtLabel = label,
                startAtMs = savedAtMs,
                endAtMs = segments.mapNotNull { it.endAtMs }.maxOrNull(),
                durationMs = null,
                distanceM = null,
                segmentCount = downloadedCount(deviceId, routeId),
                coverSegmentId = null,
            )
        }.sortedByDescending { it.startAtMs ?: 0L }

    private fun JsonObject.longOrNull(key: String): Long? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong

    /** 本机所有已建档的行程（离线列表用）。 */
    fun archivedRoutes(deviceId: String): List<String> {
        val dir = File(root, sanitize(deviceId))
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isDirectory && manifestFile(deviceId, it.name).isFile }
            ?.map { it.name }
            .orEmpty()
    }

    /** 已下载分段数（用于列表角标）。`.part` 是中断残留的临时文件，不能算已完成。 */
    fun downloadedCount(deviceId: String, routeId: String): Int {
        val dir = routeDir(deviceId, routeId)
        if (!dir.isDirectory) return 0
        return dir.listFiles()?.count { it.isFile && it.name.startsWith("seg_") && !it.name.endsWith(".part") } ?: 0
    }

    /**
     * 清理最久未动的行程，直到总占用低于 [keepBytes]。
     *
     * 报告 §3.4 要求"总量配额 + 最早优先清理"。排序键取 manifest 的 `savedAtMs`；
     * 没有 manifest / 字段缺失时才退回文件修改时间。
     *
     * R-3：上一版注释写的是 `savedAtMs`，代码却用 `manifest.json` 的
     * `lastModified()` —— 而 `savePosition()` 每次存播放进度都会重写 manifest，
     * 于是"看过的行程"会被当成"最新的"，清理顺序与设计相反。
     *
     * @param protectRouteId 不参与清理的目录名（刚下载完的那一条），null = 全都可以清
     * @return 删掉的行程数
     */
    fun pruneToFit(deviceId: String, keepBytes: Long, protectRouteId: String? = null): Int {
        val dir = File(root, sanitize(deviceId))
        if (!dir.isDirectory) return 0
        val routes = dir.listFiles()?.filter { it.isDirectory }.orEmpty()
            .filter { protectRouteId == null || it.name != protectRouteId }
            .map { it to archiveTimestamp(deviceId, it) }
            .sortedBy { it.second }
        var total = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        var removed = 0
        for ((routeDto, _) in routes) {
            if (total <= keepBytes) break
            val size = routeDto.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            if (routeDto.deleteRecursively()) {
                total -= size
                removed++
            }
        }
        return removed
    }

    /** 归档时间：优先 manifest.savedAtMs（建档时刻，不随播放进度变），其次文件 mtime。 */
    private fun archiveTimestamp(deviceId: String, routeDir: File): Long {
        val savedAt = runCatching {
            manifest(deviceId, routeDir.name).get("savedAtMs")
                ?.takeIf { it.isJsonPrimitive }?.asLong
        }.getOrNull()
        if (savedAt != null && savedAt > 0) return savedAt
        return routeDir.lastModified().takeIf { it > 0 } ?: Long.MAX_VALUE
    }

    private fun File.writeTextSafely(text: String) {
        parentFile?.let { if (!it.isDirectory) it.mkdirs() }
        val temp = File(parentFile, "$name.part")
        temp.writeText(text)
        if (exists()) delete()
        if (!temp.renameTo(this)) {
            temp.copyTo(this, overwrite = true)
            temp.delete()
        }
    }
}
