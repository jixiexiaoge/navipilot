package com.navipilot.amap2tesla.projection

import android.content.Context

/**
 * 运行模式：App 一次只跑**一种**地图源、只建**一块**虚拟屏。
 *
 * 10.2.0 之前的模型是「主屏高德车机版 + 副屏腾讯地图画中画」两块屏同时在跑：
 * 两块屏各自编码、两个地图 app 各自导航，耗电翻倍，而且在车机上还得靠「长按目的地」
 * 轮换布局才看得全。现在改成开机时二选一，只建所选模式那一路。
 *
 * 为什么把包名也放进枚举：虚拟屏里拉起哪个 app 完全由它决定，
 * The selected car map app owns the primary projection slot.
 */
enum class RunMode(
    /** 落盘用的稳定 key。改这个值等于让老用户丢掉已保存的选择，不要动。 */
    val storageKey: String,
    /** 给用户看的名字，与投屏页/弹窗里的文案保持一致。 */
    val label: String,
    /** 该模式下虚拟屏里要拉起的包名。 */
    val packageName: String,
) {
    AMAP("amap", "高德车机版", "com.autonavi.amapauto"),
    BYD_AMAP("byd_amap", "比亚迪高德", "io.dushu.car"),
    TENCENT("tencent", "腾讯车机版", "com.tencent.wecarnavi");

    val isTencent: Boolean get() = this == TENCENT
    val isBydAmap: Boolean get() = this == BYD_AMAP

    companion object {
        /** 无法识别（null / 脏值 / 老版本残留）一律当高德：那是历史默认，也是装得最多的一个。 */
        fun fromKey(key: String?): RunMode? = entries.firstOrNull { it.storageKey == key }
    }
}

/**
 * 运行模式的持久化。
 *
 * 与 [SecondaryPrefs] 的区别：那个是「副屏开不开」的布尔开关，本类是「只跑哪一个」的
 * 三态（高德 / 腾讯 / **还没选过**）。`load()` 返回 null 是刻意的 —— 首次启动必须让用户
 * 明确选一次，不能靠默认值静默替他决定，否则他会以为「装完就能用腾讯」。
 */
object RunModePrefs {
    private const val PREFS = "amap2tesla_run_mode"
    private const val KEY_MODE = "run_mode"

    /** null = 用户还没有做过选择（首次启动），调用方应弹选择框。 */
    fun load(context: Context): RunMode? = RunMode.fromKey(
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODE, null)
    )

    fun save(context: Context, mode: RunMode) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.storageKey)
            .apply()
    }

    /** 读不到就给高德 —— 只给「已经确定要走流程、不该再问用户」的地方用。 */
    fun loadOrDefault(context: Context): RunMode = load(context) ?: RunMode.AMAP
}
