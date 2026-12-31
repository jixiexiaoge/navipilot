package com.jixiexiaoge.drivingassist

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Carrot HTTP参数客户端
 * 通过carrot_server.py的REST API (port 7000) 读写comma3设备参数
 * 替代ZMQ方式，延迟更低（毫秒级 vs 秒级）
 *
 * API端点:
 * - POST /api/param_set  body: {"name":"ExperimentalMode","value":1}
 * - GET  /api/params_bulk?names=ExperimentalMode
 */
class CarrotParamClient(
    private val deviceIP: String
) {
    companion object {
        private const val TAG = "CarrotParamClient"
        private const val PORT = 7000
        private const val TIMEOUT_MS = 3000L

        /**
         * 允许写入的参数名白名单（2026-11-06）。
         *
         * 车端 `/api/param_set`（`server/features/params.py`）对**未知 key 是盲写**：
         * 查不到 schema 就不做类型/范围夹取，直接把值落进 Params。
         * 也就是说拼错一个字母不会报错，只会安静地在车端写一条垃圾键，
         * 之后既没人读、也难排查。这里在客户端先挡一道。
         *
         * 新增参数时必须同步加进这个集合，否则会拿到明确的 failure 而不是静默成功。
         */
        internal val WRITABLE_PARAMS = setOf(
            // 实验性纵向 / 横向
            "ExperimentalMode", "AlwaysLateral", "SpeedFromPCM", "ShareData",
            // 自动转向 / 单位 / 语言 / 调试面板
            "AutoTurnControl", "AutoTurnControlSpeedTurn", "IsMetric",
            "LanguageSetting", "ShowDebugUI", "ShowDateTime",
            // 车机 cluster 屏幕模式（0..7）
            "ClusterHudScreenMode",
        )
    }

    private val baseUrl = "http://$deviceIP:$PORT"

    private val client = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    /**
     * 设置参数值。
     *
     * 只接受 [WRITABLE_PARAMS] 里登记过的名字——车端对未知 key 是盲写，不挡就会写出垃圾参数。
     */
    suspend fun setParam(name: String, value: Any, source: String = "android_app"): Result<Boolean> = withContext(Dispatchers.IO) {
        if (name !in WRITABLE_PARAMS) {
            Log.w(TAG, "⛔ 拒绝写入未登记的参数: $name")
            return@withContext Result.failure(IllegalArgumentException("未登记的参数名: $name"))
        }
        try {
            val json = JSONObject().apply {
                put("name", name)
                put("value", value)
                // 车端会把来源写进哈希链变更历史（/api/param_changes 可按 source 过滤）。
                // 不传就是 "web_ui"，App 改的和网页改的就分不清了。
                put("source", source)
            }
            val body = json.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("$baseUrl/api/param_set")
                .post(body)
                .build()

            val response = client.newCall(request).execute()
            val responseBody = response.body?.string() ?: ""

            if (response.isSuccessful) {
                val resp = JSONObject(responseBody)
                if (resp.optBoolean("ok", false)) {
                    Log.i(TAG, "✅ 参数设置成功: $name=$value")
                    Result.success(true)
                } else {
                    val error = resp.optString("error", "未知错误")
                    Log.e(TAG, "❌ 参数设置失败: $error")
                    Result.failure(Exception(error))
                }
            } else {
                Log.e(TAG, "❌ HTTP错误: ${response.code} $responseBody")
                Result.failure(Exception("HTTP ${response.code}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ 参数设置异常: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * 批量读取参数值
     */
    suspend fun getParams(vararg names: String): Result<Map<String, Any>> = withContext(Dispatchers.IO) {
        try {
            val namesStr = names.joinToString(",")
            val request = Request.Builder()
                .url("$baseUrl/api/params_bulk?names=$namesStr")
                .get()
                .build()

            val response = client.newCall(request).execute()
            val responseBody = response.body?.string() ?: ""

            if (response.isSuccessful) {
                val resp = JSONObject(responseBody)
                if (resp.optBoolean("ok", false)) {
                    val values = resp.getJSONObject("values")
                    val result = mutableMapOf<String, Any>()
                    for (key in values.keys()) {
                        result[key] = values.get(key)
                    }
                    Result.success(result)
                } else {
                    Result.failure(Exception(resp.optString("error", "未知错误")))
                }
            } else {
                Result.failure(Exception("HTTP ${response.code}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ 参数读取异常: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * 读取单个参数的当前值（读不到返回 null）。
     *
     * 9.4.0 的「提案制」要用它：确认卡上得写清「现在是几 → 改成几」，
     * 光说「改成 3」用户没法判断这是不是他想要的那一档。
     */
    suspend fun getParam(name: String): Any? =
        getParams(name).getOrNull()?.get(name)

    /**
     * 设置横向控制开关（AlwaysLateral 0/1）
     */
    suspend fun setAlwaysLateral(enabled: Boolean): Result<Boolean> {
        return setParam("AlwaysLateral", if (enabled) 1 else 0)
    }

    fun getDeviceIP(): String = deviceIP
}
