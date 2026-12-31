package com.navipilot.amap2tesla.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import com.jixiexiaoge.drivingassist.MainActivity
import java.net.NetworkInterface
import java.util.Collections

class TeslaVirtualIpService : VpnService() {
    private val handler = Handler(Looper.getMainLooper())
    private var interfaceDescriptor: ParcelFileDescriptor? = null
    private var handedOff = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("正在准备 Tesla 固定访问地址"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            closeVirtualInterface()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (isReady()) {
            updateNotification("Tesla 固定访问地址 $CLIENT_ADDRESS 已就绪")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (interfaceDescriptor == null) {
            try {
                interfaceDescriptor = establishFixedAddressInterface()
                handler.postDelayed(::retireActiveVpn, ROUTE_RETIRE_DELAY_MS)
            } catch (error: Throwable) {
                Log.e(TAG, "Failed to establish Tesla virtual IP", error)
                closeVirtualInterface()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun buildFixedAddressBuilder(includeLegacy: Boolean): Builder {
        val builder = Builder()
            .setSession("Amap2Tesla fixed local address")
            .setMtu(1500)
        for (address in virtualClientAddresses(includeLegacy)) {
            builder.addAddress(address, 32)
            // 必须显式 addRoute：VpnService.Builder 在未调用 addRoute() 时会装上
            // 0.0.0.0/0 默认路由，而本服务从不读写隧道 fd —— 从 establish() 到
            // retireActiveVpn() 的 150ms 内整机流量都会被吸进黑洞。
            // 这里只接管自己的 /32，其余流量照常走原网卡。
            builder.addRoute(address, 32)
        }
        // 本应用自身的流量也不走隧道（避免自环）
        runCatching { builder.addDisallowedApplication(packageName) }
        return builder
    }

    private fun establishFixedAddressInterface(): ParcelFileDescriptor {
        runCatching {
            buildFixedAddressBuilder(includeLegacy = true).establish()
        }.onFailure { error ->
            Log.w(TAG, "Dual virtual IP establish failed, falling back to $CLIENT_ADDRESS only", error)
        }.getOrNull()?.let { return it }

        return buildFixedAddressBuilder(includeLegacy = false).establish()
            ?: error("Android 未能创建临时 VPN 接口")
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked")
        closeVirtualInterface()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (!handedOff) {
            handler.removeCallbacksAndMessages(null)
            runCatching { interfaceDescriptor?.close() }
            interfaceDescriptor = null
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Amap2Tesla Tesla 网络",
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun buildNotification(content: String): Notification {
        val activity = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, TeslaVirtualIpService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mapmode)
            .setContentTitle("Amap2Tesla Tesla 模式")
            .setContentText(content)
            .setContentIntent(activity)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭", stop)
            .build()
    }

    private fun updateNotification(content: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(content))
    }

    private fun retireActiveVpn() {
        val fixedAddressDescriptor = interfaceDescriptor
            ?: return failBootstrap("临时 VPN 接口已丢失")
        interfaceDescriptor = null

        try {
            synchronized(DESCRIPTOR_LOCK) {
                runCatching { dormantDescriptor?.close() }
                dormantDescriptor = fixedAddressDescriptor
            }
            handedOff = true

            // 替代接口同样只接管自己的 /32，否则又会装上默认路由
            val retirement = Builder()
                .setSession("Amap2Tesla route retirement")
                .addAddress(RETIREMENT_ADDRESS, 32)
                .addRoute(RETIREMENT_ADDRESS, 32)
                .setMtu(1500)
            runCatching { retirement.addDisallowedApplication(packageName) }
            retirement.establish()
                ?.use { }
                ?: error("Android 未能创建替代 VPN 接口")

            handler.postDelayed(
                {
                    if (isReady()) {
                        val registered = currentInterfaceAddresses()
                            .filter { it == CLIENT_ADDRESS || it == LEGACY_CLIENT_ADDRESS }
                            .toList()
                        Log.i(TAG, "Dormant Tesla route ready: ${registered.joinToString()}")
                    } else {
                        Log.e(TAG, "Dormant Tesla route did not remain registered")
                        closeVirtualInterface()
                    }
                },
                ROUTE_VERIFY_DELAY_MS
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } catch (error: Throwable) {
            Log.e(TAG, "Failed to retire active VPN route", error)
            closeVirtualInterface()
            stopSelf()
        }
    }

    private fun failBootstrap(message: String) {
        Log.e(TAG, message)
        closeVirtualInterface()
        stopSelf()
    }

    private fun closeVirtualInterface() {
        runCatching { interfaceDescriptor?.close() }
            .onFailure { error -> Log.w(TAG, "Failed to close Tesla virtual interface", error) }
        interfaceDescriptor = null
        synchronized(DESCRIPTOR_LOCK) {
            runCatching { dormantDescriptor?.close() }
                .onFailure { error ->
                    Log.w(TAG, "Failed to close dormant Tesla interface", error)
                }
            dormantDescriptor = null
        }
        handedOff = false
    }

    companion object {
        const val CLIENT_ADDRESS = "6.6.6.6"
        const val LEGACY_CLIENT_ADDRESS = "99.99.99.99"
        private const val RETIREMENT_ADDRESS = "192.0.2.1"
        private const val ROUTE_RETIRE_DELAY_MS = 150L
        private const val ROUTE_VERIFY_DELAY_MS = 300L
        private const val TAG = "Amap2TeslaVpn"
        private const val CHANNEL_ID = "navipilot_amap_tesla_network"
        private const val NOTIFICATION_ID = 7102
        private const val ACTION_STOP = "com.jixiexiaoge.drivingassist.AMAP_TESLA_VPN_STOP"

        /** 首查延迟：正常路径（establish 后 150ms 退役）在这个时刻已经就绪 */
        private const val READY_INITIAL_DELAY_MS = 500L

        /** 首查未就绪后的重试间隔：250ms 能在第 2~3 次命中，又不至于频繁唤醒主线程 */
        private const val READY_POLL_INTERVAL_MS = 250L

        /**
         * 就绪等待总上限。必须覆盖「用户手动点掉 VPN 授权弹窗」的耗时（1~2 秒），
         * 又不至于让用户盯着转圈。
         */
        private const val READY_TIMEOUT_MS = 3_000L

        private val DESCRIPTOR_LOCK = Any()

        @Volatile
        private var dormantDescriptor: ParcelFileDescriptor? = null

        fun start(context: Context) {
            context.startForegroundService(Intent(context, TeslaVirtualIpService::class.java))
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, TeslaVirtualIpService::class.java).setAction(ACTION_STOP)
            )
        }

        /**
         * 「Tesla 固定访问地址是否可用」的**唯一判据**（10.2.6 收紧）。
         *
         * 原来只查系统网络接口上有没有 99.99.99.99，有两个假阳性：
         *
         * 1. **退役窗口**：establish 之后地址立刻就存在，但 fd 要到
         *    [ROUTE_RETIRE_DELAY_MS] 后才交给 [dormantDescriptor]。这 150ms 内
         *    `isReady()=true`，若随后 retire 失败（[retireActiveVpn] 的 catch 分支），
         *    地址随之消失，而调用方已经"就绪即启动"了。
         * 2. **外部同名地址**：同机其它 App 也用 99.99.99.99 时地址照样存在，
         *    但本进程不持有任何 fd —— 地址不受本进程生命周期管理，随时会没。
         *
         * 现在要求「**本进程持有有效 dormantDescriptor** 且地址仍在注册表里」。
         * fd 在进程退出/被关闭后 `valid()` 为 false，语义天然正确。
         *
         * 连带影响：退役窗口内会判为未就绪，调用方的轮询自然多等 ~150ms。
         * 这是正确行为，但轮询窗口必须留够余量（见 `startTeslaProjectionFromDashboard`）。
         */
        internal fun virtualClientAddresses(includeLegacy: Boolean = true): List<String> =
            if (includeLegacy) {
                // 旧书签地址在前、主地址 6.6.6.6 在后：
                // Android 12+ (Netd RTM_NEWADDR) 两个 /32 地址同时生效；
                // 若个别定制 ROM 退化为 SIOCSIFADDR 覆盖写，后写入的主地址 6.6.6.6 仍必定留存。
                listOf(LEGACY_CLIENT_ADDRESS, CLIENT_ADDRESS)
            } else {
                listOf(CLIENT_ADDRESS)
            }

        internal fun hasPrimaryVirtualAddress(hostAddresses: Sequence<String>): Boolean =
            hostAddresses.any { it == CLIENT_ADDRESS }

        private fun currentInterfaceAddresses(): Sequence<String> =
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .asSequence()
                .flatMap { Collections.list(it.inetAddresses).asSequence() }
                .mapNotNull { it.hostAddress }

        fun isReady(): Boolean {
            if (!descriptorAlive(dormantDescriptor)) return false
            return runCatching {
                hasPrimaryVirtualAddress(currentInterfaceAddresses())
            }.getOrDefault(false)
        }

        /** fd 是否仍可用：已 close 的 `ParcelFileDescriptor.fd` 为 -1（或直接抛异常）。 */
        private fun descriptorAlive(descriptor: ParcelFileDescriptor?): Boolean {
            if (descriptor == null) return false
            return runCatching {
                descriptor.fd >= 0 && descriptor.fileDescriptor.valid()
            }.getOrDefault(false)
        }

        /**
         * 等固定地址就绪后再执行 [onReady]（主线程轮询）。
         *
         * 为什么需要它：[isReady] 现在要等"退役完成"（~150ms）才为 true，而两处调用方
         * 原来都是**只查一次**（500ms / 1500ms 的 postDelayed）。设备负载一高就会在
         * 就绪前查一次，然后误报"地址创建失败"。
         *
         * 首查仍延迟 [READY_INITIAL_DELAY_MS]（正常路径一次就过，不额外等），
         * 之后每 [READY_POLL_INTERVAL_MS] 重试，总时长不超过 [timeoutMillis]。
         * 全部回调都在主线程，调用方可以直接操作 UI。
         */
        fun whenReady(
            context: Context,
            timeoutMillis: Long = READY_TIMEOUT_MS,
            initialDelayMillis: Long = READY_INITIAL_DELAY_MS,
            pollIntervalMillis: Long = READY_POLL_INTERVAL_MS,
            onReady: () -> Unit,
            onTimeout: () -> Unit = {},
        ) {
            val handler = Handler(Looper.getMainLooper())
            val deadlineAt = android.os.SystemClock.elapsedRealtime() + timeoutMillis
            object : Runnable {
                override fun run() {
                    if (isReady()) {
                        onReady()
                        return
                    }
                    if (android.os.SystemClock.elapsedRealtime() >= deadlineAt) {
                        Log.w(TAG, "Tesla route not ready within ${timeoutMillis}ms")
                        onTimeout()
                        return
                    }
                    handler.postDelayed(this, pollIntervalMillis)
                }
            }.also { handler.postDelayed(it, initialDelayMillis) }
        }
    }
}
