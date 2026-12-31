package com.jixiexiaoge.drivingassist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * CarrotAmap前台服务
 * 确保应用在后台稳定运行，处理高德地图数据转发
 */
class CarrotAmapForegroundService : Service() {
    
    companion object {
        private const val TAG = "CarrotAmapForegroundService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "carrot_amap_foreground"
        private const val CHANNEL_NAME = "CarrotAmap前台服务"
        
        // 服务控制Action
        const val ACTION_START_SERVICE = "START_SERVICE"
        const val ACTION_STOP_SERVICE = "STOP_SERVICE"
        const val ACTION_UPDATE_STATUS = "UPDATE_STATUS"
        /**
         * 只重新走一次 `startForeground`，用于把降级后的类型升级回来（R-6）。
         * 场景：首次安装时用户还没给定位权限，服务以 specialUse 进前台；
         * 用户点"允许"之后必须补发一次 location 类型，否则本次运行一直没有定位保活优先级。
         */
        const val ACTION_REFRESH_TYPE = "REFRESH_TYPE"

        // 服务状态。跨线程读（UI 线程读、Service 线程写），必须 @Volatile：
        // 否则可能出现"服务已经停了，UI 仍显示运行中"这类看不见的脏读。
        @Volatile
        private var isServiceRunning = false
    }
    
    // 服务组件
    private lateinit var notificationManager: NotificationManager
    private var serviceStartTime = 0L
    private var dataProcessedCount = 0
    private var lastUpdateTime = 0L
    
    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "🔧 前台服务创建")
        
        // 初始化通知管理器
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        
        // 创建通知渠道
        createNotificationChannel()
        
        serviceStartTime = System.currentTimeMillis()
        isServiceRunning = true
        
        Log.i(TAG, "✅ 前台服务初始化完成")
    }
    
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "🚀 前台服务启动命令")
        
        when (intent?.action) {
            ACTION_START_SERVICE -> {
                startForegroundService()
            }
            ACTION_STOP_SERVICE -> {
                stopForegroundService()
            }
            ACTION_UPDATE_STATUS -> {
                updateServiceStatus()
            }
            ACTION_REFRESH_TYPE -> {
                // 权限刚到位：按当前权限重新声明一次类型（已在前台时等于原地升级）
                startForegroundService()
            }
            else -> {
                // 默认启动前台服务
                startForegroundService()
            }
        }
        
        // 返回START_STICKY确保服务被系统杀死后自动重启
        return START_STICKY
    }
    
    override fun onBind(intent: Intent?): IBinder? {
        return null
    }
    
    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "🔧 前台服务销毁")
        
        isServiceRunning = false
        
        // 停止前台服务
        @Suppress("DEPRECATION")
        stopForeground(true)
        
        Log.i(TAG, "✅ 前台服务已停止")
    }
    
    /**
     * 启动前台服务。
     *
     * **2026-11-28（S0-2）**：原来直接 `startForeground(id, notification)`，外层一个
     * `catch (Exception)` 吞掉全部异常。清单里是 `foregroundServiceType="location"`，
     * 而 Android 14+ 以 location 类型进前台**要求已授予位置权限**，否则抛 SecurityException。
     *
     * 崩溃链：`MainActivityLifecycle.onCreate` 一进来就拉这个服务（此时权限还没申请）
     * → SecurityException 被吞 → 服务从未进入前台 → 系统 ~5 秒后抛
     * `RemoteServiceException: did not then call Service.startForeground()` → **进程崩溃**。
     *
     * 一直没暴露是因为测试机始终用 `adb install -g` 安装（自动授予全部运行时权限）。
     *
     * 现在两层防御：
     * ① 没有位置权限时**降级为 specialUse**（清单同时声明两种类型，权限已具备）；
     * ② 任何情况下都没能进前台，就 `stopSelf()` —— 宁可这次不驻留，也不能让进程被杀。
     */
    private fun startForegroundService() {
        Log.i(TAG, "🔔 启动前台服务")

        val notification = createForegroundNotification()
        val hasLocation = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val type = if (hasLocation) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            Log.w(TAG, "无位置权限，前台服务降级为 specialUse（权限到位后重启可切回 location）")
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            Log.i(TAG, "✅ 前台服务已启动（type=$type）")
        } catch (e: Exception) {
            // 关键：没进前台就必须自己停，否则 5 秒后系统判定"没调 startForeground"直接杀进程
            Log.e(TAG, "❌ 启动前台服务失败，主动停止服务避免进程被杀", e)
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            runCatching { stopSelf() }
        }
    }
    
    /**
     * 停止前台服务
     */
    private fun stopForegroundService() {
        Log.i(TAG, "🛑 停止前台服务")
        
        try {
            @Suppress("DEPRECATION")
            stopForeground(true)
            stopSelf()
            
            Log.i(TAG, "✅ 前台服务已停止")
            
        } catch (e: Exception) {
            Log.e(TAG, "❌ 停止前台服务失败: ${e.message}", e)
        }
    }
    
    /**
     * 更新服务状态
     */
    private fun updateServiceStatus() {
        Log.d(TAG, "📊 更新服务状态")
        
        try {
            val notification = createForegroundNotification()
            notificationManager.notify(NOTIFICATION_ID, notification)
            
            lastUpdateTime = System.currentTimeMillis()
            
        } catch (e: Exception) {
            Log.e(TAG, "❌ 更新服务状态失败: ${e.message}", e)
        }
    }
    
    /**
     * 创建通知渠道
     */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "CarrotAmap前台服务通知渠道"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            
            notificationManager.createNotificationChannel(channel)
            Log.i(TAG, "📢 通知渠道已创建")
        }
    }
    
    /**
     * 创建前台服务通知
     */
    private fun createForegroundNotification(): Notification {
        // 创建点击通知时打开应用的Intent
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            mainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        
        // 计算运行时间
        val runningTime = System.currentTimeMillis() - serviceStartTime
        val runningMinutes = runningTime / (1000 * 60)
        
        // 构建通知内容
        val contentText = buildString {
            append("运行时间: ${runningMinutes}分钟")
            if (dataProcessedCount > 0) {
                append(" | 处理数据: ${dataProcessedCount}条")
            }
        }
        
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("CarrotAmap正在运行")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
            .build()
    }
    
    /**
     * 更新数据处理计数
     */
    fun updateDataProcessedCount(count: Int) {
        dataProcessedCount = count
        updateServiceStatus()
    }
    
    /**
     * 获取服务运行状态
     */
    fun isServiceRunning(): Boolean {
        return isServiceRunning
    }
    
    /**
     * 获取服务运行时间
     */
    fun getServiceRunningTime(): Long {
        return if (isServiceRunning) {
            System.currentTimeMillis() - serviceStartTime
        } else {
            0L
        }
    }
    
    /**
     * 获取数据处理计数
     */
    fun getDataProcessedCount(): Int {
        return dataProcessedCount
    }
}
