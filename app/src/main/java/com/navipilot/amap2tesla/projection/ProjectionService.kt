package com.navipilot.amap2tesla.projection

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.navipilot.amap2tesla.ConnectionMode
import com.navipilot.amap2tesla.DualNavigationCoordinator
import com.navipilot.amap2tesla.ProjectionLayout
import com.navipilot.amap2tesla.ProjectionState
import com.navipilot.amap2tesla.network.TeslaVirtualIpService
import com.navipilot.amap2tesla.privileged.IPrivilegedDisplayService
import com.navipilot.amap2tesla.privileged.PrivilegedBridge
import com.navipilot.amap2tesla.privileged.PrivilegedContract
import com.navipilot.amap2tesla.privileged.parseInterfaceVersion
import com.jixiexiaoge.drivingassist.MainActivity
import com.navipilot.amap2tesla.server.ControlSink
import com.navipilot.amap2tesla.server.LocalProjectionServer
import com.navipilot.amap2tesla.server.LocalProjectionServer.Companion.SLOT_PRIMARY
import com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge
import com.navipilot.amap2tesla.server.LocalProjectionServer.Companion.SLOT_SECONDARY
import com.navipilot.amap2tesla.video.LatestFrameStore
import com.navipilot.amap2tesla.video.MjpegEncoder
import com.navipilot.amap2tesla.video.choosePrimaryProfile
import com.navipilot.amap2tesla.video.chooseSecondaryProfile
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class ProjectionService : Service() {
    /**
     * 一块虚拟屏 = 一个槽位。
     *
     * 9.7 之前服务里 `displayId` / `encoder` / `frameStore` 都是单值，
     * 只能投一路。现在主槽（高德车机版，铺满浏览器）与副槽（高德手机版，画中画）
     * 各自持有独立的一套，互不干扰 —— 副屏挂掉绝不能把主屏一起拖下水。
     */
    private class DisplaySlot(
        val key: String,
        /** 传给 createVirtualDisplay 的名字：同名重建时只会回收自己那块屏。 */
        val displayName: String,
        /**
         * 这块屏里拉起哪个 app。
         *
         * 10.2.0 起是 `var`：主槽按运行模式承载**高德车机版或高德手机版**其中一路，
         * 包名必须在建屏前（`installSlot` 读它之前）按模式写好。
         */
        var packageName: String,
        val fps: Int,
        val quality: Int,
        /** true = 尺寸随浏览器视口协商（主屏）；false = 用固定尺寸（高德手机版必须保持竖屏比例）。 */
        val adaptive: Boolean,
        initialWidth: Int,
        initialHeight: Int,
        initialDensityDpi: Int
    ) {
        val frameStore = LatestFrameStore()
        @Volatile var displayId: Int? = null
        @Volatile var encoder: MjpegEncoder? = null
        @Volatile var width = initialWidth
        @Volatile var height = initialHeight
        @Volatile var densityDpi = initialDensityDpi
    }

    private val primary = DisplaySlot(
        key = SLOT_PRIMARY,
        displayName = DISPLAY_NAME_PRIMARY,
        packageName = AMAP_AUTO_PACKAGE,
        fps = DISPLAY_FPS,
        quality = JPEG_QUALITY,
        adaptive = true,
        initialWidth = DEFAULT_DISPLAY_WIDTH,
        initialHeight = DEFAULT_DISPLAY_HEIGHT,
        initialDensityDpi = DISPLAY_DENSITY_DPI
    )

    @Volatile
    private var secondary: DisplaySlot? = null

    private val pipelineExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "Amap2Tesla-pipeline").apply { isDaemon = true }
        }
    private var server: LocalProjectionServer? = null
    private var privileged: IPrivilegedDisplayService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var displayWatchdog: ScheduledExecutorService? = null
    private var projectionTimeout: ScheduledExecutorService? = null
    @Volatile
    private var destroyed = false

    /**
     * 生命周期代次（10.2.6）：每进一次 [onDestroy] 自增。
     *
     * 解决的是「启动链跑到一半被停」的残留建屏：
     * `installSlot → createVirtualDisplay / launchPackage` 是**阻塞 Binder 调用**（秒级），
     * `destroyed` 只在线程拿到执行权时检查一次，Binder 返回后 onDestroy 早已跑完 ——
     * 新屏建成却没人释放，表现为退出后还在编码耗电。
     *
     * 所以阻塞调用**返回后**还要比对代次：不一致说明这次启动已经作废，
     * 立刻把本次刚建的屏交回系统并中止后续步骤（见 [installSlot] / [startProjectionPipeline]）。
     * 只在 `destroyed` 上打转是不够的：`destroyed` 是布尔量，无法区分
     * 「同一个实例的第几次会话」，而代次可以。
     */
    @Volatile
    private var lifecycleGeneration = 0

    private var finalStatus = "已停止"
    private var connectionMode = ConnectionMode.LAN
    private var maxProjectionDurationMillis: Long? = DAILY_TRIAL_DURATION_MILLIS
    private var trialMode = true
    @Volatile
    private var requestedWidth = DEFAULT_DISPLAY_WIDTH
    @Volatile
    private var requestedHeight = DEFAULT_DISPLAY_HEIGHT
    @Volatile
    private var requestedDensityDpi = DISPLAY_DENSITY_DPI

    /** 视口请求的去抖调度器；每个槽位各有一个代次，只有最新的那条会被执行。 */
    private var viewportDebounce: ScheduledExecutorService? = null

    private val viewportGenerations =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    /** 上次成功重建主屏的时刻（`elapsedRealtime`），用于冷却窗口。 */
    @Volatile
    private var lastInstallAtMs = 0L

    /** 切布局后补发高德手机版导航的定时器（9.9.9，见 [scheduleSecondaryNavigationResume]）。 */
    private val navResumeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val navResumeTask = Runnable { resumeSecondaryNavigation() }

    /** P1-7：等待重建后第一帧的轮询器（跑在主线程，只做一次轻量 sequence 比较）。 */
    private val resizeHandler = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile
    private var firstFrameWatchdog: Runnable? = null

    /** P2-11：最近一次触摸时刻（elapsedRealtime）与已应用的档位签名，用于去重。 */
    @Volatile
    private var lastInteractionAtMs = 0L

    @Volatile
    private var lastAppliedEncodingProfile = ""

    /** 高德手机版副屏是否被用户开启。持久化在 SharedPreferences，下次启动沿用。 */
    @Volatile
    private var secondaryRequested = false

    /**
     * 本次服务的运行模式（10.2.0）。
     *
     * 腾讯模式下**只建主槽**（主槽里拉起高德手机版，尺寸自适应与高德完全一致），
     * 副屏一律不建 —— 这个字段也用来把 `secondaryRequested` 压成 false，
     * 防止老用户存过「副屏开」把第二块屏又带起来。
     */
    @Volatile
    private var runMode: RunMode = RunMode.AMAP

    /**
     * 是否成功进入前台。
     *
     * Android 14+ 对带类型的 FGS 有额外前置权限要求，缺失时 `startForeground` 会抛
     * `SecurityException`，而异常发生在 `onCreate` 里会直接**杀掉进程**（表现为点「投屏」闪退）。
     * 这里兜底：进不了前台就记下失败原因并结束服务，让上层看到状态文本而不是崩溃。
     */
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        ProjectionState.previewFrameStore = primary.frameStore
        ProjectionState.layoutMode = ProjectionLayout.load(this).wire
        // 起始尺寸来自默认值；只有局域网/车机浏览器上报才会改成 external（9.9）。
        ProjectionState.viewportOwner = ProjectionState.VIEWPORT_DEFAULT
        ProjectionState.finishResize()
        ProjectionState.secondaryRunning = false
        ProjectionState.secondaryStatus = if (secondaryRequested) "等待主屏就绪" else "未启用"
        createNotificationChannel()
        foregroundStarted = runCatching {
            startForeground(NOTIFICATION_ID, buildNotification("正在准备增强投屏"))
            true
        }.onFailure { Log.e(TAG, "startForeground rejected", it) }.getOrDefault(false)
        if (!foregroundStarted) {
            // 不 throw：调用方（Activity）会读到 ProjectionState.status 并提示用户
            finalStatus = "错误：系统不允许投屏后台服务，请检查前台服务权限"
            ProjectionState.running = false
            ProjectionState.status = finalStatus
            ProjectionState.previewFrameStore = null
            stopSelf()
            return
        }
        // PARTIAL_WAKE_LOCK 必须有超时：无超时的 acquire() 在服务异常退出（进程被杀、
        // release 路径抛异常）时会一直持有，导致整机无法休眠、耗电飞快。
        // 12 小时远长于任何单次投屏会话，onStartCommand 里会按需续期。
        wakeLock = (getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:projection")
            .apply { acquire(WAKE_LOCK_TIMEOUT_MS) }
    }

    /** 投屏会话续期 wakelock：超时后若服务仍在跑，下一次 start/重建会重新拿锁。 */
    private fun renewWakeLock() {
        val lock = wakeLock ?: return
        runCatching { if (!lock.isHeld) lock.acquire(WAKE_LOCK_TIMEOUT_MS) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted) {
            Log.w(TAG, "Ignoring start command, foreground notification unavailable")
            return START_NOT_STICKY
        }
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            fail("高德投屏仅支持 Android 13 及更高版本")
            return START_NOT_STICKY
        }
        renewWakeLock()
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SECONDARY_ON -> {
                // 腾讯模式是单屏运行，「开启第二块屏」在这套模式下没有意义：
                // 直接吞掉，避免老快捷入口把副屏又唤起来。
                if (runMode.isTencent) {
                    Log.i(TAG, "Ignore SECONDARY_ON: tencent mode is single-screen")
                    return startMode(intent)
                }
                secondaryRequested = true
                SecondaryPrefs.save(this, true)
                // 主屏还没装好就只记偏好：startProjectionPipeline 末尾会自己补上第二块屏，
                // 否则这里抢先建屏会和主屏抢 Shizuku 调用。
                if (primary.encoder != null) runOnPipeline { remote -> startSecondary(remote) }
                return startMode(intent)
            }
            ACTION_SECONDARY_OFF -> {
                secondaryRequested = false
                SecondaryPrefs.save(this, false)
                runOnPipeline { stopSecondary() }
                return startMode(intent)
            }
            ACTION_LAYOUT_CHANGED -> {
                // 腾讯模式没有「两块屏怎么摆」，布局命令一律忽略。
                if (runMode.isTencent) return START_NOT_STICKY
                // 「全屏高德手机版」期间副屏被浏览器拉成了窗口大小；切回分屏/全屏车机版时
                // 必须把它恢复成竖屏基准尺寸，否则分屏里那条窄缝里塞的是一张横屏画面。
                if (secondary != null) runOnPipeline { remote ->
                    reconcileSecondaryForLayout(remote)
                    scheduleSecondaryNavigationResume()
                }
                // P2-11：布局变了，副屏/主屏是否可见也变了，立刻重算编码档位。
                applyEncodingProfiles()
                return START_NOT_STICKY
            }
            ACTION_SECONDARY_NAVI -> {
                // 双地图并行导航：把车机版刚规划出来的目的地（GCJ-02）经 URI 转投给高德手机版副屏。
                val latitude = intent?.getDoubleExtra(EXTRA_NAVI_LAT, 0.0) ?: 0.0
                val longitude = intent?.getDoubleExtra(EXTRA_NAVI_LON, 0.0) ?: 0.0
                val poiName = intent?.getStringExtra(EXTRA_NAVI_NAME) ?: ""
                if (latitude != 0.0 && longitude != 0.0) {
                    runOnPipeline { remote ->
                        launchSecondaryNavigation(remote, latitude, longitude, poiName)
                    }
                }
                return startMode(intent)
            }
            ACTION_START, null -> {
                maxProjectionDurationMillis = intent?.getLongExtra(
                    EXTRA_MAX_DURATION_MILLIS,
                    DAILY_TRIAL_DURATION_MILLIS,
                )?.takeIf { it > 0L }
                trialMode = intent?.getBooleanExtra(EXTRA_TRIAL_MODE, maxProjectionDurationMillis != null)
                    ?: (maxProjectionDurationMillis != null)
                // 运行模式以 intent 为准（启动时已由调用方落盘），逐条命令则回落到持久化值。
                val mode = intent?.getStringExtra(EXTRA_RUN_MODE)?.let { RunMode.fromKey(it) }
                    ?: RunModePrefs.loadOrDefault(this)
                /*
                 * 换模式的兜底拦截（10.2.6）。
                 *
                 * 正常路径由 [ProjectionService.start] 的重入互斥处理：先停旧会话再起新的。
                 * 但万一有人绕过 start() 直接发 ACTION_START，这里**不能**静默地只改
                 * `primary.packageName`：屏上的 app 还是旧的，虚拟屏和投屏服务也都
                 * 还挂在旧会话上 —— 结果就是「选了腾讯、跑着高德」这种最难排查的状态。
                 * 明确拒绝并给出可操作提示，比"半个新会话"安全得多。
                 */
                if (primary.displayId != null && primary.packageName != mode.packageName) {
                    Log.w(
                        TAG,
                        "Refuse in-place run mode switch: ${primary.packageName} → ${mode.packageName}"
                    )
                    ProjectionState.status = "运行模式已切换，请重新点击「投屏」"
                    return START_NOT_STICKY
                }
                applyRunMode(mode)
                secondaryRequested = if (mode.isTencent) false else {
                    intent?.getBooleanExtra(
                        EXTRA_SECONDARY_ENABLED,
                        SecondaryPrefs.load(this)
                    ) ?: SecondaryPrefs.load(this)
                }
                ProjectionState.trialMode = trialMode
                ProjectionState.secondaryStatus = if (secondaryRequested) "等待主屏就绪" else "未启用"
                connectionMode = intent?.getStringExtra(EXTRA_CONNECTION_MODE)
                    ?.let { name -> ConnectionMode.entries.firstOrNull { it.name == name } }
                    ?: ConnectionMode.load(this)
                ProjectionState.connectionModeName = connectionMode.name
                if (connectionMode == ConnectionMode.TESLA && !TeslaVirtualIpService.isReady()) {
                    fail("Tesla 固定访问地址尚未就绪，请重新授权 VPN")
                } else {
                    bindPrivilegedService()
                }
            }
        }
        return START_NOT_STICKY
    }

    /** 副屏开关的 intent 也可能是服务已运行时的第一条命令（例如从通知/页面切换），
     *  此时连接已建立，直接在管道线程里执行即可；没连接就按普通启动流程走。 */
    private fun startMode(intent: Intent?): Int {
        if (privileged == null) {
            bindPrivilegedService()
        }
        reportSecondaryState()
        return START_NOT_STICKY
    }

    /**
     * 把当前运行模式落到槽位上。**必须在 installSlot 之前调用**（建屏那一刻读 `slot.packageName`）。
     *
     * 腾讯模式要压掉副屏：老用户存过「画中画开启」的偏好，不压的话启动时会
     * 在主槽（腾讯）之外再建一块腾讯副屏，等于同一个 app 开两路编码 —— 正是这次要取消的行为。
     */
    private fun applyRunMode(mode: RunMode) {
        runMode = mode
        // 供 start() 的换会话判断与诊断页读取（见 ProjectionState.runModeKey 注释）
        ProjectionState.runModeKey = mode.storageKey
        primary.packageName = mode.packageName
        val (canvasWidth, canvasHeight, canvasDpi) = if (mode.isBydAmap) {
            Triple(BYD_DISPLAY_WIDTH, BYD_DISPLAY_HEIGHT, BYD_DISPLAY_DENSITY_DPI)
        } else {
            Triple(DEFAULT_DISPLAY_WIDTH, DEFAULT_DISPLAY_HEIGHT, DISPLAY_DENSITY_DPI)
        }
        requestedWidth = canvasWidth
        requestedHeight = canvasHeight
        requestedDensityDpi = canvasDpi
        primary.width = canvasWidth
        primary.height = canvasHeight
        primary.densityDpi = canvasDpi
        if (mode.isTencent || mode.isBydAmap) {
            secondaryRequested = false
            ProjectionState.secondaryRunning = false
            ProjectionState.secondaryStatus = "${mode.label}为单屏运行，不启用第二块虚拟屏"
        }
        /*
         * 10.2.3 修复：**两种模式都必须锁成全屏布局**。
         *
         * 浏览器端 `amap2tesla_player.html` 的默认 `data-layout` 是 `split`（左右分栏），
         * 落盘默认值也是 split —— 那是「主屏高德 + 副屏腾讯」双屏时代的默认。
         * 单屏架构下还按 split 摆，唯一那一路画面会被塞进左半栏（右侧留一条空白），
         * 浏览器里看到的就是「画面被压扁、比例完全不对」。
         *
         * 上一版只对腾讯模式强制了 MAP，高德模式仍沿用历史存值，正是这个 bug 的来源。
         * 现在一律强制：单屏只有「铺满」一种布局。
         */
        runCatching {
            com.navipilot.amap2tesla.ProjectionLayout.save(this, com.navipilot.amap2tesla.ProjectionLayout.MAP)
            ProjectionState.broadcastLayout(com.navipilot.amap2tesla.ProjectionLayout.MAP.wire)
        }.onFailure { Log.w(TAG, "锁定全屏布局失败（已忽略）: ${it.message}") }
        Log.i(TAG, "RunMode=${mode.storageKey} primaryPackage=${primary.packageName} secondary=$secondaryRequested")
    }

    /** 单屏模式下只有一块屏，「怎么摆两块屏」的布局概念不适用 → 固定成全屏那一路。 */
    private fun isLayoutLocked(): Boolean = runMode.isTencent || runMode.isBydAmap

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 用户从最近任务里把 app 划掉（真正的「退出」）时，投屏必须跟着收。
     *
     * 不这么做的话，两块虚拟屏和两个高德会一直留在后台：虚拟屏持续编码耗电、
     * 高德还占着导航会话与音频焦点，而 app 界面已经没了，用户完全看不到也点不到。
     * 这里只 stopSelf 即可 —— [onDestroy] 会 release 主副两块虚拟屏，
     * 屏上的高德任务随之销毁（高德进程降级为缓存进程，由系统回收）。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (KeepAlivePrefs.load(this)) {
            Log.i(TAG, "App task removed; keep-alive enabled, keeping background projection alive")
            super.onTaskRemoved(rootIntent)
            return
        }
        Log.i(TAG, "App task removed; shutting down projection and displays")
        ProjectionState.secondaryStatus = "app 已退出，投屏已停止"
        val remote = privileged
        val secondaryDisplayId = ProjectionState.secondaryDisplayId
        val primaryDisplayId = ProjectionState.displayId
        if (remote == null) {
            stopSelf()
            super.onTaskRemoved(rootIntent)
            return
        }
        // 顺序很重要：**先释放虚拟屏**，再收高德，最后才 stopSelf。
        // 实测先 stopSelf 的话，进程在 onDestroy 跑完前就被系统杀掉，
        // 两块虚拟屏会以「UserService 仍持有引用」的形式残留，退出后还在编码。
        // 全部放后台线程：Binder + shell 是阻塞调用，主线程跑会 ANR。
        // releaseDisplay 幂等（displays.remove 拿不到就什么都不做），
        // onDestroy 里再释放一次是安全的。
        Thread({
            runCatching {
                secondaryDisplayId?.let { remote.releaseDisplay(it) }
                primaryDisplayId?.let { remote.releaseDisplay(it) }
            }
            runCatching {
                ProjectionState.secondaryRunning = false
                ProjectionState.secondaryDisplayId = null
                ProjectionState.displayId = null
            }
            runCatching {
                // 10.2.0：只收**本次模式**拉起的那一个 app；另一个地图可能正是用户手里在用的，
                // 顺手 stopPackage 会把它从后台掐掉。副屏存在时才补上腾讯那一路。
                remote.stopPackage(runMode.packageName)
                if (secondaryDisplayId != null && !runMode.isTencent) {
                    remote.stopPackage(SECONDARY_NAVI_PACKAGE)
                }
            }
            stopSelf()
        }, "Amap2Tesla-shutdown").apply { isDaemon = true }.start()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyed = true
        /*
         * 先自增代次，再做清理：任何正在管道线程里跑的启动步骤会在下一个检查点
         * 发现代次已变，把**自己刚建的**资源交回（见 [installSlot]）。
         * 顺序不能反 —— 先清理后自增，会让"检查点刚好落在中间"的那次建屏失去判据。
         */
        lifecycleGeneration++
        cancelFirstFrameWatchdog()
        navResumeHandler.removeCallbacks(navResumeTask)
        ProjectionState.running = false
        ProjectionState.previewFrameStore = null
        ProjectionState.status = "正在停止"
        displayWatchdog?.shutdownNow()
        displayWatchdog = null
        projectionTimeout?.shutdownNow()
        projectionTimeout = null
        synchronized(this) {
            viewportDebounce?.shutdownNow()
            viewportDebounce = null
        }
        val remote = privileged
        secondary?.let { slot -> runCatching { releaseSlot(remote, slot) } }
        secondary = null
        runCatching { releaseSlot(remote, primary) }
        ProjectionState.displayId = null
        ProjectionState.secondaryRunning = false
        ProjectionState.secondaryDisplayId = null
        ProjectionState.secondaryStatus = "已停止"
        runCatching { server?.stop() }
        server = null
        pipelineExecutor.shutdownNow()
        privileged = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        ProjectionState.reset(finalStatus)
        if (connectionMode == ConnectionMode.TESLA) {
            TeslaVirtualIpService.stop(this)
        }
        if (trialMode) {
            DailyProjectionTrial.finish(this)
        }
        super.onDestroy()
    }

    private fun bindPrivilegedService() {
        detectSiblingInstalls()
        if (privileged != null || destroyed || pipelineExecutor.isShutdown) return
        ProjectionState.running = true
        ProjectionState.status = "正在连接特权服务"
        pipelineExecutor.execute {
            if (destroyed) return@execute
            val status = PrivilegedBridge.probe(this)
            Log.i(TAG, "Binding privileged service: backend=${status.backend} ready=${status.ready} auth=${status.authorized} uid=${status.uid}")
            when {
                !status.ready || !status.authorized -> {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        if (!destroyed) fail("特权服务未运行，请在投屏页开启无线调试")
                    }
                }
                else -> {
                    val binders = PrivilegedBridge.acquireDaemonBinders(this)
                    if (binders == null) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            if (!destroyed) fail("内置特权守护进程握手超时，请重新激活无线调试")
                        }
                        return@execute
                    }
                    if (destroyed) return@execute
                    privileged = binders.display
                    startProjectionPipeline()
                }
            }
        }
    }

    /**
     * P0-1：检测设备上是否还装着兄弟包（debug 变体）。
     *
     * 两个包各跑一套 ProjectionService 会抢同一批高德进程与本地服务端口：真机上出现过
     * /health 读数在两个实例之间来回跳、车机版被 watchdog 反复重拉。端口段已经隔离，
     * 但「抢高德」无法靠端口解决，所以这里给出显式警告，用户能一眼看到原因。
     * 只做检测与提示，不阻断启动（用户可能有正当的双包用途）。
     */
    private fun detectSiblingInstalls() {
        // 只列 AndroidManifest <queries> 里声明过的包，否则 Android 11+ 包可见性
        // 会让 getPackageInfo 直接查不到，检测形同虚设。
        val candidates = listOf("$packageName.debug")
        val siblings = candidates.filter { candidate ->
            candidate != packageName && runCatching {
                packageManager.getPackageInfo(candidate, 0)
                true
            }.getOrDefault(false)
        }
        ProjectionState.siblingPackages = siblings.joinToString(",")
        ProjectionState.compatibilityWarning = if (siblings.isEmpty()) "" else
            "检测到并存的安装包：${siblings.joinToString("、")}。" +
                "两套投屏会争抢地图进程，建议只保留一个（本项目 release 包）。"
        if (siblings.isNotEmpty()) {
            Log.w(TAG, "Sibling installs detected: ${ProjectionState.compatibilityWarning}")
        }
    }

    /**
     * P0-2：握手失败（连到覆盖安装前残留的旧 UserService 进程）时的自愈。
     *
     * 只自动重连一次：切到新的 `processNameSuffix` 让 Shizuku 起一个全新进程
     * （不依赖可能失败的 unbind）；若第二次仍是旧版本，才明确报错让用户重启 Shizuku/设备，
     * 而不是无限重连，也不是继续建屏后让新方法静默 RemoteException。
     */
    private fun handleStalePrivilegedService(iface: Int) {
        PrivilegedBridge.shutdownDaemon(this)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (!destroyed) {
                fail(
                    "内置特权守护进程版本过旧（iface=$iface，需要 " +
                        "${PrivilegedContract.INTERFACE_VERSION}），已自动终止，请重新激活"
                )
            }
        }
    }

    /** 在管道线程里安全执行（服务未起来 / 正在销毁时直接丢弃）。 */
    private fun runOnPipeline(block: (IPrivilegedDisplayService) -> Unit) {
        if (destroyed || pipelineExecutor.isShutdown) return
        try {
            pipelineExecutor.execute {
                if (destroyed) return@execute
                val remote = privileged ?: return@execute
                block(remote)
            }
        } catch (error: RejectedExecutionException) {
            Log.w(TAG, "Pipeline task rejected", error)
        }
    }

    /**
     * 本次启动是否仍然有效。
     *
     * 两个条件缺一不可：[destroyed] 挡住"已经开始销毁"，[generation] 挡住
     * "启动步骤在阻塞 Binder 调用里跨过了销毁点"。只查前者是这次修复前的写法，
     * 也正是残留屏的来源。
     */
    private fun isSessionAlive(generation: Int): Boolean =
        !destroyed && generation == lifecycleGeneration

    private fun startProjectionPipeline() {
        if (destroyed || primary.encoder != null || pipelineExecutor.isShutdown) return
        val remote = privileged ?: return
        val generation = lifecycleGeneration
        try {
            pipelineExecutor.execute {
                if (!isSessionAlive(generation)) return@execute
                try {
                    ProjectionState.status = "正在检测虚拟屏能力"
                    val probe = remote.probeCapabilities()
                    Log.i(TAG, "Capability probe: $probe")
                    if (!probe.startsWith("可用")) error(probe)

                    // P0-2：AIDL 接口版本握手。覆盖安装后 Shizuku 的独立 UserService
                    // 进程可能仍是旧 AIDL 实现，此时调用新接口直接 RemoteException。
                    // 旧进程没有 iface= 段 → 解析为 0 → 先解绑重连一次，仍不行就明确报错。
                    val iface = parseInterfaceVersion(probe)
                    ProjectionState.privilegedInterface = iface
                    if (iface < PrivilegedContract.INTERFACE_VERSION) {
                        handleStalePrivilegedService(iface)
                        return@execute
                    }

                    releaseOrphanDisplays(remote)
                    // 探活 + 清孤儿屏都是阻塞调用：先确认会话还在，再动手建屏
                    if (!isSessionAlive(generation)) return@execute
                    if (!installPrimary(remote, requestedWidth, requestedHeight, requestedDensityDpi, generation)) {
                        return@execute
                    }
                    if (!isSessionAlive(generation)) {
                        // 建屏返回后服务被停：这块屏是"刚落成、onDestroy 没见过"的那块
                        runCatching { releaseSlot(remote, primary) }
                        return@execute
                    }
                    val newServer = LocalProjectionServer.startWithFallback(
                        this,
                        { key -> if (key == SLOT_SECONDARY) secondary?.frameStore else primary.frameStore },
                        object : ControlSink {
                            override fun onPointer(
                                slot: String,
                                gestureId: Int,
                                action: Int,
                                x: Float,
                                y: Float,
                                pointerId: Int
                            ): Boolean {
                                // P2-11：有触摸 = 有人在看，接下来 8 秒维持活跃档。
                                lastInteractionAtMs = android.os.SystemClock.elapsedRealtime()
                                val target = slotOf(slot) ?: return false
                                val targetDisplayId = target.displayId ?: return false
                                return try {
                                    remote.injectTouch(
                                        targetDisplayId,
                                        gestureId,
                                        action,
                                        x,
                                        y,
                                        pointerId
                                    )
                                } catch (error: Throwable) {
                                    Log.w(TAG, "Pointer injection failed", error)
                                    false
                                }
                            }

                            override fun onCancel(slot: String, gestureId: Int) {
                                val targetDisplayId = slotOf(slot)?.displayId ?: return
                                runCatching {
                                    remote.cancelTouch(targetDisplayId, gestureId)
                                }.onFailure { error ->
                                    Log.w(TAG, "Pointer cancellation failed", error)
                                }
                            }

                            override fun onKey(slot: String, keyCode: Int): Boolean {
                                val targetDisplayId = slotOf(slot)?.displayId ?: return false
                                return try {
                                    remote.injectKey(targetDisplayId, keyCode)
                                } catch (error: Throwable) {
                                    Log.w(TAG, "Key injection failed", error)
                                    false
                                }
                            }

                            override fun onViewport(
                                slot: String,
                                width: Int,
                                height: Int,
                                dpr: Float
                            ): Boolean {
                                return requestViewportResize(slot, width, height, dpr)
                            }
                        },
                        firstPort = SERVER_PORT,
                        attempts = 1,
                        playerAsset = PLAYER_AMAP,
                    )
                    if (!isSessionAlive(generation)) {
                        // 端口已 bind 成功但会话作废：关掉刚起的 server，别留一个没人管的端口
                        newServer.stop()
                        runCatching { releaseSlot(remote, primary) }
                        return@execute
                    }
                    server = newServer
                    // 布局切换要即时推给已连上的浏览器，不必等前端 1 秒一次的 /health 轮询。
                    ProjectionState.layoutBroadcaster = { layout ->
                        runCatching { newServer.broadcastLayout(layout) }
                    }
                    ProjectionState.accessUrl = newServer.accessUrl(connectionMode)
                    ProjectionState.serverPort = newServer.activePort
                    runCatching {
                        com.jixiexiaoge.drivingassist.tencentcar.logcat.EngineLogProbe.ensureStarted(this)
                    }.onFailure { Log.w(TAG, "引擎采集启动失败（不影响投屏）", it) }

                    if (runMode.isTencent) {
                        runCatching {
                            TencentNaviBridge.ensureStarted(this)
                        }
                    }
                    if (!isSessionAlive(generation)) {
                        runCatching { server?.stop() }
                        server = null
                        runCatching { releaseSlot(remote, primary) }
                        return@execute
                    }
                    ProjectionState.running = true
                    ProjectionState.status = "投屏已启动，等待车机浏览器"
                    scheduleProjectionTimeout()
                    updateNotification("车机打开 ${ProjectionState.accessUrl}")
                    startDisplayWatchdog(remote)

                    // 副屏放在主屏稳定之后再起：主屏失败就整单失败，副屏失败只降级。
                    // 10.2.0：腾讯模式单屏运行，副屏一律不建（`secondaryRequested` 已被压成 false，
                    // 这里再挡一次，防止任何路径把它重新置 true）。
                    if (secondaryRequested && !runMode.isTencent) startSecondary(remote, generation)
                } catch (error: Throwable) {
                    // 会话已作废时不再 fail()：那会把状态写成"错误"并再次 stopSelf，
                    // 覆盖掉用户看到的"已停止"，也会让下一次启动读到脏状态。
                    if (isSessionAlive(generation)) {
                        fail(if (error is java.net.BindException) "投屏端口 $SERVER_PORT 被占用" else error.rootMessage())
                    }
                }
            }
        } catch (error: RejectedExecutionException) {
            if (isSessionAlive(generation)) {
                fail("投屏启动任务未能提交：${error.rootMessage()}")
            }
        }
    }

    private fun slotOf(key: String): DisplaySlot? = when (key) {
        SLOT_SECONDARY -> secondary
        else -> primary.takeIf { it.displayId != null }
    }

    private fun requestViewportResize(slotKey: String, width: Int, height: Int, dpr: Float): Boolean {
        val secondarySlot = slotKey == SLOT_SECONDARY
        /*
         * 主屏尺寸由 applyRunMode 选定，不随浏览器视口改变。
         *
         * 用户要求「虚拟屏就是 960×720」，而此前主屏是 adaptive 的：浏览器窗口多大，
         * 虚拟屏就被协商成多大（只锁 4:3）。于是同一套投屏在
         * 「App 内嵌预览（约 348dp 宽）」「手机浏览器」「PC 浏览器」里尺寸全都不同，
         * 两台机器对比时看起来就像「强制按窗口的物理分辨率布局」—— 因为事实如此。
         *
         * 现在主屏直接忽略视口请求，尺寸只由常量决定：
         * 窗口大就等比放大看（清晰度靠 contain 缩放），窗口小就等比缩小，
         * 但虚拟屏本身保持当前地图模式/设备形态选定的画布。
         *
         * 副屏（腾讯竖屏 608×1312）仍保留协商：它本来就是给「全屏手机画面」用的，
         * 尺寸得跟显示区域走，而且单屏架构下基本不会被创建。
         */
        if (!secondarySlot) {
            return width >= MIN_VIEWPORT_WIDTH && height >= MIN_VIEWPORT_HEIGHT
        }
        val target = secondary ?: return false
        // 副屏跑的是**高德手机版**，逻辑宽基准必须用手机档位（360dp），
        // 不能沿用主屏车机版的 800dp：同样 1360px 宽，800dp → 272dpi（高德手机版控件小一半、
        // 地图信息过密），360dp → 604dpi 才是手机 App 该有的排版密度。
        var size = normalizeViewport(
            width,
            height,
            dpr,
            if (secondarySlot) SECONDARY_LOGICAL_WIDTH_DP else TARGET_LOGICAL_WIDTH_DP,
            // 副屏是高德手机版的竖屏形态（608:1312），不能套主屏的横屏比例，
            // 否则 0.463 的画面会被裁成 1.333，直接变形。
            if (secondarySlot) SECONDARY_DISPLAY_WIDTH.toDouble() / SECONDARY_DISPLAY_HEIGHT
            else TARGET_ASPECT,
        ) ?: return false
        if (secondarySlot && ProjectionState.layoutMode == ProjectionLayout.PHONE.wire) {
            // 9.9.9「全屏高德手机版」= 让高德按**折叠屏/平板的大屏形态**铺开，不是把一部
            // 359dp 宽的手机拉大。高德（以及绝大多数大屏适配）判据是
            // `smallestScreenWidthDp ≥ 600`，只看宽度的话 16:9 的区域高度只有
            // ~380dp，smallest=380 仍然走手机竖屏排版 —— 画面是铺满了，形态还是手机。
            // 所以按**短边**反推密度，让短边在 dp 上刚好到大屏门槛。
            val shortest = minOf(size.width, size.height)
            val wideDpi = (160.0 * shortest / SECONDARY_LARGE_SCREEN_MIN_DP).toInt()
                .coerceIn(MIN_DENSITY_DPI, MAX_DENSITY_DPI)
            size = size.copy(densityDpi = wideDpi)
        }
        if (destroyed || pipelineExecutor.isShutdown) return false
        if (isSameSlotSize(target, size)) {
            return true
        }
        // 冷却：刚重建完的 [VIEWPORT_COOLDOWN_MS] 内，只有「尺寸几乎没变」的请求会被丢掉。
        // 外部浏览器接入时会连发 2~3 条视口（初始 → 布局生效 → 窗口稳定），
        // 如果不合并，每一条都要 release + create + 重新拉起高德，
        // 用户看到的就是「投屏一直在重启」，十几秒都出不来图。
        val sinceLastInstall = android.os.SystemClock.elapsedRealtime() - lastInstallAtMs
        if (lastInstallAtMs > 0 && sinceLastInstall < VIEWPORT_COOLDOWN_MS &&
            isSameSlotSize(target, size, tolerance = COOLDOWN_SIZE_TOLERANCE_PX)
        ) {
            Log.i(
                TAG,
                "Viewport resize ignored during cooldown: slot=$slotKey ${size.width}x${size.height}"
            )
            return true
        }
        // 去抖：把 [VIEWPORT_DEBOUNCE_MS] 内到达的多条请求合并成最后一条。
        val generation = slotGeneration(slotKey).incrementAndGet()
        scheduleViewportApply(slotKey, generation, size)
        return true
    }

    /** 每个槽位一个代次：主屏的去抖不能被副屏的请求顶掉，反之亦然。 */
    private fun slotGeneration(slotKey: String): java.util.concurrent.atomic.AtomicInteger =
        viewportGenerations.getOrPut(slotKey) { java.util.concurrent.atomic.AtomicInteger(0) }

    private fun isSameSlotSize(
        slot: DisplaySlot,
        size: DisplaySize,
        tolerance: Int = MIN_RESIZE_DELTA
    ): Boolean =
        abs(size.width - slot.width) < tolerance &&
            abs(size.height - slot.height) < tolerance &&
            abs(size.densityDpi - slot.densityDpi) < MIN_RESIZE_DPI_DELTA

    /**
     * 延迟 [VIEWPORT_DEBOUNCE_MS] 后再执行，期间来的新请求会顶掉旧的。
     *
     * 用独立的单线程调度器而不是 sleep：重建本身是在 pipeline 线程里串行跑的，
     * 如果在那儿 delay 会把副屏开关、停止命令一起堵住。
     */
    private fun scheduleViewportApply(slotKey: String, generation: Int, size: DisplaySize) {
        val scheduler = synchronized(this) {
            if (viewportDebounce == null || viewportDebounce!!.isShutdown) {
                viewportDebounce = Executors.newSingleThreadScheduledExecutor { task ->
                    Thread(task, "Amap2Tesla-viewport").apply { isDaemon = true }
                }
            }
            viewportDebounce!!
        }
        runCatching {
            scheduler.schedule(
                { applyViewportIfCurrent(slotKey, generation, size) },
                VIEWPORT_DEBOUNCE_MS,
                TimeUnit.MILLISECONDS
            )
        }.onFailure { error ->
            Log.w(TAG, "Viewport debounce scheduling failed", error)
        }
    }

    private fun applyViewportIfCurrent(slotKey: String, generation: Int, size: DisplaySize) {
        if (destroyed || pipelineExecutor.isShutdown) return
        // 后面又来了更新的尺寸：这次直接作废，只保留最后一次。
        if (slotGeneration(slotKey).get() != generation) return
        try {
            pipelineExecutor.execute {
                if (destroyed || slotGeneration(slotKey).get() != generation) return@execute
                val remote = privileged ?: return@execute
                // 本任务的会话代次（与上面视口去抖的 generation 不是一回事）
                val session = lifecycleGeneration
                if (!isSessionAlive(session)) return@execute
                val slot = resolveSlot(slotKey) ?: return@execute
                if (isSameSlotSize(slot, size)) return@execute
                val previousWidth = slot.width.takeIf { it > 0 } ?: DEFAULT_DISPLAY_WIDTH
                val previousHeight = slot.height.takeIf { it > 0 } ?: DEFAULT_DISPLAY_HEIGHT
                val previousDensity = slot.densityDpi.takeIf { it > 0 } ?: DISPLAY_DENSITY_DPI
                val primarySlot = slot.key != SLOT_SECONDARY
                if (primarySlot) {
                    ProjectionState.status = "正在适配浏览器 ${size.width}×${size.height}"
                } else {
                    ProjectionState.secondaryStatus = "正在适配窗口 ${size.width}×${size.height}"
                }
                try {
                    // 9.9.9：先原地改尺寸 —— 屏上的高德（高德手机版导航中尤其重要）只是收到一次
                    // 配置变更、按新尺寸重排，进程不重启、路线不丢。系统拒绝才退回重建。
                    val inPlace = resizeSlotInPlace(remote, slot, size.width, size.height, size.densityDpi)
                    if (!inPlace) {
                        // 返回 false = 建屏期间会话被停（屏已由 installSlot 交回），后面的状态一律不写
                        if (!installSlot(remote, slot, size.width, size.height, size.densityDpi, session)) {
                            return@execute
                        }
                    }
                    publishSlotState(slot)
                    if (primarySlot) {
                        ProjectionState.status = "投屏已启动，已适配浏览器"
                        updateNotification("已适配浏览器 ${size.width}×${size.height}")
                    } else {
                        ProjectionState.secondaryStatus = "高德手机版已就绪（副屏）"
                    }
                } catch (resizeError: Throwable) {
                    // 会话已作废：既不要"恢复原尺寸"，也不要 fail()（会把状态改写成错误）
                    if (!isSessionAlive(session)) return@execute
                    Log.e(TAG, "Viewport resize failed; restoring previous size", resizeError)
                    if (primarySlot) {
                        requestedWidth = previousWidth
                        requestedHeight = previousHeight
                        requestedDensityDpi = previousDensity
                    }
                    try {
                        if (!installSlot(remote, slot, previousWidth, previousHeight, previousDensity, session)) {
                            return@execute
                        }
                        publishSlotState(slot)
                        if (primarySlot) {
                            ProjectionState.status = "浏览器尺寸适配失败，已恢复原尺寸"
                            updateNotification(ProjectionState.status)
                        } else {
                            ProjectionState.secondaryStatus = "高德手机版窗口适配失败，已恢复原尺寸"
                        }
                    } catch (restoreError: Throwable) {
                        resizeError.addSuppressed(restoreError)
                        // 主屏恢复失败才整体算失败；副屏是可选增强，降级即可。
                        if (primarySlot) {
                            fail("浏览器尺寸适配失败：${resizeError.rootMessage()}")
                        } else {
                            ProjectionState.secondaryStatus =
                                "高德手机版窗口适配失败：${restoreError.rootMessage()}"
                        }
                    }
                }
            }
        } catch (error: RejectedExecutionException) {
            if (!destroyed) {
                Log.w(TAG, "Viewport resize ignored because projection is stopping", error)
            }
        }
    }

    private fun resolveSlot(slotKey: String): DisplaySlot? =
        if (slotKey == SLOT_SECONDARY) secondary else primary.takeIf { it.displayId != null }

    /**
     * 布局变化后把副屏尺寸校回「该有的样子」。
     *
     * 只有「全屏高德手机版」允许副屏跟着窗口走；一旦回到分屏或全屏车机版，
     * 副屏必须回到 608×1312 竖屏基准 —— 否则分屏左侧那条窄缝里塞的是一张
     * 横屏画面，高德手机版 App 自己也会按横屏重排，看着完全不对。
     */
    private fun reconcileSecondaryForLayout(remote: IPrivilegedDisplayService) {
        val slot = secondary ?: return
        if (ProjectionState.layoutMode == ProjectionLayout.PHONE.wire) return
        if (slot.width == SECONDARY_DISPLAY_WIDTH &&
            slot.height == SECONDARY_DISPLAY_HEIGHT &&
            slot.densityDpi == SECONDARY_DENSITY_DPI
        ) {
            return
        }
        try {
            // 从「全屏高德手机版」切回分屏：优先原地改回竖屏基准，导航中的高德手机版不用重开。
            if (!resizeSlotInPlace(
                    remote,
                    slot,
                    SECONDARY_DISPLAY_WIDTH,
                    SECONDARY_DISPLAY_HEIGHT,
                    SECONDARY_DENSITY_DPI
                )
            ) {
                // 返回 false = 建屏期间会话被停，此时不要再写任何 ProjectionState
                if (!installSlot(
                        remote,
                        slot,
                        SECONDARY_DISPLAY_WIDTH,
                        SECONDARY_DISPLAY_HEIGHT,
                        SECONDARY_DENSITY_DPI
                    )
                ) {
                    return
                }
            }
            publishSlotState(slot)
            ProjectionState.secondaryStatus = "高德手机版已就绪（副屏）"
            Log.i(
                TAG,
                "Secondary restored to ${SECONDARY_DISPLAY_WIDTH}x$SECONDARY_DISPLAY_HEIGHT"
            )
        } catch (error: Throwable) {
            ProjectionState.secondaryStatus = "高德手机版恢复竖屏失败：${error.rootMessage()}"
            Log.e(TAG, "Secondary restore failed", error)
        }
    }

    private fun launchSecondaryNavigation(
        remote: IPrivilegedDisplayService,
        latitude: Double,
        longitude: Double,
        poiName: String,
    ) {
        val displayId = secondary?.displayId ?: return
        val uri = "androidamap://navi?sourceApplication=Navipilot&lat=$latitude&lon=$longitude&dev=0&style=2"
        val exitCode = runCatching {
            remote.startActivityOnDisplayVerbose(displayId, Intent.ACTION_VIEW, uri, SECONDARY_NAVI_PACKAGE)
                .exitCodeFromVerbose()
        }.getOrElse { error ->
            Log.e(TAG, "Secondary navigation launch failed", error)
            -1
        }
        ProjectionState.secondaryStatus = if (exitCode == 0) {
            applyEncodingProfiles()
            "已发送手机版高德导航请求：${poiName.ifBlank { "目的地" }}"
        } else {
            "并行导航发送失败（exit=$exitCode）"
        }
    }

    /**
     * 切布局后补发一次高德手机版导航（9.9.9）。
     *
     * 「全屏高德手机版」要把副屏改成折叠屏大屏尺寸，高德会按大屏重排；系统拒绝原地 resize
     * 时还会走重建。两种情况下导航都可能断掉 —— 用户不用再按一次「回家」：
     * 车机版 10001 引导流里本来就有当前目的地，隔几秒按同一个 URI 再发一次，
     * 高德手机版就会自动重新起导航（[DualNavigationCoordinator.activeDestination] 只在
     * 车机版确实在导航时才给坐标，导航结束后不会乱起）。
     */
    private fun scheduleSecondaryNavigationResume() {
        navResumeHandler.removeCallbacks(navResumeTask)
        if (DualNavigationCoordinator.activeDestination() == null) return
        navResumeHandler.postDelayed(navResumeTask, SECONDARY_NAV_RESUME_DELAY_MS)
    }

    private fun resumeSecondaryNavigation() {
        if (ProjectionState.layoutMode == ProjectionLayout.MAP.wire) return
        val destination = DualNavigationCoordinator.activeDestination() ?: return
        runOnPipeline { remote ->
            if (ProjectionState.layoutMode == ProjectionLayout.MAP.wire) return@runOnPipeline
            Log.i(TAG, "Resuming secondary navigation after layout switch: ${destination.third}")
            launchSecondaryNavigation(remote, destination.first, destination.second, destination.third)
        }
    }

    private fun String.exitCodeFromVerbose(): Int =
        Regex("exit=(-?\\d+)").find(this)?.groupValues?.get(1)?.toIntOrNull() ?: -1

    /** 把槽位的实际尺寸写回全局状态，供 UI / `/health` / 卡片宽高比读取。 */
    private fun publishSlotState(slot: DisplaySlot) {
        if (slot.key == SLOT_SECONDARY) {
            ProjectionState.secondaryDisplayId = slot.displayId
            ProjectionState.secondaryWidth = slot.width
            ProjectionState.secondaryHeight = slot.height
            ProjectionState.secondaryDensityDpi = slot.densityDpi
        } else {
            ProjectionState.displayId = slot.displayId
            ProjectionState.width = slot.width
            ProjectionState.height = slot.height
            ProjectionState.densityDpi = slot.densityDpi
            ProjectionState.targetFps = slot.fps
        }
    }


    /**
     * 清理**本进程没持有**的同名虚拟屏（10.2.4）。
     *
     * 实测现场：vivo 上同时挂着两块 `MapProjection`（1280×960 的新屏 + 1180×920 的旧屏），
     * 旧屏是上一次进程被杀时没来得及 `releaseDisplay` 留下来的孤儿 —— 它还占着一份
     * ImageReader + 编码线程，白白吃掉一个核，用户看到的却是「一切正常」。
     *
     * AIDL 没有「列出我的所有屏」的接口（加接口要升 INTERFACE_VERSION、重编特权服务），
     * 但 `DisplayManager` 在 App 侧就能枚举全部 display，按名字 + 不在当前持有集合里
     * 两个条件即可精确识别孤儿。
     *
     * 只在主屏安装之前调用一次：此时本进程还没建屏，`primary.displayId` 为 null，
     * 任何同名的屏都必然是上一轮残留。
     */
    private fun releaseOrphanDisplays(remote: IPrivilegedDisplayService) {
        val manager = runCatching {
            getSystemService(android.hardware.display.DisplayManager::class.java)
        }.getOrNull() ?: return
        val keep = setOfNotNull(primary.displayId, secondary?.displayId)
        manager.displays.forEach { display ->
            val name = display.name
            if (name != DISPLAY_NAME_PRIMARY && name != DISPLAY_NAME_SECONDARY) return@forEach
            if (display.displayId in keep) return@forEach
            Log.i(TAG, "Releasing orphan virtual display: $name id=${display.displayId}")
            runCatching { remote.releaseDisplay(display.displayId) }
                .onFailure { Log.w(TAG, "Orphan release failed for id=${display.displayId}", it) }
        }
    }

    /**
     * 建主屏。返回 **false = 本次会话在建屏期间已作废**（屏已自行交回，调用方直接结束）。
     *
     * 用返回值而不是抛异常：作废是**正常的生命周期事件**（用户点了停止），不是错误。
     * 抛异常会落进各调用点的 `catch (Throwable)` 里被当成失败，进而写出"错误：…"
     * 状态、甚至再 stopSelf 一次，把用户看到的"已停止"覆盖掉。
     */
    private fun installPrimary(
        remote: IPrivilegedDisplayService,
        width: Int,
        height: Int,
        densityDpi: Int,
        generation: Int = lifecycleGeneration,
    ): Boolean {
        ProjectionState.status = "正在创建 ${width}×${height} ${runMode.label}虚拟屏"
        if (!installSlot(remote, primary, width, height, densityDpi, generation)) return false
        ProjectionState.displayId = primary.displayId
        ProjectionState.width = width
        ProjectionState.height = height
        ProjectionState.densityDpi = densityDpi
        ProjectionState.targetFps = primary.fps
        Log.i(TAG, "Primary display ready: id=${primary.displayId} ${width}x$height")
        return true
    }

    /**
     * 高德手机版副屏。尺寸固定为 608×1312@300dpi（≈324×700dp 逻辑视口，接近小屏手机），
     * 因为高德手机版是竖屏应用，尺寸必须跟浏览器视口脱钩，否则画中画里会被拉成横屏。
     */
    private fun startSecondary(remote: IPrivilegedDisplayService, generation: Int = lifecycleGeneration) {
        if (!isSessionAlive(generation)) return
        if (secondary?.displayId != null) {
            reportSecondaryState()
            return
        }
        ProjectionState.secondaryStatus = "正在创建高德手机版虚拟屏"
        val slot = DisplaySlot(
            key = SLOT_SECONDARY,
            displayName = DISPLAY_NAME_SECONDARY,
            packageName = SECONDARY_NAVI_PACKAGE,
            fps = SECONDARY_FPS,
            quality = SECONDARY_JPEG_QUALITY,
            adaptive = false,
            initialWidth = SECONDARY_DISPLAY_WIDTH,
            initialHeight = SECONDARY_DISPLAY_HEIGHT,
            initialDensityDpi = SECONDARY_DENSITY_DPI
        )
        try {
            if (!installSlot(
                    remote,
                    slot,
                    SECONDARY_DISPLAY_WIDTH,
                    SECONDARY_DISPLAY_HEIGHT,
                    SECONDARY_DENSITY_DPI,
                    generation,
                )
            ) {
                return
            }
            secondary = slot
            ProjectionState.secondaryRunning = true
            ProjectionState.secondaryStatus = "高德手机版已就绪（副屏）"
            ProjectionState.secondaryDisplayId = slot.displayId
            ProjectionState.secondaryWidth = SECONDARY_DISPLAY_WIDTH
            ProjectionState.secondaryHeight = SECONDARY_DISPLAY_HEIGHT
            ProjectionState.secondaryDensityDpi = SECONDARY_DENSITY_DPI
            ProjectionState.secondaryTargetFps = SECONDARY_FPS
            Log.i(
                TAG,
                "Secondary display ready: id=${slot.displayId} " +
                    "${SECONDARY_DISPLAY_WIDTH}x$SECONDARY_DISPLAY_HEIGHT@$SECONDARY_DENSITY_DPI"
            )
            updateNotification("已开启高德手机版画中画")
        } catch (error: Throwable) {
            ProjectionState.secondaryRunning = false
            ProjectionState.secondaryStatus = "高德手机版副屏启动失败：${error.rootMessage()}"
            ProjectionState.secondaryDisplayId = null
            Log.e(TAG, "Secondary display failed", error)
            runCatching { slot.encoder?.close() }
        }
    }

    private fun stopSecondary() {
        val slot = secondary ?: run {
            ProjectionState.secondaryRunning = false
            ProjectionState.secondaryStatus = "未启用"
            return
        }
        secondary = null
        releaseSlot(privileged, slot)
        ProjectionState.secondaryRunning = false
        ProjectionState.secondaryStatus = "已关闭"
        ProjectionState.secondaryDisplayId = null
        ProjectionState.secondaryWidth = 0
        ProjectionState.secondaryHeight = 0
        Log.i(TAG, "Secondary display released")
        runCatching { updateNotification("高德手机版画中画已关闭") }
    }

    private fun reportSecondaryState() {        ProjectionState.secondaryRunning = secondary?.displayId != null
        if (secondaryRequested && !ProjectionState.secondaryRunning &&
            ProjectionState.secondaryStatus == "未启用"
        ) {
            ProjectionState.secondaryStatus = "等待主屏就绪"
        }
    }

    private fun releaseSlot(remote: IPrivilegedDisplayService?, slot: DisplaySlot) {
        val displayId = slot.displayId
        slot.displayId = null
        if (displayId != null) {
            runCatching { remote?.releaseDisplay(displayId) }
        }
        slot.frameStore.clear()
        val encoder = slot.encoder
        slot.encoder = null
        runCatching { encoder?.close() }
    }

    /**
     * 原地改尺寸：优先让屏上的 App 自己按新尺寸重排（**进程不动、导航不丢**），
     * 系统拒绝时才返回 false，由调用方退回 release + create + 重新拉起。
     *
     * 9.9.9 之前 cut 到「全屏高德手机版」是整屏重建，高德手机版会被杀掉重开：
     * 导航中的路线直接没了，用户看到的就是「切个布局导航断了」。
     */
    private fun resizeSlotInPlace(
        remote: IPrivilegedDisplayService,
        slot: DisplaySlot,
        width: Int,
        height: Int,
        densityDpi: Int
    ): Boolean {
        val displayId = slot.displayId ?: return false
        val newEncoder = MjpegEncoder(
            width = width,
            height = height,
            frameStore = slot.frameStore,
            fps = slot.fps,
            quality = slot.quality
        )
        val code = runCatching {
            remote.resizeDisplay(displayId, width, height, densityDpi, newEncoder.surface)
        }.getOrElse { error ->
            Log.w(TAG, "In-place resize failed for ${slot.key}", error)
            -1
        }
        if (code != 0) {
            runCatching { newEncoder.close() }
            Log.i(TAG, "In-place resize rejected for ${slot.key} (code=$code); rebuilding")
            return false
        }
        val oldEncoder = slot.encoder
        slot.encoder = newEncoder
        slot.width = width
        slot.height = height
        slot.densityDpi = densityDpi
        runCatching { oldEncoder?.close() }
        lastInstallAtMs = android.os.SystemClock.elapsedRealtime()
        Log.i(TAG, "Slot ${slot.key} resized in place: ${width}x$height@${densityDpi}dpi (no relaunch)")
        applyEncodingProfiles()
        return true
    }

    /**
     * P1-7：重建后等第一帧。
     *
     * `installSlot` 刻意保留 frameStore 旧帧，所以「屏建好了」不等于「出图了」。
     * 这里用 frameStore 的 sequence 判断新帧是否到达（不额外解码、不碰编码链路）：
     * 到达则结束 resizing；超过 12 秒仍未到达则标记超时，
     * 前端显示「适配超时 + 重试」按钮，避免一直卡在「正在适配分辨率」。
     */
    private fun scheduleFirstFrameWatchdog(slot: DisplaySlot, previousSequence: Long) {
        cancelFirstFrameWatchdog()
        val task = object : Runnable {
            private var attempts = 0
            override fun run() {
                if (destroyed) return
                val sequence = runCatching { slot.frameStore.metrics().sequence }.getOrDefault(0L)
                when {
                    sequence > previousSequence -> {
                        ProjectionState.finishResize()
                        firstFrameWatchdog = null
                        Log.i(TAG, "First frame arrived for ${slot.key}; resize complete")
                    }
                    attempts >= FIRST_FRAME_MAX_ATTEMPTS -> {
                        ProjectionState.finishResize(timedOut = true)
                        firstFrameWatchdog = null
                        ProjectionState.status = "虚拟屏已就绪，但等待高德首帧超时"
                        Log.w(TAG, "First frame timeout for ${slot.key}; viewer gets retry")
                    }
                    else -> {
                        attempts++
                        resizeHandler.postDelayed(this, FIRST_FRAME_POLL_MS)
                    }
                }
            }
        }
        firstFrameWatchdog = task
        resizeHandler.postDelayed(task, FIRST_FRAME_POLL_MS)
    }

    private fun cancelFirstFrameWatchdog() {
        firstFrameWatchdog?.let { resizeHandler.removeCallbacks(it) }
        firstFrameWatchdog = null
    }

    /**
     * 建（或重建）一块槽位的虚拟屏。
     *
     * 返回 **false = 建屏期间会话被停**：本次刚建的屏已经交回系统，调用方必须立刻结束，
     * 不能再写 ProjectionState / 继续后续步骤（详见 [lifecycleGeneration]）。
     */
    private fun installSlot(
        remote: IPrivilegedDisplayService,
        slot: DisplaySlot,
        width: Int,
        height: Int,
        densityDpi: Int,
        generation: Int = lifecycleGeneration,
    ): Boolean {
        /*
         * 10.2.5 关键修复：重建前**必须释放这块槽位原来的屏**。
         *
         * 原实现只做 `slot.displayId = null` 就把旧 id 丢了，从没调用过 releaseDisplay ——
         * 于是每重建一次（改分辨率、换模式、watchdog 兜底）就多挂一块孤儿虚拟屏。
         * 实测 vivo 上同时挂着 1180×920 和 1280×960 两块 MapProjection，
         * 两块都在跑 ImageReader + 编码线程，白吃一个核，界面却显示「一切正常」。
         */
        val previousDisplayId = slot.displayId
        slot.displayId = null
        if (previousDisplayId != null) {
            runCatching { remote.releaseDisplay(previousDisplayId) }
                .onFailure { Log.w(TAG, "释放旧虚拟屏失败 id=$previousDisplayId", it) }
        }
        // 刻意**不清空** frameStore：重建一次要等高德冷启动 5~10 秒，
        // 清空会让内嵌预览和车机浏览器整块黑掉，体感就是「投屏坏了」。
        // 保留最后一帧，用户看到的是旧画面短暂冻结；新屏第一帧到达后自然覆盖。
        // （旧帧的宽高比和新屏可能不同，前端是 object-fit: contain，最多轻微拉伸。）
        // P1-7：重建拆成「建屏 → 拉起高德 → 等首帧」三个阶段，前端能显示进度与耗时。
        cancelFirstFrameWatchdog()
        ProjectionState.beginResize(ProjectionState.RESIZE_PHASE_CREATING)
        // 重建前的帧序号：新屏第一帧到达后 sequence 才会增长，据此判定「真的出图了」。
        val previousSequence = runCatching { slot.frameStore.metrics().sequence }.getOrDefault(0L)

        val newEncoder = MjpegEncoder(
            width = width,
            height = height,
            frameStore = slot.frameStore,
            fps = slot.fps,
            quality = slot.quality
        )
        try {
            // 文案按当前模式取，别写死「高德车机版」——腾讯模式下会显示成高德，误导排查。
            ProjectionState.status = "正在创建 ${width}×${height} ${runMode.label}虚拟屏"
            val newDisplayId = remote.createVirtualDisplay(
                slot.displayName,
                width,
                height,
                densityDpi,
                slot.fps.toFloat(),
                newEncoder.surface
            )
            if (newDisplayId < 0) error("系统未能创建虚拟 Display")

            /*
             * ★ 建屏是秒级阻塞 Binder 调用。返回时服务可能已经销毁 —— 此时 onDestroy
             * 早就把「当时已知的」屏释放完了，这块新屏它从没见过，只能由这里交回。
             * 不交回的后果：投屏"停止"后虚拟屏继续编码耗电，且下次启动会被当成孤儿屏
             * （releaseOrphanDisplays 能兜住，但那是下一轮才生效）。
             */
            if (!isSessionAlive(generation)) {
                runCatching { remote.releaseDisplay(newDisplayId) }
                newEncoder.close()
                ProjectionState.finishResize()
                Log.i(TAG, "Discard display $newDisplayId: session stopped while creating")
                return false
            }

            ProjectionState.updateResizePhase(ProjectionState.RESIZE_PHASE_LAUNCHING)
            ProjectionState.status = if (slot.adaptive) {
                "正在虚拟屏中启动高德车机版"
            } else {
                "正在虚拟屏中启动${runMode.label}"
            }
            if (!remote.launchPackage(newDisplayId, slot.packageName)) {
                remote.releaseDisplay(newDisplayId)
                error("无法在虚拟屏启动 ${slot.packageName}")
            }
            // launchPackage 同样是阻塞调用，返回后再复核一次（窗口更窄，但代价只有一次比较）
            if (!isSessionAlive(generation)) {
                runCatching { remote.releaseDisplay(newDisplayId) }
                newEncoder.close()
                ProjectionState.finishResize()
                Log.i(TAG, "Discard display $newDisplayId: session stopped while launching app")
                return false
            }
            val oldEncoder = slot.encoder
            slot.encoder = newEncoder
            slot.displayId = newDisplayId
            slot.width = width
            slot.height = height
            slot.densityDpi = densityDpi
            runCatching { oldEncoder?.close() }
            lastInstallAtMs = android.os.SystemClock.elapsedRealtime()
            // P1-7：屏建好 ≠ 有画面。保持 resizing=true 直到 frameStore 收到新帧，
            // 前端这期间显示「等待高德首帧…（已 N 秒）」；超时给重试入口。
            ProjectionState.updateResizePhase(ProjectionState.RESIZE_PHASE_WAITING)
            scheduleFirstFrameWatchdog(slot, previousSequence)
            // P2-11：新建的 encoder 用的是固定默认档，按当前可见性立刻套用自适应档。
            applyEncodingProfiles()
            Log.i(TAG, "Slot ${slot.key} ready: id=$newDisplayId ${width}x$height")
            return true
        } catch (error: Throwable) {
            ProjectionState.finishResize()
            newEncoder.close()
            throw error
        }
    }

    /**
     * 浏览器上报的是 **CSS 像素**，虚拟屏却按物理像素渲染。
     * 9.0 起把 `devicePixelRatio` 乘进来（上限 [MAX_DPR]），
     * 否则在 3.25x 的高分屏上「680px 的虚拟屏铺到 2209px 的物理区域」，
     * 每个源像素被放大 3.25 倍，地图文字必然发糊。
     *
     * 同时让 dpi 跟着像素比一起放大，逻辑尺寸（dp）始终等于浏览器 CSS 视口，
     * 高德的排版不会因为像素翻倍而变得忽大忽小。
     * dpr = 1（车机浏览器）时保持旧的 1:1 + 280dpi 行为，避免影响已验证的车机模式。
     */
    /**
     * 浏览器上报的是 **CSS 像素**，虚拟屏却按物理像素渲染。
     *
     * 9.9 起密度不再「跟着像素比一起放大」，而是**按目标逻辑宽度反推**：
     *
     *     densityDpi = 160 × 物理像素宽 ÷ 目标逻辑宽
     *
     * 因为高德看到的排版尺寸是**逻辑 dp**，不是像素。以前分两条分支算：
     * 内嵌预览（dpr 3.25 → clamp 2.0）走 `200 × dpr` 得 400dpi，逻辑宽只有 544dp；
     * 车机浏览器（dpr=1）直接拿 280dpi，逻辑宽 631dp。同一块虚拟屏、两种客户端，
     * 逻辑视口差 16%，高德每换一次客户端就重排一遍 —— 用户体感就是
     * 「地图上的搜索框和底栏一会有、一会没有」。
     *
     * 现在两端收敛到同一个目标逻辑宽度：排版一致，物理像素仍按 dpr 放大保清晰。
     * 宽高对齐到 16：ImageReader 的 rowStride 按 16 字节补齐，
     * 宽度不是 16 的倍数时每帧都要在 CPU 上多做一次整幅 blit（1.4MP ≈ 5.5MB）。
     */
    private fun normalizeViewport(
        width: Int,
        height: Int,
        dpr: Float,
        logicalWidthDp: Double = TARGET_LOGICAL_WIDTH_DP,
        /** 这块槽位要锁定的宽高比。主屏按模式取（横 4:3 / 竖 16:9），副屏用 608:1312。 */
        targetAspect: Double = TARGET_ASPECT,
    ): DisplaySize? {
        if (width < MIN_VIEWPORT_WIDTH || height < MIN_VIEWPORT_HEIGHT) return null
        val pixelRatio = if (dpr.isFinite() && dpr > 1f) dpr.coerceAtMost(MAX_DPR) else 1f
        /*
         * 10.2.3：先把视口收敛到 TARGET_ASPECT，再算像素。
         *
         * 收敛方向取决于窗口比目标「更宽」还是「更高」：
         * - 更宽（PC 16:9）→ 高度是瓶颈，宽度按目标比例缩回来；
         * - 更高（手机竖持）→ 宽度是瓶颈，高度缩回来。
         * 两种都保证结果是窗口内能放下的**最大**目标比例矩形，
         * 剩余部分交给浏览器 object-fit: contain 留黑边。
         */
        var fitWidth = width.toDouble()
        var fitHeight = height.toDouble()
        val viewportAspect = fitWidth / fitHeight
        if (viewportAspect > targetAspect) {
            fitWidth = fitHeight * targetAspect
        } else if (viewportAspect < targetAspect) {
            fitHeight = fitWidth / targetAspect
        }
        val targetWidth = fitWidth * pixelRatio
        val targetHeight = fitHeight * pixelRatio
        val scale = minOf(
            1.0,
            MAX_DISPLAY_WIDTH.toDouble() / targetWidth,
            MAX_DISPLAY_HEIGHT.toDouble() / targetHeight
        )
        val normalizedWidth = alignTo16((targetWidth * scale).toInt())
        val normalizedHeight = alignTo16((targetHeight * scale).toInt())
        val densityDpi = (160.0 * normalizedWidth / logicalWidthDp)
            .toInt()
            .coerceIn(MIN_DENSITY_DPI, MAX_DENSITY_DPI)
        return DisplaySize(normalizedWidth, normalizedHeight, densityDpi)
    }

    /**
     * P2-11：按「副屏是否可见 / 是否导航中 / 近期有没有交互」重算两路编码档位。
     *
     * 只调 `MjpegEncoder.updateProfile()` 改帧率与 JPEG 质量，不动 ImageReader/Surface，
     * 因此不会触发虚拟屏重建、也不会打断导航。档位变化才写入，watchdog 每 3 秒调用一次
     * 也不会产生额外开销。主屏在 phone 布局（不可见）时才降档，其余情况保持 24fps/q78。
     */
    private fun applyEncodingProfiles() {
        val layout = ProjectionState.layoutMode
        val secondaryVisible = secondary != null && layout != ProjectionLayout.MAP.wire
        val now = android.os.SystemClock.elapsedRealtime()
        val active = DualNavigationCoordinator.activeDestination() != null ||
            (lastInteractionAtMs > 0L && now - lastInteractionAtMs < ENCODING_ACTIVE_WINDOW_MS)
        val secondaryProfile = chooseSecondaryProfile(secondaryVisible, active)
        val primaryProfile = choosePrimaryProfile(
            hidden = layout == ProjectionLayout.PHONE.wire,
            normalFps = DISPLAY_FPS,
            normalQuality = JPEG_QUALITY,
        )
        val signature = "$secondaryProfile/$primaryProfile"
        if (signature == lastAppliedEncodingProfile) return
        lastAppliedEncodingProfile = signature
        runCatching { primary.encoder?.updateProfile(primaryProfile.fps, primaryProfile.quality) }
            .onFailure { Log.w(TAG, "Primary profile update failed", it) }
        runCatching { secondary?.encoder?.updateProfile(secondaryProfile.fps, secondaryProfile.quality) }
            .onFailure { Log.w(TAG, "Secondary profile update failed", it) }
        ProjectionState.encodingProfile = "副屏 $secondaryProfile · 主屏 $primaryProfile"
        Log.i(TAG, "Encoding profiles applied: $signature")
    }

    private fun startDisplayWatchdog(remote: IPrivilegedDisplayService) {
        displayWatchdog?.shutdownNow()
        displayWatchdog = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "Amap2Tesla-display-watchdog").apply { isDaemon = true }
        }.also { executor ->
            executor.scheduleWithFixedDelay(
                {
                    if (!ProjectionState.running) {
                        return@scheduleWithFixedDelay
                    }
                    // P2-11：复用 watchdog 的 3 秒节拍重算编码档位，不新增线程。
                    applyEncodingProfiles()
                    // 主副两路都要看：高德手机版被系统拉回主屏时，画中画会直接变黑。
                    val slots = listOfNotNull(primary.takeIf { it.displayId != null }, secondary)
                    slots.forEach { slot ->
                        val displayId = slot.displayId ?: return@forEach
                        try {
                            when (val result = remote.ensurePackageOnDisplay(displayId, slot.packageName)) {
                                1 -> {
                                    Log.w(TAG, "${slot.packageName} returned to display $displayId")
                                    runCatching {
                                        updateNotification(
                                            if (slot.adaptive) "已自动恢复高德车机版虚拟屏"
                                            else "已自动恢复高德手机版画中画"
                                        )
                                    }
                                }
                                0 -> Unit
                                else -> Log.w(TAG, "Display watchdog failed for ${slot.key}: $result")
                            }
                        } catch (error: Throwable) {
                            Log.w(TAG, "Display watchdog error for ${slot.key}", error)
                        }
                    }
                },
                WATCHDOG_INITIAL_DELAY_SECONDS,
                WATCHDOG_INTERVAL_SECONDS,
                TimeUnit.SECONDS
            )
        }
    }

    private fun scheduleProjectionTimeout() {
        val durationMillis = maxProjectionDurationMillis ?: return
        projectionTimeout?.shutdownNow()
        projectionTimeout = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "Amap2Tesla-projection-timeout").apply { isDaemon = true }
        }.also { executor ->
            executor.schedule(
                {
                    if (destroyed || !ProjectionState.running) return@schedule
                    finalStatus = "今日试用时长已达 45 分钟，已自动停止"
                    ProjectionState.status = finalStatus
                    updateNotification(finalStatus)
                    stopSelf()
                },
                durationMillis,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun fail(message: String) {
        Log.e(TAG, message)
        finalStatus = "错误：$message"
        ProjectionState.running = false
        ProjectionState.status = finalStatus
        updateNotification("启动失败：$message")
        stopSelf()
    }

    private fun createNotificationChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Amap2Tesla 投屏",
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun buildNotification(content: String): android.app.Notification {
        val activity = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, ProjectionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return android.app.Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mapmode)
            .setContentTitle("Amap2Tesla")
            .setContentText(content)
            .setContentIntent(activity)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop)
            .build()
    }

    private fun updateNotification(content: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(content))
    }

    companion object {
        /**
         * PARTIAL_WAKE_LOCK 的超时窗口。
         *
         * 原本是 `acquire()`（无超时），一旦 release 路径没走到就会永久持锁。
         * 取 12 小时：比任何单次投屏会话都长得多，服务每次收到 start 命令会再续期一次，
         * 因此正常使用不会中途掉锁，异常退出则最迟 12 小时后由系统收回。
         */
        private const val WAKE_LOCK_TIMEOUT_MS = 12L * 60 * 60 * 1000

        /** P2-11：交互后维持活跃档的窗口；超过后按静止降档。 */
        private const val ENCODING_ACTIVE_WINDOW_MS = 8_000L

        /** P1-7：首帧轮询间隔与最大次数（500ms × 24 = 12 秒）。 */
        private const val FIRST_FRAME_POLL_MS = 500L
        private const val FIRST_FRAME_MAX_ATTEMPTS = 24

        private const val SERVER_PORT = LocalProjectionServer.PROJECTION_PORT

        /** 高德和腾讯车机共用播放器。 */
        internal const val PLAYER_AMAP = "amap2tesla_player.html"

        private const val CHANNEL_ID = "navipilot_amap_projection"
        private const val TAG = "Amap2TeslaService"
        private const val NOTIFICATION_ID = 7101
        private const val ACTION_START = "com.jixiexiaoge.drivingassist.AMAP_PROJECTION_START"
        private const val ACTION_STOP = "com.jixiexiaoge.drivingassist.AMAP_PROJECTION_STOP"
        const val ACTION_SECONDARY_ON = "com.jixiexiaoge.drivingassist.AMAP_PROJECTION_SECONDARY_ON"
        const val ACTION_SECONDARY_OFF = "com.jixiexiaoge.drivingassist.AMAP_PROJECTION_SECONDARY_OFF"
        private const val ACTION_LAYOUT_CHANGED = "com.jixiexiaoge.drivingassist.AMAP_PROJECTION_LAYOUT_CHANGED"
        private const val ACTION_SECONDARY_NAVI = "com.jixiexiaoge.drivingassist.AMAP_PROJECTION_SECONDARY_NAVI"
        private const val EXTRA_NAVI_LAT = "navi_latitude"
        private const val EXTRA_NAVI_LON = "navi_longitude"
        private const val EXTRA_NAVI_NAME = "navi_poi_name"
        private const val EXTRA_CONNECTION_MODE = "connection_mode"
        private const val EXTRA_SECONDARY_ENABLED = "secondary_enabled"
        /** 10.2.0：本次运行模式（amap / tencent）。缺省时回落到 [RunModePrefs]。 */
        private const val EXTRA_RUN_MODE = "run_mode"
        private const val AMAP_AUTO_PACKAGE = "com.autonavi.amapauto"

        /** 高德模式的可选副屏；腾讯车机模式不创建副屏。 */
        private const val SECONDARY_NAVI_PACKAGE = "com.autonavi.minimap"
        private const val DISPLAY_NAME_PRIMARY = "MapProjection"
        private const val DISPLAY_NAME_SECONDARY = "PhoneMirror"
        /**
         * 默认画布（10.2.6）：**960×720 @192dpi**。
         *
         * 这是 9.x~10.1.x 长期验证过的组合，逻辑尺寸 800×600dp：
         * - 高德车机版控件能完整留住（低于 ~630dp 会收起搜索栏/底栏）；
         * - 像素 0.69MP / 24fps MJPEG，单核压力最小，长时间投屏不容易掉帧。
         *
         * 用户明确指定这个尺寸（此前试过 1280×960 与 1408×1280 两档）。
         * 想换回大画布只改这三个常量 + [TARGET_LOGICAL_WIDTH_DP]，别只改一个：
         * 像素与 dpi 不同步调整会让控件尺度整体变形。
         */
        private const val DEFAULT_DISPLAY_WIDTH = 773
        private const val DEFAULT_DISPLAY_HEIGHT = 601
        /**
         * 比亚迪高德车机版（`io.dushu.car`）画布：773×601 @160dpi。
         */
        private const val BYD_DISPLAY_WIDTH = 773
        private const val BYD_DISPLAY_HEIGHT = 601
        private const val BYD_DISPLAY_DENSITY_DPI = 160
        /**
         * 画布目标宽高比（4:3）——**服务端锁死，浏览器窗口比例不再决定它**。
         *
         * 否则在 PC 浏览器（16:9）里画布就是 16:9、在手机竖屏浏览器里又变竖条，
         * 同一套投屏在不同窗口下长得完全不一样。
         * 现在无论窗口什么比例，都取窗口内**最大的 4:3 矩形**，
         * 剩余部分由浏览器 `object-fit: contain` 留黑边，画面永不变形。
         */
        private val TARGET_ASPECT: Double = DEFAULT_DISPLAY_WIDTH.toDouble() / DEFAULT_DISPLAY_HEIGHT
        private const val MIN_VIEWPORT_WIDTH = 320
        private const val MIN_VIEWPORT_HEIGHT = 240
        private const val MIN_RESIZE_DELTA = 8
        private const val MIN_RESIZE_DPI_DELTA = 8

        /**
         * 视口请求去抖窗口。
         *
         * 外部浏览器（车机/PC）一次接入会连发 2~3 条视口：连接建立时一条、
         * 布局生效（分屏收窄）后一条、窗口稳定后一条。每一条都重建一次虚拟屏，
         * 就是每一条都让高德冷启动 5~10 秒 —— 实测内嵌 + 外部同开时会连续重建两轮。
         * 600ms 足以把这几条合并成一条，又不会让人明显感到「等了很久才适配」。
         */
        private const val VIEWPORT_DEBOUNCE_MS = 600L

        /** 重建完成后的冷却窗口，期间尺寸几乎没变的请求一律丢弃。 */
        private const val VIEWPORT_COOLDOWN_MS = 1_500L

        /** 冷却期内判定「尺寸几乎没变」的容差（像素）。 */
        private const val COOLDOWN_SIZE_TOLERANCE_PX = 48
        /** 虚拟屏像素比上限：2.5 是画质与编码压力的折中（3.0+ 全量渲染手机扛不住 24fps） */
        private const val MAX_DPR = 2.5f

        /**
         * 主屏的目标逻辑宽度（dp）——**唯一决定排版宽度的参数**。
         *
         * 高德车机版是给车机屏设计的：车机常见 1024×600@160dpi，逻辑宽 1024dp。
         * 逻辑宽掉到 600dp 出头，它会把搜索栏和底栏整块收起（实测 631dp 时
         * 画面里只剩地图，看着像"没加载完"）。
         *
         * 10.2.6 回到 **800dp**：与默认画布 960px@192dpi 严格对应。
         * 10.2.2~10.2.5 期间试过 1024dp（更接近车机原生档位），但用户最终选了
         * 960×720 这套「像素最小、编码最省」的组合，逻辑宽必须跟着回到 800dp，
         * 否则同一块屏上前端上报的 dpi 与默认 dpi 不一致，画面会跳一次。
         *
         * 往大调 → UI 更完整，但同样像素下 dpi 更低、帧内容更密、编码压力更大；
         * 往小调 → 更流畅，但控件会继续塌缩。
         */
        private const val TARGET_LOGICAL_WIDTH_DP = 800.0

        /** 密度钳制范围：低于 120 dpi 排版会碎，高于 640 dpi 纯属浪费像素。 */
        private const val MIN_DENSITY_DPI = 120
        private const val MAX_DENSITY_DPI = 640
        /**
         * 默认虚拟屏密度（车机浏览器还没连上时用）。
         *
         * 必须和 [TARGET_LOGICAL_WIDTH_DP] 的换算结果一致，否则「只有内嵌预览」
         * 和「车机已连上」两种状态下排版会不一样，用户会觉得画面在跳。
         * 960px ÷ 800dp → **192dpi**（逻辑 800×600dp）。
         */
        private const val DISPLAY_DENSITY_DPI = 160

        /**
         * 像素上限（10.2.2 放宽）：原来 1920×1080 会把「纵向更长的画布」直接压扁，
         * 折叠屏展开（2248×2480）那一档根本进不来。现在放到 2048×1536，
         * 足够容纳 1024dp 逻辑宽在大 dpr 下的渲染，同时仍留一道保险防止
         * 越界请求把 ImageReader 撑爆。
         */
        private const val MAX_DISPLAY_WIDTH = 2048
        private const val MAX_DISPLAY_HEIGHT = 1536
        private const val DISPLAY_FPS = 12
        private const val JPEG_QUALITY = 78

        /**
         * 高德手机版副屏参数。
         *
         * 608×1312 已按 16 对齐（ImageReader 的 rowStride 对齐要求），比例 0.463
         * 接近主流手机 1080×2340。
         *
         * **dpi 从 300 改成 270（9.9）**：300dpi 时逻辑视口只有 324×700dp，
         * 而高德手机版是按 360dp 宽设计的（Pixel/主流安卓的逻辑宽度），
         * 324dp 下它会压缩边距、按钮挤叠。270dpi → 360×778dp，正好落在设计档位，
         * 像素总数不变，编码开销一分没多。
         *
         * 10fps / q62 是刻意的：主屏 24fps 已经吃掉一个核左右，副屏只是「看得清、点得动」，
         * 帧率和画质往下压能省下近一半编码开销，避免双开时主屏掉帧。
         */
        private const val SECONDARY_DISPLAY_WIDTH = 608
        private const val SECONDARY_DISPLAY_HEIGHT = 1312
        private const val SECONDARY_DENSITY_DPI = 270

        /**
         * 副屏（高德手机版）的目标逻辑宽度。
         *
         * 主屏那套 800dp 是给**车机版**用的（车机屏逻辑宽本来就 1024dp 级）；
         * 高德手机版是按 360dp 宽设计的，用 800dp 反推 dpi 会让它的控件全部缩到一半，
         * 地图反而挤满信息、点起来费劲。608×1312@270dpi 正好是 360dp ——
         * 这里把它写成显式常量，窗口尺寸变化时才能一直守在手机档位上。
         */
        private const val SECONDARY_LOGICAL_WIDTH_DP = 360.0
        /**
         * 「全屏高德手机版」时的**大屏门槛**（smallestScreenWidthDp）。
         *
         * 高德/大多数 Android 大屏适配都按 600dp 的短边判断「这是折叠屏/平板」，所以
         * 副屏在 phone 布局下的密度按「短边 = 600dp」反推：1360×1072 的窗口 →
         * 285dpi → 逻辑 763×601dp → 走折叠屏平铺形态；分屏（608×1312）仍按 360dp
         * 手机档位，保持竖屏排版。
         */
        private const val SECONDARY_LARGE_SCREEN_MIN_DP = 600.0

        /** 切布局后等几秒再补发导航：留出「浏览器上报新尺寸 + 高德按大屏重排」的时间。 */
        private const val SECONDARY_NAV_RESUME_DELAY_MS = 6_000L

        private const val SECONDARY_FPS = 10
        private const val SECONDARY_JPEG_QUALITY = 62

        private const val WATCHDOG_INITIAL_DELAY_SECONDS = 2L
        private const val WATCHDOG_INTERVAL_SECONDS = 3L
        private const val DAILY_TRIAL_DURATION_MILLIS = DailyProjectionTrial.DAILY_LIMIT_MILLIS
        private const val EXTRA_MAX_DURATION_MILLIS = "max_duration_millis"
        private const val EXTRA_TRIAL_MODE = "trial_mode"

        /**
         * 换会话（改运行模式 / 连接方式）时等待旧会话退出的上限。
         *
         * `onDestroy` 里要同步 release 两块虚拟屏 + 停三四个本地端口，全是阻塞 Binder/IO；
         * 实测 1~2 秒可完成，4 秒是留足余量的上限 —— 超时就**放弃启动**而不是硬起第二个会话。
         */
        private const val SESSION_SWAP_TIMEOUT_MS = 4_000L

        /** 换会话等待的轮询间隔：100ms 足够细，又不至于把线程唤醒成忙等。 */
        private const val SESSION_SWAP_POLL_MS = 100L

        /**
         * 启动投屏会话。
         *
         * ## 重入互斥（10.2.6）
         *
         * 原来对已运行的服务是**直接再发一条 ACTION_START**：虚拟屏还在跑，
         * `primary.packageName` 被改成新模式，但已建立的 ServiceConnection 不会重跑
         * `onServiceConnected`，旧屏没人释放、新 app 也没起 —— 界面上就是
         * 「选了腾讯、屏上还是高德」。Tesla / LAN 之间互切同理。
         *
         * 现在：**模式或连接方式变了 = 换会话**。先 `stopService`，等 `running` 归零
         * （`onDestroy` 会同步释放两块虚拟屏与端口），再发启动意图。
         *
         * 为什么不在服务内部原地换：一块虚拟屏背后还挂着投屏服务、编码器与 Watchdog，
         * 这些都是"每会话一份"的资源，
         * 原地改只会得到半个新会话；停掉重来是唯一能把它们全部换干净的路径。
         *
         * 等待放后台线程：`start()` 由 UI 点击直接调用，阻塞主线程会 ANR。
         * 这期间界面读 [ProjectionState.status]，会看到"正在停止上一路投屏…"。
         */
        fun start(
            context: Context,
            mode: ConnectionMode = ConnectionMode.load(context),
            trialMode: Boolean = true,
            secondaryEnabled: Boolean = SecondaryPrefs.load(context),
            /**
             * 运行模式（10.2.0）。不给就以持久化值为准，仍然没有则高德。
             *
             * 调用方（[AutoProjectionStarter] / 主界面「投屏」按钮）都必须把用户选定的模式传进来：
             * 这个参数决定虚拟屏里拉起哪个 app，传错的后果是「选了腾讯却起了高德」。
             */
            runMode: RunMode = RunModePrefs.loadOrDefault(context),
        ) {
            if (!needsSessionSwap(mode, runMode)) {
                launchStart(context, mode, trialMode, secondaryEnabled, runMode)
                return
            }
            ProjectionState.status = "正在停止上一路投屏…"
            Thread({
                runCatching { context.stopService(Intent(context, ProjectionService::class.java)) }
                    .onFailure { Log.w(TAG, "stopService during session swap failed", it) }
                val deadlineAt =
                    android.os.SystemClock.elapsedRealtime() + SESSION_SWAP_TIMEOUT_MS
                while (ProjectionState.running &&
                    android.os.SystemClock.elapsedRealtime() < deadlineAt
                ) {
                    runCatching { Thread.sleep(SESSION_SWAP_POLL_MS) }
                }
                if (ProjectionState.running) {
                    // 旧会话没停下来就不要再起一路：两个会话会抢同一个端口和虚拟屏
                    ProjectionState.status =
                        "切换失败：上一路投屏未能在 ${SESSION_SWAP_TIMEOUT_MS / 1000} 秒内停止，请稍后重试"
                    Log.w(TAG, "Session swap aborted: previous projection still running")
                    return@Thread
                }
                launchStart(context, mode, trialMode, secondaryEnabled, runMode)
            }, "Amap2Tesla-session-swap").apply { isDaemon = true }.start()
        }

        /** 已在运行且模式/连接方式与本次请求不同 → 必须先换会话。 */
        internal fun needsSessionSwap(mode: ConnectionMode, runMode: RunMode): Boolean {
            if (!ProjectionState.running) return false
            val runModeChanged = ProjectionState.runModeKey.isNotEmpty() &&
                ProjectionState.runModeKey != runMode.storageKey
            val connectionChanged = ProjectionState.connectionModeName.isNotEmpty() &&
                ProjectionState.connectionModeName != mode.name
            return runModeChanged || connectionChanged
        }

        /** 真正落盘偏好 + 起前台服务（原 [start] 的实现，抽出以便换会话后复用）。 */
        private fun launchStart(
            context: Context,
            mode: ConnectionMode,
            trialMode: Boolean,
            secondaryEnabled: Boolean,
            runMode: RunMode,
        ) {
            ConnectionMode.save(context, mode)
            // 腾讯模式是单屏，副屏偏好不落盘 true，免得下次切回高德时莫名其妙多出一块屏。
            val effectiveSecondary = if (runMode.isTencent || runMode.isBydAmap) false else secondaryEnabled
            SecondaryPrefs.save(context, effectiveSecondary)
            RunModePrefs.save(context, runMode)
            val maxDurationMillis = if (trialMode) DailyProjectionTrial.begin(context) else null
            if (trialMode && maxDurationMillis == 0L) {
                ProjectionState.running = false
                ProjectionState.status = "今日 45 分钟试用额度已用完"
                return
            }
            // 先记下本次会话的模式再置 running：换会话判断读的就是这两个字段
            ProjectionState.runModeKey = runMode.storageKey
            ProjectionState.connectionModeName = mode.name
            ProjectionState.running = true
            ProjectionState.status = "正在启动服务"
            ProjectionState.trialMode = trialMode
            val intent = Intent(context, ProjectionService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_CONNECTION_MODE, mode.name)
                .putExtra(EXTRA_MAX_DURATION_MILLIS, maxDurationMillis ?: -1L)
                .putExtra(EXTRA_TRIAL_MODE, trialMode)
                .putExtra(EXTRA_SECONDARY_ENABLED, effectiveSecondary)
                .putExtra(EXTRA_RUN_MODE, runMode.storageKey)
            runCatching { context.startForegroundService(intent) }
                .onFailure { error ->
                    // 起不来（无 FGS 权限等）时 running 必须归零，否则下一次"换会话"会白等 4 秒
                    Log.e(TAG, "startForegroundService rejected", error)
                    ProjectionState.running = false
                    ProjectionState.status = "启动失败：${error.message ?: "系统拒绝启动投屏服务"}"
                }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ProjectionService::class.java))
        }

        /**
         * 切换浏览器端的画面布局。
         *
         * 只影响「怎么摆这两块屏」，不重建任何虚拟屏 —— 所以长按切换是**瞬时**的，
         * 不会出现黑屏或高德重载。服务没跑时只落盘，下次启动生效。
         */
        fun setLayout(context: Context, layout: ProjectionLayout) {
            /*
             * 10.2.3：单屏架构下只有「铺满」一种合法布局，入参一律收敛成 MAP。
             *
             * 上一版只对腾讯模式收敛，高德模式仍允许 split/phone —— 而浏览器端默认值
             * 也是 split，于是高德模式下打开投屏看到的是「画面挤在左半栏、右侧一条空白」，
             * 看起来就是比例严重不对。现在无所谓当前是什么模式，都锁 MAP。
             */
            val effective = ProjectionLayout.MAP
            ProjectionLayout.save(context, effective)
            ProjectionState.broadcastLayout(effective.wire)
            // 服务没在跑就只落盘，别为了切个布局把前台服务拉起来。
            if (!ProjectionState.running) return
            // 让服务把副屏尺寸校回来：全屏高德手机版期间副屏可能已经被浏览器拉成窗口大小。
            val intent = Intent(context, ProjectionService::class.java)
                .setAction(ACTION_LAYOUT_CHANGED)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.w(TAG, "Layout change notify rejected", it) }
        }

        /** 长按九宫格「目的地」：全屏车机版 → 全屏高德手机版 → 左右双屏 → 全屏车机版。 */
        fun cycleLayout(context: Context): ProjectionLayout {
            // 10.2.0：九宫格已不再提供轮换入口；腾讯模式单屏，轮换只会把画面挤成半屏。
            if (RunModePrefs.loadOrDefault(context).isTencent) {
                setLayout(context, ProjectionLayout.MAP)
                return ProjectionLayout.MAP
            }
            val next = ProjectionLayout.load(context).next()
            setLayout(context, next)
            return next
        }

        /** 运行中开关高德手机版画中画：不走重启，直接给已运行的服务发指令。 */
        fun setSecondaryEnabled(context: Context, enabled: Boolean) {
            SecondaryPrefs.save(context, enabled)
            // 服务没在跑就只落偏好，别为了关一个开关把前台服务拉起来。
            if (!ProjectionState.running) return
            val intent = Intent(context, ProjectionService::class.java)
                .setAction(if (enabled) ACTION_SECONDARY_ON else ACTION_SECONDARY_OFF)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.w(TAG, "Secondary toggle rejected", it) }
        }

        /**
         * 双地图并行导航：把一个目的地（GCJ-02 坐标）送进高德手机版副屏开始导航。
         * 服务没在跑 / 副屏没建好时不拉起服务——这是增强功能，不该有副作用。
         */
        fun startSecondaryNavigation(
            context: Context,
            latitude: Double,
            longitude: Double,
            poiName: String,
        ): Boolean {
            if (!ProjectionState.running || !ProjectionState.secondaryRunning) {
                Log.i(TAG, "Secondary navigation skipped: projection/secondary not running")
                return false
            }
            val intent = Intent(context, ProjectionService::class.java)
                .setAction(ACTION_SECONDARY_NAVI)
                .putExtra(EXTRA_NAVI_LAT, latitude)
                .putExtra(EXTRA_NAVI_LON, longitude)
                .putExtra(EXTRA_NAVI_NAME, poiName)
            return runCatching {
                context.startForegroundService(intent)
                true
            }.onFailure {
                Log.w(TAG, "Secondary navigation start rejected", it)
                false
            }.getOrDefault(false)
        }

        fun isSecondaryRequested(context: Context): Boolean = SecondaryPrefs.load(context)

    }
}



