package com.navipilot.amap2tesla.projection

import android.content.Context
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.util.Log
import com.navipilot.amap2tesla.ConnectionMode
import com.navipilot.amap2tesla.ProjectionState
import com.navipilot.amap2tesla.membership.ProjectionPermanentUnlock
import com.navipilot.amap2tesla.network.TeslaVirtualIpService
import com.navipilot.amap2tesla.privileged.PrivilegedBridge

/**
 * App 冷启动时，在**前置条件全部满足**的情况下自动把用户选定的地图投到虚拟屏。
 *
 * 10.2.0：只投 [RunMode] 选中的那一个 —— 高德车机版或腾讯车道级，不再两路并开。
 * 运行模式由主界面启动流程落盘（首次启动会先问用户选哪个），本类只读不写。
 *
 * 为什么可以静默启动：投屏走的是 Shizuku 特权服务（`PrivilegedDisplayService`）
 * 创建虚拟 Display + `launchPackage` 拉起高德车机版，再用 MJPEG 推 HTTP 流；
 * 它**不用 MediaProjection**，所以没有「开始录屏」授权弹窗。唯一需要用户手动
 * 点一次的是 Shizuku 授权和特斯拉模式的 VPN 授权，这两项在条件判定里会被检查。
 *
 * 触发时机由 MainActivityLifecycle 控制：仅冷启动、仅一次、延迟到自检权限弹窗之后。
 * 服务一旦起来，`ProjectionState.serverPort` 非空，实时页的地图卡会自动切到投屏画面
 * （`RealTimePage.mapPaneVisible`），不需要额外跳页。
 */
object AutoProjectionStarter {
    /** 默认开启：用户要的就是「启动 App 自动投屏」，开关在投屏页可关。 */
    const val DEFAULT_ENABLED = true

    private const val TAG = "AutoProjection"
    private const val PREFS = "auto_projection"
    private const val KEY_ENABLED = "auto_start_enabled"
    private const val KEY_LAST_RESULT = "last_result"
    private const val TESLA_VPN_READY_DELAY_MS = 1_500L

    fun isEnabled(context: Context): Boolean =
        preferences(context).getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** 上一次冷启动自动投屏的结果，给投屏页显示「为什么没自动起来」。 */
    fun lastResult(context: Context): String? =
        preferences(context).getString(KEY_LAST_RESULT, null)

    private fun saveLastResult(context: Context, result: String) {
        preferences(context).edit().putString(KEY_LAST_RESULT, result).apply()
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 探测出来的全部前置条件。抽成数据类是为了让 [evaluate] 保持纯函数、可 JVM 单测，
     * 真实探测（Shizuku Binder / PackageManager / VpnService.prepare）都留在 [probe] 里跑 IO 线程。
     */
    data class Environment(
        val supportedAndroid: Boolean,
        val privilegedReady: Boolean,
        val privilegedAuthorized: Boolean,
        /**
         * **当前运行模式**要拉起的那一个地图 app 是否已安装。
         *
         * 10.2.0 起不再固定查高德：腾讯模式下装没装高德与本次投屏无关，
         * 拿「未安装高德车机版」去拦腾讯模式会让人完全找不到原因。
         */
        val targetAppInstalled: Boolean,
        val alreadyRunning: Boolean,
        val permanentlyUnlocked: Boolean,
        val trialRemainingMillis: Long,
        val connectionMode: ConnectionMode,
        val vpnPrepared: Boolean,
        /** 本次要跑哪个模式；缺省高德，保持与单测/旧调用点兼容。 */
        val runMode: RunMode = RunMode.AMAP,
    )

    sealed interface Decision {
        data class Start(
            val mode: ConnectionMode,
            val trialMode: Boolean,
            val runMode: RunMode = RunMode.AMAP,
        ) : Decision

        data class Skip(val reason: String) : Decision
    }

    /** 纯函数：条件判定。顺序即优先级，第一条不满足就直接返回，不做任何副作用。 */
    fun evaluate(env: Environment, enabled: Boolean): Decision = when {
        !enabled -> Decision.Skip("自动投屏已关闭")
        !env.supportedAndroid -> Decision.Skip("系统版本低于 Android 13")
        !env.privilegedReady -> Decision.Skip("特权服务未运行（请开启无线调试）")
        !env.privilegedAuthorized -> Decision.Skip("特权服务未授权")
        !env.targetAppInstalled -> Decision.Skip("未安装${env.runMode.label}（${env.runMode.packageName}）")
        env.alreadyRunning -> Decision.Skip("投屏服务已在运行")
        !env.permanentlyUnlocked && env.trialRemainingMillis <= 0L ->
            Decision.Skip("今日 45 分钟试用额度已用完")
        env.connectionMode == ConnectionMode.TESLA && !env.vpnPrepared ->
            Decision.Skip("特斯拉模式需先手动授权 VPN")
        else -> Decision.Start(env.connectionMode, !env.permanentlyUnlocked, env.runMode)
    }

    /** 同步 IPC / 包查询，必须在 IO 线程调用。所有单点失败都降级为「条件不满足」，不抛。 */
    fun probe(context: Context): Environment {
        val app = context.applicationContext
        val priv = runCatching { PrivilegedBridge.probe(app) }
            .getOrDefault(PrivilegedBridge.Status(ready = false, authorized = false, backend = PrivilegedBridge.Backend.NONE))
        val runMode = RunModePrefs.loadOrDefault(app)
        return Environment(
            supportedAndroid = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
            privilegedReady = priv.ready,
            privilegedAuthorized = priv.authorized,
            targetAppInstalled = runCatching {
                app.packageManager.getPackageInfo(runMode.packageName, 0)
            }.isSuccess,
            alreadyRunning = ProjectionState.running || ProjectionState.serverPort != null,
            permanentlyUnlocked = ProjectionPermanentUnlock.isActive(app),
            trialRemainingMillis = DailyProjectionTrial.remainingMillis(app),
            connectionMode = ConnectionMode.load(app),
            vpnPrepared = runCatching { VpnService.prepare(app) == null }.getOrDefault(false),
            runMode = runMode,
        )
    }

    @Volatile
    private var attemptedThisProcess = false

    /**
     * 冷启动入口，**每个进程只尝试一次**（切后台回来 / 旋转屏幕 / 再次 onResume 都不会重复启动，
     * 也不会重复消耗每日 45 分钟试用额度）。返回 null 表示本进程已经尝试过。
     *
     * 这里不抛任何异常：Android 12+ 从异常时机起 FGS 会抛
     * `ForegroundServiceStartNotAllowedException`，自动启动失败只该记日志，绝不能拖垮 App 启动。
     */
    fun runOnce(context: Context): Decision? {
        synchronized(this) {
            if (attemptedThisProcess) return null
            attemptedThisProcess = true
        }
        val app = context.applicationContext
        val decision = runCatching { evaluate(probe(app), isEnabled(app)) }
            .getOrElse { error ->
                Log.w(TAG, "前置条件检测失败", error)
                Decision.Skip("前置条件检测失败：${error.message ?: error.javaClass.simpleName}")
            }
        when (decision) {
            is Decision.Skip -> {
                Log.i(TAG, "⏭️ 自动投屏跳过：${decision.reason}")
                saveLastResult(app, decision.reason)
            }
            is Decision.Start -> {
                Log.i(
                    TAG,
                    "🚀 自动投屏条件满足：mode=${decision.mode} trial=${decision.trialMode} " +
                        "runMode=${decision.runMode.storageKey}"
                )
                runCatching { startProjection(app, decision) }
                    .onSuccess {
                        saveLastResult(app, "已自动启动（${decision.mode} · ${decision.runMode.label}）· 可在运行状态核对")
                    }
                    .onFailure { error ->
                        Log.w(TAG, "自动启动投屏服务失败", error)
                        saveLastResult(app, "启动失败：${error.message ?: error.javaClass.simpleName}")
                    }
            }
        }
        return decision
    }

    private fun startProjection(context: Context, decision: Decision.Start) {
        // 10.2.0：单屏单模式 —— 副屏恒关，虚拟屏里只跑用户选定的那一个地图。
        val secondary = false
        if (decision.mode == ConnectionMode.TESLA) {
            // 特斯拉模式要先建专用地址，等 VPN 起来才能挂投屏服务。
            // 到这里 vpnPrepared 已为 true，TeslaVirtualIpService.start 不会再弹授权。
            // 10.2.6：就绪判定变严（要求本进程持有有效 fd），单次 postDelayed 会误报，
            // 统一走 whenReady 的限时轮询（自己最多等 3 秒）。
            TeslaVirtualIpService.start(context)
            TeslaVirtualIpService.whenReady(
                context = context,
                initialDelayMillis = TESLA_VPN_READY_DELAY_MS,
                onReady = {
                    ProjectionService.start(
                        context, ConnectionMode.TESLA, decision.trialMode,
                        secondaryEnabled = secondary, runMode = decision.runMode,
                    )
                },
                onTimeout = {
                    Log.w(TAG, "特斯拉专用地址未就绪，放弃本次自动投屏")
                    saveLastResult(context, "特斯拉专用地址未就绪")
                },
            )
        } else {
            ProjectionService.start(
                context, ConnectionMode.LAN, decision.trialMode,
                secondaryEnabled = secondary, runMode = decision.runMode,
            )
        }
    }
}
