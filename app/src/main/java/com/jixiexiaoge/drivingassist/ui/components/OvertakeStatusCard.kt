package com.jixiexiaoge.drivingassist.ui.components

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.jixiexiaoge.drivingassist.OvertakeStatusData
import com.jixiexiaoge.drivingassist.data.OvertakeDisplaySnapshot
import com.jixiexiaoge.drivingassist.data.OvertakeSideDisplay
import com.jixiexiaoge.drivingassist.data.TelemetryAvailability
import com.jixiexiaoge.drivingassist.data.AutomationObservation
import com.jixiexiaoge.drivingassist.ui.theme.Accent
import com.jixiexiaoge.drivingassist.ui.utils.localized

/**
 * 车道线原始码 → 人话。
 *
 * 编码与 carrot 官方渲染器一致（`model_renderer.py:904`）：
 * 个位 `0`=虚线 / `4`=双线 / 其它=实线；十位 `1`=白、`2`=黄、`3`=蓝；负值=车辆未分类。
 */
internal fun laneMarkingLabel(code: Int?): String {
    if (code == null) return localized("未知", "Unknown")
    if (code < 0) return localized("未报告车道线（码 $code）", "No line reported (code $code)")
    val color = when (code / 10) {
        1 -> localized("白色", "White")
        2 -> localized("黄色", "Yellow")
        3 -> localized("蓝色", "Blue")
        else -> ""
    }
    val type = when (code % 10) {
        0 -> localized("虚线", "Dashed")
        4 -> localized("双线", "Double")
        else -> localized("实线", "Solid")
    }
    return "$color$type · ${localized("原始码", "raw code")} $code"
}

internal fun overtakeSidesUseTwoColumns(widthDp: Float, fontScale: Float): Boolean =
    telemetryMetricColumns((widthDp - 8f) / 2f - 16f, fontScale) >= 2

@Composable
internal fun automationCapabilityNotice(observation: AutomationObservation) {
    /*
     * 2026-11-28：原 `experimental` 分支（"条件实验：仅配置 · 自动切换未启用"）随
     * 条件实验模式模块一起删除 —— 那个页面已经不存在，保留一句只有它会用的文案
     * 只会让后来者以为功能还在。
     */
    Info(
        localized("7000 缺少驾驶员接管数据，自动变道请求已暂停",
            "Auto lane changes paused: driver override data unavailable"),
        emphasis = true,
    )
    Info(when (observation) {
        AutomationObservation.Disconnected -> localized("7000未连接", "7000 disconnected")
        AutomationObservation.Waiting -> localized("等待7000必要服务数据", "Waiting for required 7000 services")
        AutomationObservation.Expired -> localized("7000必要服务数据过期或时钟异常",
            "Required 7000 services expired or clock invalid")
        AutomationObservation.MissingAuthority -> localized("7000观测新鲜，不代表控制授权",
            "Fresh observations do not grant control authority")
    })
}

/**
 * 自动超车的配置与**实时**状态。
 *
 * 2026-11-07 起 App 侧真的会跑自动超车决策（见 `data/OvertakeInputs.kt`），
 * 所以这里不再固定输出「已暂停/只读」，而是显示当前模式 + 车端此刻给出的判定。
 */
@Composable
internal fun overtakeConfigurationStatus(
    mode: Int,
    observation: AutomationObservation,
    status: OvertakeStatusData? = null,
) {
    val availability = when (observation) {
        AutomationObservation.MissingAuthority -> TelemetryAvailability.Fresh
        AutomationObservation.Expired -> TelemetryAvailability.Expired
        else -> TelemetryAvailability.Missing
    }
    TelemetryCard(localized("自动超车状态", "Overtake status"),
        "overtake-status", Accent, Icons.Default.Info, availability,
        sourceLabel = localized("7000 carState/modelV2/carControl", "7000 carState/modelV2/carControl")) {
        overtakeConfiguration(mode)
        Info(status?.statusText ?: localized("等待车端数据", "Waiting for device"), emphasis = true)
        status?.roadSummary?.let { Info(it) }
        status?.blockingReason?.takeIf { mode != 0 }?.let { Info(localized("暂停原因", "Blocked") + ": $it") }
        // 门禁明细默认收起：一帧可能有十几条，展开会把整张卡顶得很长。
        // 只留一行「N 条未通过」的摘要，现场要排查时点一下再看全量。
        if (mode != 0) {
            status?.blockedGates?.takeIf { it.isNotEmpty() }?.let { gates ->
                var gatesExpanded by remember { mutableStateOf(false) }
                Row(
                    Modifier.fillMaxWidth().clickable { gatesExpanded = !gatesExpanded },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Info(
                        (if (gatesExpanded) "▾ " else "▸ ") +
                            localized("本帧未通过门禁", "Gates not passed") + " (${gates.size})",
                        emphasis = true,
                    )
                }
                if (gatesExpanded) gates.forEach { Info("· $it") }
            }
        }
        automationCapabilityNotice(observation)
    }
}

@Composable
private fun overtakeConfiguration(mode: Int) {
    Info(when (mode) {
        0 -> localized("配置：禁止超车", "Configured: disabled")
        1 -> localized("配置：仅提示", "Configured: prompt only")
        2 -> localized("配置：自动超车", "Configured: automatic")
        else -> localized("配置：未知", "Configured: unknown")
    }, emphasis = true)
}

@Composable
internal fun OvertakeStatusCard(data: OvertakeDisplaySnapshot, showObservations: Boolean = true) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("CarrotAmap", Context.MODE_PRIVATE) }
    var mode by remember(prefs) { mutableIntStateOf(prefs.getInt("overtake_mode", 1)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "overtake_mode") mode = prefs.getInt(key, 1)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    OvertakeStatusCard(data, mode, showObservations)
}

@Composable
internal fun OvertakeStatusCard(data: OvertakeDisplaySnapshot, mode: Int, showObservations: Boolean = true) {
    TelemetryCard(localized("自动超车状态", "Overtake status"),
        "overtake-status", Accent, Icons.Default.Info, data.left.vehicleAvailability,
        sourceLabel = "7000/carState") {
        overtakeConfiguration(mode)
        Info(localized("7000 缺少驾驶员接管数据，自动变道请求已暂停",
            "Auto lane changes paused: driver override data unavailable"), emphasis = true)
        if (showObservations) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (overtakeSidesUseTwoColumns(maxWidth.value, LocalDensity.current.fontScale)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) { sidePanel(data.left, true) }
                        Column(Modifier.weight(1f)) { sidePanel(data.right, false) }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        sidePanel(data.left, true)
                        sidePanel(data.right, false)
                    }
                }
            }
            Info(localized("侧前方目标不保证位于相邻车道；未检出、虚线和高概率均不代表可变道",
                "Side-forward selections may not be adjacent; no detection, dashed lines and high scores are not clearance"))
            Info(localized("本车绝对车道与变道完成未确认；本卡不发送命令",
                "Absolute ego lane and lane-change completion unconfirmed; this card sends no commands"))
        }
    }
}

@Composable
private fun sidePanel(side: OvertakeSideDisplay, left: Boolean) {
    val key = if (left) "left" else "right"
    fun age(value: TelemetryAvailability) = when (value) {
        TelemetryAvailability.Fresh -> localized("本机接收新鲜", "Locally fresh")
        TelemetryAvailability.Expired -> localized("已过期", "Expired")
        TelemetryAvailability.Missing -> localized("未收到", "Not received")
    }
    DetailPanel(Accent, Modifier.testTag("overtake-$key")) {
        Info(if (left) localized("左侧观察", "Left observations") else localized("右侧观察", "Right observations"),
            emphasis = true)
        MetricGrid(listOf(
            Metric("overtake-$key-blindspot", localized("盲区触发", "Blindspot"), blindspotLabel(side.blindspot)),
            Metric("overtake-$key-marking", localized("车辆车道线", "Vehicle marking"), laneMarkingLabel(side.laneCode)),
            Metric("overtake-$key-target", localized("侧前方选中目标", "Side-forward selection"), when (side.targetPresent) {
                true -> localized("报告目标", "Target reported")
                false -> localized("未检出（非通行确认）", "Not detected (not clearance)")
                null -> localized("未知", "Unknown")
            }),
            Metric("overtake-$key-distance", localized("目标距离", "Target distance"), side.targetDistanceM?.let { "${decimal(it)} m" } ?: "—"),
            Metric("overtake-$key-relative", localized("相对速度（负值接近）", "Relative speed (negative closing)"),
                side.targetRelativeKph?.let { "${decimal(it)} km/h" } ?: "—"),
            Metric("overtake-$key-probability", localized("边界 / 外侧线概率", "Boundary / outer line probability"),
                listOf(side.boundaryProbability, side.outerProbability).joinToString(" / ") {
                    it?.let { value -> "${(value * 100).toInt()}%" } ?: "—"
                }),
        ), Accent, maxColumns = 2)
        Info(localized("车辆 ${age(side.vehicleAvailability)} · 目标 ${age(side.targetAvailability)} · 模型 ${age(side.modelAvailability)}",
            "Vehicle ${age(side.vehicleAvailability)} · target ${age(side.targetAvailability)} · model ${age(side.modelAvailability)}"))
    }
}
