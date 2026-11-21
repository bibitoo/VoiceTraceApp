package cn.jetool.jetdesk.discovery

import org.json.JSONObject

/**
 * 容器分级发现的**身份信息**：`GET /api/discover`（免鉴权，只有身份）。
 *
 * 规范（`desktop-container.md §5.4`）要求这个接口**不返回任何地址与口令**，
 * 客户端据此「自动跟随」：看到 `auth_required: true` 就按 [authHeader] 带上访问密钥
 * 去调 [endpointsPath]，**不把接口路径写死在客户端里**。
 */
data class ContainerIdentity(
    val service: String? = null,
    val name: String? = null,
    val version: String? = null,
    /** true = 这个后端要 `X-Access-Key`；缺省按 true 处理（宁可多带一个头，也别白跑一趟）。 */
    val authRequired: Boolean = true,
    /** 取地址与口令的接口路径，默认 `/api/endpoints`。 */
    val endpointsPath: String = JetDeskConfig.DEFAULT_ENDPOINTS_PATH,
    /** 带口令用的请求头名，默认 `X-Access-Key`。 */
    val authHeader: String = JetDeskConfig.DEFAULT_ACCESS_KEY_HEADER,
) {
    companion object {
        fun fromJson(
            json: JSONObject,
            defaultEndpointsPath: String,
            defaultAuthHeader: String,
        ): ContainerIdentity {
            val path = json.str("endpoints_path")
                ?.takeIf { it.startsWith("/") }
                ?: defaultEndpointsPath
            val header = json.str("auth_header")
                ?.takeIf { it.isNotBlank() }
                ?: defaultAuthHeader
            return ContainerIdentity(
                service = json.str("service"),
                name = json.str("name"),
                version = json.str("version"),
                authRequired = json.bool("auth_required", true),
                endpointsPath = path,
                authHeader = header,
            )
        }
    }
}

/**
 * `/api/endpoints` 里的一个**端口事实**（`endpoints[]` 的一项）。
 *
 * `hostPort` 是桌面回告的宿主端口，`portSource` 说明它是谁定的
 * （`desktop-push` / `env JETDESK_PORT_<容器端口>` / `compose`），排障时看这个。
 */
data class ContainerEndpoint(
    val name: String,
    /** `http` / `https` / `rtmp` / `rtmps`。 */
    val protocol: String,
    val containerPort: Int? = null,
    val hostPort: Int? = null,
    /** 需要口令的端点才有，通常是 `key`（拼 `?key=` 给播放器/iframe 用）。 */
    val keyQuery: String? = null,
    val portSource: String? = null,
    /** 完整入口地址（HTTP 类不带 `?key=`）。 */
    val url: String? = null,
    /** 推流地址，**已带好 `?key=<publish_key>`**，只对推流端点有值。 */
    val publishUrl: String? = null,
) {
    val isHttp: Boolean
        get() = protocol.equals("http", true) || protocol.equals("https", true)

    val isPush: Boolean
        get() = protocol.equals("rtmp", true) || protocol.equals("rtmps", true)

    /**
     * 给无头客户端（播放器 / HLS / iframe / ffmpeg）用的地址：把访问密钥拼进 [keyQuery]。
     *
     * 只用于 `?key=` 这一种载体；**不要**把它用于推流——推流口令是另一个值（`publishUrl` 已带好）。
     */
    fun urlWithKey(accessKey: String): String? {
        val raw = url?.takeIf { it.isNotBlank() } ?: return null
        if (accessKey.isEmpty()) return raw
        val queryName = keyQuery?.takeIf { it.isNotBlank() } ?: return raw
        val separator = if ('?' in raw) '&' else '?'
        return raw + separator + queryName + "=" + encodeQueryValue(accessKey)
    }

    companion object {
        fun fromJson(json: JSONObject, fallbackName: String): ContainerEndpoint {
            val publishUrl = json.str("publishUrl")
            val url = json.str("url")
            val protocol = json.str("protocol")
                ?: when {
                    publishUrl != null -> "rtmp"
                    else -> "http"
                }
            return ContainerEndpoint(
                name = json.str("name") ?: fallbackName,
                protocol = protocol.lowercase(),
                containerPort = json.intOrNull("containerPort"),
                hostPort = json.intOrNull("hostPort"),
                keyQuery = json.str("keyQuery"),
                portSource = json.str("portSource"),
                url = url,
                publishUrl = publishUrl,
            )
        }
    }
}

/**
 * `GET /api/endpoints` 的完整结果：端口表 + 推流口令 + 控制台地址。
 *
 * ⚠️ [publishKey] 是**推流口令**，和访问密钥是两个不同的值：
 * 推流只用 [publishUrl]（已带 `?key=`），HTTP 请求只用 `X-Access-Key`。
 * 它只活在内存里，日志与 `toString()` 都不打。
 */
data class ContainerEndpoints(
    val service: String? = null,
    /** 同一趟拿到的身份信息（可能为 null：老后端没有 `/api/discover`）。 */
    val identity: ContainerIdentity? = null,
    val endpoints: List<ContainerEndpoint> = emptyList(),
    /** `rtmp://host:port/live/` 形式的前缀；推流地址仍以 [ContainerEndpoint.publishUrl] 为准。 */
    val rtmpBase: String? = null,
    val rtmpPort: String? = null,
    /** 控制台地址（用浏览器打开的那个页面）。 */
    val ui: String? = null,
    val uiPort: Int? = null,
    /** 推流口令，只在内存里，**永不**进日志，也不要塞进 `access_key` 的位置。 */
    val publishKey: String? = null,
    val autoRecord: Boolean? = null,
    /** 取到的时间（epoch 毫秒），排障看新鲜度。 */
    val fetchedAtMs: Long = System.currentTimeMillis(),
) {

    /** 按端点名取（如 `http` / `rtmp`）。 */
    fun endpoint(name: String): ContainerEndpoint? =
        endpoints.firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** 第一个 HTTP(S) 端点——业务请求应该打它。 */
    fun httpEndpoint(): ContainerEndpoint? = endpoints.firstOrNull { it.isHttp }

    /** 第一个推流端点。 */
    fun pushEndpoint(): ContainerEndpoint? = endpoints.firstOrNull { it.isPush }

    /** 现成的推流地址（`endpoints[].publishUrl` 优先）。 */
    fun publishUrl(): String? =
        endpoints.firstNotNullOfOrNull { it.publishUrl?.takeIf { url -> url.isNotBlank() } }

    /** 数据类默认 `toString()` 会把推流口令打出去，这里改成安全描述。 */
    override fun toString(): String = buildString {
        append("ContainerEndpoints(service=").append(service ?: "-")
        append(", endpoints=").append(endpoints.size)
        if (endpoints.isNotEmpty()) {
            append("[").append(endpoints.joinToString(",") { it.name + ":" + it.protocol }).append("]")
        }
        append(", publishKey=").append(if (publishKey.isNullOrEmpty()) "无" else "有")
        append(")")
    }

    companion object {
        fun fromJson(root: JSONObject, identity: ContainerIdentity?): ContainerEndpoints {
            val rawEndpoints = root.array("endpoints")
            val parsed = ArrayList<ContainerEndpoint>()
            if (rawEndpoints != null) {
                for (i in 0 until rawEndpoints.length()) {
                    val item = rawEndpoints.optJSONObject(i) ?: continue
                    parsed.add(ContainerEndpoint.fromJson(item, "endpoint-${i + 1}"))
                }
            }
            return ContainerEndpoints(
                service = root.str("service") ?: identity?.service,
                identity = identity,
                endpoints = parsed,
                rtmpBase = root.str("rtmp_base"),
                rtmpPort = root.str("rtmp_port"),
                ui = root.str("ui"),
                uiPort = root.intOrNull("ui_port"),
                publishKey = root.str("publish_key"),
                autoRecord = if (root.has("auto_record")) root.bool("auto_record") else null,
            )
        }
    }
}

/** 取正整数端口；缺失 / 非数字 / `<= 0` 都当没有。 */
private fun JSONObject.intOrNull(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    val value = optInt(key, -1)
    return value.takeIf { it > 0 }
}

/**
 * 查询参数值编码：只保留 RFC 3986 的非保留字符，其余按 UTF-8 百分号编码。
 *
 * 不用 `URLEncoder`：它把空格编成 `+`（那是 `application/x-www-form-urlencoded` 的语义），
 * 拼在播放器 / iframe 的地址里会被当成字面加号。
 */
private fun encodeQueryValue(raw: String): String {
    val out = StringBuilder(raw.length + 8)
    for (byte in raw.toByteArray(Charsets.UTF_8)) {
        val value = byte.toInt() and 0xFF
        val ch = value.toChar()
        val safe = (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') ||
            ch == '-' || ch == '.' || ch == '_' || ch == '~'
        if (safe) {
            out.append(ch)
        } else {
            out.append('%').append(HEX_UPPER[value ushr 4]).append(HEX_UPPER[value and 0x0F])
        }
    }
    return out.toString()
}

private val HEX_UPPER = "0123456789ABCDEF".toCharArray()
