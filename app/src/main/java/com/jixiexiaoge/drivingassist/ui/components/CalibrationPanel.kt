package com.jixiexiaoge.drivingassist.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jixiexiaoge.drivingassist.tencentcar.CalibrationBookmark
import com.jixiexiaoge.drivingassist.tencentcar.CalibrationBookmarkStore
import com.jixiexiaoge.drivingassist.tencentcar.CalibrationOption
import com.jixiexiaoge.drivingassist.tencentcar.CalibrationTruth
import com.jixiexiaoge.drivingassist.ui.theme.AppColors
import com.jixiexiaoge.drivingassist.ui.theme.Surface900
import com.jixiexiaoge.drivingassist.ui.theme.TextPrimary
import com.jixiexiaoge.drivingassist.ui.theme.TextSecondary

/**
 * 路测多字段标定工作台（2026-11-29）。
 *
 * ## 交互分工（为什么是这两个手势）
 *
 * - **九宫格 7 号格单击** = 盲打一枪：不跳转、不挡投屏，只冻结这一拍的全通道原始字段。
 *   驾驶中能做的只有"按一下"，任何需要看屏的操作都不该在这一刻出现；
 * - **长按** = 进这个面板：停车/副驾时再补真值。面板里做的每一件事都要求"看得清路面"，
 *   所以它不提供任何驾驶中可用的快捷操作。
 *
 * ## 三条防错
 *
 * 1. **顶部先说这一帧多旧**：停车后打开面板，选中项是"最近一条"，可能是 20 分钟前
 *    在别的路段打的。不提示就会把真值标到错的帧上（标定集最贵的错误）。
 * 2. **单条可删**：盲打必然误触，没有删除就只能整份清空重来。
 * 3. **清空要二次确认**：一次误触不该毁掉整趟路测的数据。
 */
@Composable
internal fun CalibrationPanel(
    onCaptureNow: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val marks by CalibrationBookmarkStore.listFlow.collectAsState()
    var selectedId by remember { mutableStateOf<Long?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    val active: CalibrationBookmark? = marks.firstOrNull { it.id == selectedId } ?: marks.firstOrNull()

    /*
     * 2026-11-29：页头改用共享的 AppPanelHeader，并**移出滚动区**。
     *
     * 原来标题和两个按钮是滚动内容的第一行，往下翻看历史书签时页头会跟着滚走，
     * 想退出得先滚回顶部 —— 面板本身有 300 条上限，这不是理论问题。
     */
    Column(modifier = modifier.fillMaxSize().background(AppColors.Bg)) {
        AppPanelHeader(
            title = "路测标定 · ${marks.size} 条",
            subtitle = "单击九宫格「标定」= 盲打一帧 · 长按 = 回这里补真值",
            onBack = onClose,
            trailing = {
                AppChip(label = "抓一帧", active = true, onClick = onCaptureNow)
            },
        )
        Column(
            Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {

        if (marks.isEmpty()) {
            Text(
                "还没有书签。驾驶时单击九宫格「标定」格即可瞬间冻结当前全通道原始字段；" +
                    "停车后长按同一格回到这里补真值。",
                color = TextSecondary, fontSize = 13.sp,
            )
            return@Column
        }

        // ---- 选择一条 ----
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            marks.forEach { item ->
                val on = item.id == active?.id
                Box(
                    Modifier
                        .border(
                            1.dp,
                            if (on) AccentBlue else Color(0xFF334155),
                            RoundedCornerShape(10.dp),
                        )
                        .background(
                            if (on) Color(0xFF1E3A8A).copy(alpha = 0.35f) else Color.Transparent,
                            RoundedCornerShape(10.dp),
                        )
                        .clickable { selectedId = item.id }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(
                        "#${item.id} · ${ageText(item)}",
                        color = if (on) TextPrimary else TextSecondary,
                        fontSize = 12.sp,
                    )
                }
            }
        }

        if (active == null) return@Column

        // ---- 这一帧的事实摘要（对照路面点真值） ----
        FrameSummary(active)

        // ---- 真值区域 ----
        TruthSection("① 实际道路类别", CalibrationOption.ROAD, active.truth.roadTruth) { tag ->
            update(active.id) { it.copy(roadTruth = it.roadTruth.toggle(tag)) }
        }

        TruthSection(
            "② 自车实际车道（从最左数）",
            CalibrationOption.laneCounts(),
            active.truth.egoLaneFromLeft?.toString(),
        ) { tag ->
            val n = tag.toIntOrNull()
            update(active.id) {
                it.copy(egoLaneFromLeft = if (it.egoLaneFromLeft == n) null else n)
            }
        }

        TruthSection(
            "③ 实际车道总数（不含应急）",
            CalibrationOption.laneCounts(),
            active.truth.physicalLaneCount?.toString(),
        ) { tag ->
            val n = tag.toIntOrNull()
            update(active.id) {
                it.copy(physicalLaneCount = if (it.physicalLaneCount == n) null else n)
            }
        }

        TruthSection("④ 电子眼 / 测速", CalibrationOption.CAMERA, active.truth.cameraTruth) { tag ->
            update(active.id) { it.copy(cameraTruth = it.cameraTruth.toggle(tag)) }
        }

        TruthSection("⑤ 转向", CalibrationOption.TURN, active.truth.turnTruth) { tag ->
            update(active.id) { it.copy(turnTruth = it.turnTruth.toggle(tag)) }
        }

        TruthSection(
            "⑥ 车道符号 / 特殊车道",
            CalibrationOption.LANE_SYMBOL,
            active.truth.laneSymbolNote,
        ) { tag ->
            update(active.id) { it.copy(laneSymbolNote = it.laneSymbolNote.toggle(tag)) }
        }

        TruthSection(
            "⑦ 是否含应急车道",
            listOf("含应急车道", "不含"),
            when (active.truth.includesEmergencyLane) {
                true -> "含应急车道"
                false -> "不含"
                null -> null
            },
        ) { tag ->
            val want = tag == "含应急车道"
            update(active.id) {
                it.copy(
                    includesEmergencyLane =
                    if (it.includesEmergencyLane == want) null else want,
                )
            }
        }

        // ---- 自由备注（flag=d、灯码 102 这类"只有现场才知道"的结论） ----
        Text("⑧ 备注（如 flag=d 实为可行驶 / 灯码 102 是绿灯）", color = TextSecondary, fontSize = 12.sp)
        // 输入缓冲按 id 重置：换选中项时自动带上那一条已有的备注，且不在组合期写状态
        var note by remember(active.id) { mutableStateOf(active.truth.extraTruth.orEmpty()) }
        OutlinedTextField(
            value = note,
            onValueChange = { v ->
                note = v.take(200)
                update(active.id) { it.copy(extraTruth = note.ifBlank { null }) }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(4.dp))

        // ---- 危险操作：单条删除 / 全部清空 ----
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallAction("删除这一条", danger = true) {
                CalibrationBookmarkStore.remove(active.id)
                selectedId = null
            }
            if (!confirmClear) {
                SmallAction("清空全部", danger = true) { confirmClear = true }
            } else {
                SmallAction("确认清空 ${marks.size} 条", danger = true) {
                    CalibrationBookmarkStore.clearAll()
                    confirmClear = false
                    selectedId = null
                }
                SmallAction("取消") { confirmClear = false }
            }
        }

        Text(
            "导出：8088 → 首页「下载全部日志」会带上 bookmarks（/navi/bookmarks.ndjson）；" +
                "或用浏览器直接打开该地址。",
            color = TextSecondary, fontSize = 11.sp,
        )
        }
    }
}

// ---------------- 内部小组件 ----------------

private val AccentBlue = Color(0xFF3B82F6)
private val AccentWarn = Color(0xFFF59E0B)

private fun update(id: Long, transform: (CalibrationTruth) -> CalibrationTruth) {
    CalibrationBookmarkStore.updateTruth(id, transform)
}

/** 点同一个标签 = 取消（避免"选错了只能选另一个"）。 */
private fun String?.toggle(tag: String): String? = if (this == tag) null else tag

private val BOOKMARK_TIME_FMT: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)

private fun ageText(item: CalibrationBookmark): String {
    if (item.wallMs <= 0L) return "--"
    return java.time.Instant.ofEpochMilli(item.wallMs)
        .atZone(java.time.ZoneId.systemDefault())
        .format(BOOKMARK_TIME_FMT)
}

@Composable
private fun FrameSummary(item: CalibrationBookmark) {
    val snap = item.snapshot
    val road = snap.optJSONObject("roadGroup")
    val lane = snap.optJSONObject("laneGroup")
    val cam = snap.optJSONObject("cameraZoneGroup")
    val turn = snap.optJSONObject("turnLightGroup")
    val dump = lane?.optJSONObject("logDumpLaneSummary")?.optJSONObject("fields")
    val light = turn?.optJSONObject("logLightRaw")?.optJSONObject("fields")

    Column(
        Modifier.fillMaxWidth().border(1.dp, Color(0xFF334155), RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            "帧 #${item.id} · ${item.mode} · ${ageText(item)}" +
                if (item.snapshot.optBoolean("_pending")) " · 组装中…" else "",
            color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        )
        Text(
            "道路：RCLS=${road?.opt("guideRoadClassRaw")} · 限速=${road?.opt("roadLimitKph")} · " +
                "路名=${road?.opt("currentRoadName")}",
            color = TextSecondary, fontSize = 11.5.sp,
        )
        Text(
            "车道：AIDL=${lane?.opt("laneCount")} · 日志=${dump?.opt("laneCount")} · " +
                "自车=${dump?.opt("laneNum")} · 一致=${lane?.optJSONObject("diag")?.opt("countAgrees")}",
            color = TextSecondary, fontSize = 11.5.sp,
        )
        Text(
            "转向：raw=${turn?.opt("turnRawAidl")}→${turn?.opt("turnMapped")} " +
                "(${turn?.opt("turnSource")}) · 灯 raw=${light?.opt("lightRaw") ?: "无"}",
            color = TextSecondary, fontSize = 11.5.sp,
        )
        Text(
            "相机 type 分布=${cam?.optJSONArray("cameraTypeHistogram")?.toString() ?: "无"}",
            color = TextSecondary, fontSize = 11.5.sp,
        )
        if (item.snapshot.optBoolean("_pending")) {
            Text("快照还在后台组装，等 1 秒再点选真值。", color = AccentWarn, fontSize = 11.sp)
        }
    }
}

@Composable
private fun TruthSection(
    title: String,
    options: List<String>,
    selected: String?,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, color = TextSecondary, fontSize = 12.sp)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            options.forEach { option ->
                val on = option == selected
                Box(
                    Modifier
                        .border(
                            1.dp,
                            if (on) AccentBlue else Color(0xFF334155),
                            RoundedCornerShape(9.dp),
                        )
                        .background(
                            if (on) Color(0xFF1E3A8A).copy(alpha = 0.35f) else Color.Transparent,
                            RoundedCornerShape(9.dp),
                        )
                        .clickable { onSelect(option) }
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    Text(
                        option,
                        color = if (on) TextPrimary else TextSecondary,
                        fontSize = 12.5.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun SmallAction(
    text: String,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val tone = if (danger) Color(0xFFF87171) else TextSecondary
    Box(
        Modifier.border(1.dp, tone.copy(alpha = 0.5f), RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = tone, fontSize = 12.sp)
    }
}