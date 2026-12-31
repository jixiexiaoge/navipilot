package com.jixiexiaoge.drivingassist.data

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 车端 carrot server 的固定端口（与 compact_state / 网页设置同端口）。 */
private const val DESTINATION_PORT = 7000
private const val MAX_ERROR_BYTES = 4096L
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * 车端 `POST /api/navigation/destination` 的客户端。
 *
 * 车端实现在 `openpilot/selfdrive/carrot/server/features/navigation.py`：
 * - 请求体 `{latitude, longitude, place_name?}`，两者必须是有限数值，
 *   `|latitude| <= 85.05112878`、`|longitude| <= 180`，否则 400；
 * - 通过后写 `/dev/shm/params` 的 `NavDestinationTemporary`（仅内存，行程结束清除），
 *   同时清空持久化的 `NavDestination` / `NavDestinationWaypoints`；
 * - 真正算路的是 `navd`（`selfdrive/navd/navd.py`），它用 **Mapbox directions**
 *   规划，所以这里下发必须是 **WGS-84**。高德给的是 GCJ-02，调用方需先转换
 *   （本工程 `AmapBroadcastHandlers` 已经把 `goalPosX/goalPosY` 转成 WGS-84 并存进
 *   `CarrotManFields`，直接取用即可）。
 *
 * 注意：`navd` 在 `carrotMan.activeCarrot > 0` 时会主动让位给 carrot 自己的
 * 速度控制、停止发布 `navInstruction`，属于车端既有行为，客户端不做规避。
 */
internal class CarrotDestinationClient(
    private val client: OkHttpClient = defaultClient,
    /** 只供测试注入；线上固定 7000。 */
    private val port: Int = DESTINATION_PORT,
) {

    data class Destination(
        val latitude: Double,
        val longitude: Double,
        val placeName: String?,
        /**
         * 车机是否配了 `MapboxPublicKey`。车端 `navd` 没有 key 就直接 `return`、不算路，
         * 这种时候 POST 依然 200 但车机上什么都不会出现，所以要探一下再决定提示文案。
         * `null` = 探测失败，不影响「目的地已写入」这个既成事实。
         */
        val mapboxKeyConfigured: Boolean? = null,
    )

    /**
     * 把目的地写到车端内存参数，让车机自己规划路线并显示导航。
     *
     * @throws IOException 网络失败、HTTP 非 2xx（含车端 400 校验失败）、响应无法解析。
     */
    suspend fun setDestination(
        host: String,
        latitude: Double,
        longitude: Double,
        placeName: String?,
    ): Destination {
        if (!latitude.isFinite() || !longitude.isFinite()) {
            throw IOException("坐标不是有效数值")
        }
        val url = urlOf(host)

        val payload = JSONObject().apply {
            put("latitude", latitude)
            put("longitude", longitude)
            // 车端会把 place_name 截到 256 字符，这里先截好，避免无意义的超长包
            placeName?.trim()?.takeIf { it.isNotEmpty() }?.let { put("place_name", it.take(256)) }
        }.toString()

        val request = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-store")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val destination = suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            val body = it.body?.string().orEmpty()
                            if (!it.isSuccessful) {
                                throw IOException(httpErrorMessage(it.code, body))
                            }
                            parseDestination(body)
                        }
                    }
                    result.fold(continuation::resume) { cause ->
                        continuation.resumeWithException(
                            if (cause is IOException) cause
                            else IOException(cause.message ?: "设置目的地失败", cause)
                        )
                    }
                }
            })
        }

        // 目的地已经进车端参数了，探测失败不能把这次成功的写入报成失败。
        val keyConfigured = runCatching { readKeyConfigured(url) }.getOrNull()
        return destination.copy(mapboxKeyConfigured = keyConfigured)
    }

    private fun urlOf(host: String): HttpUrl = runCatching {
        HttpUrl.Builder()
            .scheme("http")
            .host(host)
            .port(port)
            .addPathSegments("api/navigation/destination")
            .build()
    }.getOrElse { throw IOException("车端地址无效：$host", it) }

    /** `GET` 同一路径会顺带返回 `key_configured`（车端有没有 Mapbox token）。 */
    private suspend fun readKeyConfigured(url: HttpUrl): Boolean {
        val request = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-store")
            .get()
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            // 探测只是锦上添花：车端老版本没有这条 GET，给它单独的短超时，
            // 别让"已经写成功"的提示被拖上好几秒。
            call.timeout().timeout(1500, TimeUnit.MILLISECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            val body = it.body?.string().orEmpty()
                            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                            JSONObject(body).optBoolean("key_configured", false)
                        }
                    }
                    result.fold(continuation::resume, continuation::resumeWithException)
                }
            })
        }
    }

    private fun parseDestination(body: String): Destination {
        val destination = runCatching { JSONObject(body).optJSONObject("destination") }
            .getOrNull() ?: throw IOException("车端没有返回目的地")
        val latitude = destination.optDouble("latitude", Double.NaN)
        val longitude = destination.optDouble("longitude", Double.NaN)
        if (!latitude.isFinite() || !longitude.isFinite()) {
            throw IOException("车端返回的坐标无效")
        }
        return Destination(
            latitude = latitude,
            longitude = longitude,
            placeName = destination.optString("place_name").takeIf { it.isNotBlank() },
        )
    }

    /** 车端错误体形如 `{"error": "Invalid destination."}`，抽出来给用户看。 */
    private fun httpErrorMessage(code: Int, body: String): String = when (code) {
        // 老车机固件没有这个路由，直接说清楚，不然用户只看到 404 一头雾水
        404 -> "车机端没有这个接口（HTTP 404），请更新车机上的 carrot"
        else -> "车端拒绝（HTTP $code）${errorMessageOf(body)}".trim()
    }

    private fun errorMessageOf(body: String): String {
        if (body.isBlank() || body.length > MAX_ERROR_BYTES) return ""
        val message = runCatching { JSONObject(body).optString("error") }.getOrNull()
        return if (message.isNullOrBlank()) "" else message
    }

    private companion object {
        // 车端只做参数落盘，不等算路，所以响应很快；超时留足弱网余量即可。
        val defaultClient = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
