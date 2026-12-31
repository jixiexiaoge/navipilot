package com.jixiexiaoge.drivingassist.navigation

/**
 * CAN 相位优先；CAN 不可用时才回退高德完整灯态。
 * 两源没有同灯关联，不能借用高德方向/倒计时。
 * CAN 黄灯没有协议槽位，撤销而不是用另一来源覆盖已知黄灯。
 *
 * 关于灯距（2026-11-23）：CAN 帧现在带上 `stopLineDistM`。
 * 它是**到停止线**的真实测距（不是灯杆位置，差几米），比"车速×红灯剩余时间"的
 * 反推可靠得多；后者在减速/读数抖动时会给出荒谬值，所以不用。
 * 只有该值本身有效（`distanceValid`）时才带，否则保持 null —— 车端允许省略。
 */
object TrafficSignalComposer {

    /** 车端码表：1 红 / 2 绿 / 3 黄 */
    private const val CAR_RED = 1
    private const val CAR_GREEN = 2

    /**
     * @param amap 高德 60073 解析出的导航灯组（可能为 null）
     * @param world 车端 7711 世界量（可能为 null / 已过期 / 超距）
     * @return 合成后的灯态；null = 两侧都没有可用相位，整条流应撤销
     */
    fun compose(amap: TrafficSignalData?, world: SignalWorld?): TrafficSignalData? {
        val car = world?.takeIf { it.usable } ?: return amap
        return when (car.lightColor) {
            CAR_RED -> TrafficSignalData(
                visible = true,
                distanceM = lampDistanceM(car),
                redValid = true,
                redOn = true,
                // 2026-11-06：source 跟着实际来源走。原来恒定 "navigation"，
                // 这帧分明是 CAN 给的，却对车端自称来自导航，按 source 分支的下游会判错。
                source = SIGNAL_SOURCE_CAR,
            )
            CAR_GREEN -> TrafficSignalData(
                visible = true,
                distanceM = lampDistanceM(car),
                greenValid = true,
                greenOn = true,
                source = SIGNAL_SOURCE_CAR,
            )
            else -> null
        }
    }

    /**
     * 到停止线的距离（米），只在源明确有效时给出。
     *
     * 负值/0 一律丢弃：`0 m` 会被车端当成"已经到了"，比"未知"更糟。
     */
    private fun lampDistanceM(world: SignalWorld): Int? =
        world.stopLineDistM?.toInt()?.takeIf { it > 0 }

    /** 诊断用：这一帧最终采用的是哪一侧 */
    fun chosenSource(amap: TrafficSignalData?, world: SignalWorld?): String = when {
        world?.usable == true && world.lightColor == CAR_RED -> "car"
        world?.usable == true && world.lightColor == CAR_GREEN -> "car"
        world?.usable == true -> "car_yellow_unsupported"
        amap != null -> "amap"
        world?.hasLamp == true && !world.distanceValid -> "car_out_of_range"
        else -> "none"
    }
}
