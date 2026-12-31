package com.jixiexiaoge.drivingassist

import com.jixiexiaoge.drivingassist.data.toVehicleObservation

import com.jixiexiaoge.drivingassist.data.toDisplayVehicleData
import com.jixiexiaoge.drivingassist.data.toOvertakeInput
import com.jixiexiaoge.drivingassist.data.toRoadContext
import com.jixiexiaoge.drivingassist.data.roadLimitKph

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import com.navipilot.amap2tesla.projection.AutoProjectionStarter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import com.jixiexiaoge.drivingassist.navigation.NaviWebSocketV2Client
import com.jixiexiaoge.drivingassist.navigation.NaviStreamManager
import com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge

/**
 * MainActivity生命周期管理类
 * 负责Activity生命周期管理、初始化流程、自检查等
 */
class MainActivityLifecycle(
    private val activity: ComponentActivity,
    private val core: MainActivityCore
) {
    companion object {
        private const val TAG = AppConstants.Logging.MAIN_ACTIVITY_TAG

        /**
         * 腾讯源断流多久后自动切回高德。
         *
         * 8 秒 = 探针 1Hz × 8 帧。太短会在过隧道/短暂丢帧时来回跳（每次跳车端都要重画），
         * 太长则用户已经在开一段没有限速和灯的路。8 秒是一个灯周期的量级，够判死、又不够危险。
         */

        /**
         * 自动超车决策的评估间隔。7000 的 `carState` 是 60Hz、`modelV2` 是 20Hz，
         * 决策没必要跟着跑：10Hz 足以让「连续 3 帧确认」在 200~300ms 内成立，
         * 又把 SoundPool / 冷却判定的调用次数压下来。
         */
        private const val OVERTAKE_EVAL_INTERVAL_MS = 100L

        /**
         * 自动投屏相对冷启动的延迟。自检流程里会连续弹位置权限 / 电池优化 / 通知权限，
         * 太早 startForegroundService 容易和弹窗抢前台状态；1.8s 后自检第一批弹窗已过，
         * 用户也刚好看到实时页，此时投屏起来地图卡能直接切画面。
         */
        private const val AUTO_PROJECTION_START_DELAY_MS = 1_800L
    }
    
    // 生命周期绑定的协程作用域，onDestroy 时统一取消
    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // 网络状态监控Job
    private var networkStatusMonitoringJob: Job? = null
    private var isActivityForeground = false

    // ===============================
    // Activity生命周期管理
    // ===============================
    
    /**
     * Activity创建时的处理
     */
    fun onCreate(savedInstanceState: Bundle?) {
        // 保持屏幕常亮
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Log.i(TAG, "🔆 已设置屏幕常亮")

        // 🔧 修复：先不请求电池优化和通知权限，避免与位置权限弹窗冲突
        // 这些权限延迟到位置权限获取后再请求（在自检查流程中）
        
        // 启动前台服务
        core.startForegroundService()

        Log.i(TAG, "🚀 MainActivity正在启动...")

        // 立即初始化权限管理器，在Activity早期阶段
        initializePermissionManagerEarly()
        
        // 立即设置用户界面，避免白屏
        setupUserInterface()
        
        // 存储Intent用于后续页面导航
        core.pendingNavigationIntent = activity.intent

        // 开始自检查流程
        startSelfCheckProcess()
        
        // 启动内存监控
        core.startMemoryMonitoring()
        
        // 注册控制指令广播接收器
        core.registerCarrotCommandReceiver()

        // 冷启动且非重建时：**先定运行模式，再拉起投屏**
        // （首次启动会先问用户选哪个；已有记录就直接按记录的来）
        if (savedInstanceState == null) {
            resolveRunModeThenStartProjection()
        }

        Log.i(TAG, "✅ MainActivity启动完成")
    }

    /**
     * 启动时的运行模式决策（10.2.0）。
     *
     * 顺序是「先定模式 → 再起投屏」，因为虚拟屏里拉起哪个 app 完全由模式决定：
     * 先起屏再定模式的话，等于先把高德拉起来、再把它换成腾讯（两次冷启动、白屏十几秒）。
     *
     * 首次启动（没有任何记录）不静默替用户选：默认高德，但必须让用户确认一次。
     * 确认结果立刻落盘，后续所有启动都不再问。
     */
    private fun resolveRunModeThenStartProjection() {
        val saved = com.navipilot.amap2tesla.projection.RunModePrefs.load(activity)
        // 先把数据链路的闸门摆到已知状态：自检流程里的广播管理器是并行初始化的，
        // 它的 `isActiveSource` 依赖 `core.runMode`，这里越早定下来越好。
        core.applyRunMode(saved ?: com.navipilot.amap2tesla.projection.RunMode.AMAP)
        if (saved != null) {
            Log.i(TAG, "🎛️ 运行模式（已保存）：${saved.storageKey}")
            if (saved.isBydAmap) {
                com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.ensureStarted(activity)
            }
            scheduleAutoProjection()
            return
        }
        Log.i(TAG, "🎛️ 首次启动，未保存运行模式 → 弹窗选择（默认高德）")
        showRunModeChooser { mode ->
            com.navipilot.amap2tesla.projection.RunModePrefs.save(activity, mode)
            core.applyRunMode(mode)
            if (mode.isTencent) startTencentCarReceiver()
            if (mode.isBydAmap) {
                com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.ensureStarted(activity)
            }
            Log.i(TAG, "🎛️ 运行模式已保存：${mode.storageKey}")
            scheduleAutoProjection()
        }
    }

    /**
     * 首次启动的运行模式选择框。
     *
     * 用系统 AlertDialog 而不是 Compose 弹窗：这一步发生在 Compose 首帧之前，
     * 走 Compose 会跟自检流程的权限弹窗抢窗口，真机上出现过「两个对话框叠在一起」。
     * 用户可以按返回键取消 —— 取消按默认（高德）落盘，不会把流程卡死。
     */
    private fun showRunModeChooser(onChosen: (com.navipilot.amap2tesla.projection.RunMode) -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) {
            onChosen(com.navipilot.amap2tesla.projection.RunMode.AMAP)
            return
        }
        var handled = false
        fun choose(mode: com.navipilot.amap2tesla.projection.RunMode) {
            if (handled) return
            handled = true
            onChosen(mode)
        }
        runCatching {
            val modes = com.navipilot.amap2tesla.projection.RunMode.entries
            val labels = modes.map { option ->
                when (option) {
                    com.navipilot.amap2tesla.projection.RunMode.AMAP -> "高德车机版（默认）"
                    com.navipilot.amap2tesla.projection.RunMode.BYD_AMAP -> "比亚迪高德（io.dushu.car）"
                    com.navipilot.amap2tesla.projection.RunMode.TENCENT -> "腾讯车机版"
                }
            }.toTypedArray()
            android.app.AlertDialog.Builder(activity)
                .setTitle("选择运行模式（单选）")
                .setItems(labels) { _, which ->
                    choose(modes.getOrElse(which) { com.navipilot.amap2tesla.projection.RunMode.AMAP })
                }
                .setOnCancelListener {
                    choose(com.navipilot.amap2tesla.projection.RunMode.AMAP)
                }
                .setCancelable(true)
                .show()
        }.onFailure { error ->
            Log.w(TAG, "运行模式选择框显示失败，按默认高德处理: ${error.message}")
            choose(com.navipilot.amap2tesla.projection.RunMode.AMAP)
        }
    }

    /**
     * 自动投屏：延迟到自检弹窗之后，在 IO 线程做完 Shizuku / 包管理 / VPN 探测，
     * 再由 AutoProjectionStarter 决定启不启。前台服务不能在 App 退到后台后起，
     * 所以启动前再确认一次 Activity 仍可见。
     */
    private fun scheduleAutoProjection() {
        lifecycleScope.launch {
            delay(AUTO_PROJECTION_START_DELAY_MS)
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                Log.i(TAG, "⏭️ 自动投屏：App 已退到后台，跳过本次")
                return@launch
            }
            withContext(Dispatchers.IO) {
                AutoProjectionStarter.runOnce(activity)
            }
        }
    }
    
    /**
     * 处理新的Intent
     */
    fun onNewIntent(intent: Intent) {
        Log.i(TAG, "📱 收到新的Intent")
        // 保存Intent供后续使用
        core.pendingNavigationIntent = intent
    }

    /**
     * Activity暂停时的处理
     */
    fun onPause() {
        Log.i(TAG, "⏸️ Activity暂停")
        isActivityForeground = false
        core.naviStreamManager?.sendAppStatus(false)
        
        // 记录使用时长（检查是否已初始化）
        try {
            core.deviceManager.recordAppUsage()
        } catch (e: UninitializedPropertyAccessException) {
            Log.d(TAG, "📝 deviceManager未初始化，跳过使用统计记录")
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ 记录使用时长失败: ${e.message}")
        }
        
        // 设置网络管理器为后台模式，调整网络策略
        try {
            core.networkManager.setBackgroundState(true)
            Log.i(TAG, "🔄 网络管理器已切换到后台模式")
        } catch (e: UninitializedPropertyAccessException) {
            Log.d(TAG, "📝 networkManager未初始化，跳过后台状态设置")
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ 设置后台状态失败: ${e.message}")
        }
        
        // 注意：不暂停GPS更新，让GPS在后台继续工作
        Log.i(TAG, "🌍 GPS位置更新在后台继续运行")
    }

    /**
     * Activity恢复时的处理
     */
    fun onResume() {
        Log.i(TAG, "▶️ Activity恢复")
        isActivityForeground = true
        core.naviStreamManager?.sendAppStatus(true)
        
        // 设置网络管理器为前台模式，恢复正常网络策略
        try {
            core.networkManager.setBackgroundState(false)
            Log.i(TAG, "🔄 网络管理器已切换到前台模式")
        } catch (e: UninitializedPropertyAccessException) {
            Log.d(TAG, "📝 networkManager未初始化，跳过前台状态设置")
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ 设置前台状态失败: ${e.message}")
        }
        
        // 重新设置屏幕常亮，确保不会被清除
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        
        // 🔧 修复：恢复时检查位置权限，如果已授予但GPS未启动则立即启动
        // 解决用户在系统设置中手动授予权限后返回app的场景
        try {
            if (core.permissionManager.isLocationPermissionGranted()) {
                val fields = core.carrotManFields.value
                // 如果位置数据为空（GPS未启动），立即启动位置更新
                if (fields.latitude == 0.0 && fields.longitude == 0.0) {
                    Log.i(TAG, "📍 检测到位置权限已授予但GPS未启动，立即启动位置更新")
                    core.locationSensorManager.startLocationUpdates()
                }
            }
        } catch (e: UninitializedPropertyAccessException) {
            Log.d(TAG, "📝 permissionManager或locationSensorManager未初始化，跳过位置检查")
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ 恢复时位置检查失败: ${e.message}")
        }
    }

    /**
     * Activity销毁时的处理
     * 🔧 关键修复：使用异步清理避免阻塞主线程，防止ANR和卡顿
     */
    fun onDestroy() {
        Log.i(TAG, "🔧 MainActivity正在销毁，清理资源...")

        try {
            tencentCarReceiver?.stop()
            tencentCarReceiver = null
            // 先取消生命周期 scope，子协程随即停止
            lifecycleScope.cancel()

            // 🔧 立即停止监控协程（轻量级操作，可以同步执行）
            stopNetworkStatusMonitoring()
            core.stopMemoryMonitoring()
            core.cleanupCoroutineScope()
            
            // 🔧 在主线程上执行必须同步的轻量级操作
            core.stopForegroundService()
            core.unregisterCarrotCommandReceiver()
            // 真正退出（finish，而不是旋转/内存回收导致的重建）时，投屏也要收：
            // 否则两块虚拟屏与两个高德会留在后台继续编码与导航，用户已经没有入口去关。
            if (activity.isFinishing) {
                com.jixiexiaoge.drivingassist.bydprobe.BydProbeManager.stop()
                com.navipilot.amap2tesla.projection.ProjectionService.stop(activity.applicationContext)
            }
            
            // 🔧 关键修复：在后台线程异步清理重量级资源，避免阻塞主线程
            // 使用IO调度器执行耗时的清理操作，避免"Skipped frames"警告
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    Log.i(TAG, "🧹 开始后台清理重量级资源...")
                    
                    // 记录应用使用时长（可能涉及IO操作）
                    try {
                        core.deviceManager.recordAppUsage()
                    } catch (e: UninitializedPropertyAccessException) {
                        Log.d(TAG, "📝 deviceManager未初始化，跳过使用统计记录")
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 记录使用时长失败: ${e.message}")
                    }
                    
                    // 清理广播管理器（可能涉及IPC操作）
                    try {
                        core.amapBroadcastManager.unregisterReceiver()
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 清理广播管理器失败: ${e.message}")
                    }
                    
                    // 清理位置传感器管理器（可能涉及系统服务注销）
                    try {
                        core.locationSensorManager.cleanup()
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 清理位置传感器管理器失败: ${e.message}")
                    }
                    
                    // 清理权限管理器
                    try {
                        core.permissionManager.cleanup()
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 清理权限管理器失败: ${e.message}")
                    }
                    
                    // 清理网络管理器（可能涉及socket关闭等耗时操作）
                    try {
                        core.networkManager.cleanup()
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 清理网络管理器失败: ${e.message}")
                    }
                    
                    // 清理设备管理器
                    try {
                        core.deviceManager.cleanup()
                    } catch (e: UninitializedPropertyAccessException) {
                        Log.d(TAG, "📝 deviceManager未初始化，跳过清理")
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 清理设备管理器失败: ${e.message}")
                    }
                    
                    // 停止 WebSocket 客户端
                    try {
                        core.carrotWsClient?.close()
                        Log.i(TAG, "✅ WebSocket 客户端已停止")
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 停止 WebSocket 客户端失败: ${e.message}")
                    }
                    // 停止 Carrot Navi v2 客户端
                    try {
                        /*
                         * 断回调再 stop：这两个闭包各自捕获了 Activity（`this` / `lifecycleScope`），
                         * 不清空的话 client 即使停了也还牵着 Activity。
                         */
                        core.naviV2Client?.onSessionReady = null
                        core.naviV2Client?.onStateChanged = null
                        core.naviStreamManager?.stop()
                        core.naviV2Client?.stop()
                        Log.i(TAG, "✅ Carrot Navi v2 客户端已停止")
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 停止 Navi v2 客户端失败: ${e.message}")
                    }

                    // 关闭 7711 世界量通道（TCP 长连 + 无限重连协程）。
                    // 旧实现在这里漏了 7711：Activity 销毁后 socket 与重连循环仍在运行，
                    // 车机反复重建会叠加出多条 7711 连接，且 DashboardStore 的进程级状态一直残留。
                    try {
                        core.xiaogeBridge?.close()
                        com.jixiexiaoge.drivingassist.data.DashboardStore.clear()
                        Log.i(TAG, "✅ 7711 世界量通道已关闭")
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 关闭 7711 世界量通道失败: ${e.message}")
                    }
                    

                    // 清理HTTP参数客户端
                    core.carrotParamClient = null
                    Log.i(TAG, "✅ HTTP参数客户端已清理")

                    // 清理自动超车管理器
                    try {
                        core.getAutoOvertakeManagerOrNull()?.cleanup()
                        Log.i(TAG, "✅ 自动超车管理器已清理")
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 清理自动超车管理器失败: ${e.message}")
                    }
                    
                    Log.i(TAG, "✅ 所有监听器已注销并释放资源（后台清理完成）")
                    
                } catch (e: Exception) {
                    Log.e(TAG, "❌ 后台清理资源异常: ${e.message}", e)
                }
            }
            
            Log.i(TAG, "✅ 主线程清理完成，重量级清理在后台进行")
            
        } catch (e: Exception) {
            Log.e(TAG, "❌ 资源清理失败: ${e.message}", e)
        }
    }

    /**
     * 重写onBackPressed，防止用户意外退出
     */
    fun onBackPressed() {
        // 不调用super.onBackPressed()，防止退出应用
        Log.i(TAG, "🔙 拦截返回键，防止退出应用")
    }

    // ===============================
    // 初始化流程管理
    // ===============================
    
    /**
     * 设置权限和位置服务
     */
    private fun setupPermissionsAndLocation() {
        try {
            core.permissionManager.smartPermissionRequest()
            
            // 输出权限状态报告
            val permissionReport = core.permissionManager.getPermissionStatusReport()
            Log.i(TAG, permissionReport)
        } catch (e: Exception) {
            Log.e(TAG, "❌ 权限设置失败: ${e.message}", e)
        }
    }

    /**
     * 初始化广播管理器
     */
    private fun initializeBroadcastManager() {
        Log.i(TAG, "📡 初始化广播管理器...")

        try {
            core.amapBroadcastManager = AmapBroadcastManager(
                activity,
                core.carrotManFields,
                core.networkManager,
                onBroadcastReceived = {
                    if (!core.runMode.value.isTencent && !core.runMode.value.isBydAmap) {
                        core.markAmapBroadcastReceived()
                    }
                },
                naviSources = core.naviSources,
                isActiveSource = {
                    !core.runMode.value.isTencent && !core.runMode.value.isBydAmap && core.activeNavMode.value == "AMAP"
                },
            )
            if (core.runMode.value.isTencent) startTencentCarReceiver()
            val success = core.amapBroadcastManager.registerReceiver()

            if (success) {
                Log.i(TAG, "✅ 广播管理器初始化成功")
            } else {
                Log.e(TAG, "❌ 广播管理器初始化失败")
            }

        } catch (e: Exception) {
            Log.e(TAG, "❌ 广播管理器初始化异常: ${e.message}", e)
        }
    }

    private fun startTencentCarReceiver() {
        if (tencentCarReceiver != null) return
        runCatching {
            tencentCarReceiver = com.jixiexiaoge.drivingassist.tencentcar.TencentCarReceiver(
                activity, lifecycleScope,
                // 2000/6、2000/22 会把目的地回吐一次：写进 CarrotManFields，
                // 6 号格（目的地 → 7000）与 AI 上下文才有东西可用（高德模式靠 endPOI* 广播）。
                onDestination = core::applyTencentDestination,
                onNavigationEnded = core::clearTencentDestination,
            ).also { it.start() }
        }.onFailure { Log.w(TAG, "Tencent car broadcast receiver unavailable", it) }
    }

    /**
     * 初始化设备管理器
     */
    private suspend fun initializeDeviceManager() {
        Log.i(TAG, "📱 初始化设备管理器...")

        try {
            core.deviceManager = DeviceManager(activity)

            // 获取设备ID并更新UI（Compose State 必须在主线程写；本函数跑在 Dispatchers.IO）
            val id = core.deviceManager.getDeviceId()
            withContext(Dispatchers.Main) { core.deviceId.value = id }

            // 记录应用启动（在设备管理器初始化后）
            core.deviceManager.recordAppStart()

            Log.i(TAG, "✅ 设备管理器初始化成功，设备ID: $id")
        } catch (e: Exception) {
            Log.e(TAG, "❌ 设备管理器初始化失败: ${e.message}", e)
        }
    }

    /**
     * 早期初始化权限管理器（在Activity早期阶段）
     */
    private fun initializePermissionManagerEarly() {
        Log.i(TAG, "🔐 早期初始化权限管理器...")

        try {
            // 创建一个临时的LocationSensorManager用于权限管理器初始化
            val tempCarrotManFields = mutableStateOf(CarrotManFields())
            val tempLocationSensorManager = LocationSensorManager(activity, tempCarrotManFields)
            core.permissionManager = PermissionManager(activity, tempLocationSensorManager)
            // R-6：定位权限从无到有时，把前台服务从 specialUse 升级成 location 类型
            core.permissionManager.onLocationPermissionGranted = {
                core.refreshForegroundServiceType()
            }
            // 在Activity早期阶段初始化，此时可以安全注册ActivityResultLauncher
            core.permissionManager.initialize()
            Log.i(TAG, "✅ 权限管理器早期初始化成功")
        } catch (e: Exception) {
            Log.e(TAG, "❌ 权限管理器早期初始化失败: ${e.message}", e)
        }
    }

    /**
     * 初始化权限管理器（在自检查流程中）
     */
    private fun initializePermissionManager() {
        Log.i(TAG, "🔐 初始化权限管理器...")

        try {
            // 更新权限管理器中的locationSensorManager引用
            core.permissionManager.updateLocationSensorManager(core.locationSensorManager)
            Log.i(TAG, "✅ 权限管理器引用更新成功")
            
            // GPS预热：提前开始位置获取
            startGpsWarmup()
            
        } catch (e: Exception) {
            Log.e(TAG, "❌ 权限管理器初始化失败: ${e.message}", e)
        }
    }

    /**
     * GPS预热：提前开始位置获取
     */
    private fun startGpsWarmup() {
        try {
            Log.i(TAG, "🌡️ 开始GPS预热...")
            // 启动GPS位置更新，提前获取位置数据
            // 🔧 修复：使用实际存在的 startLocationUpdates() 方法
            core.locationSensorManager.startLocationUpdates()
            Log.i(TAG, "✅ GPS预热已启动")
        } catch (e: Exception) {
            Log.e(TAG, "❌ GPS预热失败: ${e.message}", e)
        }
    }

    /**
     * 初始化位置和传感器管理器
     */
    private fun initializeLocationSensorManager() {
        Log.i(TAG, "🧭 初始化位置和传感器管理器...")

        try {
            core.locationSensorManager = LocationSensorManager(activity, core.carrotManFields, core.naviSources)
            core.locationSensorManager.initializeSensors()
            
            // 🚀 关键修复：立即启动GPS位置更新服务
            // 这样可以确保手机GPS数据能够实时更新到carrotManFields中
            Log.i(TAG, "📍 正在启动GPS位置更新服务...")
            core.locationSensorManager.startLocationUpdates()
            
            Log.i(TAG, "✅ 位置和传感器管理器初始化成功（GPS已启动）")
        } catch (e: Exception) {
            Log.e(TAG, "❌ 位置和传感器管理器初始化失败: ${e.message}", e)
        }
    }

    /**
     * 初始化网络管理器（仅初始化，不启动网络服务）
     */
    /**
     * 启动 7711 世界量通道（Tesla 红绿灯 / 停止线）。
     *
     * 客户端只负责收帧与断线重连，收到什么原样交给 `DashboardStore`，
     * 过期判定与「灯色 / 停止线是否可见」都在数据层做，UI 不重复判断。
     */
    private fun startXiaogeBridge() {
        if (core.xiaogeBridge != null) return
        val bridge = com.jixiexiaoge.drivingassist.data.XiaogeBridgeClient(lifecycleScope)
        core.xiaogeBridge = bridge
        lifecycleScope.launch {
            bridge.world.collect { com.jixiexiaoge.drivingassist.data.DashboardStore.publishWorld(it) }
        }
        bridge.connect(core.networkManager.getCurrentDeviceIP())
        Log.i(TAG, "🌉 7711 世界量通道已启动")
    }

    private fun initializeNetworkManagerOnly() {
        Log.i(TAG, "🌐 初始化网络管理器（延迟启动网络服务）...")

        try {
            core.networkManager = NetworkManager(activity, core.carrotManFields)
            core.networkManager.setOnDeviceIPUpdated { deviceIP ->
                if (core.selectedCameraHost.value != deviceIP.takeIf { it.isNotBlank() }) {
                    core.resetSpeedRecovery()
                }
                core.selectedCameraHost.value = deviceIP.takeIf { it.isNotBlank() }
                // 车端 7711 广播同一台设备，IP 一变就跟着换
                core.xiaogeBridge?.connect(deviceIP)
            }
            startXiaogeBridge()
            
            // 启动网络状态监控
            startNetworkStatusMonitoring()

            // 仅创建NetworkManager实例，不启动网络服务
            Log.i(TAG, "✅ 网络管理器初始化成功（网络服务待启动）")
        } catch (e: Exception) {
            Log.e(TAG, "❌ 网络管理器初始化失败: ${e.message}", e)
        }
    }

    /**
     * 启动网络状态监控
     */
    private fun startNetworkStatusMonitoring() {
        // 🔧 关键修复：使用Job跟踪协程，确保可以在onDestroy时停止
        networkStatusMonitoringJob = lifecycleScope.launch {
            try {
                while (isActive) { // 使用isActive检查协程是否被取消
                    try {
                        val connectionStatus = core.networkManager.getConnectionStatus()
                        val deviceInfo = connectionStatus["currentDevice"] as? String ?: ""
                        val isRunning = connectionStatus["isRunning"] as? Boolean ?: false
                        
                        // 改进日志显示逻辑：只有在网络未运行或明确断开连接时才记录警告
                        // 如果网络正在运行但设备信息为"无连接"，说明只是还没发现设备，这是正常的
                        if (isRunning && deviceInfo == "无连接") {
                            // 网络运行中但还没发现设备，使用VERBOSE级别
                            Log.v(TAG, "🔍 网络状态监控 (运行中，搜索设备...)")
                        } else {
                            // 其他情况正常记录
                            //Log.d(TAG, "🌐 网络状态监控: $status, 设备: $deviceInfo")
                        }
                    } catch (e: UninitializedPropertyAccessException) {
                        // NetworkManager还未初始化，跳过本次更新
                        Log.d(TAG, "🔍 NetworkManager未初始化，跳过状态更新")
                    } catch (e: CancellationException) {
                        // 协程被取消，正常退出
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "⚠️ 网络状态监控异常: ${e.message}")
                    }
                    
                    delay(2000) // 每2秒更新一次
                }
            } catch (e: CancellationException) {
                Log.i(TAG, "⏹️ 网络状态监控已停止（协程已取消）")
            }
        }
        Log.i(TAG, "🔍 网络状态监控已启动")
    }
    
    /**
     * 停止网络状态监控
     */
    private fun stopNetworkStatusMonitoring() {
        networkStatusMonitoringJob?.cancel()
        networkStatusMonitoringJob = null
        Log.i(TAG, "⏹️ 停止网络状态监控")
    }

    /**
     * 启动网络服务（延迟启动）
     */
    private fun startNetworkService() {
        Log.i(TAG, "🌐 启动网络服务...")

        try {
            val success = core.networkManager.initializeNetworkClient()
            if (success) {
                Log.i(TAG, "✅ 网络服务启动成功")
            } else {
                Log.e(TAG, "❌ 网络服务启动失败")
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ 网络服务启动失败: ${e.message}", e)
        }
    }

    /**
     * 初始化高德地图管理器
     * 🎯 已整合：所有功能已整合到AmapBroadcastHandlers中，无需单独初始化
     */
    private fun initializeAmapManagers() {
        Log.i(TAG, "🗺️ 高德地图管理器已整合到AmapBroadcastHandlers，无需单独初始化")
        // 所有高德地图相关功能已整合到AmapBroadcastHandlers中
        // AmapBroadcastManager会自动创建AmapBroadcastHandlers实例
    }

    /**
     * 执行初始位置更新
     */
    private fun performInitialLocationUpdate() {
        Log.i(TAG, "🚀 执行初始位置更新...")

        lifecycleScope.launch {
            try {
                val currentFields = core.carrotManFields.value
                val latitude = if (currentFields.vpPosPointLat != 0.0) currentFields.vpPosPointLat else 39.9042
                val longitude = if (currentFields.vpPosPointLon != 0.0) currentFields.vpPosPointLon else 116.4074
                val source = if (currentFields.vpPosPointLat != 0.0) "缓存/GPS" else "默认(北京)"
                Log.i(TAG, "📍 初始位置: lat=$latitude, lon=$longitude ($source)")
            } catch (e: Exception) {
                Log.e(TAG, "❌ 初始位置更新失败: ${e.message}", e)
            }
        }
    }

    // ===============================
    // 自检查流程管理
    // ===============================
    
    /**
     * 开始自检查流程 - 优化版：异步初始化
     */
    private fun startSelfCheckProcess() {
        // 使用IO调度器在后台线程执行初始化，避免阻塞主线程
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                Log.i(TAG, "🚀 开始异步自检查流程...")
                
                // 1. 网络管理器初始化（仅创建实例，不启动服务）
                updateSelfCheckStatusAsync("网络管理器", "正在初始化...", false)
                initializeNetworkManagerOnly()
                updateSelfCheckStatusAsync("网络管理器", "初始化完成", true)
                delay(100)

                // 2. 位置和传感器管理器初始化（主线程）
                updateSelfCheckStatusAsync("位置传感器管理器", "正在初始化...", false)
                withContext(Dispatchers.Main) { // LocationManager requires main thread
                    initializeLocationSensorManager()
                }
                updateSelfCheckStatusAsync("位置传感器管理器", "初始化完成", true)
                delay(100) // 减少延迟时间

                // 4. 权限管理器初始化（主线程）
                updateSelfCheckStatusAsync("权限管理器", "正在初始化...", false)
                withContext(Dispatchers.Main) { // PermissionManager might interact with UI/LocationManager
                    initializePermissionManager()
                }
                updateSelfCheckStatusAsync("权限管理器", "初始化完成", true)
                delay(100)

                // 5. 权限管理和位置服务初始化（主线程）— 位置权限优先请求
                updateSelfCheckStatusAsync("权限和位置服务", "正在设置...", false)
                withContext(Dispatchers.Main) { // LocationManager requires main thread
                    setupPermissionsAndLocation()
                }
                updateSelfCheckStatusAsync("权限和位置服务", "设置完成", true)
                delay(100)

                // 5.5 🔧 延迟请求电池优化和通知权限，避免与位置权限弹窗冲突
                // 等待一段时间让位置权限弹窗先处理完
                delay(2000)
                withContext(Dispatchers.Main) {
                    core.requestIgnoreBatteryOptimizations()
                }
                // 延迟后再请求通知权限，避免同时请求多个权限冲突
                delay(1500)
                withContext(Dispatchers.Main) {
                    core.requestNotificationPermissionIfNeeded()
                }
                delay(100)

                // 7-9. 并行初始化高德地图、广播和设备管理器（后台线程）
                updateSelfCheckStatusAsync("系统管理器", "正在并行初始化...", false)
                
                // 并行执行三个管理器的初始化
                val amapJob = launch(Dispatchers.IO) {
                    initializeAmapManagers()
                }
                val broadcastJob = launch(Dispatchers.IO) {
                    initializeBroadcastManager()
                    /*
                     * 标定书签（2026-11-29）：把 filesDir 里的 jsonl 回放到内存。
                     *
                     * 必须在 UI 可用之前完成 —— 九宫格 7 号格会显示"已标 N"，
                     * 晚一步就会先显示 0 再跳变。放在 IO 协程里是因为要读文件。
                     */
                    runCatching {
                        com.jixiexiaoge.drivingassist.tencentcar.CalibrationBookmarkStore
                            .init(activity)
                    }.onFailure { Log.w(TAG, "标定书签初始化失败（不影响其它功能）", it) }
                }
                val deviceJob = launch(Dispatchers.IO) {
                    initializeDeviceManager()
                }
                
                // 等待所有并行任务完成
                amapJob.join()
                broadcastJob.join()
                deviceJob.join()
                
                updateSelfCheckStatusAsync("系统管理器", "并行初始化完成", true)
                delay(100)

                delay(50)

                // 10. 执行初始位置更新（主线程）
                updateSelfCheckStatusAsync("位置更新", "正在执行...", false)
                withContext(Dispatchers.Main) { // LocationManager requires main thread
                    performInitialLocationUpdate()
                }
                updateSelfCheckStatusAsync("位置更新", "执行完成", true)
                delay(100)

                // 9. 处理静态接收器Intent（后台线程）
                updateSelfCheckStatusAsync("静态接收器", "正在处理...", false)
                core.handleIntentFromStaticReceiver(activity.intent)
                updateSelfCheckStatusAsync("静态接收器", "处理完成", true)
                delay(50)

                // 10. 使用统计更新
                updateSelfCheckStatusAsync("使用统计", "后台更新中...", false)
                launch(Dispatchers.IO) {
                    try {
                        val durationMinutes = core.deviceManager.getTotalUsageDurationMinutes()
                        withContext(Dispatchers.Main) {
                            core.usageDurationMinutes.value = durationMinutes
                            updateSelfCheckStatus("使用统计", "更新完成", true)
                        }
                    } catch (e: UninitializedPropertyAccessException) {
                        Log.d(TAG, "📝 deviceManager未初始化，跳过使用统计更新")
                        withContext(Dispatchers.Main) {
                            updateSelfCheckStatus("使用统计", "设备管理器未初始化", false)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "❌ 自动更新使用时长失败: ${e.message}", e)
                        withContext(Dispatchers.Main) {
                            updateSelfCheckStatus("使用统计", "更新失败: ${e.message}", false)
                        }
                    }
                }
                delay(50)

                // 11. 启动网络服务（NetworkManager）
                updateSelfCheckStatusAsync("网络服务", "正在启动...", false)
                startNetworkService()
                updateSelfCheckStatusAsync("网络服务", "启动完成", true)
                delay(100)

                // 6. 获取和显示IP地址信息（网络服务已启动，可以正确获取IP）
                updateSelfCheckStatusAsync("IP地址信息", "正在获取...", false)
                val ipPhone = try { core.networkManager.getPhoneIP() } catch (_: Exception) { "获取失败" }
                val ipDevice = try { core.networkManager.getCurrentDeviceIP() } catch (_: Exception) { null }
                val ipInfo = "手机: $ipPhone, 设备: ${ipDevice ?: "未连接"}"
                Log.i(TAG, "📱 IP地址信息: $ipInfo")
                updateSelfCheckStatusAsync("IP地址信息", ipInfo, true)
                delay(100)

                // 12. 等待设备发现并启动 WebSocket 客户端
                waitForDeviceAndStartXiaogeReceiver()

                // 13. 初始化 AutoOvertakeManager
                updateSelfCheckStatusAsync("自动超车管理器", "正在初始化...", false)
                try {
                    core.autoOvertakeManager = AutoOvertakeManager(activity, core.networkManager)
                    updateSelfCheckStatusAsync("自动超车管理器", "初始化完成", true)
                } catch (e: Exception) {
                    Log.e(TAG, "❌ 自动超车管理器初始化失败: ${e.message}", e)
                    updateSelfCheckStatusAsync("自动超车管理器", "初始化失败: ${e.message}", false)
                }
                delay(50)

                // 13.5. 初始化 Carrot Navi v2 WebSocket 客户端（与旧版 UDP 共存）
                updateSelfCheckStatusAsync("Navi v2 连接", "正在初始化...", false)
                initializeNaviV2Client()
                updateSelfCheckStatusAsync("Navi v2 连接", "初始化完成", true)
                delay(50)
                
                // 13.5. [已移除] 驾驶评分数据采集器（模块暂未恢复）
                updateSelfCheckStatusAsync("驾驶评分系统", "模块暂未加载", false)
                delay(50)

                // 14. 设置UI界面（后台线程）
                updateSelfCheckStatusAsync("用户界面", "正在设置...", false)
                updateSelfCheckStatusAsync("用户界面", "设置完成", true)
                delay(50)

                // 所有检查完成
                updateSelfCheckStatusAsync("系统检查", "所有检查完成", true)
                withContext(Dispatchers.Main) {
                    core.selfCheckStatus.value = core.selfCheckStatus.value.copy(isCompleted = true)
                }

                Log.i(TAG, "✅ 异步自检查流程完成")

            } catch (e: Exception) {
                Log.e(TAG, "❌ 异步自检查流程失败: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    updateSelfCheckStatus("系统检查", "检查失败: ${e.message}", false)
                }
            }
        }
    }

    /**
     * 等待设备发现并启动 WebSocket 客户端（替代 XiaogeDataReceiver）
     */
    private suspend fun waitForDeviceAndStartXiaogeReceiver() {
        updateSelfCheckStatusAsync("车辆数据连接", "正在初始化...", false)

        try {
            // 创建 WebSocket 客户端
            val wsClient = com.jixiexiaoge.drivingassist.data.CarrotWsClient(lifecycleScope)
            core.carrotWsClient = wsClient

            // 监听连接状态
            lifecycleScope.launch {
                wsClient.connectionState.collect { state ->
                    core.wsConnected.value = (state == com.jixiexiaoge.drivingassist.data.ConnectionState.CONNECTED)
                }
            }

            // 监听数据超时
            lifecycleScope.launch {
                wsClient.isDataTimeout.collect { timeout ->
                    core.wsDataTimeout.value = timeout
                }
            }
            lifecycleScope.launch {
                wsClient.compactState.collect {
                    core.carrotTelemetry.value = it
                    com.jixiexiaoge.drivingassist.data.DashboardStore.telemetry = it
                    core.refreshDashboard()
                    core.updateLaneGeometry(it)
                }
            }
            lifecycleScope.launch {
                wsClient.decodeFailure.collect { failure ->
                    if (failure != null) Log.e(TAG, "7000 数据解析失败: $failure")
                }
            }
            lifecycleScope.launch {
                wsClient.connectionError.collect { error ->
                    if (error != null) Log.e(TAG, "7000 连接错误: $error")
                }
            }

            // Compact仅供展示，不携带完整的驾驶员接管/故障/控制授权信息。
            lifecycleScope.launch {
                wsClient.vehicleData.collect { vd ->
                    // 注意：这里**不再**调用 suspendForIncompleteTelemetry()。
                    // 自动超车的挂起/恢复已由下面 compactState 那条决策循环统一负责，
                    // 两边都调的话，vehicleData（另一条发射流）每来一帧就会把
                    // 「已确认待执行 2.5 秒」的变道取消掉，自动超车永远走不到执行。
                    core.compactVehicleDisplayOnly.value = true
                    core.xiaogeData.value = vd?.toDisplayVehicleData(core.carrotManFields.value.nTBTDist)
                }
            }

            // 自动超车决策：每来一帧 compact 遥测就评估一次（100ms 节流，≈10Hz）。
            // 授权判据 = selfdriveState.enabled && carControl.latActive，见 data/OvertakeInputs.kt。
            lifecycleScope.launch {
                var lastEvalMs = 0L
                wsClient.compactState.collect { telemetry ->
                    val manager = core.getAutoOvertakeManagerOrNull() ?: return@collect
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastEvalMs < OVERTAKE_EVAL_INTERVAL_MS) return@collect
                    lastEvalMs = now
                    val fields = core.carrotManFields.value
                    manager.navLaneCountCache = fields.nLaneCount
                    // A 组：道路类型只认 10001 在 10s 内明确报过的那一份，不用
                    // CarrotManFields 的兜底旧值（导航结束后它可能还停在「高速」）。
                    // 这不是「导航中」开关 —— 无导航但 10001 仍在播报时照样生效。
                    val roadType = com.jixiexiaoge.drivingassist.data.freshRoadType(
                        core.naviSources.snapshot().roadCategory,
                        System.currentTimeMillis(),
                    )
                    core.overtakeStatus.value = manager.update(
                        telemetry.toOvertakeInput(fields.nTBTDist),
                        roadType,
                        /*
                         * segAssistantAction：`SEG_ASSISTANT_ACTION` 广播解析出来的"驶出"标记。
                         *
                         * 2026-11-25 之前这里写死 `null` —— 数据采到了、UI 也用了，
                         * 唯独超车决策拿不到，导致 `maneuverRequiresLateral()` 只剩文本关键词，
                         * 高速出口前既不禁超、也不提醒，**整个转向点保护提前量失效**。
                         *
                         * 用 `takeIf { it >= 0 }` 而不是直接传：字段默认值 `-1` 表示"没有动作"，
                         * 传 null 让"未知/无动作"与"动作=1"在类型上分开，不依赖下游约定。
                         */
                        fields.segAssistantAction.takeIf { it >= 0 },
                        fields.szTBTMainText,
                        telemetry.toRoadContext(),
                        // 道路限速：只认 compact `speed`（roadLimitValid）或 carrotMan 报上来的值，
                        // 拿不到就传 null，由决策侧当作「没有这条判据」而不是 0。
                        roadLimit = telemetry.roadLimitKph(),
                    )
                    // 转向车道就位已于 9.9.12 下线（车道数源不稳），此处不再评估。
                }
            }

            // 设置网络回调：获取设备 IP 后连接
            core.networkManager.setOnDeviceIPUpdated { deviceIP ->
                if (deviceIP.isNotEmpty()) {
                    wsClient.connect(deviceIP)
                    // HTTP 参数客户端
                    core.carrotParamClient = com.jixiexiaoge.drivingassist.CarrotParamClient(deviceIP)
                    Log.i(TAG, "7000 compact 客户端开始连接: $deviceIP")
                }
            }

            updateSelfCheckStatusAsync("车辆数据连接", "等待设备IP...", true)

        } catch (e: Exception) {
            Log.e(TAG, "❌ WebSocket 客户端初始化失败: ${e.message}")
            updateSelfCheckStatusAsync("车辆数据连接", "初始化失败: ${e.message}", false)
        }
    }

    /** Navi v2 数据推送协程 */
    private var naviV2SendJob: Job? = null

    /**
     * 腾讯源断流的起始时刻（0 = 当前没断）；用于「断多久才自动切回高德」的判定。
     *
     * 存的是 [android.os.SystemClock.elapsedRealtime]（开机后单调毫秒），**不是墙钟**：
     * 宽限期量的是真实流逝时间，墙钟回跳会让它永远到不了、前跳会让它一瞬间满足。
     */
    private var tencentCarReceiver: com.jixiexiaoge.drivingassist.tencentcar.TencentCarReceiver? = null

    /**
     * 初始化 Carrot Navi v2 WebSocket 客户端
     * 与旧版 UDP NetworkManager 共存，旧版 UDP 通道不受影响
     */
    private fun initializeNaviV2Client() {
        try {
            val v2Client = NaviWebSocketV2Client()
            core.naviV2Client = v2Client

            val guidancePrefs = activity.getSharedPreferences("CarrotAmap", Context.MODE_PRIVATE)
            val streamManager = NaviStreamManager(v2Client, core.naviSources,
                /*
                 * 派生 guidance 的 time_sec 需要车端速度：读已有 7000 观测（carState.vEgo），
                 * 不新开连接、不改 speed 流。默认 null 时行为与之前完全一致（高德源不受影响）。
                 */
                vehicleSpeedKph = {
                    val obs = com.jixiexiaoge.drivingassist.data.DashboardStore.telemetry
                        ?.toVehicleObservation()
                    if (obs?.vehicleAvailability ==
                        com.jixiexiaoge.drivingassist.data.TelemetryAvailability.Fresh
                    ) {
                        obs.vehicleSpeedKph?.toDouble()
                    } else {
                        null
                    }
                },
                /*
                 * 腾讯源的观察项：只进 route.observations，不碰任何控车字段。
                 *
                 * - speed_limit_zone：AIDL 有 model、区间语义未核准
                 * - guide_line_ego：引擎日志独有，group 是"地图车道组"不是"第几条"
                 *
                 * 两个 provider 各自返回 {"<key>":{...}}，这里取内层对象再合并，
                 * 避免 route.observations 里套成 `{"speed_limit_zone":{"speed_limit_zone":…}}`。
                 * 两边都为空时返回 null —— 空对象不该让 observations 出现。
                 * 高德源下两个 provider 都返回 null，行为与改动前完全一致。
                 */
                extraObservations = {
                    val merged = org.json.JSONObject()
                    com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge
                        .speedLimitZoneObservation()
                        ?.optJSONObject("speed_limit_zone")
                        ?.let { merged.put("speed_limit_zone", it) }
                    com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge
                        .engineGuideObservation()
                        ?.optJSONObject("guide_line_ego")
                        ?.let { merged.put("guide_line_ego", it) }
                    /*
                     * position_diagnosis：吸附偏移（origin → route）+ 下一路口剩余。
                     * 1944 里 >10m 占 11.5%，集中在路口瞬时 —— 用来区分"数据跳变"还是"定位跳变"。
                     * 同样只进 observations，不进 vehicle.*。
                     */
                    com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge
                        .positionDiagnosisObservation()
                        ?.optJSONObject("position_diagnosis")
                        ?.let { merged.put("position_diagnosis", it) }
                    /*
                     * hd_switch_lane：HD 地图给出的"这条车道在某处要变到哪边"。
                     *
                     * 只观测：`dir` 是方向、`dist_m` 是地图几何距离（不是倒计时），
                     * 都不能进控车字段。多条 switchInfo 时不发布单个 dir（归属未核准）。
                     */
                    com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge
                        .switchLaneObservation()
                        ?.optJSONObject("hd_switch_lane")
                        ?.let { merged.put("hd_switch_lane", it) }
                    /*
                     * lane_match_update：引擎自己的车道匹配工作态（2026-11-28）。
                     *
                     * 只观察：`is_changing_lane` 是"引擎认为在变道"，**不是**偏航，
                     * 绝不能映射到 off_route 或任何变道判据。
                     */
                    com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge
                        .laneMatchUpdateObservation()
                        ?.optJSONObject("lane_match_update")
                        ?.let { merged.put("lane_match_update", it) }
                    /*
                     * broadcast_highway：广播 2005 的高速出口/服务区（2026-11-28）。
                     *
                     * 只观察：`type` 码表未标定，且它不进任何控车字段。
                     * AIDL 侧同类信息是 code80（轮询成功才有值），两条链路独立。
                     */
                    com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge
                        .broadcastHighwayObservation()
                        ?.optJSONObject("broadcast_highway")
                        ?.let { merged.put("broadcast_highway", it) }
                    /*
                     * engine_context：隧道/室内 + 纵向加速度 + 路线进度（2026-11-28）。
                     *
                     * 三块都是"解释现象"的旁证：定位为什么降级、速度是不是冻住了、
                     * 这趟还剩多少路。全部只进 observations。
                     */
                    com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge
                        .engineContextObservation()
                        ?.optJSONObject("engine_context")
                        ?.let { merged.put("engine_context", it) }
                    /*
                     * entrance_exit：AIDL 回调 12 的隧道/匝道进出（2026-11-28）。
                     * 只观察，不改限速、不下发控制。
                     */
                    com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge
                        .entranceExitObservation()
                        ?.optJSONObject("entrance_exit")
                        ?.let { merged.put("entrance_exit", it) }
                    if (merged.length() == 0) null else merged
                },
                suppressHighwayLeftGuidance = {
                    guidancePrefs.getBoolean(
                        com.jixiexiaoge.drivingassist.navigation.LeftGuidancePolicy.PREFERENCE_KEY, true,
                    )
                })
            core.naviStreamManager = streamManager

            // 监听会话就绪事件 → 启动流管理器 + 数据推送
            v2Client.onSessionReady = { session ->
                Log.i(TAG, "✅ Navi v2 会话就绪: ${session.sessionId}")
                lifecycleScope.launch {
                    if (core.naviV2Client !== v2Client || v2Client.getSession()?.sessionId != session.sessionId ||
                        !v2Client.isReady()) return@launch
                    streamManager.start()
                    streamManager.sendAppStatus(isActivityForeground)
                    updateNaviStreams(streamManager)
                    startNaviV2DataPush() // 启动数据推送协程
                    core.addPipelineEvent("Navi v2 已连接")
                }
            }

            v2Client.onStateChanged = { state ->
                Log.d(TAG, "Navi v2 状态: $state")
            }

            v2Client.onError = { error ->
                Log.e(TAG, "Navi v2 错误: $error")
            }

            core.networkManager.setOnDeviceIPUpdated { deviceIP ->
                if (deviceIP.isNotBlank() && core.naviV2Client === v2Client) {
                    v2Client.setTarget(deviceIP)
                    v2Client.start()
                }
            }

            Log.i(TAG, "✅ Navi v2 客户端初始化完成")

        } catch (e: Exception) {
            Log.e(TAG, "❌ Navi v2 客户端初始化失败: ${e.message}", e)
        }
    }

    /**
     * 启动 Navi v2 数据推送协程
     * 周期性读取 CarrotManFields，通过 v2 StreamManager 发送到 CarrotPilot
     */
    private fun startNaviV2DataPush() {
        naviV2SendJob?.cancel()
        naviV2SendJob = lifecycleScope.launch {
            Log.i(TAG, "🚀 Navi v2 数据推送已启动")
            while (isActive) {
                delay(NaviStreamManager.Companion.CHECK_INTERVAL_MS)
                val msgr = core.naviStreamManager
                /*
                 * 采集不能依赖 7714 是否连上：车端没连时仍然要采，否则"一上车就是空的"。
                 * 发布仍然走原来的就绪判断。
                 */
                if (core.runMode.value.isTencent) {
                    TencentNaviBridge.ensureStarted(activity)
                }
                if (msgr != null && core.naviV2Client?.isReady() == true) {
                    updateNaviStreams(msgr)
                }
            }
        }
    }

    private fun updateNaviStreams(manager: NaviStreamManager) {
        android.os.Trace.beginSection("Navipilot.7714.update")
        try {
            val base = core.carrotManFields.value
            val tencentMode = core.runMode.value.isTencent
            val bydAmapMode = core.runMode.value.isBydAmap
            val amapSelected = !tencentMode && !bydAmapMode && core.activeNavMode.value == "AMAP"
            if (tencentMode) {
                com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.stop()
                TencentNaviBridge.ensureStarted(activity)
                core.networkManager.setNavigationActive(TencentNaviBridge.isNavigating())
                TencentNaviBridge.publish(manager)
            } else if (bydAmapMode) {
                TencentNaviBridge.stop()
                com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.ensureStarted(activity)
                core.networkManager.setNavigationActive(
                    com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.isNavigating(),
                )
                com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.publish(manager)
            } else {
                TencentNaviBridge.stop()
                com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge.stop()
                core.networkManager.setNavigationActive(base.isNavigating && amapSelected)
                manager.update(base, amapSelected)
            }
        } finally {
            android.os.Trace.endSection()
        }
    }

    /**
     * 获取手机IP地址
     */
    private fun getPhoneIPAddress(): String {
        return try {
            // 直接尝试访问networkManager，如果未初始化会抛出异常
            val phoneIP = core.networkManager.getPhoneIP()
            Log.i(TAG, "📱 获取到手机IP: $phoneIP")
            phoneIP
        } catch (e: UninitializedPropertyAccessException) {
            Log.w(TAG, "⚠️ 网络管理器未初始化，无法获取手机IP")
            "网络管理器未初始化"
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ 获取手机IP地址失败: ${e.message}")
            "获取失败"
        }
    }

    /**
     * 获取comma3设备IP地址
     */
    private fun getDeviceIPAddress(): String? {
        return try {
            // 直接尝试访问networkManager，如果未初始化会抛出异常
            val deviceIP = core.networkManager.getCurrentDeviceIP()
            Log.i(TAG, "🔗 获取到设备IP: $deviceIP")
            deviceIP
        } catch (e: UninitializedPropertyAccessException) {
            Log.w(TAG, "⚠️ 网络管理器未初始化，无法获取设备IP")
            null
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ 获取设备IP地址失败: ${e.message}")
            null
        }
    }

    /**
     * 更新自检查状态
     */
    private fun updateSelfCheckStatus(component: String, message: String, isCompleted: Boolean) {
        val currentStatus = core.selfCheckStatus.value
        val newStatus = currentStatus.copy(
            currentComponent = component,
            currentMessage = message,
            isCompleted = isCompleted,
            completedComponents = if (isCompleted) {
                currentStatus.completedComponents + component
            } else {
                currentStatus.completedComponents
            },
            completedMessages = if (isCompleted) {
                currentStatus.completedMessages + (component to message)
            } else {
                currentStatus.completedMessages
            }
        )
        core.selfCheckStatus.value = newStatus
        Log.i(TAG, "🔍 自检查: $component - $message")
    }

    /**
     * 异步更新自检查状态（从后台线程调用）
     */
    private suspend fun updateSelfCheckStatusAsync(component: String, message: String, isCompleted: Boolean) {
        withContext(Dispatchers.Main) {
            updateSelfCheckStatus(component, message, isCompleted)
        }
    }

    // ===============================
    // UI设置
    // ===============================
    
    /**
     * 设置用户界面
     */
    private fun setupUserInterface() {
        // UI设置逻辑已移至MainActivityUI类
        // 这里只是占位，实际UI设置在MainActivity中调用
        Log.i(TAG, "🎨 用户界面设置已委托给MainActivityUI")
    }
    
    // ===============================
    // 驾驶评分系统监听
}
