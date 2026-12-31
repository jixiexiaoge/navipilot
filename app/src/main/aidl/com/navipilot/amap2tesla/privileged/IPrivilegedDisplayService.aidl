package com.navipilot.amap2tesla.privileged;

import android.view.Surface;

/**
 * P0-2 接口契约：**每改一次本文件的方法签名或语义，必须把
 * PrivilegedContract.INTERFACE_VERSION 加 1**。app 端通过 probeCapabilities() 返回的
 * `iface=N` 握手，识别覆盖安装后仍存活的旧 UserService 进程并自动解绑重连。
 * 握手刻意复用已有方法，不新增 AIDL 方法（旧服务上调用新方法本身就调不通）。
 *
 * probeCapabilities 返回串格式：`可用：..., iface=N`（不可用则没有 iface 段）。
 */
interface IPrivilegedDisplayService {
    String probeCapabilities();
    int createVirtualDisplay(String name, int width, int height, int densityDpi, float refreshRate, in Surface surface);
    /**
     * 原地改尺寸：不 release / 不重建 / 不重新拉起应用。
     * 返回 0 成功；-1 系统拒绝；-2 没有这块屏；-3 参数非法。
     */
    int resizeDisplay(int displayId, int width, int height, int densityDpi, in Surface surface);
    boolean launchPackage(int displayId, String packageName);
    int ensurePackageOnDisplay(int displayId, String packageName);
    boolean injectTouch(int displayId, int gestureId, int action, float x, float y, int pointerId);
    void cancelTouch(int displayId, int gestureId);
    boolean injectKey(int displayId, int keyCode);
    void releaseDisplay(int displayId);
    int startActivityOnDisplay(int displayId, String action, String data, String packageName);
    String startActivityOnDisplayVerbose(int displayId, String action, String data, String packageName);
    boolean stopPackage(String packageName);
}
