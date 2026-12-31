package com.navipilot.amap2tesla.privileged

/**
 * 特权服务（Shizuku UserService）与 app 进程之间的接口契约版本（P0-2）。
 *
 * 为什么需要：Shizuku 的 `:privileged-v2` 是**独立进程**，覆盖安装 APK 后它可能还活着，
 * 跑的是上一个版本的 AIDL 实现。此时 app 调用新增方法（例如 `resizeDisplay`）会直接
 * RemoteException，用户只看到「并行导航发送失败」这类含糊日志，很难反推是版本问题。
 *
 * 规则：**每次修改 `IPrivilegedDisplayService.aidl` 的方法签名/语义，必须把
 * [INTERFACE_VERSION] 加 1**。握手走已有的 `probeCapabilities()`（旧服务也能响应），
 * 不新增 AIDL 方法 —— 否则「探测方法本身就调不通」，等于没握手。
 *
 * 版本历史（「只改实现不改签名」也要升，否则老用户升级后跑的还是旧行为）：
 * - 1：初版。
 * - 2：`ensureCaller()` 调用方 UID 校验 + `am start` 参数白名单（非法返回 -3）
 *      + `launchPackage/stopPackage/ensurePackageOnDisplay` 包名白名单。
 */
object PrivilegedContract {
    const val INTERFACE_VERSION = 2

    const val METHOD_REGISTER_DAEMON = "registerDaemon"
    const val EXTRA_DISPLAY_BINDER = "displayBinder"
    const val EXTRA_LOGCAT_BINDER = "logcatBinder"
    const val EXTRA_INTERFACE_VERSION = "ifaceVersion"
    const val EXTRA_DAEMON_UID = "daemonUid"
    const val EXTRA_DAEMON_PID = "daemonPid"
    const val EXTRA_ACCEPTED = "accepted"

    fun daemonSocketName(packageName: String): String = "cp_priv_daemon_$packageName"

    fun daemonTcpPort(packageName: String): Int =
        if (packageName.endsWith(".debug")) 18090 else 18089
}

/**
 * 从 `probeCapabilities()` 的返回串里解析接口版本；旧版服务没有 `iface=` 段，返回 0。
 * 纯函数，便于单测覆盖「旧服务 / 新服务 / 异常串」三种情况。
 */
internal fun parseInterfaceVersion(probe: String): Int {
    val match = Regex("""iface=(\d+)""").find(probe) ?: return 0
    return match.groupValues[1].toIntOrNull() ?: 0
}
