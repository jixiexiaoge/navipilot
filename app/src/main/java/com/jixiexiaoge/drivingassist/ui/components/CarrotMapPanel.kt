package com.jixiexiaoge.drivingassist.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jixiexiaoge.drivingassist.ui.theme.AppColors
import com.jixiexiaoge.drivingassist.ui.theme.AppType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val CARROT_MAP_TEST_TAG = "carrot-map-panel"

/**
 * 车机 7000 的地图帧接口约定。
 *
 * ## ⚠️ 这个端点**未经验证**
 *
 * `GET /api/navigation/map.png` 与响应头 `X-Nav-Map-Status` 来自需求方给出的设计稿，
 * 本工程全部源码（含 7000 上已知的 `carrot_server.py` 端点清单：`/api/heartbeat_status`、
 * `/api/settings`、`/api/navigation/destination`、`/api/dashcam/…`、`/ws/compact_state` …）
 * **没有任何一处出现过它**。也就是说：
 * - 车端真有这个接口 → 面板直接可用；
 * - 车端没有 → 请求返回 404，面板会明确写「车端没有该接口」，而不是黑屏让人猜。
 *
 * 之所以把路径/头名提成常量集中在这里，是为了车端换实现时只改一行；
 * 而"猜错也要可解释"是整个面板的设计前提 —— 见 [describeMapStatus]。
 */
internal object CarrotMapSpec {
    const val PORT = 7000
    const val PATH = "/api/navigation/map.png"
    const val STATUS_HEADER = "X-Nav-Map-Status"

    /** 约 3.3 Hz：车端渲染是分钟级变化的地图，再快只是白烧车机小核。 */
    const val POLL_INTERVAL_MS = 300L

    fun endpoint(host: String): String = "http://$host:$PORT$PATH"
}

/** 面板当前状态。文本直接给中文：这是诊断信息，不是产品文案。 */
internal sealed interface CarrotMapState {
    val text: String

    data object Connecting : CarrotMapState {
        override val text: String = "连接车机地图中…"
    }

    /** 出图了。`note` 用于说明"出图但车端没报状态"这类情况。 */
    data class Live(override val text: String = "实时同步中") : CarrotMapState

    /** 车端在响应里报了一个"还没准备好"的原因。 */
    data class Waiting(override val text: String) : CarrotMapState

    /** 拿不到图，且原因确定。 */
    data class Failed(override val text: String) : CarrotMapState
}

/**
 * 把一次 HTTP 结果翻译成人能看懂的状态。
 *
 * 优先级：**车端自己报的状态** > HTTP 码 > 图片能否解码。理由是车端最清楚
 * "现在是缺路线还是缺定位"，而 HTTP 200 只说明服务器活着。
 *
 * 状态头缺失时**不当作失败**：老版本车端可能根本没有这个头，
 * 但图是好的；此时出图就算成功，只在文案里注明"未报状态"。
 */
internal fun describeMapStatus(
    statusHeader: String?,
    httpCode: Int,
    imageDecoded: Boolean,
): CarrotMapState {
    if (httpCode == 404 || httpCode == 501) {
        // 最可能的现实：车端没有这个端点。这句提示必须比"未响应"更具体，
        // 否则用户会去查网络，而问题在接口不存在。
        return CarrotMapState.Failed("车端没有 ${CarrotMapSpec.PATH}")
    }
    if (httpCode !in 200..299) {
        return CarrotMapState.Failed("车端返回 HTTP $httpCode")
    }
    if (!statusHeader.isNullOrBlank()) {
        return when (statusHeader.trim().lowercase()) {
            "ready" -> CarrotMapState.Live()
            "route" -> CarrotMapState.Waiting("等待导航路线")
            "position" -> CarrotMapState.Waiting("等待 GPS 定位")
            "instruction" -> CarrotMapState.Waiting("等待导航指引")
            "tiles" -> CarrotMapState.Waiting("地图瓦片加载或缺失")
            else -> CarrotMapState.Waiting("车端状态：$statusHeader")
        }
    }
    return if (imageDecoded) {
        CarrotMapState.Live("实时同步中（车端未报状态）")
    } else {
        CarrotMapState.Failed("响应不是图片")
    }
}

/**
 * 车机实时导航地图（13.24.3）。
 *
 * 从 7000 按 ~3.3 Hz 拉 `map.png` 逐帧显示。**只有面板打开时才请求**：
 * 协程挂在组合上，退出面板即取消，车端 `mapsd` 随之休眠，不留后台轮询。
 *
 * 为什么不做成悬浮窗：悬浮卡会盖在 8080 投屏画面上（老的 `dashpilotOverlayVisible`
 * 就是这毛病）；走 `MapCardPanel` 体系则与投屏天然互斥，自带 BackHandler 与统一页头。
 *
 * @param deviceIp 车机地址；null/空 = 还没连上，直接显示"未连接"不发起请求
 * @param onBack 关闭面板（恢复 8080 投屏）
 */
@Composable
internal fun CarrotMapPanel(
    deviceIp: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    var state by remember { mutableStateOf<CarrotMapState>(CarrotMapState.Connecting) }
    var detail by remember { mutableStateOf<String?>(null) }
    var httpCode by remember { mutableIntStateOf(0) } // 0 = 还没拿到任何响应
    var byteCount by remember { mutableIntStateOf(0) }

    /*
     * 解码宽度跟着屏幕走，而不是照原图整幅解。
     *
     * 车机地图常见 1280×720，整幅 ARGB_8888 约 3.6MB/帧；3.3Hz 连续分配会给
     * 大核之外的 GC 造成明显抖动（表现是面板里画面周期性地"顿一下"）。
     * 按 480dp 降采样后通常只要 1/4 面积，视觉上在手机屏里看不出差别。
     */
    val density = LocalDensity.current
    val targetWidthPx = with(density) { 480.dp.roundToPx() }

    LaunchedEffect(deviceIp) {
        frame = null
        httpCode = 0
        byteCount = 0

        if (deviceIp.isNullOrBlank()) {
            state = CarrotMapState.Failed("未连接车机：先在投屏页连上 7000")
            detail = null
            return@LaunchedEffect
        }

        val url = CarrotMapSpec.endpoint(deviceIp)
        detail = url
        state = CarrotMapState.Connecting

        while (isActive) {
            when (val result = fetchMapFrame(url, targetWidthPx)) {
                is FrameResult.Ok -> {
                    httpCode = result.httpCode
                    byteCount = result.byteCount
                    result.image?.let { frame = it }
                    state = describeMapStatus(
                        statusHeader = result.statusHeader,
                        httpCode = result.httpCode,
                        imageDecoded = result.image != null,
                    )
                }

                is FrameResult.Error -> {
                    // 网络层挂掉时**保留上一帧**：宁可显示 300ms 前的画面并标红状态，
                    // 也不要把画面清成黑底 —— 清空会让用户以为是车机崩了。
                    httpCode = 0
                    state = CarrotMapState.Failed(result.message)
                }
            }
            delay(CarrotMapSpec.POLL_INTERVAL_MS)
        }
    }

    Column(modifier.fillMaxSize().background(AppColors.Bg).testTag(CARROT_MAP_TEST_TAG)) {
        AppPanelHeader(
            title = "车机实时导航地图",
            subtitle = state.text,
            onBack = onBack,
        )
        /*
         * 必须用 weight(1f) 而不是 fillMaxSize()：在 Column 里 fillMaxSize 会把
         * **剩余高度全部吃掉**，下面那条诊断栏会被挤成 0 高度（真机实测过：
         * 面板里只看得到图，URL/HTTP 那两行根本不渲染）。
         */
        Box(
            modifier = Modifier.weight(1f).fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            val current = frame
            if (current != null) {
                Image(
                    bitmap = current,
                    contentDescription = "车机实时导航地图",
                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)),
                    contentScale = ContentScale.Fit,
                )
            } else {
                Text(
                    text = state.text,
                    color = AppColors.TextTertiary,
                    fontSize = AppType.BodySp,
                    textAlign = TextAlign.Center,
                )
            }
        }
        /*
         * 诊断脚注：URL / HTTP 码 / 字节数。
         *
         * 端点未经验证（见 [CarrotMapSpec]），所以把这三项摊开给用户看 ——
         * 「404 + 0 字节」和「200 + 180KB 但显示不出来」是两种完全不同的故障，
         * 没有这行信息就只能靠猜。
         */
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                // 没连车机时不要留一个孤零零的「—」：那不是信息，只是占位。
                text = detail ?: "未连接车机 · 未发起任何请求",
                color = AppColors.TextTertiary,
                fontSize = AppType.MicroSp,
            )
            Text(
                text = when {
                    // 连上了但还没拿到第一帧：说明正在等响应，而不是"无响应"
                    detail != null && httpCode == 0 ->
                        "等待第一帧 · 每 ${CarrotMapSpec.POLL_INTERVAL_MS} ms 一轮"
                    detail == null ->
                        "面板打开时才轮询，收起即停"
                    else -> buildString {
                        append("HTTP $httpCode")
                        if (byteCount > 0) append(" · ${byteCount / 1024} KB")
                        append(" · 每 ${CarrotMapSpec.POLL_INTERVAL_MS} ms 刷新")
                    }
                },
                color = AppColors.TextTertiary,
                fontSize = AppType.MicroSp,
            )
        }
    }
}

private sealed interface FrameResult {
    data class Ok(
        val image: ImageBitmap?,
        val httpCode: Int,
        val statusHeader: String?,
        val byteCount: Int,
    ) : FrameResult

    data class Error(val message: String) : FrameResult
}

/**
 * 拉一帧并解码。
 *
 * 用 `enqueue` 而不是 `execute()`：`execute()` 阻塞在 IO 线程上时，协程取消
 * （用户关面板）**打断不了它**，只能等 readTimeout 到点 —— 那意味着"关掉面板后
 * 车端还会被多拉一次"。`invokeOnCancellation` 直接 cancel 掉 call，退出即真退出。
 */
private suspend fun fetchMapFrame(url: String, targetWidthPx: Int): FrameResult {
    val request = Request.Builder().url(url).get().build()
    val response = try {
        MapHttp.client.newCall(request).await()
    } catch (e: IOException) {
        return FrameResult.Error("车机 7000 未响应")
    } catch (e: IllegalStateException) {
        return FrameResult.Error("地图地址无效")
    }

    return response.use { resp ->
        val code = resp.code
        val header = resp.header(CarrotMapSpec.STATUS_HEADER)
        val bytes = runCatching { resp.body?.bytes() }.getOrNull()
        val count = bytes?.size ?: 0
        val image = if (code in 200..299 && bytes != null && count > 0) {
            withContext(Dispatchers.Default) { decodeScaled(bytes, targetWidthPx) }
        } else {
            null
        }
        FrameResult.Ok(
            image = image,
            httpCode = code,
            statusHeader = header,
            byteCount = count,
        )
    }
}

/**
 * 按目标宽度降采样解码；解不出来返回 null（不是图片 / 头部损坏都算）。
 *
 * 先 `inJustDecodeBounds` 读尺寸（只扫头部，不解像素），再算 2 的幂 `inSampleSize`。
 */
private fun decodeScaled(bytes: ByteArray, targetWidthPx: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sample = 1
    val target = targetWidthPx.coerceAtLeast(1)
    while (bounds.outWidth / (sample * 2) >= target) sample *= 2

    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    }.getOrNull()
}

/** 3.3 Hz 的短连接：超时压到 2s 以内，免得一帧卡住把整个刷新节奏拖垮。 */
private object MapHttp {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(2000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}
