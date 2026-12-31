package com.jixiexiaoge.drivingassist.data

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Bounded display telemetry from :7000/ws/compact_state, with no guessed Cap'n Proto offsets.
 * compactState is the truthful API; vehicleData remains a legacy HUD adapter, not automation
 * input. Unsupported legacy numerics are NaN; unsupported active/engageable stay false.
 * The lifecycle owner must call close(), or supply a scope whose Job it cancels.
 */
class CarrotWsClient(scope: CoroutineScope? = null) {
    companion object {
        private const val TAG = "CarrotWsClient"
        private const val RECONNECT_BASE_MS = 2000L
        private const val RECONNECT_MAX_MS = 30000L
        private const val DATA_TIMEOUT_MS = 4000L

        /** 连续解码失败多少次后主动断开重协商 */
        private const val DECODE_FAILURE_RECONNECT = 5

        /**
         * 订阅的服务全集（21 个，与车端 `compact_state.CARROT_STATE_SERVICES` 对齐）。
         *
         * 2026-11-06 从 12 个补到全量：liveCalibration / roadCameraState / liveDelay /
         * liveTorqueParameters / liveParameters / liveTracks / cameraOdometry / livePose /
         * peripheralState —— 这些车端一直在推，我们之前没订阅。
         */
        val DEFAULT_SERVICES = CompactStateDecoder.supportedServices

        /**
         * 车端返回 404 时回退到的核心集。
         *
         * `ws_compact_state` 对**任何一个**不认识的 service 直接 `HTTPNotFound`
         * （`server/features/ws.py`），所以拿全量列表去撞旧版 carrot 会让整条遥测连不上。
         * 这 12 个是早先已经验证过、任何在用的 carrot 版本都有的。
         */
        private val CORE_SERVICES = listOf(
            "carState", "controlsState", "deviceState", "carrotMan", "selfdriveState",
            "gpsLocationExternal", "longitudinalPlan", "modelV2", "lateralPlan",
            "radarState", "carControl", "carrotNavi",
        )
    }

    private val ownerJob = SupervisorJob(scope?.coroutineContext?.get(Job))
    private val workScope = CoroutineScope(
        (scope?.coroutineContext ?: Dispatchers.Default) + Dispatchers.Default + ownerJob)
    private val lock = Any()
    private val client = OkHttpClient.Builder().retryOnConnectionFailure(true)
        .pingInterval(15, TimeUnit.SECONDS).build()
    private val store = CompactTelemetryStore()
    private var socket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var timeoutJob: Job? = null
    private var generation = 0L
    private var stopped = true
    private var disposed = false
    private var negotiated = false
    private var host: String? = null
    private var reconnectAttempts = 0
    private var lastDataAtMs = 0L
    private var connectedAtMs = 0L
    private val watchdog = DataWatchdog()
    val lastInterruptionAtMs: Long? get() = watchdog.lastInterruptionAtMs

    /**
     * 连续解码失败次数。原来解码失败只记一条 error、不断开，
     * 于是会一直停在「CONNECTED 但没有数据」的状态，只能等界面靠 DATA_TIMEOUT 变灰。
     * 连续 [DECODE_FAILURE_RECONNECT] 次失败就主动重协商一次。
     */
    private var consecutiveDecodeFailures = 0

    /**
     * 本次连接实际订阅的服务列表。初次是全量 [DEFAULT_SERVICES]；
     * 车端回 404（有它不认识的服务）时降到 [CORE_SERVICES]，之后一直用降级列表。
     */
    private var activeServices: List<String> = DEFAULT_SERVICES

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState = _connectionState.asStateFlow()
    private val _isDataTimeout = MutableStateFlow(false)
    val isDataTimeout = _isDataTimeout.asStateFlow()
    private val _vehicleData = MutableStateFlow<VehicleData?>(null)
    val vehicleData = _vehicleData.asStateFlow()
    private val _compactState = MutableStateFlow(CompactTelemetry())
    val compactState = _compactState.asStateFlow()
    private val _decodeFailure = MutableStateFlow<CompactDecodeFailure?>(null)
    val decodeFailure = _decodeFailure.asStateFlow()
    private val _connectionError = MutableStateFlow<String?>(null)
    val connectionError = _connectionError.asStateFlow()

    init {
        ownerJob.invokeOnCompletion {
            synchronized(lock) {
                disposed = true
                stopLocked()
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    fun connect(host: String) = synchronized(lock) {
        check(!disposed && ownerJob.isActive) { "CarrotWsClient is closed" }
        val cleaned = host.trim().removePrefix("http://").removePrefix("https://")
            .removePrefix("ws://").removePrefix("wss://").substringBefore('/')
        require(cleaned.isNotEmpty()) { "empty device host" }
        // Caller supplies host/IP, optionally including :7000. URL builder handles IPv6.
        val url = okhttp3.HttpUrl.Builder().scheme("http")
            .host(cleaned.removeSuffix(":7000").removeSurrounding("[", "]")).port(7000)
            .addPathSegments("ws/compact_state")
            .addQueryParameter("services", activeServices.joinToString(",")).build()
            .toString()
        if (!stopped && this.host == url) return@synchronized
        stopLocked()
        // 换了设备（或换了 IP）就重新从全集开始试，别把上一台设备的降级结果带过来
        if (this.host?.substringBefore('?') != url.substringBefore('?')) activeServices = DEFAULT_SERVICES
        this.host = url
        stopped = false
        reconnectAttempts = 0
        _connectionError.value = null
        openLocked(url)
        timeoutJob = workScope.launch {
            while (isActive) {
                delay(250)
                synchronized(lock) {
                    if (!stopped) {
                        val now = monotonicMs()
                        val action = if (negotiated) watchdog.check(now) else WatchdogAction.NONE
                        _isDataTimeout.value = watchdog.stale ||
                            (now - maxOf(lastDataAtMs, connectedAtMs) > DATA_TIMEOUT_MS)
                        if (_isDataTimeout.value) watchdog.interrupted(System.currentTimeMillis())
                        publish(store.snapshot(now))
                        if (action == WatchdogAction.RESTART) {
                            val stalled = socket
                            val currentToken = generation
                            lost(currentToken, "compact telemetry stalled (watchdog restart)")
                            stalled?.cancel()
                        }
                    }
                }
            }
        }
    }

    /** Stops this connection and cancels its reconnects; an explicit connect may start a new one. */
    fun disconnect() = synchronized(lock) { stopLocked() }

    /** Permanently cancels the owned child scope and releases this client's resources. */
    fun close() {
        synchronized(lock) { disposed = true; stopLocked() }
        workScope.cancel()
    }

    fun resetReconnectAttempts() = synchronized(lock) { reconnectAttempts = 0 }

    private fun stopLocked() {
        stopped = true
        generation++
        reconnectJob?.cancel()
        reconnectJob = null
        timeoutJob?.cancel()
        timeoutJob = null
        socket?.cancel()
        socket = null
        negotiated = false
        store.clear()
        publish(store.snapshot(monotonicMs()))
        _connectionState.value = ConnectionState.DISCONNECTED
        _isDataTimeout.value = false
        lastDataAtMs = 0
        connectedAtMs = 0
        watchdog.reset()
    }

    private fun openLocked(url: String) {
        val token = ++generation
        negotiated = false
        _connectionState.value = ConnectionState.CONNECTING
        connectedAtMs = monotonicMs()
        // host 内部保持 http:// 形式（便于 HttpUrl 解析与降级改写），只在建连时换成 ws://
        socket = client.newWebSocket(
            Request.Builder().url(url.replaceFirst("http://", "ws://")).build(), Listener(token)
        )
    }

    private fun accepts(token: Long) = !stopped && !disposed && ownerJob.isActive && token == generation

    private inner class Listener(private val token: Long) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) { if (!accepts(token)) webSocket.cancel() }
        }

        override fun onMessage(webSocket: WebSocket, text: String) = synchronized(lock) {
            if (!accepts(token)) return@synchronized
            try {
                if (text.length > 16 * 1024) throw CompactDecodeException("compact hello too large")
                val hello = JSONObject(text)
                if (hello.optString("mode") != "carrot-state-v1") {
                    throw CompactDecodeException("unsupported compact hello")
                }
                val services = hello.optJSONArray("services") ?: throw CompactDecodeException("missing hello services")
                val offered = (0 until services.length()).map { services.getString(it) }.toSet()
                // 2026-11-06：原来这里是 `offered.containsAll(DEFAULT_SERVICES)`，恒真——
                // 车端 hello 是**回显请求列表**（server/features/ws.py），必然包含我们请求的每一条，
                // 所以那个断言从来没有起过作用。现在改成校验"确实回了服务"，
                // 并把车端没提供的服务记下来，方便排查「订了但一直没数据」。
                if (offered.isEmpty()) throw CompactDecodeException("hello offers no services")
                val missing = DEFAULT_SERVICES.toSet() - offered
                if (missing.isNotEmpty()) {
                    Log.w(TAG, "车端 hello 未包含 ${missing.size} 个已订阅服务: $missing")
                }
                negotiated = true
                consecutiveDecodeFailures = 0
                reconnectAttempts = 0
                watchdog.connected(monotonicMs())
                _connectionError.value = null
                _connectionState.value = ConnectionState.CONNECTED
            } catch (error: org.json.JSONException) {
                recordFailure("malformed hello: ${error.message}")
                webSocket.cancel()
            } catch (error: CompactDecodeException) {
                recordFailure(error.message ?: "invalid hello")
                webSocket.cancel()
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = synchronized(lock) {
            if (!accepts(token)) return@synchronized
            try {
                if (!negotiated) throw CompactDecodeException("binary frame before compact hello")
                if (bytes.size > CompactStateDecoder.MAX_MESSAGE_BYTES) throw CompactDecodeException("message exceeds 1 MiB")
                val frames = CompactStateDecoder.decode(bytes.toByteArray())
                if (frames.isNotEmpty()) {
                    val now = monotonicMs()
                    publish(store.accept(frames, now))
                    consecutiveDecodeFailures = 0
                    if (store.modelResetLastBatch) {
                        // 2026-11-06：不再 cancel + 整条重连。
                        // store 已经把 modelV2 单独剔掉、并以本帧 frameId 作新基线，
                        // 原来这里整条 socket 断掉重协商，会把 carState / carrotNavi 等
                        // 完全无关的服务一起清空，表现是"模型帧一回退整屏数据都闪一下"。
                        Log.w(TAG, "modelV2 帧序回退，已重置该服务样本（不断开连接）")
                    }
                    if (store.rejectedFramesLastBatch > 0) {
                        recordFailure("rejected ${store.rejectedFramesLastBatch} duplicate or out-of-order samples")
                    }
                    if (store.acceptedFramesLastBatch > 0) {
                        lastDataAtMs = now
                        watchdog.onData(now)
                        _isDataTimeout.value = false
                    }
                }
            } catch (error: CompactDecodeException) {
                recordFailure(error.message ?: "invalid frame")
                // 连续失败到阈值就重协商：否则会卡在"已连接但永远没数据"
                if (++consecutiveDecodeFailures >= DECODE_FAILURE_RECONNECT) {
                    consecutiveDecodeFailures = 0
                    webSocket.cancel()
                    lost(token, "compact telemetry decode failed $DECODE_FAILURE_RECONNECT times in a row")
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(token, "closed $code: $reason")
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            lost(token, t.message ?: "socket failure", response?.code)
    }

    private fun lost(token: Long, reason: String, httpCode: Int? = null) = synchronized(lock) {
        if (!accepts(token)) return@synchronized
        watchdog.interrupted(System.currentTimeMillis())
        var message = reason
        // 404 = 车端不认识我们请求的某个 service（旧版 carrot）。
        // `ws_compact_state` 对任意一个未知服务直接 HTTPNotFound，所以必须降级重试，
        // 否则全量订阅在老车机上会永远连不上（表现为"未连接"但 IP 是通的）。
        if (httpCode == 404 && activeServices.size > CORE_SERVICES.size) {
            activeServices = CORE_SERVICES
            host = host?.let { url ->
                url.toHttpUrlOrNull()?.newBuilder()
                    ?.setQueryParameter("services", CORE_SERVICES.joinToString(","))
                    ?.build()?.toString()
            }
            message = "$reason；车端 404，订阅降级到 ${CORE_SERVICES.size} 个核心服务"
            Log.w(TAG, message)
        }
        // Invalidate all subsequent callbacks from this attempt before scheduling the next.
        generation++
        socket = null
        negotiated = false
        consecutiveDecodeFailures = 0
        store.clear()
        publish(store.snapshot(monotonicMs()))
        _connectionState.value = ConnectionState.DISCONNECTED
        _connectionError.value = message
        Log.w(TAG, "Compact telemetry disconnected: $message")
        reconnectJob?.cancel()
        val retryToken = generation
        val waitMs = min(RECONNECT_BASE_MS * (1L shl min(reconnectAttempts++, 4)), RECONNECT_MAX_MS)
        reconnectJob = workScope.launch {
            delay(waitMs)
            synchronized(lock) {
                if (accepts(retryToken)) host?.let { openLocked(it) }
            }
        }
    }

    private fun recordFailure(message: String) {
        _decodeFailure.value = CompactDecodeFailure(message, monotonicMs(), (_decodeFailure.value?.count ?: 0) + 1)
        Log.w(TAG, "Rejected compact telemetry: $message")
    }

    private fun publish(snapshot: CompactTelemetry) {
        _compactState.value = snapshot
        _vehicleData.value = snapshot.toVehicleData(System.currentTimeMillis())
    }

    private fun monotonicMs() = System.nanoTime() / 1_000_000
}

data class CompactDecodeFailure(val message: String, val receivedAtMs: Long, val count: Long)

data class VehicleData(
    val carState: CarState? = null,
    val modelV2: ModelV2? = null,
    val controlsState: ControlsState? = null,
    val selfdriveState: SelfdriveState? = null,
    val carrotMan: Map<String, Any?>? = null,
    val timestamp: Long = System.currentTimeMillis(),
)

data class CarState(
    val vEgo: Float = Float.NaN,
    val steeringAngleDeg: Float = Float.NaN,
    val leftLatDist: Float = Float.NaN,
    val leftBlindspot: Boolean = false,
    val rightBlindspot: Boolean = false,
    val leftBlinker: Boolean = false,
    val rightBlinker: Boolean = false,
)

data class ModelV2(
    val leadX: Float = Float.NaN,
    val leadV: Float = Float.NaN,
    val leadProb: Float = Float.NaN,
    val laneLineProbs: List<Float> = emptyList(),
    val leftDist: Float = Float.NaN,
    val rightDist: Float = Float.NaN,
    val orientationRate: Float = Float.NaN,
)

data class ControlsState(
    val enabled: Boolean = false,
    val active: Boolean = false,
    val vCruise: Float = Float.NaN,
    val angleSteers: Float = Float.NaN,
    val curvature: Float = Float.NaN,
)

data class SelfdriveState(
    val enabled: Boolean = false,
    val active: Boolean = false,
    val engageAllowed: Boolean = false,
)

enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED }
