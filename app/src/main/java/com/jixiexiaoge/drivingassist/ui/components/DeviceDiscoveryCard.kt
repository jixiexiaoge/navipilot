package com.jixiexiaoge.drivingassist.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jixiexiaoge.drivingassist.NetworkManager
import com.jixiexiaoge.drivingassist.discovery.CarrotDiscoveryState
import com.jixiexiaoge.drivingassist.ui.utils.localized
import kotlinx.coroutines.delay

/**
 * 车机连接卡片（9.2.1）。
 *
 * 原来 App 只靠 7705 UDP 广播拿车机地址，界面上没有任何「手动找设备」的入口：
 * 广播不通时，投屏、控制台、目的地、AI 里所有依赖 IP 的功能都是灰的，
 * 用户唯一能做的只有重启 App 碰运气。
 *
 * 这里补三件事：
 * 1. 显示当前连的是哪个 IP；
 * 2. 「立即搜索」——扫本机网段找 `http://<ip>:7000`（移植自 CarrotAssist 的连接层）；
 * 3. 手动输 IP 兜底，校验通过后记住，下次启动优先探它。
 */
@Composable
internal fun DeviceDiscoveryCard(
    networkManager: NetworkManager?,
    modifier: Modifier = Modifier,
    /**
     * 顶部让位高度。内嵌到地图卡片时，卡片右上区域有一个悬浮的「投屏状态 ×」角标，
     * 这张卡正好在最上面会被压住——传 26dp 把标题行让开。
     * 整页使用时保持 0，不要凭空多出一条空白。
     */
    topInset: androidx.compose.ui.unit.Dp = 0.dp,
) {
    if (networkManager == null) return

    val state by networkManager.discoveryState
    // getCurrentDeviceIP() 不是 Compose 状态，靠轮询刷新得到「广播刚连上」也能立刻显示
    var currentIp by remember { mutableStateOf(networkManager.getCurrentDeviceIP().orEmpty()) }
    LaunchedEffect(networkManager) {
        while (true) {
            currentIp = networkManager.getCurrentDeviceIP().orEmpty()
            delay(1_000)
        }
    }
    var manual by remember { mutableStateOf("") }
    var showManualInput by remember { mutableStateOf(false) }

    Column(
        modifier
            .fillMaxWidth()
            .padding(top = topInset)
            .background(Color(0xFF0F172A), RoundedCornerShape(10.dp))
            .padding(12.dp)
            .testTag("device-discovery-card"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                localized("车机连接", "Device"),
                color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = if (currentIp.isNotEmpty()) currentIp else localized("未连接", "offline"),
                color = if (currentIp.isNotEmpty()) Color(0xFF86EFAC) else Color(0xFFFCA5A5),
                fontSize = 12.sp,
            )
            if (state is CarrotDiscoveryState.Scanning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = Color(0xFF38BDF8),
                )
            }
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                TextButton(
                    onClick = { networkManager.searchCarrotDevice(manual = true) },
                    enabled = state !is CarrotDiscoveryState.Scanning,
                    modifier = Modifier.testTag("device-discovery-scan"),
                ) {
                    Text(
                        localized("立即搜索", "Scan"),
                        color = if (state is CarrotDiscoveryState.Scanning) Color(0xFF64748B) else Color(0xFF7DD3FC),
                        fontSize = 12.sp,
                    )
                }
                TextButton(
                    onClick = { showManualInput = !showManualInput },
                    modifier = Modifier.testTag("device-discovery-manual-toggle"),
                ) {
                    Text(localized("手动", "Manual"), color = Color(0xFF94A3B8), fontSize = 12.sp)
                }
            }
        }

        Text(
            text = discoveryDetail(state),
            color = Color(0xFF94A3B8), fontSize = 11.sp, lineHeight = 16.sp,
        )

        if (showManualInput) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = manual,
                    onValueChange = { manual = it },
                    singleLine = true,
                    placeholder = { Text("192.168.1.100", fontSize = 12.sp, color = Color(0xFF64748B)) },
                    textStyle = TextStyle(color = Color.White, fontSize = 12.sp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color(0xFF38BDF8),
                        unfocusedBorderColor = Color.White.copy(alpha = 0.18f),
                        cursorColor = Color(0xFF38BDF8),
                    ),
                    modifier = Modifier.weight(1f).height(52.dp).testTag("device-discovery-manual-input"),
                )
                TextButton(
                    onClick = { networkManager.setManualDeviceIp(manual) },
                    enabled = manual.isNotBlank(),
                    modifier = Modifier.testTag("device-discovery-manual-connect"),
                ) {
                    Text(localized("连接", "Connect"), color = Color(0xFF86EFAC), fontSize = 12.sp)
                }
            }
        }
    }
}

private fun discoveryDetail(state: CarrotDiscoveryState): String = when (state) {
    CarrotDiscoveryState.Idle -> localized(
        "自动监听车机广播；收不到地址时可点「立即搜索」扫本机网段",
        "Listening for broadcasts; tap Scan to sweep the local subnet",
    )
    is CarrotDiscoveryState.Scanning -> if (state.total <= 0) {
        localized("正在准备搜索…", "Preparing scan…")
    } else {
        localized(
            "正在扫描 ${state.done}/${state.total} 个地址…",
            "Scanning ${state.done}/${state.total} addresses…",
        )
    }
    is CarrotDiscoveryState.Found -> localized(
        if (state.via == "cache") "已连上（使用上次的地址）" else "已找到并连接 ${state.ip}",
        "Connected to ${state.ip}",
    )
    CarrotDiscoveryState.NotFound -> localized(
        "扫描完成但没找到车机：确认手机和车机在同一个 Wi-Fi，或手动填 IP",
        "No device found — check both are on the same Wi-Fi, or enter the IP manually",
    )
    is CarrotDiscoveryState.Failed -> state.reason
}
