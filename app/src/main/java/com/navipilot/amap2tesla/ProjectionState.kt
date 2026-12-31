package com.navipilot.amap2tesla

import com.navipilot.amap2tesla.video.LatestFrameStore
import android.os.SystemClock
import kotlin.math.roundToInt

object ProjectionState {
    /** 尺寸来自默认值（或内嵌预览期间沿用上次值）。 */
    const val VIEWPORT_DEFAULT = "default"

    /** 尺寸由局域网/车机浏览器协商决定。 */
    const val VIEWPORT_EXTERNAL = "external"

    @Volatile
    var running = false

    @Volatile
    var status = "未启动"

    /**
     * 当前（或最近一次请求的）**运行模式**键（`amap` / `tencent`）。
     *
     * 存在的唯一目的：让 [com.navipilot.amap2tesla.projection.ProjectionService.start]
     * 能判断「这次点击是不是在换模式」。换模式 = 换会话，虚拟屏与投屏服务须重启。
     * 空串表示本次进程还没启动过投屏（此时不做换会话判断，走普通启动）。
     */
    @Volatile
    var runModeKey = ""

    /** 当前会话的**连接模式**名（`LAN` / `TESLA`）；用途同上，切换连接模式同样要换会话。 */
    @Volatile
    var connectionModeName = ""

    /**
     * P0-1：设备上检测到的「兄弟包」（逗号分隔，如 com.jixiexiaoge.drivingassist.debug）。
     * 两个包各自跑一套投屏服务会抢同一批高德进程与本地端口，历史上造成过
     * /health 读数跳变、车机版被反复冷启动。这里只做检测与提示，不阻断启动。
     */
    @Volatile
    var siblingPackages = ""

    /** P0-1：需要在投屏设置页展示的兼容性警告；空串表示无警告。 */
    @Volatile
    var compatibilityWarning = ""

    /** P0-2：当前特权服务的接口版本；0 = 旧版进程（未通过握手）。 */
    @Volatile
    var privilegedInterface = 0

    /** P2-11：当前两路编码档位（如「副屏 10fps/q62 · 主屏 24fps/q78」）。 */
    @Volatile
    var encodingProfile = ""

    @Volatile
    var accessUrl: String? = null

    @Volatile
    var serverPort: Int? = null

    @Volatile
    internal var previewFrameStore: LatestFrameStore? = null

    internal val activePreviewFrameStore: LatestFrameStore?
        get() = if (running) previewFrameStore else null

    internal suspend fun awaitFirstFrame(): Boolean = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
        while (running && activePreviewFrameStore?.snapshot() == null) {
            kotlinx.coroutines.delay(250)
        }
        activePreviewFrameStore?.snapshot() != null
    } ?: false

    val localPreviewUrl: String?
        get() = if (running) serverPort?.let { "http://127.0.0.1:$it/?embedded=1&transport=mjpeg" } else null

    @Volatile
    var displayId: Int? = null

    @Volatile
    var width = 0

    @Volatile
    var height = 0

    @Volatile
    var densityDpi = 0

    @Volatile
    var targetFps = 0

    /**
     * 主屏尺寸的「权威来源」。
     *
     * 9.9 起规则收窄成一条：**只有局域网/车机浏览器能改虚拟屏尺寸**，
     * 内嵌预览（`?embedded=1`）是纯观看端，不上报视口。
     * 所以这里只有两个值，用来回答「车机没连的时候画面为什么是这个比例」。
     */
    @Volatile
    var viewportOwner: String = VIEWPORT_DEFAULT

    /** 正在重建虚拟屏（高德冷启动 5~10 秒）。前端据此显示「正在适配分辨率」而不是黑屏。 */
    @Volatile
    var resizing = false

    // ── P1-7：重建阶段进度 ──
    const val RESIZE_PHASE_CREATING = "creating"
    const val RESIZE_PHASE_LAUNCHING = "launching"
    const val RESIZE_PHASE_WAITING = "waiting"

    /** 当前重建阶段；空串表示没有在重建。 */
    @Volatile
    var resizingPhase = ""

    /** 本轮重建开始时刻（elapsedRealtime），供 /health 计算已耗时。 */
    @Volatile
    var resizingSinceMs = 0L

    /** 上一轮重建「等到首帧」超时：前端据此显示重试按钮。 */
    @Volatile
    var resizeTimedOut = false

    val resizingElapsedMs: Long
        get() = if (resizingSinceMs > 0L) SystemClock.elapsedRealtime() - resizingSinceMs else 0L

    fun beginResize(phase: String) {
        resizing = true
        resizingPhase = phase
        resizingSinceMs = SystemClock.elapsedRealtime()
        resizeTimedOut = false
    }

    fun updateResizePhase(phase: String) {
        if (resizing) resizingPhase = phase
    }

    fun finishResize(timedOut: Boolean = false) {
        resizing = false
        resizingPhase = ""
        resizingSinceMs = 0L
        resizeTimedOut = timedOut
    }

    /** 虚拟屏的**逻辑**尺寸（dp）。高德看到的排版宽度就是它，不是物理像素宽。 */
    val logicalWidthDp: Int
        get() = if (densityDpi > 0) (width * 160.0 / densityDpi).roundToInt() else 0

    val logicalHeightDp: Int
        get() = if (densityDpi > 0) (height * 160.0 / densityDpi).roundToInt() else 0

    // ── 9.7 腾讯地图副屏（画中画）状态 ──
    // 副屏是「可选增强」：失败不影响主屏投屏，所以单独一组字段，不复用上面的主屏值。
    @Volatile
    var secondaryRunning = false

    @Volatile
    var secondaryStatus = "未启用"

    @Volatile
    var secondaryDisplayId: Int? = null

    @Volatile
    var secondaryWidth = 0

    @Volatile
    var secondaryHeight = 0

    @Volatile
    var secondaryDensityDpi = 0

    /** 副屏的逻辑尺寸（dp）：分屏是 360dp 手机档，全屏腾讯地图按大屏门槛反推。 */
    val secondaryLogicalWidthDp: Int
        get() = if (secondaryDensityDpi > 0) {
            (secondaryWidth * 160.0 / secondaryDensityDpi).roundToInt()
        } else 0

    val secondaryLogicalHeightDp: Int
        get() = if (secondaryDensityDpi > 0) {
            (secondaryHeight * 160.0 / secondaryDensityDpi).roundToInt()
        } else 0

    @Volatile
    var secondaryTargetFps = 0

    /**
     * 当前显示布局（"split" / "map" / "phone"）。
     *
     * 放这里而不是只放 SharedPreferences，是因为三处都要读：
     * 服务端广播、`/health` 兜底、Compose 侧显示当前态。
     */
    @Volatile
    var layoutMode: String = ProjectionLayout.DEFAULT_WIRE

    /**
     * 布局变化的广播出口，由 `ProjectionService` 在 WebSocket 服务起来后挂上。
     * 服务没跑时为 null，切换布局只落盘不广播。
     */
    internal var layoutBroadcaster: ((String) -> Unit)? = null

    fun broadcastLayout(wire: String) {
        layoutMode = wire
        layoutBroadcaster?.invoke(wire)
    }

    @Volatile
    var trialMode = true

    fun reset(statusText: String = "未启动") {
        running = false
        status = statusText
        // P0-1：兄弟包检测是设备状态，不随投屏停止而失效，刻意不重置。
        accessUrl = null
        serverPort = null
        previewFrameStore = null
        displayId = null
        width = 0
        height = 0
        densityDpi = 0
        targetFps = 0
        viewportOwner = VIEWPORT_DEFAULT
        finishResize()
        encodingProfile = ""
        secondaryRunning = false
        secondaryStatus = "未启用"
        secondaryDisplayId = null
        secondaryWidth = 0
        secondaryHeight = 0
        secondaryDensityDpi = 0
        secondaryTargetFps = 0
        layoutBroadcaster = null
        trialMode = true
    }
}
