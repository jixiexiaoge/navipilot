package com.jixiexiaoge.drivingassist.tripcenter

import android.content.Context
import com.jixiexiaoge.drivingassist.ui.utils.localized
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 行程中心的**连接层**（2026-11-27）。
 *
 * 拆成独立文件的理由：这里的三个东西都是纯逻辑或纯存储，不依赖 Compose ——
 * 地址校验、连接探活判定、手动地址记忆。它们是最容易出错、也最值得单测的部分，
 * 放在 `TripCenterPage.kt` 里会被 800 行 UI 淹没。
 *
 * ## 为什么"能连上"不能只看请求成功
 *
 * 车端固件旧时 `/api/dashcam/routes` 会 404，但**这不等于连不上车机**：
 * 网络是通的、HTTP 是通的，只是这个模块没有。所以探活把三种结果分开：
 * 有数据（[TripProbe.Ok]）、有响应（[TripProbe.Reachable]/[TripProbe.FirmwareTooOld]）、
 * 根本没响应（[TripProbe.Unreachable]）。前三种都算"连上了"，只有最后一种才让用户改地址。
 */

// ── 地址校验 ─────────────────────────────────────────────────────────────

/** 手动输入地址的解析结果。空值与非法值必须分开报，否则用户不知道该改哪里。 */
internal sealed interface TripIpParse {

    /** 归一化后的 IPv4（去掉了协议头、端口、路径，并把 `010` 收成 `10`） */
    data class Valid(val ip: String) : TripIpParse

    /** 输入框是空的（或只有空格） */
    data object Blank : TripIpParse

    data class Invalid(val problem: TripIpProblem) : TripIpParse
}

internal enum class TripIpProblem {
    /** 少于 4 段，例如 `10.0.0` */
    NOT_ENOUGH_PARTS,

    /** 多于 4 段，例如 `10.0.0.2.22` */
    TOO_MANY_PARTS,

    /** 某段不是数字，或为空（`10..0.2`） */
    NON_NUMERIC,

    /** 某段超过 255 */
    OUT_OF_RANGE,

    /** 结构合法但一定不是车机：0.0.0.0 / 255.255.255.255 / 127.x 回环 */
    UNUSABLE,

    /** 带 IPv6 冒号之类无法处理的东西 */
    EXTRA_CHARS,
}

/**
 * 把用户输入收成一个可以直接拼 URL 的 IPv4。
 *
 * 接受的写法（都来自真实粘贴场景）：`10.0.0.222`、` 10.0.0.222 `、
 * `http://10.0.0.222:7000/`、`10.0.0.222:7000`。
 * **端口一律忽略**：车端 HTTP 固定 7000，让用户填端口只会多一个填错的机会。
 */
internal fun parseTripIp(raw: String): TripIpParse {
    var text = raw.trim()
    if (text.isEmpty()) return TripIpParse.Blank

    text = text.removePrefix("http://").removePrefix("https://").removePrefix("//")
    text = text.substringBefore('/').substringBefore('?').substringBefore('#')

    /*
     * 冒号只处理"一个"：那是 `ip:port`。出现多个基本就是 IPv6 或乱码，
     * 而车机热点从来不是 IPv6，所以直接判非法比猜一个出来更诚实。
     */
    when (text.count { it == ':' }) {
        0 -> Unit
        1 -> text = text.substringBefore(':')
        else -> return TripIpParse.Invalid(TripIpProblem.EXTRA_CHARS)
    }
    if (text.isEmpty()) return TripIpParse.Invalid(TripIpProblem.UNUSABLE)

    /*
     * 段数不对时先看"是不是数字串"：
     * `carrot.local` 只有 2 段，若直接报"IP 要写全 4 段"，用户会以为是少写了数字，
     * 真实问题却是这个地址根本不是数字 IP。有字母 → 报非法字符，否则才报段数。
     */
    val parts = text.split('.')
    if (parts.size != 4) {
        val hasLetters = text.any { !it.isDigit() && it != '.' }
        return TripIpParse.Invalid(
            when {
                hasLetters -> TripIpProblem.EXTRA_CHARS
                parts.size < 4 -> TripIpProblem.NOT_ENOUGH_PARTS
                else -> TripIpProblem.TOO_MANY_PARTS
            },
        )
    }

    val octets = IntArray(4)
    for ((index, part) in parts.withIndex()) {
        if (part.isEmpty() || part.any { !it.isDigit() }) {
            return TripIpParse.Invalid(TripIpProblem.NON_NUMERIC)
        }
        if (part.length > 3) return TripIpParse.Invalid(TripIpProblem.OUT_OF_RANGE)
        val value = part.toIntOrNull() ?: return TripIpParse.Invalid(TripIpProblem.OUT_OF_RANGE)
        if (value !in 0..255) return TripIpParse.Invalid(TripIpProblem.OUT_OF_RANGE)
        octets[index] = value
    }

    if (octets.all { it == 0 }) return TripIpParse.Invalid(TripIpProblem.UNUSABLE)
    if (octets.all { it == 255 }) return TripIpParse.Invalid(TripIpProblem.UNUSABLE)
    // 127.x 是本机回环，填了必然连到自己手机上
    if (octets[0] == 127) return TripIpParse.Invalid(TripIpProblem.UNUSABLE)

    return TripIpParse.Valid(octets.joinToString("."))
}

/** 校验失败的中文说明（UI 直接用，不再拼字符串）。 */
internal fun tripIpProblemText(problem: TripIpProblem): String = when (problem) {
    TripIpProblem.NOT_ENOUGH_PARTS -> localized("IP 要写全 4 段，例如 10.0.0.222", "Need 4 parts, e.g. 10.0.0.222")
    TripIpProblem.TOO_MANY_PARTS -> localized("IP 只有 4 段，多了", "An IPv4 address has 4 parts")
    TripIpProblem.NON_NUMERIC -> localized("每段只能是 0~255 的数字", "Each part must be 0-255")
    TripIpProblem.OUT_OF_RANGE -> localized("某一段超过 255 了", "A part exceeds 255")
    TripIpProblem.UNUSABLE -> localized("这个地址不可能是车机（0.0.0.0 / 127.x 等）", "Not a usable device address")
    TripIpProblem.EXTRA_CHARS -> localized("只支持数字 IP（如 10.0.0.222），不要带域名或 IPv6", "Digits-only IPv4 (e.g. 10.0.0.222)")
}

// ── 探活 ─────────────────────────────────────────────────────────────────

/**
 * 一次探活的结果。
 *
 * [reachable] 是 UI 唯一需要判断的东西：true 就进列表页（列表自己再处理 404/数据缺失），
 * false 才停在连接页让用户改地址。
 */
internal sealed interface TripProbe {
    val reachable: Boolean

    /** 通，而且 `routes` 能解析出来 */
    data class Ok(val routeCount: Int) : TripProbe {
        override val reachable: Boolean get() = true
    }

    /** 通，但响应不是预期形状（固件版本差异）—— 仍然进列表，让具体接口去报错 */
    data class Reachable(val detail: String) : TripProbe {
        override val reachable: Boolean get() = true
    }

    /** 通，但 `/api/dashcam` 整块不存在（固件太旧） */
    data class FirmwareTooOld(val path: String) : TripProbe {
        override val reachable: Boolean get() = true
    }

    /** 连不上：超时 / 拒绝 / 不可达 */
    data class Unreachable(val host: String, val reason: String) : TripProbe {
        override val reachable: Boolean get() = false
    }
}

/**
 * 把网络异常翻译成"用户能据此行动"的一句话。
 *
 * 不直接抛 `e.message`：`Failed to connect to /10.0.0.222:7000` 这种原文
 * 对用户没有任何指导价值，而"车机没开机 / 不在同一 Wi-Fi / 端口没开"能。
 */
internal fun describeConnectFailure(error: Throwable, host: String): String = when (error) {
    is SocketTimeoutException -> localized(
        "连接超时：${host}:7000 没有响应。确认车机已开机、手机仍连着车机热点",
        "Timeout: no response from $host:7000",
    )
    is ConnectException -> localized(
        "连接被拒绝：$host 上 7000 端口没开（Carrot Web 没跑起来？）",
        "Refused: nothing listening on $host:7000",
    )
    is NoRouteToHostException, is PortUnreachableException -> localized(
        "路由不可达：手机和车机可能不在同一个 Wi-Fi",
        "Unreachable: phone and device are not on the same network",
    )
    is UnknownHostException -> localized(
        "地址无效：解析不到 $host",
        "Cannot resolve $host",
    )
    else -> {
        val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        localized("连接 $host:7000 失败：$detail", "Failed to reach $host:7000: $detail")
    }
}

// ── 手动地址记忆 ─────────────────────────────────────────────────────────

/**
 * 记住上一次**手动输入并连接成功**的地址。
 *
 * 只记成功的、只记手动的：
 * - 自动发现的地址由 [com.jixiexiaoge.drivingassist.NetworkManager] 自己持久化，重复记会打架；
 * - 失败地址记下来只会在下次启动时多等一次超时。
 */
internal class TripConnectionStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lastManualIp(): String? = prefs.getString(KEY_MANUAL_IP, null)?.takeIf { it.isNotBlank() }

    fun rememberManualIp(ip: String) {
        if (ip.isBlank()) return
        prefs.edit().putString(KEY_MANUAL_IP, ip).apply()
    }

    fun forget() {
        prefs.edit().remove(KEY_MANUAL_IP).apply()
    }

    private companion object {
        const val PREFS = "trip_center_conn"
        const val KEY_MANUAL_IP = "manual_ip"
    }
}
