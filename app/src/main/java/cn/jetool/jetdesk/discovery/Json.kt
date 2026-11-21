package cn.jetool.jetdesk.discovery

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * `org.json` 的薄封装（除了 [Json] 这个解析入口，其余都是**顶层扩展函数**，
 * 包内直接写 `json.str("name")`）。
 *
 * 用 `org.json`（Android 系统自带）而不是 Gson/Moshi/kotlinx.serialization，
 * 是为了让这个组件**零第三方运行时依赖**——被多个 App 依赖时才不会撞版本。
 *
 * 解析原则：**宽容读、严格用**。字段缺了给默认值，类型不对当作没有，
 * 但绝不「猜」内容——服务端字段名按协议来，不在客户端做兼容性改名。
 * 单条记录坏了只跳过这条，不能让整批发现失败。
 */
internal object Json {

    fun parseObject(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        return try {
            JSONObject(raw)
        } catch (_: JSONException) {
            null
        }
    }

    fun parseArray(raw: String?): JSONArray? {
        if (raw.isNullOrBlank()) return null
        return try {
            JSONArray(raw)
        } catch (_: JSONException) {
            null
        }
    }
}

/** 取字符串；缺失、null、空串都返回 null（空串在协议里没有额外语义）。 */
internal fun JSONObject.str(key: String): String? {
    val value = optString(key, "")
    return value.takeIf { it.isNotEmpty() }
}

internal fun JSONObject.bool(key: String, fallback: Boolean = false): Boolean = optBoolean(key, fallback)

internal fun JSONObject.longOrNull(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    return when (val value = opt(key)) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull()
        else -> null
    }
}

internal fun JSONObject.obj(key: String): JSONObject? {
    if (!has(key) || isNull(key)) return null
    return optJSONObject(key)
}

internal fun JSONObject.array(key: String): JSONArray? {
    if (!has(key) || isNull(key)) return null
    return optJSONArray(key)
}

internal fun JSONObject.stringList(key: String): List<String> {
    val source = array(key) ?: return emptyList()
    val out = ArrayList<String>(source.length())
    for (i in 0 until source.length()) {
        val value = source.optString(i, "")
        if (value.isNotEmpty()) out.add(value)
    }
    return out
}

/** 把 `{"kind": {...}}` 解析成有序 map；值不是对象的键跳过。 */
internal fun JSONObject.objectMap(key: String): Map<String, JSONObject> {
    val container = obj(key) ?: return emptyMap()
    val out = LinkedHashMap<String, JSONObject>()
    val keys = container.keys()
    while (keys.hasNext()) {
        val name = keys.next()
        val value = container.optJSONObject(name) ?: continue
        out[name] = value
    }
    return out
}
