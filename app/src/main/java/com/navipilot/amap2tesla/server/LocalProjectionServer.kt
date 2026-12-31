package com.navipilot.amap2tesla.server

import android.content.Context
import android.util.Log
import com.navipilot.amap2tesla.ConnectionMode
import com.navipilot.amap2tesla.ProjectionState
import com.navipilot.amap2tesla.network.TeslaVirtualIpService
import com.navipilot.amap2tesla.video.LatestFrameStore
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class LocalProjectionServer private constructor(
    private val context: Context,
    val activePort: Int,
    private val frameStoreFor: (String) -> LatestFrameStore?,
    private val controlSink: ControlSink,
    /**
     * `/` 与 `/index.html` 返回哪个HTML（10.6.0）。
     *
     * 两种模式统一在 8088 上提供服务，但**投屏页按模式隔离**：
     * - 高德 `amap2tesla_player.html`：沿用 9.x 以来那套（双槽位 / 视口协商 / 手势回流 / 布局切换）；
     * - 腾讯 `tencent_player.html`：独立的新页面，只做取帧 + 等比显示，按手机竖屏比例呈现。
     *
     * 页面名由 [com.navipilot.amap2tesla.projection.ProjectionService] 按 RunMode 传入，
     * 本类不自己读偏好 —— 服务一旦起来就不该在运行中换页面（换页面意味着模式切换，
     * 那条路径本来就会整体重启）。
     */
    private val playerAsset: String
) : NanoWSD("0.0.0.0", activePort) {
    private val nextGestureId = AtomicInteger(1)
    private val controlClients = AtomicInteger(0)
    private val viewportOwner = AtomicInteger(0)

    /**
     * 外部浏览器（车机/PC）是否已经定过虚拟屏尺寸。
     *
     * 9.9 起它只是**诊断标记**，不再参与优先级判定：内嵌预览已经完全退出尺寸协商，
     * 所以不存在两边抢 owner 的问题。保留它是为了 `/health` 能回答
     * 「这块屏的尺寸是车机定的还是默认值」。
     */
    @Volatile
    private var externalViewportClaimed = false

    /** 活着的控制连接，用于把布局切换即时推给浏览器（不用等前端轮询 /health）。 */
    private val layoutClients: MutableSet<WebSocket> =
        Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    fun broadcastLayout(layout: String) {
        val payload = JSONObject().put("type", "layout").put("value", layout).toString()
        layoutClients.toList().forEach { client ->
            runCatching { client.send(payload) }
                .onFailure { layoutClients.remove(client) }
        }
    }

    override fun serveHttp(session: IHTTPSession): Response {
        return when (session.uri) {
            "/dashboard" -> {
                if (session.method != Method.GET) {
                    newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, "text/plain", "Read-only endpoint")
                } else {
                    val snapshot = com.jixiexiaoge.drivingassist.data.DashboardStore.snapshot(
                        System.nanoTime() / 1_000_000)
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", snapshot.toWireJson())
                        .apply { addHeader("Cache-Control", "no-store, max-age=0") }
                }
            }
            "/dashboard.css", "/dashboard.js" -> {
                serveAsset(
                    session.uri.removePrefix("/"),
                    if (session.uri.endsWith(".css")) "text/css; charset=utf-8"
                    else "application/javascript; charset=utf-8",
                )
            }
            "/", "/index.html" -> {
                // 10.6.0：按模式返回不同投屏页（高德旧页面 / 腾讯独立页面）。
                serveAsset(playerAsset, "text/html; charset=utf-8", strongNoCache = true)
            }
            "/stream" -> {
                val store = frameStoreFor(slotOf(session)) ?: return noSecondary()
                newChunkedResponse(
                    Response.Status.OK,
                    "multipart/x-mixed-replace; boundary=frame",
                    MjpegInputStream(store)
                ).apply {
                    addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
                    addHeader("Pragma", "no-cache")
                    addHeader("Connection", "close")
                }
            }
            "/frame" -> {
                val store = frameStoreFor(slotOf(session)) ?: return noSecondary()
                val snapshot = store.snapshot()
                val response = if (snapshot == null) {
                    newFixedLengthResponse(Response.Status.NO_CONTENT, "image/jpeg", "")
                } else {
                    newFixedLengthResponse(
                        Response.Status.OK, "image/jpeg",
                        snapshot.bytes.inputStream(), snapshot.bytes.size.toLong(),
                    ).apply {
                        addHeader("X-Frame-Sequence", snapshot.sequence.toString())
                    }
                }
                response.apply { addHeader("Cache-Control", "no-store, no-cache, must-revalidate") }
            }
            "/health" -> {
                val metrics = frameStoreFor(SLOT_PRIMARY)?.metrics()
                val json = JSONObject()
                    .put("service", "navipilot-projection")
                    .put("schema_version", 2)
                    .put("port", activePort)
                    .put("running", ProjectionState.running)
                    .put("status", ProjectionState.status)
                    .put("displayId", ProjectionState.displayId ?: -1)
                    .put("width", ProjectionState.width)
                    .put("height", ProjectionState.height)
                    .put("densityDpi", ProjectionState.densityDpi)
                    .put("logicalWidth", ProjectionState.logicalWidthDp)
                    .put("logicalHeight", ProjectionState.logicalHeightDp)
                    .put("viewportOwner", ProjectionState.viewportOwner)
                    .put("externalViewportClaimed", externalViewportClaimed)
                    .put("resizing", ProjectionState.resizing)
                    // P1-7：分阶段进度 / 已耗时 / 首帧超时，供播放器显示与重试。
                    .put("resizingPhase", ProjectionState.resizingPhase)
                    .put("resizingElapsedMs", ProjectionState.resizingElapsedMs)
                    .put("resizeTimedOut", ProjectionState.resizeTimedOut)
                    .put("targetFps", ProjectionState.targetFps)
                    .put("trialMode", ProjectionState.trialMode)
                    .put("fps", metrics?.encodedFps?.toDouble() ?: 0.0)
                    .put("frameSequence", metrics?.sequence ?: 0L)
                    .put("frameAgeMs", metrics?.frameAgeMillis ?: -1L)
                    .put("controlClients", controlClients.get())
                    .put("layout", ProjectionState.layoutMode)
                    // P0-1：双包并存是「投屏读数跳变 / 高德反复重拉」的高频根因，
                    // 直接暴露给 /health 与诊断导出，别再靠人肉 adb 猜。
                    .put("siblingPackages", ProjectionState.siblingPackages)
                    .put("compatibilityWarning", ProjectionState.compatibilityWarning)
                    .put("privilegedInterface", ProjectionState.privilegedInterface)
                    .put("encodingProfile", ProjectionState.encodingProfile)
                    .put(
                        "secondary",
                        JSONObject()
                            .put("running", ProjectionState.secondaryRunning)
                            .put("status", ProjectionState.secondaryStatus)
                            .put("displayId", ProjectionState.secondaryDisplayId ?: -1)
                            .put("width", ProjectionState.secondaryWidth)
                            .put("height", ProjectionState.secondaryHeight)
                            // 排查「折叠屏大屏形态」用：分屏 360dp（竖屏排版），
                            // 全屏手机版按 short 边 600dp 反推密度（大屏排版）。
                            .put("densityDpi", ProjectionState.secondaryDensityDpi)
                            .put("logicalWidth", ProjectionState.secondaryLogicalWidthDp)
                            .put("logicalHeight", ProjectionState.secondaryLogicalHeightDp)
                            .put("targetFps", ProjectionState.secondaryTargetFps)
                    )
                    .toString()
                newFixedLengthResponse(Response.Status.OK, "application/json", json)
            }
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
        }
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket {
        return ControlWebSocket(handshake, nextGestureId.getAndIncrement())
    }

    fun accessUrl(mode: ConnectionMode): String {
        val host = if (mode == ConnectionMode.TESLA) {
            TeslaVirtualIpService.CLIENT_ADDRESS
        } else {
            findLocalIpv4()
        }
        val port = if (activePort > 0) activePort else listeningPort
        return "http://$host:$port"
    }

    /**
     * 副屏未开启（或正在重建）时返回 204。
     * 前端收到 204 就知道「这一路暂时没有画面」，不会把它当成服务故障去触发整页重连。
     */
    private fun noSecondary(): Response =
        newFixedLengthResponse(Response.Status.NO_CONTENT, "text/plain", "")

    /**
     * 静态资产（2026-11-29，模块六）。
     *
     * 以前 `/dashboard.css`、`/dashboard.js`、播放页三处直接 `context.assets.open(...)`：
     * 打包漏了文件就会把 `IOException` 抛出 `serve()`，由 NanoHTTPD 兜成 500，
     * 页面上只看到"服务器错误"，日志里也没有资源名 —— 和 `ProbeServer`
     * /`UnifiedProbeServer` 已有的"404 + 记名"处理不一致。
     *
     * 这里统一走一个出口：缺失 → 404 + 明确 asset 名（属打包问题，不是运行时故障）。
     */
    private fun serveAsset(name: String, mime: String, strongNoCache: Boolean = false): Response = try {
        newChunkedResponse(Response.Status.OK, mime, context.assets.open(name)).apply {
            if (strongNoCache) {
                addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
                addHeader("Pragma", "no-cache")
            } else {
                addHeader("Cache-Control", "no-store")
            }
        }
    } catch (error: IOException) {
        Log.e(TAG, "投屏页资源缺失: $name", error)
        newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "asset missing: $name")
    }

    private inner class ControlWebSocket(
        handshake: IHTTPSession,
        private val gestureId: Int
    ) : WebSocket(handshake) {
        private val embeddedPreview = handshake.parameters["embedded"]?.firstOrNull() == "1"

        override fun onOpen() {
            controlClients.incrementAndGet()
            layoutClients.add(this)
            if (!embeddedPreview) viewportOwner.compareAndSet(0, gestureId)
            send("""{"type":"ready","gestureId":$gestureId}""")
            // 连上就先同步一次布局：不依赖「切换时正好在线」这个前提。
            send(
                JSONObject()
                    .put("type", "layout")
                    .put("value", ProjectionState.layoutMode)
                    .toString()
            )
        }

        override fun onClose(
            code: WebSocketFrame.CloseCode?,
            reason: String?,
            initiatedByRemote: Boolean
        ) {
            Log.i(
                TAG,
                "Control socket closed gesture=$gestureId code=$code " +
                    "remote=$initiatedByRemote reason=${reason.orEmpty()}"
            )
            controlSink.onCancel(SLOT_PRIMARY, gestureId)
            controlSink.onCancel(SLOT_SECONDARY, gestureId)
            layoutClients.remove(this)
            viewportOwner.compareAndSet(gestureId, 0)
            controlClients.updateAndGet {
                (it - 1).coerceAtLeast(0)
            }
        }

        override fun onMessage(message: WebSocketFrame) {
            val response = try {
                val json = JSONObject(message.textPayload)
                if (json.optString("type") == "ping") {
                    send("""{"type":"pong"}""")
                    return
                }
                val type = json.optString("type")
                // 前端不传 slot 时一律视为主屏，兼容旧版播放页/已缓存页面。
                val slot = normalizeSlot(json.optString("slot"))
                if (type == "viewport") {
                    // 9.9：**内嵌预览彻底退出尺寸协商**。
                    //
                    // 9.0~9.8 的做法是「内嵌没人占时先占、外部来了让位」，但两块屏共用
                    // 一块自适应虚拟屏，无论怎么排优先级，只要换人就一定要 release +
                    // create + 重新 launchPackage —— 高德车机版要冷启动 5~10 秒。
                    // 实测内嵌先建 1360×1024@400，车机浏览器一接入，连续重建两次
                    // （1424×720@280 → 1104×720@280），内嵌那边黑屏十几秒。
                    //
                    // 所以现在只有一个尺寸权威：**局域网/车机浏览器**。内嵌只负责
                    // 「看」——它按虚拟屏真实宽高比做 object-fit: contain，永远铺满，
                    // 根本不需要协商尺寸。这条规则同时也把「折叠屏内屏↔外屏切换」
                    // 这种窗口尺寸抖动挡在了外面（内嵌 WebView 会 resize，但不再上报）。
                    if (embeddedPreview) {
                        // 9.9.9 收窄一档：内嵌卡片**可以**协商副屏（手机版），主屏仍然
                        // 只有车机浏览器一个权威。
                        //
                        // 为什么主屏不能让：9.0~9.8 的坑是「内嵌先建 1360×1024，车机浏览器
                        // 一接入又改 1424×720 → 1104×720」，每次都要 release + create +
                        // 重新拉起高德，内嵌那边黑屏十几秒。
                        //
                        // 为什么副屏可以让：app 里点「全屏手机版」时，那张卡片就是这块
                        // 画面**唯一**的显示区域；不协商尺寸，竖屏 608×1312 塞进横卡片
                        // 只能两边留大黑边。而且 9.9.9 起副屏改尺寸是原地 resize
                        // （不重开高德、导航不丢），代价远小于重建。车机浏览器在场时
                        // （externalViewportClaimed）仍然让位，避免两个客户端抢同一块屏。
                        if (slot != SLOT_SECONDARY || externalViewportClaimed) {
                            send(
                                JSONObject()
                                    .put("type", "viewportResult")
                                    .put("primary", false)
                                    .put("ok", false)
                                    .put("reason", "embedded-readonly")
                                    .toString()
                            )
                            return
                        }
                        val accepted = controlSink.onViewport(
                            slot,
                            json.getInt("width"),
                            json.getInt("height"),
                            json.optDouble("dpr", 1.0).toFloat()
                        )
                        send(
                            JSONObject()
                                .put("type", "viewportResult")
                                .put("slot", slot)
                                .put("primary", false)
                                .put("ok", accepted)
                                .toString()
                        )
                        return
                    }
                    externalViewportClaimed = true
                    viewportOwner.set(gestureId)
                    ProjectionState.viewportOwner = ProjectionState.VIEWPORT_EXTERNAL
                    // slot 由前端指定：默认 'a'（车机版）；「全屏手机版」布局下前端会发 'b'，
                    // 让副屏也跟着窗口自适应（以前副屏写死 608×1312，横窗口里只能看一条竖条）。
                    val accepted = controlSink.onViewport(
                        slot,
                        json.getInt("width"),
                        json.getInt("height"),
                        json.optDouble("dpr", 1.0).toFloat()
                    )
                    send(
                        JSONObject()
                            .put("type", "viewportResult")
                            .put("slot", slot)
                            .put("primary", true)
                            .put("ok", accepted)
                            .toString()
                    )
                    return
                }
                val accepted = when (type) {
                    "pointer" -> {
                        val action = json.getInt("action")
                        val x = json.getDouble("x").toFloat()
                        val y = json.getDouble("y").toFloat()
                        val pointerId = json.optInt("pointerId", 0)
                        if (action !in 0..3 || !x.isFinite() || !y.isFinite() ||
                            x !in 0f..1f || y !in 0f..1f
                        ) {
                            throw IllegalArgumentException("Invalid pointer event")
                        }
                        controlSink.onPointer(
                            slot,
                            gestureId,
                            action,
                            x,
                            y,
                            pointerId
                        )
                    }
                    "key" -> controlSink.onKey(slot, json.getInt("keyCode"))
                    else -> throw IllegalArgumentException("Unsupported control message")
                }
                JSONObject()
                    .put("type", "controlResult")
                    .put("ok", accepted)
                    .toString()
            } catch (error: Throwable) {
                JSONObject()
                    .put("type", "error")
                    .put("reason", error.message ?: error.javaClass.simpleName)
                    .toString()
            }
            send(response)
        }

        override fun onPong(pong: WebSocketFrame) = Unit

        override fun onException(exception: IOException) {
            Log.w(TAG, "Control socket exception gesture=$gestureId", exception)
            controlSink.onCancel(SLOT_PRIMARY, gestureId)
            controlSink.onCancel(SLOT_SECONDARY, gestureId)
        }
    }

    companion object {
        private const val TAG = "Amap2TeslaServer"
        private const val SERVER_READ_TIMEOUT_MS = 0

        /** 主槽：高德车机版，铺满浏览器。 */
        const val SLOT_PRIMARY = "a"

        /** 副槽：腾讯地图（原高德手机版），画中画小窗。 */
        const val SLOT_SECONDARY = "b"

        fun normalizeSlot(raw: String?): String =
            if (raw == SLOT_SECONDARY) SLOT_SECONDARY else SLOT_PRIMARY

        private fun slotOf(session: IHTTPSession): String =
            normalizeSlot(session.parameters["slot"]?.firstOrNull())

        const val PROJECTION_PORT = 8088

        fun startWithFallback(
            context: Context,
            frameStoreFor: (String) -> LatestFrameStore?,
            controlSink: ControlSink,
            firstPort: Int = PROJECTION_PORT,
            attempts: Int = 1,
            playerAsset: String = "amap2tesla_player.html",
        ): LocalProjectionServer {
            var lastError: IOException? = null
            for (port in firstPort until firstPort + attempts) {
                val server = LocalProjectionServer(
                    context.applicationContext,
                    port,
                    frameStoreFor,
                    controlSink,
                    playerAsset,
                )
                try {
                    server.start(SERVER_READ_TIMEOUT_MS, false)
                    return server
                } catch (error: IOException) {
                    lastError = error
                    runCatching { server.stop() }
                }
            }

            throw lastError ?: IOException("没有可用的本地服务端口")
        }

        private fun findLocalIpv4(): String {
            val addresses = Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { it.isUp && !it.isLoopback }
                .flatMap { Collections.list(it.inetAddresses) }
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress }

            return addresses.firstOrNull { it.isSiteLocalAddress }?.hostAddress
                ?: addresses.firstOrNull()?.hostAddress
                ?: "127.0.0.1"
        }
    }
}

interface ControlSink {
    fun onPointer(
        slot: String,
        gestureId: Int,
        action: Int,
        x: Float,
        y: Float,
        pointerId: Int
    ): Boolean

    fun onCancel(slot: String, gestureId: Int)

    fun onKey(slot: String, keyCode: Int): Boolean

    /**
     * 浏览器申请虚拟屏尺寸。
     *
     * [slot] 是本次要改的槽位：`a` = 车机版主屏（默认），`b` = 手机版副屏
     * （只有「全屏手机版」布局才会上报，那时手机画面铺满整个窗口）。
     */
    fun onViewport(slot: String, width: Int, height: Int, dpr: Float): Boolean
}

private class MjpegInputStream(
    private val frameStore: LatestFrameStore
) : InputStream() {
    private var sequence = -1L
    private var current = ByteArray(0)
    private var offset = 0
    @Volatile
    private var closed = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
    }

    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        if (closed) return -1
        while (offset >= current.size) {
            val snapshot = frameStore.awaitAfter(sequence, 5_000)
            if (snapshot == null) {
                // 无帧 / 超时：退避一小段再重试，绝不空转（否则该连接的 NanoHTTPD 线程会独占一个核）
                if (closed) return -1
                try {
                    Thread.sleep(50)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return -1
                }
                continue
            }
            sequence = snapshot.sequence
            val header = (
                "--frame\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: ${snapshot.bytes.size}\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
            val trailer = "\r\n".toByteArray(Charsets.US_ASCII)
            current = ByteArray(header.size + snapshot.bytes.size + trailer.size)
            header.copyInto(current, 0)
            snapshot.bytes.copyInto(current, header.size)
            trailer.copyInto(current, header.size + snapshot.bytes.size)
            offset = 0
        }
        val count = minOf(len, current.size - offset)
        current.copyInto(buffer, off, offset, offset + count)
        offset += count
        return count
    }

    override fun close() {
        closed = true
    }
}
