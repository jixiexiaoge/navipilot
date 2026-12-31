package com.navipilot.amap2tesla.video

/**
 * P2-11：双路编码自适应档位（纯决策逻辑，便于单测）。
 *
 * 目标是在「不改变已验证画质上限」的前提下省 CPU / 省电：
 *  - 活跃档 = 现有实测档位（10fps / q62），**不提高**，避免增加负载；
 *  - 静止或隐藏时才降档，且始终保持有帧流过，恢复显示时不需要等冷启动。
 */
data class EncodingProfile(val fps: Int, val quality: Int) {
    override fun toString(): String = "${fps}fps/q$quality"
}

/** 副屏被布局隐藏（map 模式）：只有内部看门狗可能用到，最低档维持连接。 */
internal val SECONDARY_HIDDEN_PROFILE = EncodingProfile(4, 45)

/** 副屏可见但静止（无导航、近期无触摸）：降一档省 CPU。 */
internal val SECONDARY_IDLE_PROFILE = EncodingProfile(6, 52)

/** 副屏可见且活跃（导航中 / 近期有交互）：保持原有档位。 */
internal val SECONDARY_ACTIVE_PROFILE = EncodingProfile(10, 62)

/** 主屏被 phone 布局隐藏：降档但继续出帧，切回 split/map 时立即可见。 */
internal val PRIMARY_HIDDEN_PROFILE = EncodingProfile(8, 50)

internal fun chooseSecondaryProfile(visible: Boolean, active: Boolean): EncodingProfile =
    when {
        !visible -> SECONDARY_HIDDEN_PROFILE
        active -> SECONDARY_ACTIVE_PROFILE
        else -> SECONDARY_IDLE_PROFILE
    }

internal fun choosePrimaryProfile(
    hidden: Boolean,
    normalFps: Int,
    normalQuality: Int,
): EncodingProfile =
    if (hidden) PRIMARY_HIDDEN_PROFILE else EncodingProfile(normalFps, normalQuality)
