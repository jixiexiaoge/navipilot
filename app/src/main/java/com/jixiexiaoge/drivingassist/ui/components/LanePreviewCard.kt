package com.jixiexiaoge.drivingassist.ui.components

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jixiexiaoge.drivingassist.bydprobe.BydLanePreviewBuilder
import com.jixiexiaoge.drivingassist.bydprobe.BydNaviBridge
import com.jixiexiaoge.drivingassist.tencentcar.TencentNaviBridge
import com.jixiexiaoge.drivingassist.tencentcar.logcat.EngineLogObservation
import com.jixiexiaoge.drivingassist.tencentcar.logcat.EngineLogParser
import com.jixiexiaoge.drivingassist.tencentcar.logcat.EngineLogProbe
import com.jixiexiaoge.drivingassist.tencentcar.logcat.EngineLogStore
import com.navipilot.amap2tesla.projection.RunMode
import kotlinx.coroutines.delay

/**
 * 车道卡片的**数据读取**：只读现有对象，不新建采集、不触发轮询。
 *
 * - 逐车道箭头/颜色：`TencentNaviBridge.laneSnapshot()`（AIDL LineInfoModel，事件驱动）
 * - 车道数与自车位置：引擎日志 `dumpLaneSummary`（持续输出）
 */
internal object LanePreviewSource {

    /** 日志侧车道数量的有效期：路口段约 1~3 秒一条，5 秒之外的数量不属于当前路口 */
    private const val LOG_TTL_MS = 5_000L

    /**
     * 引导线有效期。
     *
     * 实测中位间隔 1.0 秒，但存在最长 425 秒的无引导空档（路口之间不产帧）。
     * 5 秒之外的拓扑一律当「无引导」—— 不能让上一个路口的 prev→next 挂在新路口上。
     */
    private const val GUIDE_TTL_MS = 5_000L

    /**
     * 行驶引导的展示有效期。
     *
     * 比 [GUIDE_TTL_MS] 宽：动作/距离是"给人看的连续信息"，路口间隙会短暂断流；
     * 5 秒会让它在两个路口之间闪成"等待更新"。10 秒之外才认为真的没有引导。
     */
    private const val GUIDE_DISPLAY_TTL_MS = 10_000L

    /**
     * `hdLaneMatch`（自车车道 + 置信度）的有效期。
     *
     * 它是**触发式 dump**（1944 里 334 帧 / 22 分钟 ≈ 0.25Hz），必须比周期帧宽：
     * 用 5s 会让它在大部分时间"看起来没有"，读的人反而以为引擎不推。
     */
    private const val HD_LANE_TTL_MS = 10_000L

    /**
     * `laneMatchUpdate`（引擎自报"正在变道"）的有效期。
     *
     * 11/28 样本 33 条 / 约 12 分钟 ≈ 0.05Hz，明显是**触发式**打印。
     * 用 5 秒会让它几乎永远不出现；30 秒与 `Switch:` 同档，拿到实测间隔后再重定。
     */
    private const val MATCH_UPDATE_TTL_MS = 30_000L

    /**
     * 电子眼角标的有效期。
     *
     * `_NaviDataCollector: camera` 是**事件帧**（电子眼进入视野时打），不是 1Hz 周期帧。
     * 5 秒会让 300m 外的提醒只闪一下就消失；30 秒 ≈ 同速下走过的距离，够用且不会
     * 在开过去之后还挂着。
     */
    private const val CAMERA_TTL_MS = 30_000L

    fun loadForMode(runMode: RunMode): LanePreview =
        if (runMode.isBydAmap) {
            load(monoNow = SystemClock.elapsedRealtime(), runMode = runMode)
        } else {
            load(monoNow = System.nanoTime() / 1_000_000, runMode = runMode)
        }

    fun load(
        monoNow: Long = System.nanoTime() / 1_000_000,
        runMode: RunMode = RunMode.TENCENT,
    ): LanePreview {
        if (runMode.isBydAmap) {
            return runCatching { BydNaviBridge.lanePreview(monoNow) }
                .getOrElse { BydLanePreviewBuilder.empty() }
        }
        /*
         * 三级回退取车道图（展示专用，不碰控车口径）：
         *   code8 事件（15s）→ code24 图标数组（1Hz，3s）→ 上一次有效组（保持显示，120s）
         *
         * 1125B 实测 code8 全程只有 23 帧，只靠它车道卡只能亮几秒 —— 这是"方向卡片时有时无"的根因。
         * code24 是腾讯自己每秒拉的同一份数据，已经在 `extras["lane"]` 里。
         */
        val (group, sourceTag) = runCatching { TencentNaviBridge.laneForDisplay(monoNow) }
            .getOrNull() ?: (null to "none")
        /*
         * 年龄**不做 coerceAtLeast(0)**（2026-11-28）。
         *
         * 负数年龄意味着"快照时间戳在未来" —— 只可能来自时钟异常或跨会话残留。
         * 把它压成 0 等于把异常帧伪装成"刚刚更新"，而调用方（Builder）用 `age >= 0`
         * 判断要不要显示，保留负数正好让它自然落到"未知"。
         */
        val aidlAge = if (group != null) monoNow - group.receivedMonoMs else -1
        val raw = group?.items?.map {
            LanePreviewBuilder.RawLane(
                index = it.index,
                arrow = it.arrowRaw,
                flag = it.flagRaw,
                property = it.propertyRaw,
                /*
                 * 只有 code8 事件带推荐位。code24 图标名里没有推荐信息，
                 * "保持显示"的组更不能用旧推荐 → 一律 false，避免上次的推荐复活。
                 */
                recommend = sourceTag == "aidl" && it.recommended,
            )
        } ?: emptyList()

        val store = runCatching { EngineLogProbe.instance()?.store }.getOrNull()
        // 一次取快照：两次读取之间可能被追加/清空，那会拼出「新引导帧 + 旧拓扑」
        val snaps = store?.latestSnapshotByKind().orEmpty()
        val session = store?.currentCaptureSession() ?: -1

        /*
         * 2026-11-28（体检报告 P1-4 + 引擎 Log 深挖建议 2）：**所有**日志快照统一走
         * [freshSnap] 的三道闸 —— 完整、同会话、年龄在窗口内。
         *
         * 原来每个消费点各写一遍 takeIf，漏一个就是一个洞：
         * - `dumpLaneSummary` 曾只判年龄 → 采集重启后的旧帧 5 秒内仍被当当前值；
         * - `laneMatch` / `hdLaneMatch` / `laneCapability` 连 `complete` 都没查 →
         *   被截断的行（laneCount 有、laneNum 没有）直接进卡片；
         * - 年龄用 `coerceAtLeast(0)` → 未来时间戳被压成"刚更新"。
         */
        val logSnap = snaps.freshSnap("dumpLaneSummary", session, monoNow, LOG_TTL_MS)
        val logAge = logSnap?.let { monoNow - it.monoMs } ?: -1
        val logFresh = logAge in 0..LOG_TTL_MS

        /*
         * 引导线旁路（logcat SetGuideLineData）。
         *
         * 三道校验缺一不可：
         * 1. `captureSession`：beginCaptureSession() 不清索引，重启/重连后的旧帧还可能在表里；
         * 2. `consistent` + `complete`：坏帧/截断帧不进卡片（页面仍能看到，排障与展示分离）；
         * 3. `routeId` 对齐：偏航换代后引导帧已更新、而 modify 索引还是旧路线时，宁可什么都不显示。
         *
         * 这里不用 [freshSnap]：它要求 `complete`，而 `gFresh` 还要额外看 `consistent`，
         * 并且 `gAge` 需要如实展示"过期了多久"，所以保留会话/时间分开判。
         */
        val gSnap = snaps["guideLine"]?.takeIf { it.captureSession == session && it.monoMs > 0 }
        val gAge = gSnap?.let { monoNow - it.monoMs } ?: -1
        val gFresh = gSnap != null && gAge in 0..GUIDE_TTL_MS &&
            gSnap.fields["consistent"] == "1" && gSnap.complete
        /*
         * modify 拓扑（变道段）。**必须和引导线同一个 TTL**（2026-11-27）。
         *
         * 原来只校验 captureSession + routeId，没有时间窗：`guideLineModify` 是
         * **事件帧**（hasModify 变 0 时不一定再推一条），所以一次"432→436"可能被
         * 留到几分钟后 —— 那期间它照样参与 `needChange` 判定，等于拿旧路的变道段
         * 判"现在要不要变道"。
         *
         * 过期后 needChange 变 null（"判不了"）是安全方向：卡片只会少说一句，
         * 不会说错一句。
         */
        val mSnap = snaps["guideLineModify"]?.takeIf {
            it.captureSession == session &&
                it.monoMs > 0 &&
                (monoNow - it.monoMs) in 0..GUIDE_TTL_MS &&
                gSnap != null && it.fields["routeId"] == gSnap.fields["routeId"]
        }

        /*
         * 自车 group（跨 kind 联动：`laneMatch.lane_TpId` × `guideTpidMap`）。
         *
         * 三道校验与引导线同口径，另加**两条**：
         * 1. `routeId` 对齐 —— guideTpidMap 是派生索引，偏航换代后旧路的映射表
         *    不能在 5 秒 TTL 内继续判"上一条路的 432→436"；
         * 2. 自车 tpId 自身也要新鲜 —— `_ROUTE` 是 5Hz 周期帧，导航结束就停；
         *    拿一小时前的 tpId 配新映射表，会判出一个"看起来合理"的错组号。
         *
         * 自车 tpId 只取 `laneMatch`：它是周期帧、样本量大；`hdLaneMatch` 是对象 dump
         * （本轮 67 帧触发式），拿它当主口径会在没有 dump 的时段直接断流。
         */
        val tSnap = snaps["guideTpidMap"]?.takeIf {
            it.captureSession == session &&
                it.monoMs > 0 &&
                (monoNow - it.monoMs) in 0..GUIDE_TTL_MS &&
                it.complete &&
                gSnap != null && it.fields["routeId"] == gSnap.fields["routeId"]
        }
        val tpToGroup = tSnap?.let { s ->
            val n = (s.fields["mapCount"]?.toIntOrNull() ?: 0).coerceAtMost(8)
            buildMap {
                for (i in 0 until n) {
                    val id = s.fields["tp${i}Id"]
                    val g = s.fields["tp${i}Group"]
                    if (!id.isNullOrBlank() && !g.isNullOrBlank()) put(id, g)
                }
            }
        }
        val laneMatchSnap = snaps.freshSnap("laneMatch", session, monoNow, GUIDE_TTL_MS)
        val egoTp = laneMatchSnap?.fields?.get("lane_TpId")
            ?.takeIf { EngineLogParser.isRealTpId(it) }
        val egoGroup = LaneGuideMatcher.egoGroupOf(egoTp, tpToGroup)

        /*
         * 自车车道的**可信度**（2026-11-25，hdLaneMatch）。
         *
         * 全库只有 `hdLaneMatch` 同时给出"车道号 + 置信度"：`dumpLaneSummary.laneNum`
         * 只有一个整数，没有可信度；AIDL 更是连车道号都不给（7714 恒 -1）。
         *
         * 它是**触发式 dump**（1944 里 334 帧 / 22 分钟 ≈ 0.25Hz），所以 TTL 给 10s 而不是 5s
         * —— 用 GUIDE_TTL_MS 会让它在大部分时间"看起来没有"，反而误导。
         *
         * 只做展示与交叉校验，**不进控车**：低置信时不下发自车车道这个门控本轮不需要，
         * 因为 7714 的 `current_lane` 本来就是 -1（没有可信口径就不给）。
         */
        val hdLaneSnap = snaps.freshSnap("hdLaneMatch", session, monoNow, HD_LANE_TTL_MS)
        val hdLaneNum = hdLaneSnap?.fields?.get("curLaneNum")?.toIntOrNull()
        val hdLaneConf = hdLaneSnap?.fields?.get("curLaneNumConf")?.toFloatOrNull()
        val hdLaneWorkMode = hdLaneSnap?.fields?.get("workMode")?.toIntOrNull()

        /*
         * 引擎是否声明**不支持车道匹配**（`laneCapability.supportLaneMatch=0`）。
         *
         * 1944 实证：1133/3572 帧为 0（约 1/3），而这段里 `dumpLaneObjects` 命中 **0 帧**
         * （真空洞），但 `hdLaneMatch` 仍有 **74.8%** 的帧有值 —— 两个源分属不同 tag
         * （`PanguNaviScene` vs `LaneLineLevelGuideHelper`），不能一起置空。
         *
         * 所以只作用于**日志侧的数量校验**：不支持时 `countAgrees` 自然变 null，
         * 诊断行显示"仅 AIDL"，而不是错误地报"两侧不一致"。
         */
        val capSnap = snaps.freshSnap("laneCapability", session, monoNow, LOG_TTL_MS)
        val laneMatchUnsupported = capSnap?.fields?.get("supportLaneMatch") == "0"

        /*
         * 三个"有就用、没有就别说"的展示量（2026-11-28）。
         *
         * - `egoOffsetRatio`：`_ROUTE.ratio`（0=左边界..1=右边界），只让小车在槽内微移；
         * - `changingLane`：`onLaneMatchResultUpdate.is_changing_lane`，触发式打印，
         *   大部分时间没有 → null 表示"不知道"，不是"没在变道"；
         * - `nearbyCameraDistM`：`_NaviDataCollector: camera.dis`，30 秒内出现过电子眼
         *   才给值；`camera` 是**事件帧**（进入视野时打一次），TTL 给 30s 比 dump 类宽。
         */
        val egoOffsetRatio = EngineLogObservation.laneOffsetRatio(snaps)
        val laneUpdateSnap = snaps.freshSnap("laneMatchUpdate", session, monoNow, MATCH_UPDATE_TTL_MS)
        // 键存在才给值：null 表示"这一路没有数据"，不能当成"没在变道"
        val changingLane = laneUpdateSnap?.fields?.get("isChangingLane")?.let { it == "true" }
        val cameraDist = snaps.freshSnap("camera", session, monoNow, CAMERA_TTL_MS)
            ?.fields?.get("disM")?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in 0.0..LanePreviewBuilder.CAMERA_BADGE_MAX_M.toDouble() }
            ?.toInt()

        // `gFresh` 已经蕴含 gSnap != null，这里用局部非空引用，避免再写一次判空
        val guideSnap = gSnap?.takeIf { gFresh }
        val guide = if (guideSnap != null) {
            LaneGuideInfo(
                routeId = guideSnap.fields["routeId"].orEmpty(),
                guideLaneCount = guideSnap.fields["laneCount"]?.toIntOrNull() ?: 0,
                guideLenM = guideSnap.fields["guideLenM"]?.toIntOrNull() ?: -1,
                hasModify = guideSnap.fields["hasModify"] == "1",
                fromGroup = mSnap?.fields?.get("modifyFromGroup")?.takeIf { it.isNotEmpty() },
                toGroup = mSnap?.fields?.get("modifyToGroup")?.takeIf { it.isNotEmpty() },
                ageMs = gAge,
                egoGroup = egoGroup,
                // 用**当前引导帧**的 hasModify，不是"mSnap 是否存在"：
                // 同一路线内旧的变道段索引会留存，拿它判"此刻要变道"会误报。
                needChange = LaneGuideMatcher.needChange(
                    egoGroup = egoGroup,
                    hasModify = guideSnap.fields["hasModify"] == "1",
                    fromGroup = mSnap?.fields?.get("modifyFromGroup"),
                    toGroup = mSnap?.fields?.get("modifyToGroup"),
                ),
            )
        } else {
            null
        }

        return LanePreviewBuilder.build(
            aidl = raw,
            // 引擎声明"不支持车道匹配"时不拿日志侧数量去比 —— 那会把"本来就该空"报成"不一致"
            logCount = if (logFresh && !laneMatchUnsupported) {
                logSnap?.fields?.get("laneCount")?.toIntOrNull()
            } else {
                null
            },
            // 自车车道号与数量同口径：引擎不支持匹配时都不取（否则会出现
            // "数量=未知、自车却在第 3 条"这种自相矛盾的组合）
            logCurrent = if (logFresh && !laneMatchUnsupported) {
                logSnap?.fields?.get("laneNum")?.toIntOrNull()
            } else {
                null
            },
            aidlAgeMs = aidlAge,
            logAgeMs = logAge,
            guide = guide,
            sourceOverride = sourceTag,
            held = sourceTag == "held",
            egoLaneConfidence = hdLaneConf,
            hdLaneNum = hdLaneNum,
            hdLaneWorkMode = hdLaneWorkMode,
            laneMatchUnsupported = laneMatchUnsupported,
            egoOffsetRatio = egoOffsetRatio,
            changingLane = changingLane,
            nearbyCameraDistM = cameraDist,
        )
    }

    /**
     * 取一帧"能当当前值"的引擎快照，三道闸缺一不可（2026-11-28 统一）。
     *
     * 1. `complete`：解析器把截断/不一致帧标了 partial，这类帧的字段是**残缺**的
     *    （典型：`laneCount` 有、`laneNum` 没有），拿它算"自车在第几条"就是编数据；
     * 2. `captureSession == session`：`beginCaptureSession()` 不清索引，
     *    采集重启后旧的索引项还会活一段时间；
     * 3. 年龄在 `0..ttlMs`：负数 = 时间戳在未来（时钟异常/跨会话残留），
     *    **不能**用 `coerceAtLeast(0)` 压成"刚更新"。
     */
    private fun Map<String, EngineLogStore.KindSnapshot>.freshSnap(
        kind: String,
        session: Long,
        nowMonoMs: Long,
        ttlMs: Long,
    ): EngineLogStore.KindSnapshot? = this[kind]?.takeIf {
        it.captureSession == session &&
            it.complete &&
            it.monoMs > 0 &&
            (nowMonoMs - it.monoMs) in 0..ttlMs
    }
}

// ---------------------------------------------------------------------------
// 尺寸基线（设计单位 = dp）
//
// 核心约束：**车宽固定、车道宽固定**，两者比例 1 : 1.54。
// 不再"车道撑满卡片、车身按车道宽百分比缩放"——那样车道越多车越小，
// 4 条道时车只占道宽 38%，看起来像贴纸而不是车。
// ---------------------------------------------------------------------------

/** 自车宽度：固定 26dp，不随车道数变化 */
private val CAR_W = 26.dp

/** 自车高度：沿用 1.9 倍车身比例 */
private val CAR_H = 49.4.dp

/** 车道宽 = 车宽 × 1.54（用户定的 1.5~1.6 区间中值） */
private val LANE_W = 40.dp

/** 车道间距：道宽的 10% */
private val LANE_GAP = 4.dp

/**
 * 车道带高度（**已废弃**，2026-11-25）。
 *
 * 150 → 116（2026-11-24）时，116 是从"方向 12+28 + 车 49.4 + 底 8"倒推出来的，
 * 高度被车身比例绑死。拆分后方向与位置各自决定高度，不再需要这个值。
 * 保留注释是为了让后来人知道 116 的来历，**不要再把它加回去**。
 */
// private val LANE_H = 116.dp

/**
 * 上半：方向芯片高。
 *
 * 34dp = 12sp 两行（掉头竖排 2×13sp ≈ 28dp）+ 上下各 3dp。
 * 横排两字 12sp 只需 24dp 宽，[LANE_W] 40dp 放得下；竖排只给"掉头"用。
 */
private val CHIP_H = 34.dp

/** 上下两部分之间：8dp 是"两块是独立的两件事"的最小视觉分隔，再大会被读成一个列表。 */
private val PART_GAP = 8.dp

/**
 * 标题行与方向芯片之间。
 *
 * 2026-11-25 去掉两个引导条后，芯片直接顶在标题下面会显得挤，加 8dp 把它推下来。
 */
private val HEADER_GAP = 8.dp

/**
 * 下半：位置条高。30dp = 小车 20.9dp + 上下各 4.5dp。
 *
 * 这里**不是**车道格：位置条只需要"读出在第几条"，不需要容下方向文字和完整车身。
 */
private val TRACK_H = 30.dp

/** 位置条里的小车：与完整车身（26×49.4）同比例缩到 0.423 倍。 */
private val MINI_CAR_W = 11.dp
private val MINI_CAR_H = 20.9.dp

/**
 * 过期/保持显示时芯片的透明度。
 *
 * 原来 0.45：15 秒后基本看不清，而"保持显示"的目的恰恰是**还能读**。
 * 旧数据由头部「保持显示」文字 + 卡片图例承担提示，不必靠把画面压暗来实现。
 */
private const val CHIP_DIM_HELD = 0.72f

/**
 * 自车车道**定位不可信**时车身的透明度。
 *
 * 位置常显（用户明确要求），所以不能隐藏；但"这条车道是我的"这件事本身不可信，
 * 半透明是唯一既能看见、又不会被当成确定事实的表达。
 */
private const val EGO_FADED_ALPHA = 0.5f

/** 卡片左右内边距 */
private val CARD_PAD_H = 16.dp

private val MIN_CARD_W = 236.dp
private val MAX_CARD_W = 360.dp

// 配色：不可用（灰+斜纹） < 可用（浅蓝） < 推荐（淡绿）
/*
 * 2026-11-29：不透明 #0E1621 → 半透明 #E60B1220，并给 Card 加 12dp 投影。
 *
 * 这张卡是浮在投屏画面上的：原来不透明、无投影，视觉上"粘"在背景里，
 * 边界只能靠那一圈 1dp 细线撑着。半透明 + 投影之后它才真的是一层浮层。
 */
private val CardBg = Color(0xE60B1220)
private val LaneRecommended = Color(0xFFA8D5A2)
/** 蓝：`flag='a'` 或 `flag='b'`（b 于 2026-11-26 确认可驶入） */
private val LaneAvailable = Color(0xFF9EC9E8)
/** 琥珀：`property='g'` 或 `arrow='!'`（两条路都是"可变车道"） */
private val LaneVariable = Color(0xFF8A6D3B)

// 空车道（`arrow='q'/'Q'`）不单独配色：按 flag 走 SPECIAL/UNKNOWN/UNAVAILABLE，
// 被推荐时由 rec='1' 的绿底覆盖 —— 与腾讯实车"空车道实色 + 被推荐"一致。
/** 中灰：`flag='1'` 特殊车道（有用途但非普通行驶道） */
private val LaneSpecial = Color(0xFF4A5560)
/** 深灰：`flag='0'` 不可驶入 —— 用户要求"由蓝改灰" */
private val LaneUnavailable = Color(0xFF3A424B)
/** 连结构都没有（只有日志数量）：比"不可用"再暗一点，且没有斜纹 */
private val LaneUnknown = Color(0xFF262D35)
private val RecBorder = Color(0xFF15803D)
private val TextOnGreen = Color(0xFF2E4A32)
private val TextOnBlue = Color(0xFF1F3A4D)
private val TextOnGray = Color(0xFFC4CDD6)
/** 可变车道上的字：与琥珀底拉开对比。 */
private val TextOnAmber = Color(0xFFF4E3BC)
private val TextOnUnknown = Color(0xFF9AA6B2)
private val TitleColor = Color(0xFFE6EDF3)
private val SubColor = Color(0xFF8B98A5)
private val CarBody = Color(0xFF2B3542)
private val CarGlass = Color(0xFF6E8296)
private val CarTail = Color(0xFFE05A5A)
/** 自车槽的细边框（自车不可行驶或未知时用） */
private val GuideBlue = Color(0xFF7DB4E6)

/** 变道提示条底色：琥珀。文字用深墨色（浅字在琥珀上对比不足，车机强光下会糊） */
private val GuideBannerBg = Color(0xFFFBBF24)

// 位置条：中性槽 / 自车所在槽
private val TrackSlot = Color(0xFF1B2530)
private val TrackEgoSlot = Color(0xFF1E3448)
/** 自车所在车道**明确可行驶**（flag=a）：浅绿底 + 深绿描边 */
/** 「待核」标记：琥珀实色，与"未知"的灰色区分开（表示"有值但没核准"，不是"没值"） */
private val LaneRoughMark = Color(0xFFFBBF24)

/** 文字牌左侧竖条：深墨色，在琥珀/中灰/绿三种底上都压得住 */
private val LanePlateInk = Color(0xFF10202E)

/** 「通行性未标定」角标的底色：比 UNKNOWN 车道底再亮一档，避免与"整格未知"混为一谈 */
private val LaneUnknownBadge = Color(0xFF33475B)

private val TrackEgoOk = Color(0xFF6FBF86)
private val TrackEgoOkEdge = Color(0xFF2E7D4F)

/**
 * 矩形实时车道卡片（5 号格单击打开）。
 *
 * 数据每 300ms 重新读一次；`LaunchedEffect` 绑定在卡片自身，关闭即停，**不会**在后台继续跑。
 *
 * 版式（2026-11-25 简化版）：
 * - 标题行（来源 · 年龄 · 实时/保持）→ **方向芯片** → 位置文字 + **位置条** → 图例 → 证据行；
 * - 上一版的两条 9sp 引导小条（行驶引导 / 车道引导）**已移除**：车机上读不完就被略过，
 *   还把方向芯片挤出视野。数据层全部保留，恢复只需加回两行调用；
 * - 方向芯片与位置条宽度都等于车道带宽度并各自居中，天然对齐；
 * - 两块各自判显隐：只有 AIDL 时上半在、下半降级为"位置未知"；只有日志时上半整块消失。
 *
 * 位置条的自车槽在**车道明确可行驶**时是浅绿色（见 [LanePreview.egoDrivable]），
 * 让"我在第几条"和"这条能不能走"在同一个格子里同时可读。
 *
 * 为什么不再"方向文字 + 车身"画在同一格：那样高度被 [CAR_H]（26×1.9）绑死，
 * 而且"有没有方向"和"知不知道位置"被迫同进同退 —— 一边没数据就要拿 116dp 画一堆空槽。
 */
@Composable
internal fun LanePreviewCard(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    runMode: RunMode = RunMode.TENCENT,
) {
    var snapshot by remember(runMode) { mutableStateOf(LanePreviewSource.loadForMode(runMode)) }
    LaunchedEffect(runMode) {
        while (true) {
            snapshot = LanePreviewSource.loadForMode(runMode)
            delay(300)
        }
    }
    val s = snapshot
    val n = s.cells.size
    val bandW = if (n > 0) LANE_W * n.toFloat() + LANE_GAP * (n - 1).toFloat() else 0.dp
    val cardW = (bandW + CARD_PAD_H * 2).coerceIn(MIN_CARD_W, MAX_CARD_W)
    Card(
        modifier = modifier.width(cardW).testTag("lane-preview-card"),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        // 投影让卡片与投屏画面分层；elevation 在深色底上不会发白，只是投出一圈暗影
        elevation = CardDefaults.cardElevation(defaultElevation = 12.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = CARD_PAD_H, vertical = 10.dp)) {
            HeaderRow(s, onClose)
            /*
             * 2026-11-25 简化（按用户要求）：**行驶引导条与车道引导条已移除**。
             *
             * 两条 9sp 小字条在车机上读不完就被略过了，反而把方向芯片挤到第二屏。
             * 数据层 `LanePreview.driveGuide` / `LanePreview.guide` 与 `LaneGuideMatcher`
             * 全部保留（group 级联动、AIDL/广播/日志三级仲裁都还在跑），
             * 要恢复只需在这里加回 `DriveGuideRow(...)` / `GuideStrip(...)` 两行。
             */
            Spacer(Modifier.height(HEADER_GAP))

            /*
             * 变道拓扑提示条（2026-11-28）。
             *
             * 数据一直就在算（`guideLine` × `guideTpidMap` × `laneMatch` 三张表联动），
             * 但 2026-11-25 删掉固定的两条 9sp 小字条后，**没有任何地方读 `s.guide`** ——
             * 属于"每 300ms 白算一次"。这里按条件渲染：只在**确实要变道**时出现一行
             * 琥珀提示，平时 0 高度，不会把方向芯片挤出视野。
             *
             * 为什么只认 `needChange == true`：`false`（已在目标组）不需要动作，
             * 说出来只是噪音；`null`（自车不在该段内/数据缺）更不能显示 —— 那是"不知道"。
             */
            s.guide?.takeIf { it.needChange == true }?.let { guide ->
                GuideChangeBanner(guide)
                Spacer(Modifier.height(6.dp))
            }

            /*
             * 两块**各自判显隐**，不做"要么都显示要么都不显示"：
             * 这样任一块的有无都不会改变另一块的高度，300ms 刷新时卡片不会跳。
             */
            /*
             * 上下两块**共享同一个横向滚动位置**（2026-11-27）。
             *
             * 以前各用各的 `rememberScrollState()`：车道多到放不下时，用户滑动上半看
             * 第 4~6 格芯片，下半位置条还停在 1~3 格 —— 而"上面第 3 格芯片对应下面第 3 格槽"
             * 正是这张卡的根本读法，错位等于破坏它本身。
             *
             * 提在这一层而不是各自 remember：两块的生命周期由这里控制，
             * 任一块因 `showDirections/showPosition` 隐藏再出现时，滚动位置也不会跳回 0。
             */
            val laneScroll = rememberScrollState()
            if (s.showDirections) {
                DirectionChips(s, bandW, laneScroll)
            }
            if (s.showDirections && s.showPosition) {
                Spacer(Modifier.height(PART_GAP))
            }
            if (s.showPosition) {
                LanePositionTrack(s, bandW, laneScroll)
            }
            if (!s.showDirections && !s.showPosition) {
                EmptyState(runMode)
            } else {
                LegendRow(s)
                DiagnosticsRow(s)
            }
        }
    }
}

@Composable
private fun HeaderRow(s: LanePreview, onClose: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "车道",
            color = TitleColor,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.width(8.dp))
        /*
         * 副标题 = 来源 · 年龄 · 实时/保持显示。
         *
         * "N 车道 · 自车第 M 条"在下半部分的文字行 —— 同一信息出现两处，
         * 一旦口径不同（头部 laneCount 来自合并结果、下半强调 currentLane 已校验）会互相打脸。
         *
         * 第三段是新增的：`held` 时画的是"最近一次有效组"，用户必须一眼看出来。
         */
        Text(
            buildString {
                // 来源标签要能读懂：`broadcast` 是 2026-11-27 新增的第四级回退（广播 2001），
                // 中文页面上混一个英文单词会被当成"坏数据"
                if (s.sourceLabel.isNotEmpty() && s.sourceLabel != "none") {
                    append(if (s.sourceLabel == "broadcast") "广播" else s.sourceLabel)
                }
                /*
                 * 用 [LanePreview.laneBandAgeMs] 而不是 `ageMs`（2026-11-28）：
                 * `ageMs` 取"最老一路"，日志 4 秒没帧会把 1Hz 刚更新的 icon24 说成 4s。
                 * 日志侧年龄改到位置行单独显示。
                 */
                if (s.laneBandAgeMs >= 0) {
                    if (isNotEmpty()) append(" · ")
                    append(ageText(s.laneBandAgeMs))
                }
                if (isNotEmpty()) append(" · ")
                append(if (s.held) "保持显示" else "实时")
            },
            color = when {
                s.held -> Color(0xFFE0A458)
                s.stale && s.hasLaneData -> Color(0xFFE0A458)
                else -> SubColor
            },
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onClose, modifier = Modifier.testTag("lane-preview-close")) {
            Text("关闭", color = SubColor, fontSize = 12.sp)
        }
    }
}

/**
 * 变道拓扑提示条：`需按引导线变道 · 剩 83m（组 175→177）`。
 *
 * 三个字段都来自 logcat `SetGuideLineData`（全库唯一给出"从哪个车道组变到哪个"的源）：
 * `guideLenM` 是**引导线剩余长度**，不是到路口的距离，也不是倒计时 —— 措辞必须区分。
 */
@Composable
private fun GuideChangeBanner(guide: LaneGuideInfo) {
    val from = guide.fromGroup
    val to = guide.toGroup
    if (from.isNullOrEmpty() || to.isNullOrEmpty()) return
    Text(
        buildString {
            append("需按引导线变道")
            // -1 = 该帧没给长度；0 也没有提示价值
            if (guide.guideLenM > 0) append(" · 剩 ").append(guide.guideLenM).append("m")
            append("（组 ").append(from).append("→").append(to).append("）")
        },
        color = Color(0xFF1A1408),
        fontSize = 11.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth()
            .background(GuideBannerBg, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .testTag("lane-guide-change"),
    )
}

@Composable
private fun EmptyState(runMode: RunMode = RunMode.TENCENT) {
    Box(
        modifier = Modifier.fillMaxWidth().height(96.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("等待车道数据", color = SubColor, fontSize = 12.sp)
            Text(
                if (runMode.isBydAmap) {
                    "SOME/IP 0030·0028 / 广播 13012·60031 / AIDL 巡航车道"
                } else {
                    "code8 LineInfoModel / code24 图标名 / 日志 dumpLaneSummary"
                },
                color = SubColor.copy(alpha = 0.7f),
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/**
 * 上半部分：每条车道一个方向芯片。
 *
 * 与下半部分**没有数据依赖**：这里只用 `direction / availability / recommended / rough`，
 * 不看 `currentLane`。自车在哪条由下半部分表达。
 *
 * 横向策略与旧版一致：车道宽恒 40dp，放不下就横向滚动、不压缩
 * —— 压缩会同时破坏"芯片宽度一致"与"上下两行对齐"。
 */
@Composable
private fun DirectionChips(s: LanePreview, bandW: Dp, scroll: androidx.compose.foundation.ScrollState) {
    BoxWithConstraints(Modifier.fillMaxWidth().height(CHIP_H)) {
        val fits = bandW <= maxWidth
        Row(
            modifier = Modifier.height(CHIP_H).then(
                if (fits) {
                    Modifier.align(Alignment.Center)
                } else {
                    Modifier.fillMaxWidth().horizontalScroll(scroll)
                },
            ),
            horizontalArrangement = Arrangement.spacedBy(LANE_GAP),
        ) {
            s.cells.forEach { cell -> DirectionChip(cell, dimmed = s.stale) }
        }
    }
}

/**
 * 单个方向芯片。
 *
 * 视觉编码（2026-11-25 按用户口径重排）：
 * - **不可驶入（flag=0）：深灰，优先级最高** —— 放在推荐之前，带推荐位也不画绿；
 * - 推荐：绿底 + 1.5dp 深绿边框（颜色之外的第二重编码，弱视/强光下仍可辨）；
 * - 可变（property=g）：琥珀 + 1dp 描边；
 * - 特殊（flag=1）：中灰；
 * - 可行驶（flag=a）：浅蓝；
 * - 未知/无：更暗的底 + 灰字。
 *
 * 与旧版差别：**不可用不再画 45° 斜纹**（34dp 里 8dp 步长会糊成一片），改"暗底 + 描边"。
 */
@Composable
private fun DirectionChip(cell: LaneCell, dimmed: Boolean) {
    val known = cell.direction != LaneDirection.NONE && cell.direction != LaneDirection.UNKNOWN
    val bg = when {
        /*
         * 安全否决排在最前，连"方向未知"都不能盖它：
         * 一条禁行车道即使箭头还没标定，也必须先让人看出"不能走"。
         */
        cell.availability == LaneAvailability.UNAVAILABLE -> LaneUnavailable
        !known -> LaneUnknown
        cell.recommended -> LaneRecommended
        cell.availability == LaneAvailability.VARIABLE -> LaneVariable
        cell.availability == LaneAvailability.SPECIAL -> LaneSpecial
        cell.availability == LaneAvailability.AVAILABLE -> LaneAvailable
        else -> LaneUnknown
    }
    val textColor = when {
        cell.availability == LaneAvailability.UNAVAILABLE -> TextOnGray
        !known -> TextOnUnknown
        cell.recommended -> TextOnGreen
        cell.availability == LaneAvailability.VARIABLE -> TextOnAmber
        cell.availability == LaneAvailability.SPECIAL -> TextOnGray
        cell.availability == LaneAvailability.AVAILABLE -> TextOnBlue
        else -> TextOnUnknown
    }
    Box(
        modifier = Modifier.width(LANE_W).height(CHIP_H)
            .alpha(if (dimmed) CHIP_DIM_HELD else 1f)
            .testTag("lane-preview-chip-${cell.index}")
            .background(bg, RoundedCornerShape(6.dp))
            .then(
                when {
                    /*
                     * 推荐 + 可变（2026-11-27）：绿底留着（那是"推荐"），描边用琥珀
                     * （那是"可变"）。
                     *
                     * 原来 recommended 的绿描边把可变描边整条盖掉了：一条被推荐的
                     * 可变车道看起来与普通推荐车道**完全一样**，用户以为它随时能走。
                     * 底与边分工，两个信号都不丢。
                     */
                    cell.recommended && cell.availability == LaneAvailability.VARIABLE ->
                        Modifier.border(1.5.dp, LaneVariable, RoundedCornerShape(6.dp))
                    cell.recommended && cell.availability != LaneAvailability.UNAVAILABLE ->
                        Modifier.border(1.5.dp, RecBorder, RoundedCornerShape(6.dp))
                    cell.availability == LaneAvailability.UNAVAILABLE ->
                        Modifier.border(1.dp, LaneUnavailable, RoundedCornerShape(6.dp))
                    cell.availability == LaneAvailability.VARIABLE ->
                        Modifier.border(1.dp, LaneVariable, RoundedCornerShape(6.dp))
                    else -> Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        ChipLabel(direction = cell.direction, color = textColor)
        /*
         * 文字牌（2026-11-27）：`!` 可变 / `q` 空车道 不是方向箭头，是一块"牌子"。
         *
         * 只靠底色区分（琥珀 vs 蓝/灰）在强光和色弱下不可靠，所以给一条**左侧竖条**
         * —— 形状差异与颜色无关，40dp 的芯片里 2dp 竖条也不会挤压文字。
         */
        if (cell.direction.isTextPlate) {
            Box(
                Modifier.align(Alignment.CenterStart)
                    .fillMaxHeight()
                    .padding(vertical = 5.dp)
                    .width(2.dp)
                    .background(LanePlateInk, RoundedCornerShape(1.dp)),
            )
        }
        /*
         * 「待核」标记（2026-11-27 加强）。
         *
         * 原来 3dp + 75% 透明度，在车机上是"肉眼几乎不可见"——而 arrow 码表里
         * 还有 6/d 等未核准字符会在实车出现，"这个方向是推的"必须一眼可辨，
         * 否则会把推测当事实读。
         *
         * 现在：6dp 实色琥珀 + 深色描边环。描边是关键 —— 芯片底有蓝/绿/灰三种，
         * 单色圆点在某个底上总会糊掉，加一圈深色边之后任何底色上都能看见。
         */
        if (cell.rough && known) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = 3.dp)
                    .size(6.dp)
                    .background(LaneRoughMark, CircleShape)
                    .border(1.dp, Color(0xFF0B1220), CircleShape),
            )
        }
        /*
         * 「通行性未标定」角标（2026-11-27，P2-1）。
         *
         * 与上面的琥珀圆点是两件事：
         * - 琥珀点 = **方向**是推的（arrow 字符未核准）；
         * - `?` = **能不能走**没标定（flag 是 `d` 这类未核准字符），方向本身是确定的。
         *
         * 为什么必须可见：`d` 在 20:39 日志出现 104 帧，不是罕见态。以前这种车道只是
         * 底色偏灰，与"本来就灰的特殊车道"混在一起，驾驶时完全看不出"有一条我没看懂"。
         * 用文字 `?` 而不是再点一个圆点：两个圆点放在同一张 40dp 芯片上没人分得清。
         */
        if (known && cell.availability == LaneAvailability.UNKNOWN) {
            Box(
                Modifier.align(Alignment.TopStart).padding(top = 2.dp, start = 2.dp)
                    .background(LaneUnknownBadge, RoundedCornerShape(3.dp))
                    .padding(horizontal = 2.dp),
            ) {
                Text(
                    "?",
                    color = TextOnUnknown,
                    fontSize = 11.sp,
                    lineHeight = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

/** 芯片内文字：两字横排 12sp；掉头竖排 11sp（34dp 高只够两行 13sp 行高）。 */
@Composable
private fun ChipLabel(direction: LaneDirection, color: Color) {
    if (direction.vertical && direction.label.length > 1) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                direction.label.take(1),
                color = color, fontSize = 11.sp, lineHeight = 13.sp,
                fontWeight = FontWeight.Medium, maxLines = 1,
            )
            Text(
                direction.label.drop(1),
                color = color, fontSize = 11.sp, lineHeight = 13.sp,
                fontWeight = FontWeight.Medium, maxLines = 1,
            )
        }
    } else {
        // 组合方向（直左右 / 直左掉 / 右右掉）是 3 个汉字：40dp 芯片用 12sp 会挤出去，
        // 降到 9sp 仍能看清，也保住"一行不折行"这个视觉约定。
        val size = if (direction.label.length >= 3) 9.sp else 12.sp
        Text(
            direction.label,
            color = color, fontSize = size,
            fontWeight = FontWeight.Medium, maxLines = 1,
        )
    }
}

/**
 * 下半部分：车道总数 + 自车在第几条。
 *
 * 只表达"位置"，不表达"能不能走"：
 * - 槽全部中性色（[TrackSlot]），**不继承**上半的可用/推荐配色
 *   —— 否则上下两块会互相暗示，读起来像"第 3 格是绿的所以第 3 条能走"；
 * - 自车槽用 [TrackEgoSlot] + 细边框 + 小车三重标记，颜色之外还有形状，色弱也能辨。
 *
 * ## 左右方向：仍不写，但有了一条实车线索（2026-11-27）
 *
 * `laneNum` 的 1-based 方向（是否从最左算起）至今**没有日志层证据**，
 * 所以排版仍按"索引 1..N 从左到右"，文案只说"第 N 条"，不说"最左/最右"。
 *
 * 新增线索（用户实车观察，**未复核**）：高架出口场景下，出口附加车道排在
 * **最右（index 最大）**，主路车道靠左。若这条观察被二次确认，`laneNum`
 * 就是"从左到右 1-based"，届时才可以开始写左右、以及区分主路/出口块。
 *
 * **在那之前任何"靠左/靠右"的排版都是猜** —— 猜错会把用户引到反向车道，
 * 这是安全表达问题，必须先标定再动布局。
 *
 * 标定方法（不需要改代码）：
 * 1. 开到一个有出口的直路段，记下卡片"自车第 N 条"；
 * 2. 确认自己实际在第几条（从最左数）；
 * 3. 两者对得上 → index 从左到右结案；对不上 → 再取一组反方向数据。
 */
@Composable
private fun LanePositionTrack(s: LanePreview, bandW: Dp, scroll: androidx.compose.foundation.ScrollState) {
    Column(Modifier.fillMaxWidth()) {
        /*
         * 车道数口径提示（2026-11-27）。
         *
         * `laneCount` 是引擎的**总车道数**，实测在路口放大段会跳到 12~28 ——
         * 那是"合并视图"，不是当前行驶路段的车道数。用户要的是"我这儿几条道"，
         * 看到突然 12 条会以为数据错了。
         *
         * 这里不改数据、只在超过 8 条时把口径说出来（普通路段 2~5 条，8 是留余量）。
         * 真正的解法是识别主路/出口后改用主路口径（见出口专题的第 2、3 步），
         * 在那之前先把波动解释清楚，比让人怀疑数据可信度好。
         */
        Text(
            buildString {
                append("${s.laneCount} 车道")
                if (s.laneCountLooksMerged) append("（路口合并视图）")
                if (s.hasEgoPosition) append(" · 自车第 ${s.currentLane} 条") else append(" · 位置未知")
                /*
                 * 日志侧年龄单独说（2026-11-28）：标题行只报车道带自己的年龄，
                 * 而"自车第几条"这个数来自 `dumpLaneSummary`（另一路、另一个 TTL）。
                 * 两者必须分开读，否则一路卡住会把另一路也显示成过期。
                 */
                if (s.logAgeMs >= 0) append(" · ").append(ageText(s.logAgeMs))
                /*
                 * 置信度直读（2026-11-28）：以前只在车身半透明上体现，用户只能猜
                 * "为什么变淡"。三种状态互斥，按信息量从具体到笼统排。
                 */
                when {
                    // 两源分歧优先：这是最能解释"车道跳变"的一条
                    s.egoLaneMismatch -> append(" · 引擎第 ").append(s.hdLaneNum).append(" 条")
                    s.hdLaneWorkMode == LanePreviewBuilder.DEGRADED_WORK_MODE -> append(" · 降级(-33)")
                    s.egoLaneConfidence != null ->
                        append(" · 置信 ").append((s.egoLaneConfidence * 100).toInt()).append("%")
                }
                // 只有明确 true 才说；null = 这一路没数据（触发式打印）
                if (s.changingLane == true) append(" · 变道中")
            },
            /*
             * 两源分歧或引擎降级时转琥珀（2026-11-28）：这一行现在要承担
             * "为什么车身变淡"的解释，纯灰字会被当成普通说明读过去。
             */
            color = when {
                s.egoLaneMismatch || s.egoLaneDistrusted -> Color(0xFFE0A458)
                else -> SubColor
            },
            // 10 → 11sp：两条 9sp 引导条删掉后，这一行是位置区唯一的文字说明，放大一档更好读
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("lane-preview-position-text"),
        )
        Spacer(Modifier.height(4.dp))
        BoxWithConstraints(Modifier.fillMaxWidth().height(TRACK_H)) {
            val fits = bandW <= maxWidth
            Row(
                modifier = Modifier.height(TRACK_H).then(
                    if (fits) {
                        Modifier.align(Alignment.Center)
                    } else {
                        Modifier.fillMaxWidth().horizontalScroll(scroll)
                    },
                ),
                horizontalArrangement = Arrangement.spacedBy(LANE_GAP),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                s.cells.forEach { cell ->
                    val isEgo = s.hasEgoPosition && s.currentLane == cell.index
                    TrackSlotBox(
                        cell = cell,
                        isEgo = isEgo,
                        /*
                         * 车道多到要横向滚动时（>8，路口合并视图），槽位加 1..N 极简序号：
                         * 往右滑之后用户没法只靠"第几格"对应 `laneNum`，序号是唯一的锚点。
                         * 普通 2~5 条不显示 —— 那时位置行已经写着"自车第 N 条"，再加数字只是噪音。
                         */
                        showIndex = s.laneCountLooksMerged,
                        /*
                         * 自车在车道内的横向位置（`_ROUTE.ratio`，0=左边界..1=右边界）。
                         * 只让小车在槽内微移 ±6dp，**不改槽与配色** —— 压线判定需要
                         * 车道宽/车身宽的实测标定，这里不越界。
                         */
                        offsetRatio = if (isEgo) s.egoOffsetRatio else null,
                        /*
                         * 绿底 = "你确实在一条明确可行驶的车道上"，两个条件都要成立：
                         * 车道 `flag='a'`（egoDrivable）+ 引擎对自车车道号可信（!egoLaneDistrusted）。
                         *
                         * 只要**有**置信度数据且不可信就撤绿（58.1% 的帧属于这种情况）；
                         * 而"引擎没推 hdLaneMatch"不算不可信（0.25Hz 触发式，大部分时间没数据），
                         * 否则绿底会长期不出现，用户会以为坏了。
                         */
                        egoOk = isEgo && s.egoDrivable && !s.egoLaneDistrusted,
                        dimmed = s.stale,
                        // 低可信时车身半透明：位置仍常显，但一眼能看出"这条车道定位不可信"
                        egoFaded = s.egoLaneDistrusted,
                    )
                }
            }
        }
    }
}

@Composable
private fun TrackSlotBox(
    cell: LaneCell,
    isEgo: Boolean,
    egoOk: Boolean,
    dimmed: Boolean,
    egoFaded: Boolean,
    showIndex: Boolean = false,
    offsetRatio: Float? = null,
) {
    /*
     * 自车所在车道若是**明确可行驶**（flag='a'）且引擎车道号可信，槽底由灰蓝改浅绿。
     *
     * 判据统一走 [LanePreview.egoDrivable] / [LanePreview.egoLaneDistrusted]，
     * 这里不再自己算一遍 —— 两处各判一次早晚会不一致，而"绿=能走"是这个条子上唯一的语义承诺。
     */
    Box(
        modifier = Modifier.width(LANE_W).height(TRACK_H)
            .alpha(if (dimmed) CHIP_DIM_HELD else 1f)
            .testTag("lane-preview-track-${cell.index}"),
        contentAlignment = Alignment.Center,
    ) {
        // 槽左右各内缩 4dp：不留缝的话相邻槽会连成一条灰带，看不出"有 6 条"
        Box(
            Modifier.fillMaxSize().padding(horizontal = 4.dp)
                .background(
                    when {
                        egoOk -> TrackEgoOk
                        isEgo -> TrackEgoSlot
                        else -> TrackSlot
                    },
                    RoundedCornerShape(4.dp),
                )
                .then(
                    when {
                        egoOk -> Modifier.border(1.dp, TrackEgoOkEdge, RoundedCornerShape(4.dp))
                        isEgo -> Modifier.border(1.dp, GuideBlue, RoundedCornerShape(4.dp))
                        else -> Modifier
                    },
                ),
        )
        if (isEgo) {
            /*
             * 低可信：车身降到 0.5 透明度并换成虚线边框（在下面），**仍然显示**。
             *
             * 不隐藏是有意的 —— 用户要的是"车道图常显"，定位不可信不该变成"什么都不画"。
             *
             * 横向微移（2026-11-28）：`ratio` 0..1 映射到 −6dp..+6dp。槽有效宽 32dp、
             * 车宽 11dp，±6dp 仍完全在槽内 —— 表达的是"偏左/偏右/居中"，
             * 不是"压线了"（那需要车道宽/车身宽的实测标定）。
             */
            val shift = if (offsetRatio != null) {
                ((offsetRatio.coerceIn(0f, 1f) - 0.5f) * 12f).dp
            } else {
                0.dp
            }
            CarSprite(
                Modifier.offset(x = shift).alpha(if (egoFaded) EGO_FADED_ALPHA else 1f),
                width = MINI_CAR_W,
                height = MINI_CAR_H,
            )
        }
        /*
         * 车道序号（1..N）：只在横向滚动场景显示，9sp 低对比度灰字，
         * 压在右下角 —— 不抢方向文字，但滑动后能立刻对上 `laneNum`。
         */
        if (showIndex) {
            Text(
                "${cell.index}",
                color = TextOnUnknown.copy(alpha = 0.5f),
                fontSize = 11.sp,
                maxLines = 1,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 5.dp, bottom = 1.dp),
            )
        }
    }
}

/** 自车：俯视车形（车身 + 前挡风 + 后窗 + 两个尾灯）。默认 26×49.4dp，位置条里按 [MINI_CAR_W] 缩小。 */
@Composable
private fun CarSprite(
    modifier: Modifier,
    width: Dp = CAR_W,
    height: Dp = CAR_H,
) {
    Canvas(modifier.width(width).height(height)) {
        val w = size.width
        val h = size.height
        drawRoundRect(
            color = CarBody,
            topLeft = Offset.Zero,
            size = Size(w, h),
            cornerRadius = CornerRadius(w * 0.22f),
        )
        // 前挡风（朝上，表示车头向前）
        drawRoundRect(
            color = CarGlass,
            topLeft = Offset(w * 0.16f, h * 0.12f),
            size = Size(w * 0.68f, h * 0.20f),
            cornerRadius = CornerRadius(w * 0.08f),
        )
        // 后窗
        drawRoundRect(
            color = CarGlass.copy(alpha = 0.65f),
            topLeft = Offset(w * 0.20f, h * 0.62f),
            size = Size(w * 0.60f, h * 0.16f),
            cornerRadius = CornerRadius(w * 0.08f),
        )
        // 尾灯
        val lampW = w * 0.20f
        val lampH = h * 0.07f
        drawRoundRect(
            color = CarTail,
            topLeft = Offset(w * 0.10f, h * 0.90f),
            size = Size(lampW, lampH),
            cornerRadius = CornerRadius(lampH * 0.4f),
        )
        drawRoundRect(
            color = CarTail,
            topLeft = Offset(w * 0.70f, h * 0.90f),
            size = Size(lampW, lampH),
            cornerRadius = CornerRadius(lampH * 0.4f),
        )
    }
}

@Composable
private fun LegendRow(s: LanePreview) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 6.dp),
        ) {
            if (s.recommendedCount > 0) LegendDot(LaneRecommended, "推荐 ${s.recommendedCount}")
            LegendDot(LaneAvailable, "可用 ${s.availableCount}")
            if (s.unavailableCount > 0) LegendDot(LaneUnavailable, "不可用 ${s.unavailableCount}")
            if (s.unknownCount > 0) LegendDot(LaneUnknown, "未知 ${s.unknownCount}")
            Spacer(Modifier.weight(1f))
            if (s.stale && s.hasLaneData) {
                Text("已过期", color = Color(0xFFE0A458), fontSize = 11.sp, maxLines = 1)
            } else if (s.laneBandAgeMs >= 0) {
                Text(
                    ageText(s.laneBandAgeMs),
                    color = SubColor.copy(alpha = 0.8f), fontSize = 11.sp, maxLines = 1,
                )
            }
        }
        /*
         * 可变 / 特殊另起一行：这两种状态在小路口通常为 0，挤进第一行会把
         * 「推荐/可用/不可用」推到 236dp 卡片外面（实测必截断）。
         * 只在出现时占一行，卡片高度不会因为"没这两种道"而变。
         */
        if (s.variableCount > 0 || s.specialCount > 0) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 3.dp),
            ) {
                if (s.variableCount > 0) LegendDot(LaneVariable, "可变 ${s.variableCount}")
                if (s.specialCount > 0) LegendDot(LaneSpecial, "特殊 ${s.specialCount}")
                Text(
                    "不作变道目标",
                    color = SubColor.copy(alpha = 0.7f),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        /*
         * 例外规则提示（2026-11-27）：只有"推荐与禁行同时出现"时才显示。
         *
         * 用户看到「推荐 N / 不可用 M」两个数同时非零，会以为哪里算错了 ——
         * 实际是纪律：禁行车道（flag='0'）即使带推荐位也不画绿、不进推荐候选。
         * 固定挂一行说明会一直占高度，所以只在容易误解的组合下出现。
         */
        if (s.recommendedCount > 0 && s.unavailableCount > 0) {
            Text(
                "禁行车道不显示推荐",
                color = SubColor.copy(alpha = 0.7f),
                fontSize = 11.sp,
                maxLines = 1,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(color, RoundedCornerShape(2.dp)))
        Spacer(Modifier.width(4.dp))
        Text(label, color = SubColor, fontSize = 11.sp)
    }
}

/**
 * 原始证据行：保留 arrow/flag/property 的**原字符**，方便和 8088 的 LineInfoModel 对照。
 *
 * 中文标签是"给人看的"，这两行是"给排障用的"——两者不能互相替代。
 *
 * 2026-11-25 按用户要求删掉了 `src=aidl+log`（来源已由标题行的 icon24/aidl/held 表达），
 * 第二行改成"两侧数量对不对得上 + laneNum + 引导开关"：
 * 数量不一致时上面所有配色都不可信，这比任何码值都更该先看见。
 */
@Composable
private fun DiagnosticsRow(s: LanePreview) {
    val rawText = s.rawDiagnosticLine ?: run {
        val arrows = s.cells.joinToString("") { it.arrowRaw.toString() }
        val flags = s.cells.joinToString("") { it.flagRaw.toString() }
        val props = s.cells.joinToString("") { it.propertyRaw.toString() }
        buildString {
            /*
             * 2026-11-25：**去掉 `src=aidl+log`**（用户明确要求）。
             * 它是"口径标签"，对驾驶无用；来源已经由标题行的 `icon24/aidl/held` 表达。
             * `laneNum` 与 `guide=on/off` 保留 —— 引导条删掉之后，这里的 `guide` 是
             * 唯一还能看出"引擎在不在推引导"的地方。
             */
            append("arrow ").append(arrows)
            append(" · flag ").append(flags)
            // property 现在承载"可变车道（g）"，不能再"全 0 才显示"，必须常显
            append(" · prop ").append(props)
        }
    }
    Text(
        rawText,
        color = SubColor.copy(alpha = 0.85f),
        fontSize = 11.sp,
        // 允许两行：排障信息宁可换行，也别被省略号吃掉
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 6.dp).testTag("lane-preview-raw"),
    )
    /*
     * 第二行：只放"两侧对不对得上"与引导开关。
     *
     * `一致 6/6` = AIDL 车道组长度 vs 日志 dumpLaneSummary.laneCount。
     * 这一条比任何码值都值钱：不一致说明两路数据描述的不是同一个路口，
     * 此时上面画的芯片颜色都不可信，所以它单独成行、不一致时转琥珀。
     */
    Text(
        buildString {
            append(s.countLabel)
            append(" · laneNum ")
            append(if (s.currentLane > 0) s.currentLane.toString() else "未知")
            /*
             * 自车车道可信度：只有 hdLaneMatch 给得出（0..1）。
             *
             * 顺带做一次**跨源交叉校验**：引擎认为自车在 `hdLaneNum` 条，
             * 而位置条按 `laneNum` 画在第 `currentLane` 条 —— 两个数不一致时直接写出来，
             * 这比单独看置信度更能定位"车道跳变"的成因。
             *
             * **低可信时不报"引擎第 N 条"**：那个数字本身不可信，写出来只会让人去追一个错的差异。
             */
            s.egoLaneConfidence?.let {
                append(" · conf ")
                append(String.format(java.util.Locale.US, "%.2f", it))
                val hd = s.hdLaneNum
                if (s.egoLaneDistrusted && hd != null) {
                    append(" · 引擎车道低可信")
                } else if (hd != null && hd > 0 && s.hasEgoPosition && hd != s.currentLane) {
                    append(" · 引擎第 ").append(hd).append(" 条")
                }
            }
            if (s.rawDiagnosticLine == null || s.guide != null) {
                append(" · guide ")
                append(if (s.guide != null) "on" else "off")
            }
        },
        color = when {
            // 有置信度但不可信 / 两侧口径打架 / 两侧数量不一致 → 琥珀：都意味着"别全信上面这张图"
            s.egoLaneDistrusted -> Color(0xFFE0A458)
            s.countAgrees == false -> Color(0xFFE0A458)
            s.hdLaneNum != null && s.egoLaneTrusted && s.hasEgoPosition &&
                s.hdLaneNum != s.currentLane -> Color(0xFFE0A458)
            else -> SubColor.copy(alpha = 0.7f)
        },
        fontSize = 11.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 2.dp).testTag("lane-preview-count"),
    )
    /*
     * 未标定车道的**原始三字符**（2026-11-28）。
     *
     * 上面那行是整条带子的 `arrow/flag/prop` 串，能对位读；但当只有某一条是 `?` 时，
     * 用户没法一眼看出它到底是 `flag='d'` 还是 `property` 出了问题 —— 而实车遇到
     * 未标定 `flag` 时，最需要记下来的就是**这一条**的三个字符。
     * 只列 UNKNOWN 项，标定完成（不再有 `?`）后这一行自动消失。
     */
    val unknownSamples = if (s.rawDiagnosticLine != null) {
        ""
    } else {
        s.cells
            .filter { it.availability == LaneAvailability.UNKNOWN }
            .joinToString(" ") { "${it.index}:${it.arrowRaw}/${it.flagRaw}/${it.propertyRaw}" }
    }
    if (unknownSamples.isNotEmpty()) {
        Text(
            "未标定 $unknownSamples",
            color = SubColor.copy(alpha = 0.8f),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp).testTag("lane-preview-unknown"),
        )
    }
    /*
     * 临近电子眼（2026-11-28）：300m 内才出现。
     *
     * 距离来自 logcat `_NaviDataCollector: camera.dis`（独家，AIDL 没有精 distance）。
     * 不做"限速/超速"判断 —— 那个字段（`is_speed_test`）语义未核准，只报距离。
     */
    s.nearbyCameraDistM?.let { meters ->
        Text(
            "电子眼 ${meters}m",
            color = Color(0xFFFBBF24),
            fontSize = 11.sp,
            maxLines = 1,
            modifier = Modifier.padding(top = 2.dp).testTag("lane-preview-camera"),
        )
    }
}

/**
 * 年龄文字（2026-11-27 去掉亚秒抖动）。
 *
 * 卡片每 300ms 重读一次，`180ms → 480ms → 780ms` 这种读数**每拍都在变**，
 * 而它想表达的只有"很新鲜"这一件事 —— 跳动的数字纯属噪声，驾驶时反而费眼。
 * 1 秒以上按秒、1 分钟以上按分钟，跨档才变。
 */
/**
 * 数据年龄文案。
 *
 * 分档而不是"每秒跳一次"（2026-11-27）：卡片每 300ms 重绘，`3s→4s→5s…` 的低龄读数
 * 在驾驶时是纯噪声 —— 眼睛会被不断变化的数字吸引，而"3 秒还是 5 秒"对判断没有区别。
 * 2 秒内不动、10 秒内 2 秒粒度、1 分钟内 5 秒粒度，只在"确实过了一段"时才变。
 */
private fun ageText(ms: Long): String = when {
    ms < 2_000 -> "刚刚"
    ms < 10_000 -> "${ms / 2_000 * 2}s"
    ms < 60_000 -> "${ms / 5_000 * 5}s"
    else -> "${ms / 60_000}min"
}
