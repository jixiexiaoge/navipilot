package com.jixiexiaoge.drivingassist.discovery

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL

/**
 * 车机（Carrot / openpilot）局域网发现器。
 *
 * 移植自 CarrotAssist 0.2.2 的连接层，原实现的做法是：
 * 按本机网卡网段生成 /24 的全部地址并发探测 `http://<ip>:7000/`，
 * 用首页标题 `<title>CarrotPilot</title>` 判定是不是车机，命中即停。
 *
 * 为什么我们需要它：本 App 原本**只靠 7705 UDP 广播**拿车机 IP。
 * 那条链路要求车机把 `carrot_man` 跑起来并在广播里带 `ip` 字段；
 * 只开 Carrot Web（7000）、只开投屏、或者车机换了 DHCP 地址而广播还没到时，
 * `getCurrentDeviceIP()` 会一直是 null，表现为「所有依赖 IP 的功能都点不动」。
 *
 * 三个刻意的设计取舍：
 *
 * 1. **不替换 7705，只做兜底**。广播延迟低（秒级且带端口信息），扫描一次要 2~4 秒，
 *    所以调用方只在「广播没给出 IP」时才触发这里。
 * 2. **判据只用一次 HTTP**。首页里就带标题，不必再打 capabilities；
 *    只有首页判定失败时才补一次能力端点，兼容没有标题的老版本。
 * 3. **可取消 + 提前退出**。命中第一个就 `cancelChildren()`，
 *    不陪跑剩下 200 多个地址；调用方 cancel 外层协程同样立刻停。
 */
internal class CarrotWebDiscovery(context: Context) {

    companion object {
        private const val TAG = "CarrotDiscovery"

        /** 车机 Carrot Web 的 HTTP 端口 */
        const val CARROT_WEB_PORT = 7000

        private const val PREFS = "carrot_discovery"
        private const val KEY_LAST_IP = "last_address"

        /**
         * 连接超时压得很短：局域网内没开的端口通常会直接 RST，
         * 只有对端防火墙丢包时才会走满超时。350ms 能把最坏情况控制在可接受范围，
         * 同时又不至于把响应慢的车机误判成「不存在」。
         */
        private const val CONNECT_TIMEOUT_MS = 350
        private const val READ_TIMEOUT_MS = 900

        /** 并发度：48 路时 /24 网段最坏约 6 轮，实测 2~4 秒 */
        private const val PARALLEL_PROBES = 48

        /** 只读这么多个字节就够判标题了，避免把整页拉下来 */
        private const val HOME_MAX_BYTES = 16 * 1024
        private const val CAPS_MAX_BYTES = 4 * 1024

        /** 整轮扫描的时间预算，超了就返回「没找到」而不是一直卡住 */
        private const val SCAN_BUDGET_MS = 15_000L

        /** 首页标题里的判定标记（CarrotAssist 同款） */
        private const val TITLE_MARKER = "CarrotPilot"

        /**
         * 可能承载车机的网卡名关键字（小写包含匹配）。
         *
         * 取自 CarrotAssist 的 `wlan|wifi|swlan|ap|softap|eth`：
         * 车机只可能挂在 Wi-Fi、热点或以太网（USB 网卡）上，
         * 排除这些以外的接口能把 VPN/隧道段整个跳过。
         */
        private val INTERFACE_HINTS = listOf("wlan", "wifi", "swlan", "ap", "softap", "eth")

        /** 一个白名单网卡都没有时最多扫几个私有网段，防止在异常设备上扫出上千地址 */
        private const val MAX_FALLBACK_SUBNETS = 2
    }

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 上一次成功连过的地址，下次启动先探它，通常一次请求就能连上 */
    fun cachedIp(): String? = prefs.getString(KEY_LAST_IP, null)?.takeIf { it.isNotBlank() }

    fun remember(ip: String) {
        if (ip.isBlank()) return
        prefs.edit().putString(KEY_LAST_IP, ip).apply()
    }

    fun forget() {
        prefs.edit().remove(KEY_LAST_IP).apply()
    }

    /** 校验单个地址是否仍然是车机（缓存命中和手动输入都走这里） */
    suspend fun verify(ip: String): Boolean = withContext(Dispatchers.IO) {
        ip.isNotBlank() && probe(ip)
    }

    /**
     * 扫描本机所在的所有私有网段，返回第一个命中的车机 IP。
     *
     * @param onProgress 每探测 16 个地址回调一次 `(已完成, 总数)`，用于界面进度
     */
    suspend fun scan(onProgress: ((done: Int, total: Int) -> Unit)? = null): String? =
        withContext(Dispatchers.IO) {
            val prefixes = localSubnetPrefixes()
            if (prefixes.isEmpty()) {
                Log.w(TAG, "没有可用的私有网段，跳过扫描（Wi-Fi 未连接？）")
                return@withContext null
            }
            val candidates = SubnetScanner.candidatesFor(prefixes, localAddresses())
            if (candidates.isEmpty()) return@withContext null
            Log.i(TAG, "开始扫描 ${prefixes.joinToString(",")} 共 ${candidates.size} 个地址")

            val found = SubnetScanner.firstMatch(
                candidates = candidates,
                parallel = PARALLEL_PROBES,
                budgetMs = SCAN_BUDGET_MS,
                onProgress = onProgress,
                probe = ::probe,
            )
            if (found != null) Log.i(TAG, "命中车机: $found")
            found
        }

    /**
     * 单地址判定。先看首页标题，失败再退到能力端点。
     *
     * 顺序不能反：首页一次请求就能定案（绝大多数车端都有标题），
     * 先打能力端点会让每个地址都多花一次往返。
     */
    private fun probe(ip: String): Boolean {
        val home = httpGet("http://$ip:$CARROT_WEB_PORT/", HOME_MAX_BYTES)
        if (home != null && home.contains(TITLE_MARKER)) return true
        if (home == null) return false
        // 首页能连通但没有标题：兼容老版本车端
        val caps = httpGet("http://$ip:$CARROT_WEB_PORT/api/carrot_navi/capabilities", CAPS_MAX_BYTES)
        return caps != null && caps.contains("\"ok\"") && caps.contains("carrot")
    }

    private fun httpGet(url: String, maxBytes: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                useCaches = false
                // 车机是明文 HTTP，不跟跳转（跳转说明不是我们要的页面）
                instanceFollowRedirects = false
                setRequestProperty("Accept", "text/html,application/json")
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { input ->
                val buffer = ByteArray(2048)
                val sb = StringBuilder()
                var total = 0
                while (total < maxBytes) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    sb.append(String(buffer, 0, read, Charsets.UTF_8))
                    total += read
                }
                sb.toString()
            }
        } catch (_: Exception) {
            // 连不上/超时/证书/协议错误都按「这个地址不是车机」处理，不往上报
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * 本机可能承载车机的私有网段（前三段，用于拼 /24 候选）。
     *
     * 必须过滤，否则在带 VPN 的机器上会扫出上千个地址：
     * 实测一台装了 utun / vgate / vEthernet 的手机枚举出 4 个私有网段、
     * 1012 个候选地址，最坏情况要几十秒——而真正有车机的只有 Wi-Fi 那 254 个。
     *
     * 三重过滤：
     * 1. 网卡名白名单（wlan / wifi / swlan / ap / softap / eth）——车机只可能在这几类接口上；
     * 2. 排除点对点接口（VPN / 隧道）；
     * 3. 一个白名单网卡都没有时，才退回「前 2 个私有网段」，避免无限扩大。
     */
    private fun localSubnetPrefixes(): List<String> = runCatching {
        val preferred = LinkedHashSet<String>()
        val fallback = LinkedHashSet<String>()
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().forEach { nif ->
            if (!nif.isUp || nif.isLoopback) return@forEach
            if (nif.isPointToPoint) return@forEach
            val name = nif.name.orEmpty().lowercase()
            val looksLikeLan = INTERFACE_HINTS.any { name.contains(it) }
            nif.interfaceAddresses.orEmpty().forEach { ia ->
                val address = ia.address
                if (address !is Inet4Address || address.isLoopbackAddress) return@forEach
                // 只扫 RFC1918 私有段：公网地址属于移动网络，既扫不到车机也浪费流量
                if (!address.isSiteLocalAddress) return@forEach
                val host = address.hostAddress ?: return@forEach
                val base = host.substringBeforeLast('.', "")
                if (base.isEmpty()) return@forEach
                if (looksLikeLan) preferred.add(base) else fallback.add(base)
            }
        }
        val chosen = if (preferred.isNotEmpty()) preferred else fallback.take(MAX_FALLBACK_SUBNETS)
        chosen.toList()
    }.getOrElse {
        Log.w(TAG, "枚举网卡失败: ${it.message}")
        emptyList()
    }

    /** 本机地址集合，扫描时跳过自己 */
    private fun localAddresses(): Set<String> = runCatching {
        val result = mutableSetOf<String>()
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().forEach { nif ->
            nif.inetAddresses?.toList().orEmpty().forEach { addr ->
                addr.hostAddress?.let { result.add(it) }
            }
        }
        result
    }.getOrElse { emptySet() }
}

/**
 * 设备发现的对外状态，供界面展示。
 *
 * `via` 区分「缓存命中（一次请求就成）」和「网段扫描」——
 * 用户看到卡顿时能判断是网络慢还是真的在扫 254 个地址。
 */
internal sealed interface CarrotDiscoveryState {
    /** 还没搜过，或已被新的连接结果覆盖 */
    data object Idle : CarrotDiscoveryState

    /** 正在搜；`total == 0` 表示还在解析网段/试缓存 */
    data class Scanning(val done: Int, val total: Int) : CarrotDiscoveryState

    /** 找到并已切换过去 */
    data class Found(val ip: String, val via: String) : CarrotDiscoveryState

    /** 扫完整个网段没有车机（Wi-Fi 没连、车机没开机、或车机不在同一网段） */
    data object NotFound : CarrotDiscoveryState

    /** 没有可用网段等硬失败 */
    data class Failed(val reason: String) : CarrotDiscoveryState
}
