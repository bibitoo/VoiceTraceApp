package cn.jetool.jetdesk.discovery

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 社区账号信息（与桌面 `CommunityUser` 同字段）。
 *
 * 桌面登录和 App 登录必须是**同一个账号**，否则服务端按 token 取到的 `userId`
 * 对不上，App 查不到任何记录——这是文档里点名的「第一号问题」（§5.0）。
 */
data class JetDeskUser(
    val id: String? = null,
    val loginName: String? = null,
    val name: String? = null,
    val avatar: String? = null,
    val superAdmin: Boolean = false,
    val roles: List<String> = emptyList(),
) {
    /** 界面上优先显示昵称，其次登录名。 */
    val displayName: String
        get() = name?.takeIf { it.isNotBlank() } ?: loginName ?: id ?: "捷兔用户"
}

/**
 * 登录会话。**token 只留在本机**，不出现在任何日志、诊断信息或上报体里。
 */
data class JetDeskSession(
    /** 社区地址，换社区后旧 token 自然失效。 */
    val baseUrl: String,
    val token: String,
    val user: JetDeskUser = JetDeskUser(),
    val loginAtEpochMs: Long = System.currentTimeMillis(),
) {
    /**
     * JWT 的 `exp` 换算成毫秒时间戳；解不出来返回 null。
     *
     * 社区 JWT 有效期 5 天且**没有 refresh 接口**（见 `app-login.md §7`），
     * 所以只能靠 `exp` 预判过期，过期后引导用户重新登录。
     */
    val expiresAtEpochMs: Long? get() = jwtExpiresAtMs(token)

    /** 是否已过期。解析不出 `exp` 时返回 false——那种情况交给服务端 401 判定。 */
    val isExpired: Boolean get() = isExpiredAt(System.currentTimeMillis())

    fun isExpiredAt(nowMs: Long): Boolean {
        val exp = expiresAtEpochMs ?: return false
        return nowMs >= exp
    }

    fun toJson(): String = JSONObject().apply {
        put("baseUrl", baseUrl)
        put("token", token)
        put("loginAtEpochMs", loginAtEpochMs)
        put("user", JSONObject().apply {
            put("id", user.id ?: "")
            put("loginName", user.loginName ?: "")
            put("name", user.name ?: "")
            put("avatar", user.avatar ?: "")
            put("superAdmin", user.superAdmin)
            put("roles", org.json.JSONArray(user.roles))
        })
    }.toString()

    companion object {
        fun fromJson(raw: String?): JetDeskSession? {
            val root = Json.parseObject(raw) ?: return null
            val token = root.str("token") ?: return null
            val userJson = root.obj("user")
            val user = if (userJson == null) {
                JetDeskUser()
            } else {
                JetDeskUser(
                    id = userJson.str("id"),
                    loginName = userJson.str("loginName"),
                    name = userJson.str("name"),
                    avatar = userJson.str("avatar"),
                    superAdmin = userJson.bool("superAdmin"),
                    roles = userJson.stringList("roles"),
                )
            }
            return JetDeskSession(
                baseUrl = root.str("baseUrl") ?: JetDeskConfig.DEFAULT_COMMUNITY_BASE_URL,
                token = token,
                user = user,
                loginAtEpochMs = root.longOrNull("loginAtEpochMs") ?: 0L,
            )
        }
    }
}

/**
 * 会话存储。默认实现是 [SharedPreferencesSessionStore]（**明文**，与桌面端处理方式一致）。
 *
 * 需要加密时实现这个接口即可，例如用 `EncryptedSharedPreferences` 或 Keystore 自己封一层：
 *
 * ```kotlin
 * JetDeskDiscovery.builder(context, "songgen-apk")
 *     .sessionStore(MyEncryptedStore(context))
 *     .build()
 * ```
 */
interface SessionStore {
    fun load(): JetDeskSession?
    fun save(session: JetDeskSession)
    fun clear()
}

/** 只存内存，进程结束即失（适合「不想持久化 token」的 App）。 */
class MemorySessionStore(initial: JetDeskSession? = null) : SessionStore {
    @Volatile
    private var session: JetDeskSession? = initial

    override fun load(): JetDeskSession? = session

    override fun save(session: JetDeskSession) {
        this.session = session
    }

    override fun clear() {
        session = null
    }
}

/**
 * 默认会话存储。
 *
 * 一个 App 一个包名，`SharedPreferences` 天然按应用隔离，所以多个 App 复用本组件
 * 不会互相看到对方的登录态。想一个 App 内区分多账号时，传不同的 [prefsName]。
 *
 * **明文**：token 是社区签发的短期凭据，处理方式与桌面端一致；
 * 日志、`diagnostics()`、发现请求体里都不会带上它。
 */
class SharedPreferencesSessionStore(
    context: Context,
    prefsName: String = DEFAULT_PREFS_NAME,
) : SessionStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun load(): JetDeskSession? = JetDeskSession.fromJson(prefs.getString(KEY_SESSION, null))

    override fun save(session: JetDeskSession) {
        prefs.edit().putString(KEY_SESSION, session.toJson()).apply()
    }

    override fun clear() {
        prefs.edit().remove(KEY_SESSION).apply()
    }

    companion object {
        const val DEFAULT_PREFS_NAME: String = "jetdesk_discovery"
        private const val KEY_SESSION = "session"
    }
}

// ───────────────────────────── JWT 过期解析

/**
 * 从 JWT 里读 `exp`（秒）并换算成毫秒。只做 base64url 解码 + JSON 取值，**不验签**。
 *
 * 为什么手写 base64url：`java.util.Base64` 要求 API 26，而本组件 minSdk 是 21；
 * `android.util.Base64` 在单元测试里拿不到实现，会返回默认值。
 */
internal fun jwtExpiresAtMs(token: String): Long? {
    val parts = token.split('.')
    if (parts.size < 2) return null
    val payload = base64UrlDecode(parts[1]) ?: return null
    return try {
        val obj = JSONObject(String(payload, Charsets.UTF_8))
        if (!obj.has("exp")) return null
        val exp = obj.optLong("exp", 0L)
        if (exp <= 0L) null else exp * 1000L
    } catch (_: Exception) {
        null
    }
}

/** 最小 base64url 解码（RFC 4648 §5），允许缺少 `=` 填充。 */
internal fun base64UrlDecode(input: String): ByteArray? {
    val s = input.trim().replace('-', '+').replace('_', '/')
    if (s.isEmpty()) return null
    val out = java.io.ByteArrayOutputStream(s.length * 3 / 4 + 3)
    var buffer = 0
    var bits = 0
    for (ch in s) {
        if (ch == '=') break
        val value = when (ch) {
            in 'A'..'Z' -> ch - 'A'
            in 'a'..'z' -> ch - 'a' + 26
            in '0'..'9' -> ch - '0' + 52
            '+' -> 62
            '/' -> 63
            else -> return null
        }
        buffer = (buffer shl 6) or value
        bits += 6
        if (bits >= 8) {
            bits -= 8
            out.write((buffer shr bits) and 0xFF)
        }
    }
    return out.toByteArray()
}
