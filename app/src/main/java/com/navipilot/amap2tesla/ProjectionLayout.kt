package com.navipilot.amap2tesla

import android.content.Context

/**
 * 投屏画面的显示布局（9.8，10.2.3 起只有 [MAP] 会被真正使用）。
 *
 * 历史：双屏时代（主屏车机版 + 副屏腾讯地图）这里决定浏览器怎么摆两块屏。
 * 10.2.0 改成「一次只跑一个源、只建一块虚拟屏」之后，`SPLIT`/`PHONE` 已经没有第二块屏可摆，
 * 但**枚举和前端样式都保留**：老版本存过的 `split` 仍要能读出来（读到就收敛成 MAP），
 * 直接删枚举会让升级用户的 SP 脏值变成异常路径。
 */
enum class ProjectionLayout(val wire: String) {
    SPLIT("split"),
    MAP("map"),
    PHONE("phone");

    /** 长按九宫格「目的地」时的下一态（10.2.1 起该入口已移除，保留纯函数给测试）。 */
    fun next(): ProjectionLayout = when (this) {
        SPLIT -> MAP
        MAP -> PHONE
        PHONE -> SPLIT
    }

    companion object {
        /**
         * 10.2.3：默认值从 `split` 改成 `map`。
         *
         * `split` 是双屏时代的默认（左腾讯 + 右车机）。单屏架构下如果还落到 split，
         * 唯一那一路画面会被塞进左半栏、右侧留一条空白 —— 浏览器里看就是
         * 「画面被压扁、比例完全不对」。这是 10.2.0~10.2.2 的实际 bug。
         */
        const val DEFAULT_WIRE = "map"

        /** 脏值/老值一律收敛成全屏：单屏架构下没有第二种合法布局。 */
        fun fromWire(raw: String?): ProjectionLayout =
            entries.firstOrNull { it.wire == raw } ?: MAP

        /**
         * 读取布局。**读到的 split/phone 会被自动迁移成 MAP 并写回**。
         *
         * 迁移必须落盘：不写回的话每次启动都要纠正一次，而 `ProjectionState.layoutMode`
         * 与前端 `/health` 之间会有一瞬间的新旧值不一致，浏览器正好在那一帧连上就会
         * 按旧布局排版（画面被压扁一次，之后要等重连才恢复）。
         */
        fun load(context: Context): ProjectionLayout {
            val parsed = fromWire(
                context.applicationContext
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY, DEFAULT_WIRE)
            )
            if (parsed != MAP) {
                save(context, MAP)
                return MAP
            }
            return parsed
        }

        /** 存盘 + 同步进程内状态，供 `ProjectionState` 和广播读取。 */
        fun save(context: Context, layout: ProjectionLayout) {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY, layout.wire)
                .apply()
            ProjectionState.layoutMode = layout.wire
        }

        private const val PREFS = "amap2tesla_layout"
        private const val KEY = "layout_mode"
    }
}
