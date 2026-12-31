package com.navipilot.amap2tesla.privileged

import android.content.Context
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

class PrivilegedDisplayService : IPrivilegedDisplayService.Stub() {
    private val displays = ConcurrentHashMap<Int, DisplayRecord>()
    private val touchLock = Any()
    private val gestures = mutableMapOf<GestureKey, GestureState>()
    private val inputManager by lazy { initializeInputManager() }
    private val injectInputEventMethod by lazy {
        inputManager.javaClass.getMethod(
            "injectInputEvent",
            InputEvent::class.java,
            Int::class.javaPrimitiveType
        )
    }
    private val setDisplayIdMethod by lazy {
        InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }

    override fun probeCapabilities(): String {
        ensureCaller()
        return try {
            val context = systemContext()
            val configClass = Class.forName("android.hardware.display.VirtualDisplayConfig")
            val globalClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val hasCreateMethod = globalClass.declaredMethods.any { method ->
                method.name == "createVirtualDisplay" &&
                    method.parameterTypes.any { it == configClass }
            }
            if (!hasCreateMethod) {
                "不可用：找不到 DisplayManagerGlobal.createVirtualDisplay"
            } else {
                "可用：uid=${Process.myUid()}, sdk=${Build.VERSION.SDK_INT}, " +
                    "package=${context.packageName}, opPackage=${context.opPackageName}" +
                    // P0-2：接口版本握手。app 端据此判断当前 UserService 是不是
                    // 覆盖安装前残留的旧进程（旧进程没有这段，解析为 0）。
                    ", iface=${PrivilegedContract.INTERFACE_VERSION}"
            }
        } catch (error: Throwable) {
            "不可用：${error.rootMessage()}"
        }
    }

    override fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        densityDpi: Int,
        refreshRate: Float,
        surface: Surface
    ): Int {
        ensureCaller()
        require(width > 0 && height > 0 && densityDpi > 0)
        require(surface.isValid)
        // 9.7：以前是无条件 releaseAllDisplays()，等于「一次只能有一块虚拟屏」。
        // 双屏（车机版主画面 + 腾讯地图画中画）要求两块屏并存，所以改成只回收**同名**的旧屏：
        // 主槽重建（浏览器改尺寸）时仍能干净地换掉自己那块，副槽不会被误杀。
        releaseDisplaysNamed(name)

        val context = systemContext()
        val configClass = Class.forName("android.hardware.display.VirtualDisplayConfig")
        val builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
        val builder = builderClass
            .getConstructor(String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .newInstance(name, width, height, densityDpi)

        builderClass.getMethod("setFlags", Int::class.javaPrimitiveType)
            .invoke(builder, virtualDisplayFlags())
        builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
        if (refreshRate > 0f) {
            runCatching {
                builderClass.getMethod("setRequestedRefreshRate", Float::class.javaPrimitiveType)
                    .invoke(builder, refreshRate)
            }
        }
        val config = builderClass.getMethod("build").invoke(builder)

        val globalClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val global = globalClass.getMethod("getInstance").invoke(null)
        val createMethod = globalClass.declaredMethods.firstOrNull { method ->
            method.name == "createVirtualDisplay" &&
                method.parameterTypes.any { it == configClass }
        } ?: error("找不到兼容的 createVirtualDisplay 方法")

        createMethod.isAccessible = true
        val arguments = createMethod.parameterTypes.map { type ->
            when {
                type == configClass -> config
                type == Context::class.java -> context
                type == String::class.java -> "com.android.shell"
                type == Boolean::class.javaPrimitiveType -> false
                type == Int::class.javaPrimitiveType -> 0
                type == Long::class.javaPrimitiveType -> 0L
                else -> null
            }
        }.toTypedArray()

        val display = createMethod.invoke(global, *arguments) as? VirtualDisplay
            ?: error("系统没有返回 VirtualDisplay")
        // U-3：系统句柄已经建出来了，后续任何一步失败都必须还回去，
        // 否则这块虚拟屏会留在系统里继续消耗合成/编码资源，而调用方只收到一个异常。
        try {
            if (display.surface !== surface) {
                display.surface = surface
            }
            val displayId = display.display.displayId
            check(displayId > 0) { "系统返回了无效虚拟屏 ID：$displayId" }
            displays[displayId] = DisplayRecord(display, name, width, height)
            Log.i(TAG, "Created display $displayId ($name): ${width}x$height@$densityDpi, alive=${displays.size}")
            return displayId
        } catch (error: Throwable) {
            runCatching { display.release() }
            throw error
        }
    }

    /** 只回收同名的虚拟屏；不同 name 的屏（例如腾讯地图画中画）保持存活。 */
    private fun releaseDisplaysNamed(name: String) {
        displays.entries
            .filter { it.value.name == name }
            .map { it.key }
            .forEach(::releaseDisplay)
    }

    /**
     * 原地改虚拟屏尺寸（9.9.9）。
     *
     * 和「release + create + launchPackage」的区别是**进程不动**：`VirtualDisplay.resize`
     * 只会让系统下发一次配置变更，屏上的 App 按新尺寸重排自己 —— 腾讯地图在导航中
     * 切到「全屏腾讯地图」时能直接把路线界面拉宽铺满，不会回到首页、也不会丢路线。
     *
     * 注意顺序：先 resize 再 setSurface。新 Surface 由调用方按新尺寸建好（ImageReader），
     * 尺寸对不上时系统会拒绝 resize 或画面被裁，所以两者必须同步传进来。
     */
    override fun resizeDisplay(
        displayId: Int,
        width: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface
    ): Int {
        ensureCaller()
        if (width <= 0 || height <= 0 || densityDpi <= 0) return -3
        if (!surface.isValid) return -3
        val record = displays[displayId] ?: return -2
        return try {
            record.virtualDisplay.resize(width, height, densityDpi)
            record.virtualDisplay.surface = surface
            displays[displayId] = record.copy(width = width, height = height)
            Log.i(TAG, "Resized display $displayId (${record.name}): ${width}x$height@$densityDpi")
            0
        } catch (error: Throwable) {
            Log.e(TAG, "Resize display $displayId failed: ${error.message}", error)
            -1
        }
    }

    override fun launchPackage(displayId: Int, packageName: String): Boolean {
        ensureCaller()
        if (!displays.containsKey(displayId)) return false
        // R-4：这个方法会以 shell 身份在虚拟屏拉起任意包的 launcher，必须过白名单
        if (!isAllowedPackage(packageName)) return false
        val component = resolveLauncherComponent(packageName)
        if (component == null) {
            Log.e(TAG, "Could not resolve launcher for $packageName")
            return false
        }
        Log.i(TAG, "Launching $component on display $displayId")
        /*
         * 10.5.5：`-f` 从 0x10000000（NEW_TASK）改成 **0x10008000（NEW_TASK | CLEAR_TASK）**。
         *
         * 原因（实测坑）：`am start --display X` 对**已经有 task 的 App 无效** ——
         * 它不会在虚拟屏新建，而是把主屏上那个旧 task 拉到前台。
         * 表现就是：腾讯地图的窗口以主屏 `type=1` 抢走焦点，
         * `mCurrentFocus=com.tencent.map/.AppIcon`，我们的 Activity 虽然
         * `mFocusedApp` 仍是前台，却收不到任何触摸 —— 九宫格点不动、长按无反应，
         * 用户看到的是"界面还在但全是死的"。
         *
         * CLEAR_TASK 只清这个 task 的 Activity 栈，不杀进程、不动进程内的导航 service，
         * 所以正在进行的导航不会丢；换来的是每次都能在目标 display 上真正新建窗口。
         */
        val result = shell(
            "am start -W --user 0 --display $displayId -f 0x10008000 -n ${quote(component)}"
        )
        if (result.exitCode != 0) {
            Log.e(TAG, "Launch failed: ${result.output}")
        }
        return result.exitCode == 0
    }

    /**
     * 在指定虚拟屏上以 `am start` 启动一个带 data URI 的 Activity（9.9.7）。
     *
     * 用途是「双地图并行导航」：把 `qqmap://map/routeplan?...` 定向打进副屏，
     * 让腾讯地图直接打开到驾车路线规划页。和 [launchPackage] 同一条 shell 通道，
     * 区别只是多了 `-a <action> -d <uri>`；URI 由调用方拼好，这里只负责转义。
     */
    override fun startActivityOnDisplay(
        displayId: Int,
        action: String,
        data: String,
        packageName: String
    ): Int {
        ensureCaller()
        if (!displays.containsKey(displayId)) return -2
        rejectActivityParams(action, data, packageName)?.let { return it }
        // 用校验过的（trim 后的）值拼命令，而不是校验副本、拼接原串
        val packageClause = if (packageName.isNotBlank()) " -p ${quote(packageName.trim())}" else ""
        // 保持与手工验证完全一致的最小命令：`am start` 自己就会带上 NEW_TASK
        // （实测 intent 里 flg=0x10000000），所以这里不需要再显式 `-f`。
        // URI 必须过 [quote]：`&` 不过 shell 引号会被当成后台分隔符，命令被截断。
        // action / packageName 用 rejectActivityParams 校验过的 trim 值。
        val result = shell(
            "am start -W --user 0 --display $displayId" +
                " -a ${quote(action.trim())} -d ${quote(data)}$packageClause"
        )
        if (result.exitCode == 0) {
            Log.i(TAG, "startActivity on display $displayId: ${result.output.take(160)}")
        } else {
            Log.e(TAG, "startActivity on display $displayId failed: ${result.output}")
        }
        return result.exitCode
    }

    /**
     * 结束一个后台 app（退出投屏时清理高德用）。
     *
     * 只杀进程、不清数据：下次投屏仍是干净的冷启动，用户的登录态/收藏都在。
     * 虚拟屏释放后高德的任务已经销毁，这一步是为了把它们的常驻定位/推送子进程
     * 一并收掉，避免退出后还在后台耗电。
     */
    override fun stopPackage(packageName: String): Boolean {
        ensureCaller()
        if (packageName.isBlank()) return false
        // R-4：`am force-stop` 对 shell 来说没有对手，只允许收掉投屏涉及的三个导航包
        if (!isAllowedPackage(packageName)) {
            Log.w(TAG, "force-stop 被拒绝：$packageName 不在白名单")
            return false
        }
        val result = shell("am force-stop ${quote(packageName.trim())}")
        Log.i(TAG, "force-stop $packageName -> exit=${result.exitCode}")
        return result.exitCode == 0
    }

    /**
     * 同 [startActivityOnDisplay]，但把 `am` 的完整输出带回调用方。
     *
     * 用途：UserService 写不了 /sdcard（SELinux），app 侧日志又被系统缓冲冲掉，
     * 只能把输出经 Binder 带回去，由 app 落到自己的 files 目录里排查。
     */
    override fun startActivityOnDisplayVerbose(
        displayId: Int,
        action: String,
        data: String,
        packageName: String
    ): String {
        ensureCaller()
        if (!displays.containsKey(displayId)) return "display-missing"
        rejectActivityParams(action, data, packageName)?.let { return "rejected: bad action/package/scheme (code=$it)" }
        val packageClause = if (packageName.isNotBlank()) " -p ${quote(packageName.trim())}" else ""
        val command = "am start -W --user 0 --display $displayId" +
            " -a ${quote(action.trim())} -d ${quote(data)}$packageClause"
        val result = shell(command)
        return "exit=${result.exitCode} cmd=$command out=${result.output.take(400)}"
    }

    override fun ensurePackageOnDisplay(displayId: Int, packageName: String): Int {
        ensureCaller()
        if (!displays.containsKey(displayId)) return ENSURE_UNKNOWN_DISPLAY
        if (!isAllowedPackage(packageName)) return ENSURE_INSPECTION_FAILED
        val targetPackage = packageName.trim()

        val stackList = shell("am stack list")
        if (stackList.exitCode != 0) {
            Log.e(TAG, "Could not inspect activity stacks: ${stackList.output}")
            return ENSURE_INSPECTION_FAILED
        }

        // 左边界要锚定：`contains("com.x/")` 会让 `fake.com.x/.Main` 也命中
        val task = ROOT_TASK_PATTERN.findAll(stackList.output)
            .firstOrNull { match -> componentOfPackage(match.value, targetPackage) }
        if (task == null) {
            return if (launchPackage(displayId, targetPackage)) {
                ENSURE_RESTORED
            } else {
                ENSURE_RESTORE_FAILED
            }
        }

        val rootTaskId = task.groupValues[1].toIntOrNull() ?: return ENSURE_INSPECTION_FAILED
        val currentDisplayId = task.groupValues[2].toIntOrNull() ?: return ENSURE_INSPECTION_FAILED
        if (currentDisplayId == displayId) return ENSURE_UNCHANGED

        Log.w(
            TAG,
            "$targetPackage moved from display $displayId to $currentDisplayId; " +
                "restoring root task $rootTaskId"
        )
        val move = shell("am display move-stack $rootTaskId $displayId")
        if (move.exitCode != 0) {
            Log.e(TAG, "Could not move root task $rootTaskId: ${move.output}")
            return ENSURE_RESTORE_FAILED
        }

        // Relaunching refreshes the layer stack after some vendor task managers move the task.
        return if (launchPackage(displayId, targetPackage)) {
            ENSURE_RESTORED
        } else {
            ENSURE_RESTORE_FAILED
        }
    }

    /**
     * `am stack list` 的一段任务输出里，是否出现 `包名/组件`。
     * 要求 `/` 前面紧贴着完整的包名，且包名左侧不是标识符字符。
     */
    private fun componentOfPackage(stackText: String, packageName: String): Boolean {
        val pattern = Regex("(?<![A-Za-z0-9_.])" + Regex.escape(packageName) + "/")
        return pattern.containsMatchIn(stackText)
    }

    /** 投屏相关操作（启动 / 强停 / 看守）只针对这三个导航包。 */
    private fun isAllowedPackage(packageName: String): Boolean =
        packageName.trim() in ALLOWED_PACKAGES

    override fun injectTouch(
        displayId: Int,
        gestureId: Int,
        action: Int,
        x: Float,
        y: Float,
        pointerId: Int
    ): Boolean {
        ensureCaller()
        val display = displays[displayId] ?: return false
        if (gestureId < 0 || pointerId !in 0 until MAX_POINTERS) return false
        if (!x.isFinite() || !y.isFinite()) return false

        synchronized(touchLock) {
            val key = GestureKey(displayId, gestureId)
            val now = SystemClock.uptimeMillis()
            val pointer = TrackedPointer(
                pointerId,
                x.coerceIn(0f, 1f) * (display.width - 1),
                y.coerceIn(0f, 1f) * (display.height - 1)
            )
            val state = gestures[key]
            val command = when (action and MotionEvent.ACTION_MASK) {
                MotionEvent.ACTION_DOWN -> {
                    val active = state ?: GestureState(now).also { gestures[key] = it }
                    if (active.pointers.containsKey(pointerId) ||
                        active.pointers.size >= MAX_POINTERS
                    ) {
                        return false
                    }
                    active.pointers[pointerId] = pointer
                    val pointerIndex = active.pointers.keys.indexOf(pointerId)
                    TouchCommand(
                        if (active.pointers.size == 1) {
                            MotionEvent.ACTION_DOWN
                        } else {
                            MotionEvent.ACTION_POINTER_DOWN or
                                (pointerIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        },
                        active
                    )
                }
                MotionEvent.ACTION_MOVE -> {
                    val active = state ?: return false
                    if (!active.pointers.containsKey(pointerId)) return false
                    active.pointers[pointerId] = pointer
                    TouchCommand(MotionEvent.ACTION_MOVE, active)
                }
                MotionEvent.ACTION_UP -> {
                    val active = state ?: return false
                    if (!active.pointers.containsKey(pointerId)) return false
                    active.pointers[pointerId] = pointer
                    val pointerIndex = active.pointers.keys.indexOf(pointerId)
                    val eventAction = if (active.pointers.size == 1) {
                        MotionEvent.ACTION_UP
                    } else {
                        MotionEvent.ACTION_POINTER_UP or
                            (pointerIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                    }
                    TouchCommand(eventAction, active, removePointerId = pointerId)
                }
                MotionEvent.ACTION_CANCEL -> {
                    val active = state ?: return false
                    TouchCommand(MotionEvent.ACTION_CANCEL, active, cancelGesture = true)
                }
                else -> return false
            }

            val injected = injectMotionEvent(displayId, now, command)
            if (!injected || command.cancelGesture) {
                gestures.remove(key)
            } else if (command.removePointerId != null) {
                command.state.pointers.remove(command.removePointerId)
                if (command.state.pointers.isEmpty()) gestures.remove(key)
            }
            return injected
        }
    }

    override fun cancelTouch(displayId: Int, gestureId: Int) {
        ensureCaller()
        synchronized(touchLock) {
            val key = GestureKey(displayId, gestureId)
            val state = gestures.remove(key) ?: return
            injectMotionEvent(
                displayId,
                SystemClock.uptimeMillis(),
                TouchCommand(MotionEvent.ACTION_CANCEL, state, cancelGesture = true)
            )
        }
    }

    override fun injectKey(displayId: Int, keyCode: Int): Boolean {
        ensureCaller()
        if (!displays.containsKey(displayId)) return false
        if (keyCode != KeyEvent.KEYCODE_BACK) return false
        val now = SystemClock.uptimeMillis()
        return injectKeyEvent(displayId, now, KeyEvent.ACTION_DOWN, keyCode) &&
            injectKeyEvent(displayId, now, KeyEvent.ACTION_UP, keyCode)
    }

    override fun releaseDisplay(displayId: Int) {
        ensureCaller()
        synchronized(touchLock) {
            gestures.keys.removeAll { it.displayId == displayId }
        }
        displays.remove(displayId)?.virtualDisplay?.release()
    }

    private fun resolveLauncherComponent(packageName: String): String? {
        val result = shell(
            "cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER ${quote(packageName)}"
        )
        Log.i(TAG, "resolve-activity exit=${result.exitCode}: ${result.output}")
        if (result.exitCode != 0) return null
        return result.output.lineSequence()
            .map(String::trim)
            .lastOrNull { it.contains('/') && !it.contains("No activity", ignoreCase = true) }
    }

    private fun initializeInputManager(): Any {
        val context = systemContext()
        val inputManagerClass = Class.forName("android.hardware.input.InputManager")
        return context.getSystemService("input")
            ?: inputManagerClass.getMethod("getInstance").invoke(null)
            ?: error("InputManager system service is unavailable")
    }

    private fun injectMotionEvent(
        displayId: Int,
        eventTime: Long,
        command: TouchCommand
    ): Boolean {
        val pointers = command.state.pointers.values.toList()
        if (pointers.isEmpty()) return false
        val properties = pointers.map { pointer ->
            MotionEvent.PointerProperties().apply {
                id = pointer.id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }.toTypedArray()
        val coordinates = pointers.map { pointer ->
            MotionEvent.PointerCoords().apply {
                x = pointer.x
                y = pointer.y
                pressure = 1f
                size = 1f
            }
        }.toTypedArray()
        val event = MotionEvent.obtain(
            command.state.downTime,
            eventTime,
            command.action,
            pointers.size,
            properties,
            coordinates,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
        return try {
            setDisplayIdMethod.invoke(event, displayId)
            val accepted = injectInputEventMethod.invoke(
                inputManager,
                event,
                INJECT_INPUT_EVENT_MODE_ASYNC
            ) == true
            if ((command.action and MotionEvent.ACTION_MASK) != MotionEvent.ACTION_MOVE) {
                Log.d(
                    TAG,
                    "Touch action=${command.action} display=$displayId " +
                        "pointers=${pointers.map { it.id }} accepted=$accepted"
                )
            }
            accepted
        } catch (error: Throwable) {
            Log.e(TAG, "Touch injection failed for display $displayId", error)
            false
        } finally {
            event.recycle()
        }
    }

    private fun injectKeyEvent(
        displayId: Int,
        eventTime: Long,
        action: Int,
        keyCode: Int
    ): Boolean {
        val event = KeyEvent(
            eventTime,
            eventTime,
            action,
            keyCode,
            0,
            0,
            0,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD
        )
        return try {
            setDisplayIdMethod.invoke(event, displayId)
            injectInputEventMethod.invoke(
                inputManager,
                event,
                INJECT_INPUT_EVENT_MODE_ASYNC
            ) == true
        } catch (error: Throwable) {
            Log.e(TAG, "Key injection failed for display $displayId", error)
            false
        }
    }

    /**
     * 调用方校验（2026-11-28，S1-3；R-4 重构为公共 [HostUidGate]）。
     *
     * 本服务以 **shell 身份**运行，能力包括任意包启动/强停、`am start` 任意 action+URI、
     * 触摸与按键注入。之前没有任何一处检查调用者——安全完全依赖 Shizuku 的包名校验这一层。
     * 这里补上纵深防御：只接受宿主 App（release/debug 两个 applicationId）与本进程内部调用。
     *
     * UNVERIFIED（一个宿主 uid 都解析不到）时放行并打 warn：这层的定位是纵深防御，
     * 不让它成为"ROM 包可见性一变、投屏就整体失效"的单点。与上一版的区别是
     * 闸门每次未命中都会实时重查，所以这种状态只持续到 PackageManager 恢复可查为止。
     */
    private fun ensureCaller() {
        when (callerGate.decide(Binder.getCallingUid(), Process.myUid())) {
            CallerDecision.ALLOW -> Unit
            CallerDecision.UNVERIFIED -> Log.w(
                TAG,
                "无法解析宿主 App uid，调用方校验暂不生效（caller uid=${Binder.getCallingUid()}）"
            )
            CallerDecision.DENY -> {
                Log.w(TAG, "拒绝非宿主调用：uid=${Binder.getCallingUid()}")
                throw SecurityException("caller uid=${Binder.getCallingUid()} 不是宿主 App，拒绝访问特权投屏服务")
            }
        }
    }

    private val callerGate = HostUidGate {
        resolveHostUidsFromPackageManager(shellSystemContext().packageManager)
    }

    private fun systemContext(): Context = shellSystemContext()

    private fun virtualDisplayFlags(): Int {
        return when {
            Build.VERSION.SDK_INT >= 34 -> 23883
            Build.VERSION.SDK_INT >= 33 -> 7499
            else -> 331
        }
    }

    /**
     * `am start` 的参数白名单（2026-11-28，S1-3 后半）。
     *
     * `startActivityOnDisplay` 会把 action / data / package 拼进 `sh -c "am start ..."`，
     * 光靠 [quote] 只能防"命令被截断"，防不了"用合法语法启动任意应用/任意深链"。
     * 这里把三个参数都收窄到**当前唯一的真实调用方**会用到的取值：
     * `ProjectionService.launchSecondaryNavigation` → `ACTION_VIEW` + `androidamap://navi?...`
     * + `com.autonavi.minimap`。
     *
     * 以后要支持新的导航深链，必须同时改这里和调用方——这是有意为之：
     * 让"多开一个可启动的目标"成为一次显式决定，而不是顺手传个新字符串。
     *
     * @return null = 参数合法；非 null = 应返回给调用方的错误码
     */
    private fun rejectActivityParams(action: String, data: String, packageName: String): Int? {
        val act = action.trim()
        if (act !in ALLOWED_ACTIONS) {
            Log.w(TAG, "拒绝 am start：未授权的 action=$act")
            return PARAM_REJECTED
        }
        val pkg = packageName.trim()
        if (pkg.isEmpty() || pkg !in ALLOWED_PACKAGES) {
            Log.w(TAG, "拒绝 am start：未授权的 package=$pkg")
            return PARAM_REJECTED
        }
        // 控制字符会把"一个参数"变成"两行命令"：即使过了 quote 也不接受
        if (data.any { it == '\u0000' || it == '\n' || it == '\r' }) {
            Log.w(TAG, "拒绝 am start：data 含控制字符")
            return PARAM_REJECTED
        }
        val scheme = data.substringBefore(':', "").trim().lowercase()
        if (scheme !in ALLOWED_URI_SCHEMES) {
            Log.w(TAG, "拒绝 am start：未授权的 URI scheme=$scheme")
            return PARAM_REJECTED
        }
        return null
    }

    private fun shell(command: String): ShellResult {
        val result = ShellRunner.run(command, SHELL_TIMEOUT_SECONDS)
        return ShellResult(result.exitCode, result.output)
    }

    private fun quote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private data class ShellResult(val exitCode: Int, val output: String)

    private data class DisplayRecord(
        val virtualDisplay: VirtualDisplay,
        val name: String,
        val width: Int,
        val height: Int
    )

    private data class GestureKey(val displayId: Int, val gestureId: Int)

    private data class TrackedPointer(val id: Int, val x: Float, val y: Float)

    private data class GestureState(
        val downTime: Long,
        val pointers: LinkedHashMap<Int, TrackedPointer> = LinkedHashMap()
    )

    private data class TouchCommand(
        val action: Int,
        val state: GestureState,
        val removePointerId: Int? = null,
        val cancelGesture: Boolean = false
    )

    companion object {
        private const val TAG = "Amap2TeslaPrivileged"
        private const val SHELL_TIMEOUT_SECONDS = 8L
        private const val ENSURE_UNKNOWN_DISPLAY = -1
        private const val ENSURE_INSPECTION_FAILED = -2
        private const val ENSURE_RESTORE_FAILED = -3
        private const val ENSURE_UNCHANGED = 0
        private const val ENSURE_RESTORED = 1
        private const val MAX_POINTERS = 2
        /** `am start` 参数非法（S1-3）：与"未知 display(-2)"、"shell 失败(-1)"区分开 */
        private const val PARAM_REJECTED = -3
        /** 只允许拉起导航类 Activity（值来自 ProjectionService 的唯一调用点） */
        private val ALLOWED_ACTIONS = setOf("android.intent.action.VIEW")
        /**
         * 投屏允许触碰的包：启动 / 强停 / 看守 / `am start -p` 共用这一份（R-4）。
         * 以后要支持新的导航 App，必须同时改这里和调用方——这是有意为之：
         * 让"多开一个可被 shell 启停的目标"成为一次显式决定。
         */
        private val ALLOWED_PACKAGES = setOf(
            "com.autonavi.amapauto",    // 高德车机版（主屏）
            "io.dushu.car",             // 比亚迪高德（主屏）
            "com.tencent.wecarnavi",    // 腾讯车机版（主屏）
            "com.autonavi.minimap",     // 高德手机版（副屏导航）
        )
        /**
         * 只放行导航类深链 scheme。http/https 已移除（R-4）：当前没有任何调用方用得到，
         * 而"以 shell 身份在车机屏幕上打开任意网址"不是投屏该有的能力。
         */
        private val ALLOWED_URI_SCHEMES = setOf("androidamap", "amapuri", "qqmap")
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
        private val ROOT_TASK_PATTERN = Regex(
            """RootTask id=(\d+).*?displayId=(\d+).*?(?=\r?\nRootTask id=|\z)""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )
    }
}
