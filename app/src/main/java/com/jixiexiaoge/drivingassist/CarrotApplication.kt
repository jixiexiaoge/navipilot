package com.jixiexiaoge.drivingassist

import android.app.Application
import android.os.StrictMode
import android.util.Log
import com.jixiexiaoge.drivingassist.core.ErrorReporterInstance
import com.jixiexiaoge.drivingassist.core.LocalErrorReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * CarrotMap 应用程序类
 *
 * 职责：
 * 1. 初始化全局配置（错误上报、日志等）
 * 2. 应用级别的生命周期管理
 */
class CarrotApplication : Application() {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    companion object {
        private const val TAG = "CarrotApplication"
    }
    
    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "🚀 CarrotApplication 初始化...")
        
        // 🔧 修复验证：启用StrictMode（仅Debug版本）
        if (BuildConfig.DEBUG) {
            enableStrictMode()
        }
        
        // 🔧 修复：迁移旧的Float格式坐标到高精度String格式（异步IO，不阻塞主线程）
        applicationScope.launch(Dispatchers.IO) {
            migrateCoordinates()
        }
        // 初始化 Timber 日志系统
        initializeTimber()
        
        // 初始化错误上报
        initializeErrorReporting()

        // 引擎 logcat 探针（8877）：完全独立的观测通道，内部全 try-catch，
        // 端口被占/Shizuku 未授权都只影响它自己，绝不动投屏/AIDL/7714 链路。
        // 必须放后台线程：Shizuku.bindUserService 是同步 Binder，主线程跑会阻塞/ANR，
        // 甚至拖慢 Application.onCreate 之后的初始化。
        applicationScope.launch(Dispatchers.IO) {
            try {
                com.jixiexiaoge.drivingassist.tencentcar.logcat.EngineLogProbe.ensureStarted(this@CarrotApplication)
            } catch (t: Throwable) {
                Log.w(TAG, "引擎探针启动异常（不影响主功能）", t)
            }
        }

        Log.i(TAG, "✅ CarrotApplication 初始化完成")
    }
    
    /**
     * 🔧 修复验证：启用StrictMode检测潜在问题
     * 仅在Debug版本启用，不影响Release性能
     */
    private fun enableStrictMode() {
        try {
            // 线程策略：检测主线程上的耗时操作
            android.os.StrictMode.setThreadPolicy(
                android.os.StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()      // 检测磁盘读取
                    .detectDiskWrites()     // 检测磁盘写入
                    .detectNetwork()        // 检测网络操作
                    .detectCustomSlowCalls() // 检测自定义慢调用
                    .penaltyLog()           // 输出到日志
                    .build()
            )
            
            // VM策略：检测内存泄漏和资源未关闭
            android.os.StrictMode.setVmPolicy(
                android.os.StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()    // 检测SQLite泄漏
                    .detectLeakedClosableObjects()   // 检测未关闭的资源
                    .detectActivityLeaks()           // 检测Activity泄漏
                    .detectLeakedRegistrationObjects() // 检测未注销的监听器
                    .penaltyLog()                    // 输出到日志
                    .build()
            )
            
            Log.i(TAG, "✅ StrictMode已启用（Debug模式）")
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ StrictMode启用失败: ${e.message}")
        }
    }
    

    
    /**
     * 初始化 Timber 日志系统
     * Debug 版本输出详细日志，Release 版本只记录错误
     */
    private fun initializeTimber() {
        try {
            // 移除所有已有的 Tree
            timber.log.Timber.uprootAll()
            
            // Debug 版本：输出所有日志
            timber.log.Timber.plant(timber.log.Timber.DebugTree())

            timber.log.Timber.d("✅ Timber 日志系统初始化完成")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Timber 初始化失败", e)
        }
    }
    
    /**
     * 初始化错误上报机制
     * 使用本地日志记录
     */
    private fun initializeErrorReporting() {
        try {
            ErrorReporterInstance.setReporter(LocalErrorReporter())
            Log.i(TAG, "✅ 错误上报器已初始化")
        } catch (e: Exception) {
            Log.e(TAG, "❌ 错误上报器初始化失败", e)
        }
    }
    
    /**
     * 🔧 修复：迁移旧的Float格式坐标到高精度String格式
     * 
     * 问题：Float精度约7位有效数字，GPS坐标需要8位小数（厘米级）
     * 解决：一次性迁移所有Float坐标到String格式（Double精度）
     */
    private fun migrateCoordinates() {
        try {
            // 迁移虚拟定位点坐标
            com.jixiexiaoge.drivingassist.utils.CoordinatePreferences.migrateFloatCoordinates(
                context = this,
                prefsName = "CarrotAmap",
                keys = listOf("vpPosPointLat", "vpPosPointLon")
            )
            
            com.jixiexiaoge.drivingassist.utils.CoordinatePreferences.migrateFloatCoordinates(
                context = this,
                prefsName = "device_prefs",
                keys = listOf("vpPosPointLat", "vpPosPointLon")
            )
            
            Log.i(TAG, "✅ GPS坐标精度升级完成")
        } catch (e: Exception) {
            Log.e(TAG, "❌ GPS坐标迁移失败（不影响功能）", e)
        }
    }
    }
