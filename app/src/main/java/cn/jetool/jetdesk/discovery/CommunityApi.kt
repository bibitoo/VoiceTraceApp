package cn.jetool.jetdesk.discovery

/**
 * 社区接口错误。
 *
 * 区分三类，因为 App 的处理方式完全不同（§6.5）：
 *  - [unauthorized]：token 失效 → 重新登录，再重试一次；
 *  - [serverFailure]（5xx）→ 指数退避，别打死社区；
 *  - [transportFailure]：网络层没通 → 同样按退避处理，但文案要说「网络」。
 */
internal class JetDeskApiException(
    val status: Int,
    val apiCode: Int? = null,
    val serverMessage: String? = null,
    message: String,
    val unauthorized: Boolean = false,
    val transportFailure: Boolean = false,
    cause: Throwable? = null,
) : Exception(message, cause) {

    val serverFailure: Boolean
        get() = status in 500..599 || transportFailure
}

/**
 * 捷兔社区接口（只读那几个 App 侧要用的）。
 *
 * 全部按 `docs/应用发现与配置传递.md` §5.0 的要求：
 * `Authorization: Bearer <token>`、`Accept: application/json`、
 * **HTTP 2xx 才算成功**（不看 `success` 字段决定成败，只看状态码，
 * 这样才与桌面客户端的判定一致）。
 */
internal class CommunityApi(
    private val config: JetDeskConfig,
    private val transport: HttpTransport,
) {

    /**
     * `GET /vapi/agent/apps?applicationId=xxx` —— 按 applicationId 查在线后端（§5.4）。
     *
     * 返回按 `updatedAt` 倒序排好的实例数组（服务端已排序，这里再排一次兜底：
     * 万一服务端忘了排序，App 也不至于每次拿到的顺序都不一样）。
     */
    fun listApps(token: String, applicationId: String): List<RemoteApp> {
        val url = config.communityUrl + config.discoveryPath +
            "?applicationId=" + UrlQuery.encode(applicationId)
        val result = execute("GET", url, token)
        val envelope = Json.parseObject(result.body)
            ?: throw JetDeskApiException(
                status = result.code,
                message = "查询后端列表失败：社区返回的内容不是 JSON（HTTP ${result.code}）",
            )
        ensureSuccess(result.code, envelope, action = "查询后端列表")

        val data = envelope.array("data") ?: return emptyList()
        val apps = ArrayList<RemoteApp>(data.length())
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val app = RemoteApp.fromJson(item)
            if (app == null) {
                JetDeskLog.w("跳过一条缺少 instanceId 的记录（第 ${i + 1} 条）")
                continue
            }
            apps.add(app)
        }
        // updatedAt 最新的排前面；解析不出时间的排最后（§5.4 稳定性要求）
        return apps.sortedWith(
            compareByDescending<RemoteApp> { it.updatedAtEpochMs ?: Long.MIN_VALUE }
                .thenBy { it.instanceId }
        )
    }

    /**
     * `POST /oauth2/sso/client/exchange` —— 用一次性票据换社区 JWT。
     *
     * 这里**不带 Authorization**：票据本身就是本次登录的凭证（与桌面端一致）。
     */
    fun exchangeTicket(ticket: String, state: String): JetDeskSession {
        val url = config.communityUrl + "/oauth2/sso/client/exchange"
        val payload = org.json.JSONObject().apply {
            put("ticket", ticket)
            put("state", state)
        }.toString().toByteArray(Charsets.UTF_8)

        val result = try {
            transport.execute(
                method = "POST",
                url = url,
                body = payload,
                contentType = "application/json",
                followRedirects = false,
                timeoutMs = config.httpTimeoutMs,
            )
        } catch (e: TransportException) {
            throw JetDeskApiException(
                status = 0,
                message = "换取登录令牌失败：${e.message}",
                transportFailure = true,
                cause = e,
            )
        }

        val envelope = Json.parseObject(result.body)
        if (result.code !in 200..299) {
            val message = envelope?.str("message")
                ?: "换取登录令牌失败：社区返回 HTTP ${result.code}"
            throw JetDeskApiException(
                status = result.code,
                serverMessage = message,
                message = message,
                unauthorized = result.code == 401 || result.code == 403,
            )
        }
        val user = envelope?.obj("user")
        val token = user?.str("token")
        if (user == null || token.isNullOrEmpty()) {
            throw JetDeskApiException(
                status = result.code,
                message = "换取登录令牌失败：社区没有返回令牌",
            )
        }
        return JetDeskSession(
            baseUrl = config.communityUrl,
            token = token,
            user = JetDeskUser(
                id = user.str("id"),
                loginName = user.str("loginName"),
                name = user.str("name"),
                avatar = user.str("avatar"),
                superAdmin = user.bool("superAdmin"),
                roles = user.stringList("roles"),
            ),
        )
    }

    /**
     * `GET /vapi/user/user/info` —— 用当前会话换**社区 JWT**（真正的访问凭证）。
     *
     * 同签名共享登录拿到的往往只是社区 App 的 Casdoor 会话 token（五段 JWE，
     * 几十分钟就过期），拿它去打 `/jetdesk/models` 只能撑一小会儿；`data.token`
     * 才是社区签发的 JWT（5 天有效）。所以登录成功后一律存这一份。
     */
    fun userInfo(token: String): JetDeskSession {
        val url = config.communityUrl + "/vapi/user/user/info"
        val result = execute("GET", url, token)
        val envelope = Json.parseObject(result.body)
            ?: throw JetDeskApiException(
                status = result.code,
                message = "读取账号信息失败：社区返回的内容不是 JSON（HTTP ${result.code}）",
            )
        ensureSuccess(result.code, envelope, action = "读取账号信息")
        val data = envelope.obj("data")
        val jwt = data?.str("token")
        if (data == null || jwt.isNullOrEmpty()) {
            throw JetDeskApiException(
                status = result.code,
                message = "读取账号信息失败：社区没有返回访问令牌",
            )
        }
        return JetDeskSession(
            baseUrl = config.communityUrl,
            token = jwt,
            user = JetDeskUser(
                id = data.str("id"),
                loginName = data.str("loginName"),
                name = data.str("name"),
                avatar = data.str("avatar"),
                superAdmin = data.bool("superAdmin"),
                roles = data.stringList("roles"),
            ),
        )
    }

    private fun execute(method: String, url: String, token: String?): HttpResult {
        val headers = HashMap<String, String>(2)
        if (!token.isNullOrEmpty()) headers["Authorization"] = "Bearer $token"
        return try {
            transport.execute(
                method = method,
                url = url,
                headers = headers,
                followRedirects = false,
                timeoutMs = config.httpTimeoutMs,
            )
        } catch (e: TransportException) {
            throw JetDeskApiException(
                status = 0,
                message = "连接捷兔社区失败：${e.message}",
                transportFailure = true,
                cause = e,
            )
        }
    }

    /**
     * 成功判定：**HTTP 2xx**。文档 §5.0 明确写了桌面客户端只看状态码，
     * 所以这里也以状态码为准；`success:false` 只是用来取更好的错误文案。
     */
    private fun ensureSuccess(status: Int, envelope: org.json.JSONObject, action: String) {
        val message = envelope.str("message")
        val successFlag = if (envelope.has("success")) envelope.optBoolean("success", true) else true
        val unauthorized = status == 401 || status == 403
        if (status !in 200..299 || !successFlag) {
            throw JetDeskApiException(
                status = status,
                apiCode = envelope.optInt("code", 0),
                serverMessage = message,
                message = when {
                    unauthorized -> "登录已失效，请重新登录捷兔社区"
                    !message.isNullOrBlank() -> "${action}失败：$message"
                    else -> "${action}失败：社区返回 HTTP $status"
                },
                unauthorized = unauthorized,
            )
        }
    }
}
