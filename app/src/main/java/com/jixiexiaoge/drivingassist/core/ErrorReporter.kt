package com.jixiexiaoge.drivingassist.core

import android.util.Log

/**
 * 错误上报接口
 * 用于将错误上报到监控平台（如 Firebase Crashlytics）
 * 
 * 当前实现为本地日志记录，后续可替换为真实的监控服务
 */
interface ErrorReporter {
    /**
     * 上报异常
     */
    fun reportException(exception: Exception, tag: String = "ErrorReporter")
    
    /**
     * 上报 Result.Error
     */
    fun reportError(error: Result.Error, tag: String = "ErrorReporter")
    
    /**
     * 记录自定义日志
     */
    fun log(message: String, tag: String = "ErrorReporter")
    
    /**
     * 设置用户标识
     */
    fun setUserId(userId: String)
    
    /**
     * 设置自定义键值对
     */
    fun setCustomKey(key: String, value: Any)
}

/**
 * 默认的错误上报实现：**纯本地**。
 *
 * ## 为什么不做远端上报（2026-11-29 定案）
 *
 * 这里原先是 `TODO: 后续集成 Firebase Crashlytics`，现在明确放弃，三条理由：
 *
 * 1. **合规**：本项目自用，日志里带车牌/目的地/坐标。接第三方崩溃平台等于把行车轨迹
 *    传出去，和"数据只在本机"的前提直接冲突；
 * 2. **可用性**：车机热点常年没有外网，远端上报在最需要它的时候必然失败，
 *    失败本身又会产生新事件，变成噪音循环；
 * 3. **够用**：崩溃栈进 `logcat`，8088 页面与 `adb` 都能取到，排查不缺这一层。
 *
 * 结论：只写 `Log`（保留 tag 与自定义键），**不做任何网络调用**。将来若真需要远端，
 * 应做成"用户显式导出诊断包"，而不是后台静默上报。
 */
class LocalErrorReporter : ErrorReporter {
    private val customKeys = mutableMapOf<String, Any>()
    private var userId: String? = null
    
    override fun reportException(exception: Exception, tag: String) {
        Log.e(tag, "Exception reported: ${exception.message}", exception)
        logCustomKeys(tag)
    }
    
    override fun reportError(error: Result.Error, tag: String) {
        Log.e(tag, """
            Error reported:
            Code: ${error.code.code} - ${error.code.description}
            Message: ${error.message}
            Exception: ${error.exception.javaClass.simpleName}
        """.trimIndent(), error.exception)
        logCustomKeys(tag)
    }
    
    override fun log(message: String, tag: String) {
        Log.d(tag, message)
    }
    
    override fun setUserId(userId: String) {
        this.userId = userId
        Log.d("ErrorReporter", "User ID set: $userId")
    }
    
    override fun setCustomKey(key: String, value: Any) {
        customKeys[key] = value
    }
    
    private fun logCustomKeys(tag: String) {
        if (customKeys.isNotEmpty() || userId != null) {
            Log.d(tag, "Context: userId=$userId, customKeys=$customKeys")
        }
    }
}

/**
 * 全局错误上报器实例
 * 
 * 使用方式：
 * ```kotlin
 * ErrorReporterInstance.reporter.reportException(exception)
 * ```
 */
object ErrorReporterInstance {
    var reporter: ErrorReporter = LocalErrorReporter()
        private set
    
    /**
     * 设置自定义的错误上报器实现
     * 例如：集成 Firebase Crashlytics 后调用
     */
    fun setReporter(newReporter: ErrorReporter) {
        reporter = newReporter
    }
}
