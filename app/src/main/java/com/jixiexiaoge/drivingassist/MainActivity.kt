package com.jixiexiaoge.drivingassist

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.jixiexiaoge.drivingassist.ui.theme.NavipilotTheme

/**
 * MainActivity - 应用主入口和协调器
 * 经过重构，现在只负责协调各个模块，具体功能委托给专门的类
 * 
 * 拆分后的架构：
 * - MainActivityCore: 核心业务逻辑和状态管理
 * - MainActivityUI: UI组件和界面逻辑
 * - MainActivityLifecycle: 生命周期管理和初始化流程
 */
class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = AppConstants.Logging.MAIN_ACTIVITY_TAG
    }

    // ===============================
    // 核心组件实例
    // ===============================

    private lateinit var core: MainActivityCore
    private lateinit var ui: MainActivityUI
    private lateinit var lifecycleManager: MainActivityLifecycle

    // ===============================
    // Activity生命周期
    // ===============================
    
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // 10.2.1：直板机一律横屏使用（横屏布局里地图铺满左栏、九宫格收进右列）；
        // 折叠屏/平板不动方向，交回系统。必须放在 setContent 之前，
        // 否则首帧会先按竖屏排版一次再翻转，看起来像闪了一下。
        applyDeviceOrientation()
        // 9.3.0：状态栏不再隐藏——顶部要能看到时间/信号/电量（用户明确要求）。
        // 底部手势导航条仍然隐藏，把高度让给九宫格。
        applySystemBars()

        // 禁用System.out输出，避免UDP发送时的调试日志
        System.setOut(object : java.io.PrintStream(System.out) {
            override fun println(x: String?) {
                // 过滤掉DatagramSocket相关的调试输出
                if (x?.contains("DatagramSocket") == true && 
                    x.contains("DatagramPacket") && 
                    x.contains("ipAddress")) {
                    return // 不输出这些调试信息
                }
                super.println(x)
            }
        })

        Log.i(TAG, "🚀 MainActivity启动 - 协调器模式")

        // 初始化核心组件
        initializeComponents()
        
        // 设置UI
        setupUI()
        
        // 处理生命周期
        lifecycleManager.onCreate(savedInstanceState)
    }
    
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        lifecycleManager.onNewIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        lifecycleManager.onPause()
    }

    /**
     * 部分 ROM（ColorOS / OriginOS）在窗口失去焦点或被系统弹窗打断后会**自动把系统栏放回来**，
     * 导致「用一会儿顶部状态栏又冒出来、页面被顶下去」。这里在重新拿到焦点时再收一次
     * （9.3.0 起只收导航条，状态栏保留）。
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applySystemBars()
    }

    override fun onResume() {
        super.onResume()
        applySystemBars()
        lifecycleManager.onResume()
    }

    /**
     * 系统栏策略（9.3.0）：
     *
     * - **状态栏显示**：顶部时间/电量/信号对驾驶时判断手机状态有用，不再隐藏；
     *   根布局有 `safeDrawingPadding()`，内容会自动让开这一条，不会被压到状态栏下面。
     * - **导航条（手势条）仍隐藏**：底部那条白条会吃掉九宫格的高度，
     *   且 [WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE]
     *   允许从边缘临时滑出，需要时随时能唤起来。
     */
    /**
     * 屏幕方向策略（10.2.1）。
     *
     * - **直板机 → 强制横屏**：竖屏下地图只有 348dp 宽、下方还得塞驾驶卡和九宫格，
     *   实际能看到的路面很小；横屏有 `LandscapeSplitLayout`（左地图 + 右九宫格），
     *   地图能铺满左栏，这才是「当导航仪用」的形态。
     * - **折叠屏 / 平板 → 不动**：它们展开后本来就有 600dp 以上的短边，
     *   系统自己的大屏适配比我们强行锁横屏更合理（合盖/悬停时锁死方向会很难受）。
     *
     * 判定用「铰链传感器 或 短边 ≥600dp」两个条件取或：
     * 只看 shortSide 会把**合上的折叠屏**误判成直板机（合盖时短边只有 400dp 出头），
     * 只看铰链传感器则会把平板漏掉。
     */
    private fun applyDeviceOrientation() {
        val shortestDp = resources.configuration.smallestScreenWidthDp
        // 形态判定统一走 DeviceFormFactor：RealTimePage 判断「DashPilot 是否让地图让位」
        // 用的是同一个函数，两处一旦各写一份，迟早出现「方向转了但布局没转」。
        if (com.jixiexiaoge.drivingassist.core.DeviceFormFactor.isLargeScreen(this)) {
            Log.i(TAG, "屏幕方向：大屏/折叠屏（shortest=${shortestDp}dp）→ 交给系统")
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            return
        }
        /*
         * 10.5.0：**取消强制横屏**。
         *
         * 10.2.x 起直板机被锁成 SENSOR_LANDSCAPE，用户反馈"设备被锁住、转不过来"——
         * 手机横竖持由传感器决定才符合直觉，App 不该替用户做这个决定。
         * 现在一律 UNSPECIFIED：跟随系统自动旋转（系统设置里关掉自动旋转时就保持当前方向）。
         *
         * 布局本身已经能自适应（`landscapeSplit` 按 maxWidth>maxHeight 判断），
         * 竖屏走"地图在上 + 九宫格在下"，横屏走"左地图 + 右九宫格"，不需要外力锁方向。
         */
        Log.i(TAG, "屏幕方向：交给系统（10.5.0 起不再强制横屏）")
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    /**
     * 系统栏策略（10.3.0）：**状态栏 + 导航栏都隐藏**，整屏交给内容。
     *
     * 9.3.0 时状态栏是显式显示的（用户当时要能看时间/信号/电量）。但横屏车机形态下
     * 顶部那条 24dp 很贵：地图卡片和九宫格的可用高度都要让给它，而且状态栏本身
     * 在开车时没人看（车速/电量 App 自己会显示）。用户明确要求「顶部状态都隐藏，更沉浸」。
     *
     * `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE` 保留：从边缘下滑仍能临时呼出状态栏，
     * 不牺牲「临时看一眼时间」的能力。
     *
     * 同时把 cutout 模式设成 `SHORT_EDGES`：刘海屏横过来时挖孔在侧边，
     * 不设的话内容会被系统按「安全区」往里缩，两侧各留一条黑边，反而不沉浸。
     */
    private fun applySystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())
            hide(WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        lifecycleManager.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 让 OnBackPressedDispatcher 处理（Compose BackHandler 依赖此机制）
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ===============================
    // 组件初始化
    // ===============================
    
    /**
     * 初始化所有核心组件
     */
    private fun initializeComponents() {
        try {
            Log.i(TAG, "🔧 初始化核心组件...")
            
            // 1. 初始化核心逻辑组件
            core = MainActivityCore(this, this)
            Log.i(TAG, "✅ MainActivityCore初始化完成")
            
            // 2. 初始化UI组件
            ui = MainActivityUI(core)
            Log.i(TAG, "✅ MainActivityUI初始化完成")
            
            // 3. 初始化生命周期管理组件
            lifecycleManager = MainActivityLifecycle(this, core)
            Log.i(TAG, "✅ MainActivityLifecycle初始化完成")
            
            Log.i(TAG, "🎉 所有核心组件初始化完成")
            
                        } catch (e: Exception) {
            Log.e(TAG, "❌ 组件初始化失败: ${e.message}", e)
            throw e
        }
    }

    /**
     * 设置用户界面
     */
    private fun setupUI() {
        setContent {
            NavipilotTheme {
                ui.SetupUserInterface()
            }
        }
    }

    // ===============================
    // 公共接口方法（供外部调用）
    // ===============================
    
    /**
     * 获取核心组件实例（供其他模块访问）
     */
    fun getCore(): MainActivityCore = core
    
    /**
     * 获取UI组件实例（供其他模块访问）
     */
    fun getUI(): MainActivityUI = ui
    
    /**
     * 获取生命周期管理组件实例（供其他模块访问）
     */
    fun getLifecycle(): MainActivityLifecycle = lifecycleManager
}