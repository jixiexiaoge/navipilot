package com.jixiexiaoge.drivingassist

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import org.json.JSONException
import org.json.JSONObject

/**
 * 高德地图广播管理器
 * 负责处理高德地图广播接收、数据解析和CarrotMan字段映射
 */
class AmapBroadcastManager(
    private val context: Context,
    private val carrotManFields: MutableState<CarrotManFields>,
    private val networkManager: NetworkManager? = null,
    private val onBroadcastReceived: (() -> Unit)? = null, // 收到广播时的回调
    private val naviSources: com.jixiexiaoge.drivingassist.navigation.NaviSourceTracker =
        com.jixiexiaoge.drivingassist.navigation.NaviSourceTracker(),
    private val isActiveSource: () -> Boolean = { true },
) {
    companion object {
        private const val TAG = "AmapBroadcastManager"

        /**
         * 允许向我们发导航广播的高德包名（2026-11-29，模块二安全项）。
         *
         * 车机版是 `com.autonavi.amapauto`，手机版是 `com.autonavi.minimap`：
         * 两个都要留，否则"手机上跑高德、车机上看诊断"的用法会被自己挡掉。
         */
        internal val TRUSTED_SENDERS = setOf("com.autonavi.amapauto", "io.dushu.car", "com.autonavi.minimap")

        /**
         * 发送方是否可接受。
         *
         * `null` = 广播没带包名（普通 `sendBroadcast(intent)` 就是这样），**无法归因，放行**；
         * 只有"明确来自某个包、但那个包不是高德"才拒 —— 与 `TencentCarReceiver` 同口径。
         * 把 null 当"不信任"会让真高德广播全部丢掉，把未知当"信任"才是这里的正确取舍：
         * 这条链路本来就没有 senderPermission 可依赖（高德不导出权限）。
         */
        internal fun trustedSender(sender: String?): Boolean =
            sender == null || sender in TRUSTED_SENDERS
    }

    /** 最近一帧策略限速（已含匝道 40→60 与下匝道阶梯降速）。 */
    fun speedPolicyLimit(): Int? = broadcastHandlers.speedPolicyLimit()

    fun resetSpeedRecovery() = broadcastHandlers.resetSpeedRecovery()

    internal data class DiagnosticPacket(
        val keyType: Int, val processedAtMs: Long, val fields: Map<String, String>, val outcome: String,
    )
    @Volatile private var diagnosticsEnabled = false
    private val diagnosticPackets = ArrayDeque<DiagnosticPacket>()

    @Synchronized
    internal fun setDiagnosticsEnabled(enabled: Boolean) {
        diagnosticsEnabled = enabled
        if (!enabled) diagnosticPackets.clear()
    }

    @Synchronized
    internal fun diagnosticSnapshot(): List<DiagnosticPacket> = diagnosticPackets.toList().asReversed()

    @Synchronized
    internal fun recordDiagnostic(intent: Intent, keyType: Int, outcome: String) {
        if (!diagnosticsEnabled) return
        val fields = intent.extras?.let { bundle ->
            var remainingCharacters = 8192
            bundle.keySet().sorted().take(48).associateWith { key ->
                @Suppress("DEPRECATION")
                val value = bundle.get(key)
                val display = "${value?.javaClass?.simpleName ?: "null"}: ${value.toString().take(2048)}"
                    .take(remainingCharacters)
                remainingCharacters -= display.length
                display
            }
        }.orEmpty()
        if (diagnosticPackets.size >= 100) diagnosticPackets.removeFirst()
        diagnosticPackets.addLast(DiagnosticPacket(keyType, System.currentTimeMillis(), fields, outcome))
    }

    // 广播数据存储 - 优化版：减少内存占用
    private val broadcastBuffer = mutableListOf<BroadcastData>() // 使用简单的MutableList，最多保留20条
    private val maxBufferSize = 20
    val broadcastDataList = mutableStateListOf<BroadcastData>()
    val receiverStatus = mutableStateOf("等待广播数据...")
    val totalBroadcastCount = mutableIntStateOf(0)
    val lastUpdateTime = mutableLongStateOf(0L)

    /**
     * Compose 的 Snapshot State 只保证主线程写入安全。`registerReceiver()` 可能被
     * `Dispatchers.IO` 调用、`clearBroadcastData()` 可能被内存监控 Timer 线程调用，
     * 跨线程直接写会丢更新 / 破坏快照。统一经这里切回主线程。
     */
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun onMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }
    
    // 🚀 性能优化：减少UI同步延迟，提升实时性
    private var lastSyncTime = 0L
    private val syncInterval = 1000L // 1秒同步一次，提升实时性

    // 协程作用域
    private val receiverScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** 接收器是否真的在册（唯一真相，用来挡重复注册/重复注销）。 */
    @Volatile
    private var registered = false

    /** 已注销：Channel 关闭、scope 取消，本实例不可再用。 */
    @Volatile
    private var closed = false

    /** 唯一的消费协程句柄；注销时取消，避免遗留消费者继续抢 Channel。 */
    private var processorJob: Job? = null
    
    // 广播处理Channel - 使用有限容量避免内存溢出
    // 容量 64 替代 UNLIMITED，防止内存无限增长导致闪退。
    // 溢出策略必须是 DROP_OLDEST：导航是「最新一帧才算数」的实时数据，
    // 满队列时丢掉刚进来的广播等于让车端看着几秒前的路况；丢最旧的才符合语义。
    private data class ReceivedBroadcast(val intent: Intent, val keyType: Int, val receivedAtMs: Long)
    private val broadcastChannel = Channel<ReceivedBroadcast>(64, BufferOverflow.DROP_OLDEST)
    private var processingReceiptMs: Long? = null

    // 广播处理器（整合了所有功能）
    private val broadcastHandlers = AmapBroadcastHandlers(
        carrotManFields, 
        networkManager, 
        context,
        null,
        naviSources,
        nowMs = { processingReceiptMs ?: System.currentTimeMillis() },
        isAmapSelected = isActiveSource,
    )

    // 智能数据变化检测
    private var lastSpeedLimit: Int? = null
    private var lastRoadName: String? = null
    private var lastSpeedLimitSendTime: Long = 0L

    // 限速信息数据类
    private data class SpeedLimitInfo(
        val speedLimit: Int,
        val roadName: String,
        val sendTime: Long
    )

    // 增强版高德地图广播接收器
    private val enhancedAmapReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (context == null || intent == null) return
            val receivedAtMs = System.currentTimeMillis()

            /*
             * 发送方白名单（2026-11-29，模块二）：Android 14 起 `sentFromPackage` 才可用。
             *
             * 以前这里对 `RECEIVER_EXPORTED` 的广播**不做任何发送方校验**：同机任意 App
             * 都能伪造 `com.autonavi.amapauto.broadcast` 注入导航态（限速、转向、导航开关），
             * 而这条链路最终会参与限速下发。腾讯接收器早有这道闸，高德一直缺。
             *
             */
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val sender = sentFromPackage
                if (!trustedSender(sender)) {
                    val keyType = intent.getIntExtra("KEY_TYPE", -1)
                    Log.w(TAG, "拒收非高德来源的广播：sender=$sender action=${intent.action} KEY_TYPE=$keyType")
                    return
                }
            }

            try {
                val action = intent.action

                // 记录广播的基本信息（对简要类型抑制详细行）
                val keyType = intent.getIntExtra("KEY_TYPE", -1)
                val extraState = intent.getIntExtra("EXTRA_STATE", -1)
                val isBriefType = false
                if (!isBriefType) {
                    
                }

                when (action) {
                    AppConstants.AmapBroadcast.ACTION_AMAP_SEND,
                    AppConstants.AmapBroadcast.ACTION_AMAP_LEGACY,
                    AppConstants.AmapBroadcast.ACTION_AUTONAVI,
                    "com.autonavi.minimap.broadcast",
                    "com.autonavi.minimap.navigation.broadcast" -> {
                        onBroadcastReceived?.invoke() // 通知收到广播
                        handleAmapSendBroadcast(intent, receivedAtMs)
                    }
                    AppConstants.AmapBroadcast.ACTION_AMAP_RECV -> {
                        logAllExtras(intent)
                    }
                    "AMAP_NAVI_ACTION_UPDATE", "AMAP_NAVI_ACTION_TURN",
                    "AMAP_NAVI_ACTION_ROUTE", "AMAP_NAVI_ACTION_LOCATION" -> {
                        Log.i(TAG, "🎯 处理高德地图导航广播")
                        onBroadcastReceived?.invoke() // 通知收到广播
                        handleAlternativeAmapBroadcast(intent, receivedAtMs)
                    }
                    else -> {
                        Log.w(TAG, "❓ 未知广播action: $action")
                        logAllExtras(intent)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "处理广播数据失败: ${e.message}", e)
            }
        }
    }

    /**
     * 创建Intent过滤器
     */
    private fun createIntentFilter(): IntentFilter {
        return IntentFilter().apply {
            // 高德地图标准广播
            addAction(AppConstants.AmapBroadcast.ACTION_AMAP_SEND)
            addAction(AppConstants.AmapBroadcast.ACTION_AMAP_RECV)
            addAction(AppConstants.AmapBroadcast.ACTION_AMAP_LEGACY)
            addAction(AppConstants.AmapBroadcast.ACTION_AUTONAVI)
            
            // 高德地图导航广播
            addAction("AMAP_NAVI_ACTION_UPDATE")
            addAction("AMAP_NAVI_ACTION_TURN")
            addAction("AMAP_NAVI_ACTION_ROUTE")
            addAction("AMAP_NAVI_ACTION_LOCATION")
            
            // 其他可能的广播
            addAction("com.autonavi.minimap.broadcast")
            addAction("com.autonavi.minimap.navigation.broadcast")
        }
    }

    /**
     * 注册广播接收器（幂等）。
     *
     * 2026-11-29（模块二）：`initializeBroadcastManager()` 可能因为重试/重建被再次调用，
     * 而 `ContextCompat.registerReceiver` 对**同一个 receiver 实例**重复注册不会报错，
     * 只会让每次广播触发两遍；同时 `startBroadcastProcessor()` 会再起一个消费者协程，
     * 两个协程抢同一个 `Channel` → 事件被拆散、处理顺序不再单调。
     * 所以这里用真实状态挡重入，而不是指望调用方只调一次。
     */
    @Synchronized
    fun registerReceiver(): Boolean {
        if (registered) {
            Log.i(TAG, "广播接收器已经在册，跳过重复注册")
            return true
        }
        if (closed) {
            // 已注销过的实例不能复用：Channel 已关闭、scope 已取消，注册上来也收不到东西
            Log.w(TAG, "该实例已注销，需重新创建 AmapBroadcastManager 再注册")
            return false
        }
        val intentFilter = createIntentFilter()
        return try {
            ContextCompat.registerReceiver(
                context,
                enhancedAmapReceiver,
                intentFilter,
                ContextCompat.RECEIVER_EXPORTED
            )
            registered = true

            // 启动广播处理协程
            startBroadcastProcessor()
            
            Log.i(TAG, "✅ 增强版广播接收器注册成功")
            /*
            Log.d(TAG, "📡 注册的广播Action列表:")
            intentFilter.actionsIterator().forEach { action ->
                Log.d(TAG, "  - $action")
            }
            */
            onMainThread { receiverStatus.value = "增强版接收器已启动，等待广播数据..." }
            true
        } catch (e: Exception) {
            registered = false
            Log.e(TAG, "❌ 广播接收器注册失败: ${e.message}", e)
            onMainThread { receiverStatus.value = "接收器注册失败: ${e.message}" }
            false
        }
    }
    
    /**
     * 启动广播处理协程 - 单个协程处理所有广播
     *
     * 句柄必须留住：`unregisterReceiver()` 靠它取消，重复注册靠上面的 `registered` 挡住。
     */
    private fun startBroadcastProcessor() {
        if (processorJob?.isActive == true) return
        processorJob = receiverScope.launch {
            Log.i(TAG, "🚀 启动广播处理协程")
            for ((intent, keyType, receivedAtMs) in broadcastChannel) {
                try {
                    withContext(Dispatchers.Main) {
                        processingReceiptMs = receivedAtMs
                        try {
                            if (isActiveSource()) processBroadcastData(intent, keyType)
                        } finally {
                            processingReceiptMs = null
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "处理广播数据失败: ${e.message}", e)
                }
            }
        }
    }

    /**
     * 取消注册广播接收器（幂等）。
     *
     * 顺序：先标记状态，再真的注销 —— 反过来的话中途抛异常会留下"registered 还是 true、
     * 系统那边其实已经没了"的假状态，之后再也注册不上。
     */
    @Synchronized
    fun unregisterReceiver() {
        if (closed) return
        closed = true
        if (registered) {
            registered = false
            runCatching { context.unregisterReceiver(enhancedAmapReceiver) }
                .onFailure { Log.w(TAG, "注销广播接收器失败: ${it.message}") }
        }
        processorJob?.cancel()
        processorJob = null
        broadcastChannel.close()
        receiverScope.cancel()
        Log.i(TAG, "✅ 广播接收器已注销")
    }

    /**
     * 清空广播数据
     */
    fun clearBroadcastData() {
        onMainThread {
            broadcastBuffer.clear()
            broadcastDataList.clear()
            totalBroadcastCount.intValue = 0
            receiverStatus.value = "数据已清空，等待新的广播..."
        }
        Log.i(TAG, "🗑️ 广播数据已清空")
    }


    /**
     * 处理来自静态接收器的Intent
     */
    fun handleIntentFromStaticReceiver(intent: Intent?) {
        intent?.let {
            if (it.action == AppConstants.AmapBroadcast.ACTION_AMAP_SEND ||
                it.action == AppConstants.AmapBroadcast.ACTION_AMAP_LEGACY ||
                it.action == AppConstants.AmapBroadcast.ACTION_AUTONAVI ||
                it.action == "com.autonavi.minimap.broadcast" ||
                it.action == "com.autonavi.minimap.navigation.broadcast") {
                Log.i(TAG, "📨 从静态接收器启动，处理Intent数据")
                handleAmapSendBroadcast(it)
            }
        }
    }

    /**
     * 🎯 处理高德地图发送的广播数据 - 核心方法（优化版）
     */
    private fun handleAmapSendBroadcast(intent: Intent, receivedAtMs: Long = System.currentTimeMillis()) {
        val keyType = intent.getIntExtra("KEY_TYPE", -1)

        // 🎯 根据KEY_TYPE决定日志输出级别
        val isBriefLog = false
        if (isBriefLog) {
            
        } else {
            // 其他KEY_TYPE - 输出详细广播数据
            // 🚀 显示所有类型的原始数据（包括 KEY_TYPE: 10001）
            Log.d(TAG, "🔍 开始处理高德地图广播数据 (KEY_TYPE: $keyType):")
            logAllExtras(intent, keyType)
        }

        try {
            // 发送到Channel处理，避免创建新协程
            // 使用trySend避免阻塞
            enqueueBroadcast(intent, keyType, receivedAtMs)
        } catch (e: Exception) {
            Log.e(TAG, "发送广播到Channel失败: ${e.message}", e)
        }
    }

    /**
     * 两条入口（标准 / 备用）唯一的入队点。
     *
     * 关于 `trySend` 的失败语义：Channel 是 `DROP_OLDEST`，**队列满时新包仍然入队成功**
     * （丢的是最旧那条），所以 `isFailure` 只可能是「队列已关闭/取消」。
     */
    private fun enqueueBroadcast(intent: Intent, keyType: Int, receivedAtMs: Long) {
        val result = broadcastChannel.trySend(ReceivedBroadcast(intent, keyType, receivedAtMs))
        if (result.isFailure) {
            Log.w(TAG, "广播队列不可用，未交付 (KEY_TYPE: $keyType)")
        }
    }
    
    /**
     * 处理广播数据 - 由单个协程调用
     */
    private fun processBroadcastData(intent: Intent, keyType: Int) {
        try {
            // 🔧 解析基础广播数据
            val broadcastData = parseBroadcastData(intent)
            
            // 通知UI更新
            updateBroadcastData(broadcastData)

            // 根据具体类型处理数据
            when (keyType) {
                AppConstants.AmapBroadcast.Navigation.MAP_STATE -> handleMapState(intent)
                AppConstants.AmapBroadcast.Navigation.GUIDE_INFO -> {
                    handleGuideInfo(intent)
                    if (broadcastHandlers.hasDriveWayPayload(intent)) {
                        handleDriveWayInfo(intent)
                    }
                }
                AppConstants.AmapBroadcast.Navigation.LOCATION_INFO -> handleLocationInfo(intent)
                AppConstants.AmapBroadcast.Navigation.TURN_INFO -> handleTurnInfo(intent)
                AppConstants.AmapBroadcast.Navigation.NAVIGATION_STATUS -> handleNavigationStatus(intent)
                AppConstants.AmapBroadcast.Navigation.ROUTE_INFO -> handleRouteInfo(intent)
                
                // 🚀 修复：移除立即发送，由NetworkManager统一200ms间隔发送避免闪烁
                10056 -> {
                    // 数据已更新到CarrotMan字段，由自动发送任务统一发送
                }
                13022 -> {
                    
                    // 数据已更新到CarrotMan字段，由自动发送任务统一发送
                }
                // 🎯 临时注释：只使用引导信息广播(KEY_TYPE: 10001)的限速数据
                AppConstants.AmapBroadcast.SpeedCamera.SPEED_LIMIT -> handleSpeedLimit(intent)
                AppConstants.AmapBroadcast.SpeedCamera.CAMERA_INFO -> broadcastHandlers.handleCameraInfo(intent)
                AppConstants.AmapBroadcast.SpeedCamera.SDI_PLUS_INFO -> broadcastHandlers.handleSdiPlusInfo(intent)
                AppConstants.AmapBroadcast.MapLocation.TRAFFIC_INFO -> broadcastHandlers.handleTrafficInfo(intent)
                AppConstants.AmapBroadcast.MapLocation.NAVI_SITUATION -> broadcastHandlers.handleNaviSituation(intent)
                AppConstants.AmapBroadcast.MapLocation.TRAFFIC_LIGHT -> broadcastHandlers.handleTrafficLightInfo(intent)
                AppConstants.AmapBroadcast.MapLocation.GEOLOCATION_INFO -> handleGeolocationInfo(intent)
                AppConstants.AmapBroadcast.LaneInfo.DRIVE_WAY_INFO -> handleDriveWayInfo(intent)
                AppConstants.AmapBroadcast.MapLocation.UNKNOWN_INFO_13011 -> broadcastHandlers.handleUnknownInfo13011(intent)
                else -> {
                    if (intent.action?.startsWith("AMAP_NAVI_ACTION_") == true) {
                        extractBasicNavigationInfo(intent)
                    }
                }
            }
            recordDiagnostic(intent, keyType,
                "分发结束 · 导航=${carrotManFields.value.isNavigating} · 路线代次=${carrotManFields.value.noaRouteGeneration}；不代表全部字段有效、发送或车端采用")
        } catch (e: Exception) {
            recordDiagnostic(intent, keyType, "处理失败：${e.message}")
            Log.e(TAG, "处理KEY_TYPE $keyType 失败: ${e.message}", e)
        }
    }

    /**
     * 🔧 记录所有Intent额外数据（调试用）
     * 🔑 优化：增强字段解析，确保所有类型都能正确输出
     */
    private fun logAllExtras(intent: Intent, keyType: Int = -1) {
        // 🚀 显示所有类型的原始数据（包括 KEY_TYPE: 10001）
        // 已移除日志抑制逻辑，确保所有广播数据都能在 logcat 中看到
        
        // 🔇 注释掉详细日志，减少日志输出
        /*
        val extras = intent.extras
        if (extras != null) {
            Log.d(TAG, "📋 Intent包含的所有数据 (KEY_TYPE: $keyType):")
            // 🔑 优化：按字母顺序排序，便于对比和查找
            val sortedKeys = extras.keySet().sorted()
            for (key in sortedKeys) {
                val value: String = try {
                    // 🔑 优化：使用更全面的类型检测和转换
                    @Suppress("DEPRECATION")
                    val obj = extras.get(key)
                    when (obj) {
                        is String -> {
                            // 空字符串也显示，用引号区分
                            if (obj.isEmpty()) "\"\""
                            else obj
                        }
                        is Int -> obj.toString()
                        is Long -> obj.toString()
                        is Double -> {
                            // 保留小数点，避免科学计数法
                            if (obj == obj.toLong().toDouble()) obj.toLong().toString()
                            else obj.toString()
                        }
                        is Float -> {
                            // Float类型：直接显示，保留小数点（如 14035.0 显示为 14035.0）
                            obj.toString()
                        }
                        is Boolean -> obj.toString()
                        is Byte -> obj.toString()
                        is Short -> obj.toString()
                        is Char -> obj.toString()
                        null -> "null"
                        is Array<*> -> {
                            // 数组类型：显示数组长度和类型
                            "${obj.javaClass.simpleName}[${obj.size}]"
                        }
                        is android.os.Bundle -> {
                            // Bundle类型：显示包含的键数量
                            "Bundle(${obj.keySet().size} keys)"
                        }
                        else -> {
                            // 其他类型：显示类型 and 值
                            val className = obj.javaClass.simpleName
                            val objString = obj.toString()
                            // 如果字符串太长，截断
                            if (objString.length > 200) {
                                "${className} = ${objString.take(200)}..."
                            } else {
                                "${className} = $objString"
                            }
                        }
                    }
                } catch (e: Exception) {
                    "获取失败: ${e.message}"
                }
                Log.d(TAG, "   📌 $key = $value")
            }
        } else {
            Log.d(TAG, "📋 Intent中没有额外数据")
        }
        */
    }

    private fun isVerboseAmapLogsEnabled(): Boolean {
        return try {
            context.getSharedPreferences("CarrotAmap", Context.MODE_PRIVATE)
                .getBoolean("amap_verbose_logs", false)
        } catch (_: Exception) {
            false
        }
    }

    // 处理其他格式的高德地图广播
    private fun handleAlternativeAmapBroadcast(intent: Intent, receivedAtMs: Long) {
        logAllExtras(intent)
        // 与标准入口共用同一个入队点（计数、时间、Channel 全部一致）
        enqueueBroadcast(intent, intent.getIntExtra("KEY_TYPE", -1), receivedAtMs)
    }

    // 从未识别的广播中提取基础导航信息
    private fun extractBasicNavigationInfo(intent: Intent) {
        // 提取常见的导航相关字段
        intent.extras?.let { bundle ->
            var hasUpdate = false

            // 提取位置信息
            val lat = intent.getSafeDoubleExtra(if (bundle.containsKey("latitude")) "latitude" else "lat", 0.0)
            val lon = intent.getSafeDoubleExtra(if (bundle.containsKey("longitude")) "longitude" else "lon", 0.0)

            if (com.jixiexiaoge.drivingassist.navigation.NaviPositionSample.validCoordinates(lat, lon)) {
                val (wgsLat, wgsLon) = com.jixiexiaoge.drivingassist.navigation.CoordinateConverter.gcj02ToWgs84(lat, lon)
                carrotManFields.value = carrotManFields.value.copy(
                    vpPosPointLat = wgsLat,
                    vpPosPointLon = wgsLon,
                    lastUpdateTime = System.currentTimeMillis()
                )
                hasUpdate = true
                Log.i(TAG, "✅ 提取到位置信息: lat=$lat, lon=$lon")
            }

            // 提取速度信息
            val speed = intent.getSafeDoubleExtra("speed", -1.0).takeIf { it.isFinite() && it in 0.0..300.0 }

            if (speed != null) {
                carrotManFields.value = carrotManFields.value.copy(
                    nPosSpeed = speed,
                    lastUpdateTime = System.currentTimeMillis()
                )
                hasUpdate = true
                Log.i(TAG, "✅ 提取到速度信息: speed=${speed}km/h")
            }

            if (hasUpdate) {
                if (com.jixiexiaoge.drivingassist.navigation.NaviPositionSample.validCoordinates(lat, lon)) {
                    val (wgsLat, wgsLon) = com.jixiexiaoge.drivingassist.navigation.CoordinateConverter.gcj02ToWgs84(lat, lon)
                    naviSources.updatePosition(com.jixiexiaoge.drivingassist.navigation.NaviPositionSample(
                        wgsLat, wgsLon, speed, null, processingReceiptMs ?: System.currentTimeMillis(),
                    ), mapMatched = true)
                }
            } else {
            }
        }
    }

    // 解析广播数据的基础方法
    private fun parseBroadcastData(intent: Intent): BroadcastData {
        val keyType = intent.getIntExtra("KEY_TYPE", -1)
        val timestamp = System.currentTimeMillis()

        // 🔧 内存优化：只提取关键字段，避免存储所有额外数据导致内存膨胀
        // 这些关键字段足以用于UI显示和调试，同时大幅减少内存占用
        val rawExtras = mutableMapOf<String, String>()
        val keyFieldsToExtract = listOf(
            "KEY_TYPE", "EXTRA_STATE", "GUIDE_ICON", "SEG_REMAIN_DIS", 
            "ROAD_NAME", "LIMIT_SPEED", "CUR_SPEED", "EXTRA_VALUE"
        )
        
        intent.extras?.let { bundle ->
            // 只提取关键字段，忽略其他不必要的数据
            for (key in keyFieldsToExtract) {
                if (bundle.containsKey(key)) {
                    val value = try {
                        @Suppress("DEPRECATION")
                        val rawValue = bundle.get(key)
                        when (rawValue) {
                            is String -> rawValue.take(100) // 限制字符串长度
                            is Int -> rawValue.toString()
                            is Long -> rawValue.toString()
                            is Double -> rawValue.toString()
                            is Float -> rawValue.toString()
                            is Boolean -> rawValue.toString()
                            null -> "null"
                            else -> rawValue.toString().take(50) // 限制其他类型长度
                        }
                    } catch (e: Exception) {
                        "解析失败"
                    }
                    rawExtras[key] = value
                }
            }
        }

        return BroadcastData(
            keyType = keyType,
            dataType = getDataTypeDescription(keyType),
            timestamp = timestamp,
            rawExtras = rawExtras,
            parsedContent = "解析中..."
        )
    }

    // 更新广播数据到UI - 优化版：减少同步频率
    @Synchronized
    fun updateBroadcastData(broadcastData: BroadcastData) {
        try {
            // 添加到环形缓冲区 - O(1)操作
            // 添加到缓冲区，保持最多maxBufferSize条记录
            broadcastBuffer.add(broadcastData)
            if (broadcastBuffer.size > maxBufferSize) {
                broadcastBuffer.removeAt(0) // 移除最旧的记录
            }
            totalBroadcastCount.intValue++
            lastUpdateTime.longValue = broadcastData.timestamp

            // 优化：基于时间间隔同步，而不是数据条数
            val currentTime = System.currentTimeMillis()
            if (currentTime - lastSyncTime > syncInterval) {
                syncBufferToList()
                lastSyncTime = currentTime
            }

            // 优化：减少状态更新频率
            if (totalBroadcastCount.intValue % 50 == 0) {
                receiverStatus.value = "已接收 ${totalBroadcastCount.intValue} 条广播数据"
            }

        } catch (e: Exception) {
            Log.e(TAG, "❌ 更新广播数据失败: ${e.message}", e)
        }
    }
    
    /**
     * 同步缓冲区数据到UI列表 - 优化版
     */
    private fun syncBufferToList() {
        try {
            // 优化：只在数据真正变化时才更新UI
            if (broadcastBuffer.size != broadcastDataList.size || 
                (broadcastBuffer.isNotEmpty() && broadcastDataList.isNotEmpty() && 
                 broadcastBuffer.last().timestamp != broadcastDataList.last().timestamp)) {
                
                broadcastDataList.clear()
                broadcastDataList.addAll(broadcastBuffer)
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ 同步缓冲区失败: ${e.message}", e)
        }
    }

    // 获取数据类型描述
    private fun getDataTypeDescription(keyType: Int): String {
        return when (keyType) {
            AppConstants.AmapBroadcast.Navigation.MAP_STATE -> "地图状态"
            AppConstants.AmapBroadcast.Navigation.GUIDE_INFO -> "引导信息"
            AppConstants.AmapBroadcast.Navigation.LOCATION_INFO -> "定位信息"
            AppConstants.AmapBroadcast.Navigation.TURN_INFO -> "转向信息"
            AppConstants.AmapBroadcast.Navigation.NAVIGATION_STATUS -> "导航状态"
            AppConstants.AmapBroadcast.Navigation.ROUTE_INFO -> "路线信息"
            AppConstants.AmapBroadcast.SpeedCamera.SPEED_LIMIT -> "限速信息"
            AppConstants.AmapBroadcast.SpeedCamera.CAMERA_INFO -> "电子眼信息"
            AppConstants.AmapBroadcast.SpeedCamera.CAMERA_INFO_V2 -> "电子眼信息V2"
            AppConstants.AmapBroadcast.MapLocation.FAVORITE_RESULT -> "收藏点结果"
            AppConstants.AmapBroadcast.NavigationControl.HOME_COMPANY_NAVIGATION -> "家/公司导航"
            AppConstants.AmapBroadcast.MapLocation.ADMIN_AREA -> "行政区域"
            AppConstants.AmapBroadcast.MapLocation.NAVI_STATUS -> "导航状态变化"
            AppConstants.AmapBroadcast.MapLocation.TRAFFIC_INFO -> "路况信息"
            AppConstants.AmapBroadcast.MapLocation.NAVI_SITUATION -> "导航态势"
            AppConstants.AmapBroadcast.MapLocation.NEXT_INTERSECTION -> "下一路口"
            AppConstants.AmapBroadcast.SpeedCamera.SPEED_LIMIT_NEW -> "新版限速"
            AppConstants.AmapBroadcast.MapLocation.SAPA_INFO -> "服务区信息"
            AppConstants.AmapBroadcast.MapLocation.TRAFFIC_LIGHT -> "红绿灯信息"
            AppConstants.AmapBroadcast.SpeedCamera.SDI_PLUS_INFO -> "SDI Plus信息"
            AppConstants.AmapBroadcast.MapLocation.ROUTE_INFO_QUERY -> "路线信息查询"
            AppConstants.AmapBroadcast.LaneInfo.DRIVE_WAY_INFO -> "车道线信息"
            AppConstants.AmapBroadcast.NavigationControl.ROUTE_PLANNING -> "路线规划"
            AppConstants.AmapBroadcast.NavigationControl.START_NAVIGATION -> "开始导航"
            AppConstants.AmapBroadcast.NavigationControl.STOP_NAVIGATION -> "停止导航"
            else -> "未知类型($keyType)"
        }
    }

    // ===============================
    // 广播处理方法委托
    // ===============================
    private fun handleMapState(intent: Intent) = broadcastHandlers.handleMapState(intent)
    private fun handleGuideInfo(intent: Intent) = broadcastHandlers.handleGuideInfo(intent)
    private fun handleLocationInfo(intent: Intent) = broadcastHandlers.handleLocationInfo(intent)
    private fun handleTurnInfo(intent: Intent) = broadcastHandlers.handleTurnInfo(intent)
    private fun handleNavigationStatus(intent: Intent) = broadcastHandlers.handleNavigationStatus(intent)
    private fun handleRouteInfo(intent: Intent) = broadcastHandlers.handleRouteInfo(intent)
    // 🎯 临时注释：只使用引导信息广播(KEY_TYPE: 10001)的限速数据
    // private fun handleSpeedLimit(intent: Intent) = broadcastHandlers.handleSpeedLimit(intent)
    private fun handleCameraInfo(intent: Intent) = broadcastHandlers.handleCameraInfo(intent)
    private fun handleSdiPlusInfo(intent: Intent) = broadcastHandlers.handleSdiPlusInfo(intent)
    private fun handleSpeedLimit(intent: Intent) = broadcastHandlers.handleSpeedLimit(intent)
    private fun handleTrafficInfo(intent: Intent) = broadcastHandlers.handleTrafficInfo(intent)
    private fun handleNaviSituation(intent: Intent) = broadcastHandlers.handleNaviSituation(intent)
    private fun handleTrafficLightInfo(intent: Intent) = broadcastHandlers.handleTrafficLightInfo(intent)
    private fun handleGeolocationInfo(intent: Intent) = broadcastHandlers.handleGeolocationInfo(intent)
    private fun handleDriveWayInfo(intent: Intent) = broadcastHandlers.handleDriveWayInfo(intent)
}
