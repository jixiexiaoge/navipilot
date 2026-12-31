package com.jixiexiaoge.drivingassist

/**
 * MainActivity 的 UI 入口。
 *
 * 具体的 @Composable 页面按职责拆到同包扩展文件里，改某个页面不用再翻两千行：
 *  - `MainActivityUIHomePages.kt`：主页框架、九宫格入口、目的地胶囊、页面壳
 *  - `MainActivityUISmartSpeed.kt`：智能限速页
 *  - `MainActivityUIMembership.kt`：会员页与开通弹窗
 *  - `MainActivityUIProjection.kt`：投屏仪表盘与特斯拉投屏启动
 *
 * 这些函数都是 `internal fun MainActivityUI.Xxx()` 扩展：调用点写法与拆之前完全一致，
 * 只是 `core` 从 private 放宽为 internal，方法体逐字未改。
 */
class MainActivityUI(
    internal val core: MainActivityCore
) {

}
