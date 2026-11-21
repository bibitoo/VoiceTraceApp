package cn.jetool.jetdesk.discovery

import org.json.JSONObject

/**
 * 社区返回的一条「在线后端实例」记录（§5.4 响应里的一个元素）。
 *
 * 字段与 `docs/应用发现与配置传递.md` §3 的上报体一一对应，
 * **字段名不要改**——服务端就是按这份契约存的。
 */
data class RemoteApp(
    /** 服务端存储主键 `deviceId:serviceId`。只用于去重和日志，**不要解析**（§6.2）。 */
    val instanceId: String,
    /** 这套后端服务的所有 App 标识（可能包含自己）。 */
    val applicationIds: List<String>,
    /** 给人看的名字，如「云端音乐生成」。 */
    val name: String,
    /** 候选入口地址，数组不是单值（一台电脑可能有多张网卡）。 */
    val addresses: List<RemoteAddress>,
    /** 探活路径，可能为空——为空时退化成打 `/`（§6.2）。 */
    val healthPath: String? = null,
    /** 后端声明的能力（如 `hasTts`）；缺自己要的能力说明后端版本太旧。 */
    val capabilities: List<String> = emptyList(),
    /** 只要 `hasKey` 和 `baseUrls`；**密钥拿不到**，要按 §6.4 向后端换。 */
    val models: Map<String, RemoteModel> = emptyMap(),
    /** 来源电脑，多台候选时用来区分「哪台电脑」。 */
    val device: RemoteDevice? = null,
    val version: String? = null,
    /** 原始字符串，原样保留，便于诊断信息里展示。 */
    val updatedAt: String? = null,
    /** 解析后的 epoch 毫秒，排序用；解析失败为 null（按最旧处理）。 */
    val updatedAtEpochMs: Long? = null,
    /**
     * 社区加密下发的**用户级访问密钥**（`apk.md §3.1`）。
     *
     * 明文只在解密后用一次、只放内存（[JetDeskDiscovery.accessKey]）。
     * 为 null 有两种可能：这套后端没设访问口令，或桌面版本太旧没上报——
     * 两种情况都**不要**弹输入框，直接不带 `X-Access-Key` 调用。
     */
    val accessKeyEnc: AccessKeyEnvelope? = null,
) {

    /** 展示名：有设备名时带上，避免两台电脑同名后端分不清。 */
    val displayName: String
        get() {
            val deviceName = device?.name?.trim()
            return if (deviceName.isNullOrEmpty() || deviceName == name) name else "$name（$deviceName）"
        }

    /** 探测与保活都打这个路径；为空时退化成 `/`（§6.2）。 */
    val effectiveHealthPath: String
        get() = healthPath?.trim()?.takeIf { it.isNotEmpty() } ?: "/"

    /** 这套后端是否声明了某种能力。 */
    fun hasCapability(capability: String): Boolean = capabilities.any { it.equals(capability, ignoreCase = true) }

    companion object {

        /**
         * 解析单条记录；缺 `instanceId` 视为坏数据返回 null（调用方跳过继续）。
         * 其余字段缺省都能忍受——地址可能暂时为空，但记录本身仍有意义（用于提示）。
         */
        fun fromJson(json: JSONObject): RemoteApp? {
            val instanceId = json.str("instanceId") ?: return null
            val rawAddresses = json.array("addresses")
            val addresses = ArrayList<RemoteAddress>()
            if (rawAddresses != null) {
                for (i in 0 until rawAddresses.length()) {
                    val item = rawAddresses.optJSONObject(i) ?: continue
                    val url = item.str("url") ?: continue
                    val scope = item.str("scope") ?: JetDeskConfig.SCOPE_LAN
                    addresses.add(RemoteAddress(url = url, scope = scope.lowercase()))
                }
            }
            return RemoteApp(
                instanceId = instanceId,
                applicationIds = json.stringList("applicationIds"),
                name = json.str("name") ?: instanceId,
                addresses = addresses,
                healthPath = json.str("healthPath"),
                capabilities = json.stringList("capabilities"),
                models = json.objectMap("models").mapValues { (kind, value) -> RemoteModel.fromJson(kind, value) },
                device = json.obj("device")?.let(RemoteDevice::fromJson),
                version = json.str("version"),
                updatedAt = json.str("updatedAt"),
                updatedAtEpochMs = Rfc3339.parseEpochMs(json.str("updatedAt")),
                accessKeyEnc = json.obj("accessKeyEnc")?.let(AccessKeyEnvelope::fromJson),
            )
        }
    }
}

/**
 * 社区加密下发的访问密钥信封（`apps?applicationId=` 条目里的 `accessKeyEnc`）。
 *
 * 解密参数**逐字节固定**（`desktop-community.md §5.1` / `apk.md §3.1`）：
 * 密钥 = `SHA-256(登录 token)` 前 16 字节、AES-128-GCM、AAD = `instanceId`、
 * `iv` 12 字节 / `tag` 16 字节 / 一律标准 Base64。实现在 [AccessKeyCrypto]。
 */
data class AccessKeyEnvelope(
    /** 固定 `AES-128-GCM`。 */
    val alg: String,
    /** 固定 `sha256-bearer-v1`；老服务端可能不带。 */
    val kdf: String? = null,
    /** Base64，12 字节。 */
    val iv: String,
    /** Base64 密文。 */
    val ct: String,
    /** Base64，16 字节。 */
    val tag: String,
) {
    /** 只有协议规定的算法才认，别自己扩展。 */
    val supported: Boolean
        get() = alg.equals(AccessKeyCrypto.ALG_AES_128_GCM, ignoreCase = true) &&
            (kdf.isNullOrBlank() || kdf.equals(AccessKeyCrypto.KDF_SHA256_BEARER_V1, ignoreCase = true))

    /** 数据类的默认 `toString()` 会把密文打出去，这里改成安全描述。 */
    override fun toString(): String =
        "AccessKeyEnvelope(alg=$alg, kdf=${kdf ?: "-"}, iv/ct/tag=已隐藏)"

    companion object {
        /** 缺 `iv`/`ct`/`tag` 的直接当作没下发。 */
        fun fromJson(json: JSONObject): AccessKeyEnvelope? {
            val iv = json.str("iv") ?: return null
            val ct = json.str("ct") ?: return null
            val tag = json.str("tag") ?: return null
            return AccessKeyEnvelope(
                alg = json.str("alg") ?: AccessKeyCrypto.ALG_AES_128_GCM,
                kdf = json.str("kdf"),
                iv = iv,
                ct = ct,
                tag = tag,
            )
        }
    }
}

/** 一个候选入口地址。`scope`：`lan` / `public` / `loopback`。 */
data class RemoteAddress(
    val url: String,
    val scope: String,
)

/** 下发给 App 的「有这类能力」信息，**不含密钥**。 */
data class RemoteModel(
    val kind: String,
    /** 候选地址数组：本机回环的模型会被换成各局域网 IP，由 App 探测哪个通。 */
    val baseUrls: List<String> = emptyList(),
    val model: String? = null,
    val source: String? = null,
    val hasKey: Boolean = false,
) {
    companion object {
        fun fromJson(fallbackKind: String, json: JSONObject): RemoteModel {
            // 服务端可能是 baseUrls 数组，也可能只给 baseUrl 单值，两种都认。
            val baseUrls = json.stringList("baseUrls").ifEmpty { listOfNotNull(json.str("baseUrl")) }
            return RemoteModel(
                kind = json.str("kind") ?: fallbackKind,
                baseUrls = baseUrls,
                model = json.str("model"),
                source = json.str("source"),
                hasKey = json.bool("hasKey"),
            )
        }
    }
}

/** 上报来源设备。 */
data class RemoteDevice(
    val id: String? = null,
    val name: String? = null,
    val platform: String? = null,
) {
    companion object {
        fun fromJson(json: JSONObject): RemoteDevice = RemoteDevice(
            id = json.str("id"),
            name = json.str("name"),
            platform = json.str("platform"),
        )
    }
}

/**
 * 探测通过的候选后端（一个 app × 一个地址）。
 *
 * [httpStatus] 是探测拿到的状态码——**任意状态码都算可达**（§6.3），
 * 只有连接超时/拒绝/DNS 失败才算不可达。
 */
data class BackendCandidate(
    val app: RemoteApp,
    val baseUrl: String,
    val scope: String,
    val httpStatus: Int,
) {
    /** 5xx 说明地址通但服务本身有问题，排序时排在 `<500` 之后（§3 healthPath 约定）。 */
    val healthy: Boolean
        get() = httpStatus in 100..499
}

/**
 * 最终选定的后端入口。
 *
 * App 拿到它之后：业务请求拼 [baseUrl]，模型配置走 [fetchModelsPath]（`baseUrl + /jetdesk/models`）。
 */
data class BackendEndpoint(
    val instanceId: String,
    /** 后端名字，如「云端音乐生成」。 */
    val name: String,
    /** 电脑名，多台候选时给用户看。 */
    val deviceName: String? = null,
    /** 选中并探测通过的地址，例如 `http://192.168.1.23:8200`（无末尾斜杠）。 */
    val baseUrl: String,
    val scope: String,
    /** 后端声明的探活路径，已退化成 `/` 兜底。 */
    val healthPath: String,
    val models: Map<String, RemoteModel> = emptyMap(),
    val applicationIds: List<String> = emptyList(),
    val updatedAtEpochMs: Long? = null,
    val version: String? = null,
    /** 社区是否下发了访问密钥密文（`accessKeyEnc`）；true 表示这套后端设了访问口令。 */
    val hasAccessKey: Boolean = false,
) {
    /** 换完整模型配置的完整 URL（§6.4）。 */
    fun modelsUrl(modelsPath: String = "/jetdesk/models"): String =
        baseUrl + (if (modelsPath.startsWith("/")) modelsPath else "/$modelsPath")

    /** 拼业务路径，例如 `backend.url("/api/songgen")`。 */
    fun url(path: String): String = baseUrl + (if (path.startsWith("/")) path else "/$path")
}

/**
 * 后端换回来的**完整**模型配置（含密钥，只在内存里活着）。
 *
 * 与本地推送报文同构：`CloudConfigPayload.models → ModelConfig`（§6.4）。
 */
data class ModelConfig(
    val kind: String,
    val baseUrl: String? = null,
    /** 可能为空：本地 ollama 不需要鉴权，空表示不用带。 */
    val apiKey: String? = null,
    val model: String? = null,
    val source: String? = null,
    val extra: Map<String, String> = emptyMap(),
) {
    /** 日志/诊断里展示时用，绝不输出密钥。 */
    val safeDescription: String
        get() = buildString {
            append(kind)
            if (!model.isNullOrBlank()) append('/').append(model)
            if (!baseUrl.isNullOrBlank()) append(" @ ").append(baseUrl)
            if (!apiKey.isNullOrBlank()) append("（含密钥）")
        }

    companion object {
        fun fromJson(fallbackKind: String, json: JSONObject): ModelConfig {
            val extra = LinkedHashMap<String, String>()
            val known = setOf("kind", "baseUrl", "baseUrls", "apiKey", "model", "source", "extra")
            json.obj("extra")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = obj.optString(key, "")
                    if (value.isNotEmpty()) extra[key] = value
                }
            }
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key in known) continue
                val value = json.optString(key, "")
                if (value.isNotEmpty()) extra[key] = value
            }
            val baseUrl = json.str("baseUrl") ?: json.stringList("baseUrls").firstOrNull()
            return ModelConfig(
                kind = json.str("kind") ?: fallbackKind,
                baseUrl = baseUrl,
                apiKey = json.str("apiKey"),
                model = json.str("model"),
                source = json.str("source"),
                extra = extra,
            )
        }

        /** 解析 `{"models": {kind: {...}}}` 报文。 */
        fun parseAll(root: JSONObject): Map<String, ModelConfig> {
            val container = root.obj("models") ?: root
            val out = LinkedHashMap<String, ModelConfig>()
            val keys = container.keys()
            while (keys.hasNext()) {
                val kind = keys.next()
                val value = container.optJSONObject(kind) ?: continue
                out[kind] = fromJson(kind, value)
            }
            return out
        }
    }
}
