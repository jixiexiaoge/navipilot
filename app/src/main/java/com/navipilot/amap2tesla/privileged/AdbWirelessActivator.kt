package com.navipilot.amap2tesla.privileged

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 内置无线调试自激活客户端。
 *
 * 流程：
 * 1. 优先检查是否已有常驻 [PrivilegedDaemonHost] / Root / Shizuku；
 * 2. 若已持有 `WRITE_SECURE_SETTINGS`，自动尝试打开 `adb_wifi_enabled = 1`；
 * 3. 通过 [NsdManager] 发现 `_adb-tls-connect._tcp` 与 `_adb-tls-pairing._tcp`；
 * 4. 若未配对，支持页面内或通知栏 [RemoteInput] 直接输入 6 位配对码完成 SPAKE2+ 配对；
 * 5. 连接成功后执行 `setsid app_process ... PrivilegedDaemonHost` 拉起脱离 App 的常驻守护进程，
 *    并顺手授予 `WRITE_SECURE_SETTINGS`。
 */
object AdbWirelessActivator {

    private const val TAG = "AdbWirelessActivator"
    private const val SERVICE_CONNECT = "_adb-tls-connect._tcp."
    private const val SERVICE_PAIRING = "_adb-tls-pairing._tcp."
    private const val CHANNEL_ID = "cp_adb_pairing"
    private const val NOTIFICATION_ID = 4109
    internal const val ACTION_PAIR_SUBMIT = "com.navipilot.amap2tesla.privileged.ACTION_PAIR_SUBMIT"
    internal const val KEY_PAIR_CODE = "adb_pair_code"

    enum class Phase {
        IDLE,
        DISCOVERING,
        NEEDS_WIRELESS_DEBUGGING,
        NEEDS_PAIRING,
        PAIRING,
        CONNECTING,
        READY,
        ERROR,
    }

    data class Endpoint(val host: String, val port: Int, val name: String)

    data class ActivationState(
        val phase: Phase = Phase.IDLE,
        val message: String = "",
        val connectEndpoint: Endpoint? = null,
        val pairingEndpoint: Endpoint? = null,
        val hasWriteSecureSettings: Boolean = false,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(ActivationState())
    val state: StateFlow<ActivationState> = _state.asStateFlow()

    private val discovering = AtomicBoolean(false)
    private val resolveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AdbNsdResolve").apply { isDaemon = true }
    }
    private val serviceInfoCallbacks = mutableListOf<NsdManager.ServiceInfoCallback>()
    private var connectListener: NsdManager.DiscoveryListener? = null
    private var pairingListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var activateJob: Job? = null

    fun refreshCapabilities(context: Context, priv: PrivilegedBridge.Status) {
        val app = context.applicationContext
        val hasPerm = app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        if (priv.ready && priv.authorized) {
            _state.value = _state.value.copy(
                phase = Phase.READY,
                message = priv.detail,
                hasWriteSecureSettings = hasPerm,
            )
        } else {
            val current = _state.value
            _state.value = if (current.phase == Phase.READY) {
                current.copy(phase = Phase.IDLE, message = priv.detail, hasWriteSecureSettings = hasPerm)
            } else current.copy(hasWriteSecureSettings = hasPerm)
        }
    }

    /** 一键开启并连接：尝试免跳转打开无线调试 → mDNS 发现 → 拉起常驻守护进程。 */
    fun activate(context: Context) {
        val app = context.applicationContext
        activateJob?.cancel()
        activateJob = scope.launch {
            val priv = PrivilegedBridge.probe(app)
            if (priv.ready && priv.authorized) {
                _state.value = _state.value.copy(phase = Phase.READY, message = priv.detail)
                stopDiscovery(app)
                dismissPairingNotification(app)
                return@launch
            }

            if (PrivilegedBridge.tryLaunchViaRoot(app)) {
                val nowPriv = PrivilegedBridge.probe(app)
                _state.value = _state.value.copy(phase = Phase.READY, message = nowPriv.detail)
                stopDiscovery(app)
                return@launch
            }

            val hasWriteSecure = app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                PackageManager.PERMISSION_GRANTED
            _state.value = _state.value.copy(
                phase = Phase.DISCOVERING,
                message = if (hasWriteSecure) "正在尝试自动开启无线调试并发现端口…" else "正在搜索无线调试端口…",
                hasWriteSecureSettings = hasWriteSecure,
            )

            if (hasWriteSecure) {
                runCatching {
                    Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 1)
                }.onFailure {
                    Log.w(TAG, "WRITE_SECURE_SETTINGS adb_wifi_enabled failed: ${it.message}")
                }
            }

            startDiscovery(app)

            // 最多等 3 秒看是否直接发现了已配对的 connect 端口
            delay(3_000)
            val current = _state.value
            if (current.phase == Phase.DISCOVERING) {
                if (current.connectEndpoint != null) {
                    connectAndLaunch(app, current.connectEndpoint)
                } else if (current.pairingEndpoint != null) {
                    _state.value = current.copy(
                        phase = Phase.NEEDS_PAIRING,
                        message = "已发现配对端口 ${current.pairingEndpoint.port}，请输入 6 位配对码",
                    )
                } else {
                    _state.value = current.copy(
                        phase = Phase.NEEDS_WIRELESS_DEBUGGING,
                        message = if (hasWriteSecure) {
                            "系统拦截了自动开启（或未连 Wi-Fi），请点下方打开「无线调试」开关"
                        } else {
                            "请先打开系统「无线调试」开关，App 将在后台自动连接"
                        },
                    )
                }
            }
        }
    }

    /** 输入 6 位配对码完成首次无线调试配对并拉起守护进程。 */
    fun pairAndActivate(context: Context, pairingCode: String, onFinished: (() -> Unit)? = null) {
        val app = context.applicationContext
        val code = pairingCode.trim()
        if (code.length != 6 || !code.all { it.isDigit() }) {
            _state.value = _state.value.copy(phase = Phase.ERROR, message = "请输入 6 位数字配对码")
            updatePairingNotification(app, "请输入 6 位数字配对码", allowInput = true)
            onFinished?.invoke()
            return
        }
        scope.launch {
            try {
                startDiscovery(app)
                Log.i(TAG, "pairAndActivate start, current pairingEndpoint=${_state.value.pairingEndpoint}, connectEndpoint=${_state.value.connectEndpoint}")
                _state.value = _state.value.copy(phase = Phase.PAIRING, message = "正在等待发现配对端口并握手…")
                var endpoint = _state.value.pairingEndpoint
                var waited = 0
                while (endpoint == null && waited < 6_000) {
                    delay(250)
                    waited += 250
                    endpoint = _state.value.pairingEndpoint
                }
                if (endpoint == null) {
                    val msg = "未检测到配对端口，请在系统「使用配对码配对设备」弹窗保持打开时输入"
                    Log.w(TAG, msg)
                    _state.value = _state.value.copy(phase = Phase.NEEDS_PAIRING, message = msg)
                    updatePairingNotification(app, msg, allowInput = true)
                    return@launch
                }
                Log.i(TAG, "Pairing with ${endpoint.host}:${endpoint.port}")
                val result = runCatching {
                    val crypto = AdbCrypto.loadOrCreate(app)
                    AdbPairingProtocol.pair(endpoint.host, endpoint.port, code, crypto)
                }
                if (result.isFailure) {
                    val err = result.exceptionOrNull()?.message ?: "配对失败"
                    Log.w(TAG, "ADB pairing failed: $err", result.exceptionOrNull())
                    val msg = "配对失败：$err（请核对 6 位配对码是否过期）"
                    _state.value = _state.value.copy(phase = Phase.NEEDS_PAIRING, message = msg)
                    updatePairingNotification(app, msg, allowInput = true)
                    return@launch
                }
                Log.i(TAG, "ADB pairing succeeded, waiting for connect endpoint")
                _state.value = _state.value.copy(phase = Phase.CONNECTING, message = "配对成功，正在连接并拉起特权服务…")
                updatePairingNotification(app, "配对成功，正在连接并拉起特权服务…", allowInput = false)
                var connectEp = _state.value.connectEndpoint
                var waitConnect = 0
                while (connectEp == null && waitConnect < 6_000) {
                    delay(250)
                    waitConnect += 250
                    connectEp = _state.value.connectEndpoint
                }
                if (connectEp != null) {
                    connectAndLaunch(app, connectEp)
                } else {
                    val msg = "配对已保存，请确认「无线调试」开关处于开启状态"
                    Log.w(TAG, msg)
                    _state.value = _state.value.copy(phase = Phase.NEEDS_WIRELESS_DEBUGGING, message = msg)
                    updatePairingNotification(app, msg, allowInput = true)
                }
            } finally {
                onFinished?.invoke()
            }
        }
    }

    /** 打开系统无线调试设置页，并发送带 RemoteInput 的通知方便直接输 6 位配对码。 */
    fun openWirelessDebuggingSettings(context: Context) {
        val app = context.applicationContext
        startDiscovery(app)
        showPairingNotification(app)
        val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
        }
        runCatching {
            context.startActivity(devIntent)
        }.onFailure {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    fun startDiscovery(context: Context) {
        val app = context.applicationContext
        if (!discovering.compareAndSet(false, true)) return
        runCatching {
            val wifi = app.getSystemService(WifiManager::class.java)
            multicastLock = wifi?.createMulticastLock("cp_adb_mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        val nsd = app.getSystemService(NsdManager::class.java) ?: run {
            discovering.set(false)
            return
        }
        connectListener = createDiscoveryListener(app, nsd, isPairing = false)
        pairingListener = createDiscoveryListener(app, nsd, isPairing = true)
        runCatching { nsd.discoverServices(SERVICE_CONNECT, NsdManager.PROTOCOL_DNS_SD, connectListener) }
        runCatching { nsd.discoverServices(SERVICE_PAIRING, NsdManager.PROTOCOL_DNS_SD, pairingListener) }
    }

    fun stopDiscovery(context: Context) {
        if (!discovering.compareAndSet(true, false)) return
        val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
        if (Build.VERSION.SDK_INT >= 34) {
            synchronized(serviceInfoCallbacks) {
                serviceInfoCallbacks.forEach { cb ->
                    runCatching { nsd?.unregisterServiceInfoCallback(cb) }
                }
                serviceInfoCallbacks.clear()
            }
        }
        connectListener?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        pairingListener?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        connectListener = null
        pairingListener = null
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    private fun createDiscoveryListener(
        app: Context,
        nsd: NsdManager,
        isPairing: Boolean,
    ): NsdManager.DiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String) {
            Log.i(TAG, "mDNS discovery started: $regType")
        }
        override fun onDiscoveryStopped(serviceType: String) = Unit
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "mDNS start failed ($serviceType): $errorCode")
        }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.i(TAG, "mDNS service lost: ${serviceInfo.serviceName} (pairing=$isPairing)")
            if (isPairing) {
                if (_state.value.pairingEndpoint?.name == serviceInfo.serviceName) {
                    _state.value = _state.value.copy(pairingEndpoint = null)
                }
            } else {
                if (_state.value.connectEndpoint?.name == serviceInfo.serviceName) {
                    _state.value = _state.value.copy(connectEndpoint = null)
                }
            }
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            Log.i(TAG, "mDNS service found: ${serviceInfo.serviceName} type=${serviceInfo.serviceType} (pairing=$isPairing)")
            if (Build.VERSION.SDK_INT >= 34) {
                val cb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        Log.w(TAG, "ServiceInfoCallback registration failed (${serviceInfo.serviceName}): $errorCode")
                    }

                    override fun onServiceUpdated(info: NsdServiceInfo) {
                        handleResolvedInfo(app, info, isPairing)
                    }

                    override fun onServiceLost() {
                        onServiceLost(serviceInfo)
                    }

                    override fun onServiceInfoCallbackUnregistered() = Unit
                }
                synchronized(serviceInfoCallbacks) { serviceInfoCallbacks.add(cb) }
                runCatching { nsd.registerServiceInfoCallback(serviceInfo, resolveExecutor, cb) }
                    .onFailure { Log.w(TAG, "registerServiceInfoCallback failed: ${it.message}") }
            } else {
                resolveLegacyWithRetry(app, nsd, serviceInfo, isPairing, attempt = 0)
            }
        }
    }

    private fun resolveLegacyWithRetry(
        app: Context,
        nsd: NsdManager,
        serviceInfo: NsdServiceInfo,
        isPairing: Boolean,
        attempt: Int,
    ) {
        resolveExecutor.execute {
            @Suppress("DEPRECATION")
            nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Resolve failed (${info.serviceName}, attempt=$attempt): $errorCode")
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && attempt < 4) {
                        scope.launch {
                            delay(250)
                            resolveLegacyWithRetry(app, nsd, serviceInfo, isPairing, attempt + 1)
                        }
                    }
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    handleResolvedInfo(app, info, isPairing)
                }
            })
        }
    }

    private fun handleResolvedInfo(app: Context, info: NsdServiceInfo, isPairing: Boolean) {
        val rawHost = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses.firstOrNull { it is java.net.Inet4Address } ?: info.hostAddresses.firstOrNull()
        } else {
            @Suppress("DEPRECATION")
            info.host
        }
        val port = info.port
        if (rawHost == null || port <= 0) return
        // 本机 adbd 监听通配地址（*:<port>），直连 127.0.0.1 更稳定
        val host = "127.0.0.1"
        val ep = Endpoint(host, port, info.serviceName)
        if (isPairing) {
            Log.i(TAG, "Resolved pairing endpoint: $host:$port")
            _state.value = _state.value.copy(
                pairingEndpoint = ep,
                phase = if (_state.value.phase in setOf(Phase.DISCOVERING, Phase.NEEDS_WIRELESS_DEBUGGING)) {
                    Phase.NEEDS_PAIRING
                } else {
                    _state.value.phase
                },
                message = "已发现配对端口 $port，可直接在下方或通知栏输入 6 位配对码",
            )
        } else {
            Log.i(TAG, "Resolved connect endpoint: $host:$port")
            _state.value = _state.value.copy(connectEndpoint = ep)
            val phase = _state.value.phase
            if (phase in setOf(Phase.DISCOVERING, Phase.NEEDS_WIRELESS_DEBUGGING, Phase.CONNECTING)) {
                scope.launch { connectAndLaunch(app, ep) }
            }
        }
    }

    private suspend fun connectAndLaunch(app: Context, endpoint: Endpoint) {
        if (PrivilegedBridge.probe(app).let { it.ready && it.authorized && it.backend == PrivilegedBridge.Backend.DAEMON }) {
            _state.value = _state.value.copy(phase = Phase.READY, message = "内置特权守护进程已就绪")
            stopDiscovery(app)
            dismissPairingNotification(app)
            return
        }
        _state.value = _state.value.copy(phase = Phase.CONNECTING, message = "正在连接无线调试 ${endpoint.host}:${endpoint.port}…")
        val launchResult = runCatching {
            val crypto = AdbCrypto.loadOrCreate(app)
            val cmd = PrivilegedBridge.buildDaemonLaunchCommand(app.packageName, app.applicationInfo.sourceDir)
            AdbTlsClient.runShellCommand(endpoint.host, endpoint.port, cmd, crypto)
            var ready = PrivilegedBridge.awaitDaemonReady(2_000L)
            var checks = 0
            while (!ready && checks < 15) {
                val probed = PrivilegedBridge.probe(app)
                if (probed.ready && probed.backend == PrivilegedBridge.Backend.DAEMON) {
                    ready = true
                    break
                }
                delay(400)
                checks++
            }
            ready
        }
        launchResult.onSuccess { ready ->
            if (ready) {
                val status = PrivilegedBridge.probe(app)
                _state.value = _state.value.copy(
                    phase = Phase.READY,
                    message = status.detail.ifBlank { "内置特权守护进程已就绪" },
                    hasWriteSecureSettings = app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                        PackageManager.PERMISSION_GRANTED,
                )
                stopDiscovery(app)
                dismissPairingNotification(app)
            } else {
                val msg = "ADB 已执行拉起命令但守护进程未回报，请重试"
                _state.value = _state.value.copy(phase = Phase.ERROR, message = msg)
                updatePairingNotification(app, msg, allowInput = false)
            }
        }.onFailure { err ->
            if (err is AdbTlsClient.AdbAuthRequiredException) {
                val msg = "尚未完成本机配对，请打开「使用配对码配对设备」并输入 6 位配对码"
                _state.value = _state.value.copy(phase = Phase.NEEDS_PAIRING, message = msg)
                updatePairingNotification(app, msg, allowInput = true)
            } else {
                Log.w(TAG, "Connect & launch failed: ${err.message}", err)
                val msg = "连接无线调试失败：${err.message ?: err.javaClass.simpleName}"
                _state.value = _state.value.copy(phase = Phase.ERROR, message = msg)
                updatePairingNotification(app, msg, allowInput = false)
            }
        }
    }

    fun showPairingNotification(context: Context) {
        updatePairingNotification(
            context,
            "点开系统「使用配对码配对设备」后，直接在此输入 6 位数字",
            allowInput = true,
        )
    }

    private fun updatePairingNotification(context: Context, contentText: String, allowInput: Boolean) {
        val app = context.applicationContext
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "无线调试配对", NotificationManager.IMPORTANCE_HIGH),
        )
        val builder = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle("CP搭子 · 无线调试快捷配对")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setOngoing(false)

        if (allowInput) {
            val remoteInput = RemoteInput.Builder(KEY_PAIR_CODE)
                .setLabel("输入 6 位无线调试配对码")
                .build()
            val replyPendingIntent = PendingIntent.getBroadcast(
                app,
                4109,
                Intent(app, AdbPairingReceiver::class.java).setAction(ACTION_PAIR_SUBMIT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            val action = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_send,
                "输入配对码",
                replyPendingIntent,
            ).addRemoteInput(remoteInput).build()
            builder.addAction(action)
        }
        runCatching { nm.notify(NOTIFICATION_ID, builder.build()) }
    }

    fun dismissPairingNotification(context: Context) {
        runCatching {
            context.applicationContext.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }
}

class AdbPairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AdbWirelessActivator.ACTION_PAIR_SUBMIT) return
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val code = results.getCharSequence(AdbWirelessActivator.KEY_PAIR_CODE)?.toString()?.trim().orEmpty()
        if (code.isNotEmpty()) {
            val pending = goAsync()
            AdbWirelessActivator.pairAndActivate(context, code) {
                runCatching { pending.finish() }
            }
        }
    }
}
