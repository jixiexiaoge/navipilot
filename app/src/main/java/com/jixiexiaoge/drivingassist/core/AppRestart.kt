package com.jixiexiaoge.drivingassist.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log

/**
 * 冷重启整个 App。
 *
 * 为什么切运行模式必须重启而不是「就地换」：
 * 运行模式决定的是**虚拟屏里拉起哪个 app**，那块屏一旦建好就绑死在某个包上
 * （createVirtualDisplay + launchPackage），没有「换 app 但保留屏」的接口。
 * 就地切换只能做到「数据源换了、画面还是上一个地图」，比不换更糟。
 *
 * 实现要点（为什么不用 `startActivity` 再 `killProcess`）：
 * 先 startActivity 的话新 Activity 会被随后的 killProcess 一起带走，等于没重启。
 * 这里把「拉起的动作」交给 AlarmManager（系统进程持有，App 死了照样触发），
 * 再杀掉自己 —— 300ms 后系统重新拉起 MainActivity，等于一次干净的冷启动。
 */
object AppRestart {
    private const val TAG = "AppRestart"
    private const val REQUEST_CODE = 0x10_21
    private const val LAUNCH_DELAY_MS = 350L

    fun restart(context: Context) {
        val app = context.applicationContext
        // 先收投屏：不停的话虚拟屏和前台服务会挂在新进程之外，
        // 新进程按新模式再建一块，就等于又出现两块屏（正是这次要消灭的东西）。
        runCatching { com.navipilot.amap2tesla.projection.ProjectionService.stop(app) }
            .onFailure { Log.w(TAG, "停止投屏失败（继续重启）: ${it.message}") }

        val launchIntent = Intent(app, com.jixiexiaoge.drivingassist.MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val pending = PendingIntent.getActivity(
            app,
            REQUEST_CODE,
            launchIntent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val alarm = app.getSystemService(AlarmManager::class.java)
        if (alarm == null) {
            // 极少数精简系统取不到 AlarmManager：退化成「只杀进程，用户手动点图标」，
            // 总比把用户留在一个半死的界面上好。
            Log.w(TAG, "AlarmManager 不可用，仅退出进程")
            Handler(Looper.getMainLooper()).postDelayed({ killSelf() }, LAUNCH_DELAY_MS)
            return
        }
        alarm.set(
            AlarmManager.ELAPSED_REALTIME,
            SystemClock.elapsedRealtime() + LAUNCH_DELAY_MS,
            pending,
        )
        Log.i(TAG, "已安排 ${LAUNCH_DELAY_MS}ms 后冷重启")
        // 留一点时间让上面的前台服务停止、Toast 能被看到，再杀进程。
        Handler(Looper.getMainLooper()).postDelayed({ killSelf() }, LAUNCH_DELAY_MS / 2)
    }

    private fun killSelf() {
        Process.killProcess(Process.myPid())
    }
}
