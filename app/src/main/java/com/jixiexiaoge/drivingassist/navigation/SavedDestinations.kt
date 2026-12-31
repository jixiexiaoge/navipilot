package com.jixiexiaoge.drivingassist.navigation

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一个被保存的常用地点。
 *
 * 坐标一律 **WGS-84**（和 `CarrotManFields.goalPosX/goalPosY` 同坐标系），
 * 因为来源就是高德广播里已经转好的那对值：
 * 发给车机（7000 `/api/navigation/destination`）时 Mapbox 要 WGS-84，直接用。
 */
data class SavedPlace(
    /** 稳定标识：`home` / `company` / `custom:<用户起的名字>`。同 key 视为同一位置。 */
    val key: String,
    /** 显示名（目的地原名，用户保存时可改）。 */
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val updatedAtMs: Long,
)

/**
 * 常用地点仓库（10.4.0）。
 *
 * 九宫格 6 号格长按保存当前目的地。腾讯车机版暂不使用这些坐标发起导航。
 *
 * 存储选 SharedPreferences + JSON 而不是 Room：数据量最多几条，
 * 读一次就在 UI 线程返回，上数据库属于给几 KB 数据装一套 SQLite。
 *
 * **同类位置覆盖写**：`key` 相同即替换（连 `updatedAtMs` 一起刷新），
 * 这样「重新存一次家」不会攒出两条家，也不会因为先后顺序不同而哪个生效说不清。
 */
object SavedDestinations {
    private const val TAG = "SavedDestinations"
    private const val PREFS = "saved_destinations"
    private const val KEY_LIST = "places_v1"

    const val KEY_HOME = "home"
    const val KEY_COMPANY = "company"
    /** 自定义地点的 key 前缀，后面接用户输入的名字。 */
    const val KEY_CUSTOM_PREFIX = "custom:"

    /** 全量读取；解析失败的条目直接跳过，不让一条脏数据把整份列表带崩。 */
    fun load(context: Context): List<SavedPlace> {
        val raw = runCatching {
            prefs(context).getString(KEY_LIST, null)
        }.getOrNull() ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrElse { error ->
            Log.w(TAG, "读取常用地点失败，按空处理: ${error.message}")
            return emptyList()
        }
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val key = item.optString("key").takeIf { it.isNotBlank() } ?: continue
                val lat = item.optDouble("lat", Double.NaN)
                val lon = item.optDouble("lon", Double.NaN)
                if (!NaviPositionSample.validCoordinates(lat, lon)) continue
                add(
                    SavedPlace(
                        key = key,
                        label = item.optString("label").ifBlank { key },
                        latitude = lat,
                        longitude = lon,
                        updatedAtMs = item.optLong("updatedAt", 0L),
                    )
                )
            }
        }
    }

    fun get(context: Context, key: String): SavedPlace? =
        load(context).firstOrNull { it.key == key }

    /**
     * 从已保存地点里挑一个「6 号格点按就直接发」的目标：**家优先，否则第一条**。
     *
     * 返回 `null` 表示一条都没存 —— 调用方应退回「发送当前广播目的地」，不让这一格变哑。
     *
     * 为什么专门抽成纯函数：这段选取原先写死在九宫格的 `onClick` 里，形式是
     * `firstOrNull { 家 } ?: saved.first()`。`saved` 为空时 `first()` 直接抛
     * `NoSuchElementException: List is empty`，而它**排在 `saved.isEmpty()` 判断之前**，
     * 于是新装设备（`saved` 恒为空）一点 6 号格就闪退。
     * Compose 的 `onClick` 只有仪器测试才跑得到，回归太贵；抽成纯函数后
     * JVM 单测能直接把「空列表不崩」钉死（见 `SavedDestinationsTest`）。
     */
    fun pickForQuickSend(saved: List<SavedPlace>): SavedPlace? =
        saved.firstOrNull { it.key == KEY_HOME } ?: saved.firstOrNull()

    /**
     * 保存 / 覆盖。返回 `true` 表示覆盖了已有同 key 记录。
     *
     * 覆盖而不是拒绝：用户重新存一次「家」通常就是搬家了，
     * 这时最合理的行为是就地更新，而不是提示「已存在，请先删除」。
     */
    fun save(context: Context, place: SavedPlace): Boolean {
        val current = load(context).toMutableList()
        val existingIndex = current.indexOfFirst { it.key == place.key }
        val replaced = existingIndex >= 0
        if (replaced) current[existingIndex] = place else current.add(place)
        val array = JSONArray()
        current.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("key", item.key)
                    put("label", item.label)
                    put("lat", item.latitude)
                    put("lon", item.longitude)
                    put("updatedAt", item.updatedAtMs)
                }
            )
        }
        runCatching {
            prefs(context).edit().putString(KEY_LIST, array.toString()).apply()
        }.onFailure { Log.w(TAG, "保存常用地点失败: ${it.message}") }
        Log.i(TAG, "已${if (replaced) "更新" else "新增"}常用地点: ${place.key} → ${place.label}")
        return replaced
    }

    fun remove(context: Context, key: String) {
        val rest = load(context).filterNot { it.key == key }
        val array = JSONArray()
        rest.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("key", item.key)
                    put("label", item.label)
                    put("lat", item.latitude)
                    put("lon", item.longitude)
                    put("updatedAt", item.updatedAtMs)
                }
            )
        }
        runCatching {
            prefs(context).edit().putString(KEY_LIST, array.toString()).apply()
        }.onFailure { Log.w(TAG, "删除常用地点失败: ${it.message}") }
    }

    /** 自定义地点的 key 由名字派生：同名即覆盖，避免攒出一堆同名条目。 */
    fun customKey(name: String): String = KEY_CUSTOM_PREFIX + name.trim()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
