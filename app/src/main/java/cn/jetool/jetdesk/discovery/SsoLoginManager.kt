package cn.jetool.jetdesk.discovery

import java.io.Closeable
import java.net.InetAddress
import java.net.MalformedURLException
import java.net.ServerSocket
import java.net.URL
import java.security.SecureRandom
import java.util.Locale

/** 登录失败。[message] 已经是给用户看的中文文案，可直接展示。 */
class JetDeskAuthException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 从社区授权入口问出来的 Casdoor 参数（organization / client_id 不硬编码在 App 里）。 */
internal data class CasdoorAuthorization(
    val organization: String,
    val clientId: String,
    val ssoBaseUrl: String,
)

/**
 * 用**捷兔统一账号（sso.jetool.net，Casdoor）**登录捷兔社区。
 *
 * 与桌面端 `community_sso.go` 等价的两条路径：
 *
 * 1. [loginWithPassword] —— 应用内登录，不打开浏览器。
 *    用户名密码只发给 Casdoor（`/api/login`，就是登录页背后调的同一个接口），
 *    拿到 Casdoor 会话 Cookie 后由客户端把 `authorize → 社区回调 → 一次性票据`
 *    这条授权码链路自己走完，最后仍用 exchange 换社区 JWT。
 *    **App 永远不接触 Casdoor 的 client_secret**，也不自己签 JWT。
 *
 * 2. [loginWithBrowser] —— 交给浏览器 / Custom Tabs。
 *    本机起一个回环端口收票据（[LoopbackCallbackServer]），适合有图形验证码、
 *    第三方登录等必须渲染登录页的情况。
 *
 * 两条路径的产物完全一样：一个社区 JWT，存进 [SessionStore]。
 * 之后的发现请求就是普通的 `Authorization: Bearer <token>`。
 *
 * 注意：桌面登录的账号和 App 登录的账号**必须是同一个**，
 * 否则服务端按 token 取到的 `userId` 对不上，查不到任何记录（文档 §5.0）。
 */
class SsoLoginManager internal constructor(
    private val config: JetDeskConfig,
    private val transport: HttpTransport,
    private val api: CommunityApi,
    private val store: SessionStore,
) {

    private val random = SecureRandom()

    /**
     * 登录串行化。
     *
     * 登录流程会 `cookieJar.clear()` 并复用同一个 [HttpTransport]：两次登录并发时
     * 会互相清掉对方的 Casdoor 会话 Cookie，表现为「密码对但登录失败」。
     * 这里用一把可重入锁把「清 Cookie → 换票 → 落盘」整段串起来。
     */
    internal val loginLock = Any()

    fun currentSession(): JetDeskSession? = store.load()

    /**
     * 是否处于有效登录态。
     *
     * 会检查 JWT 的 `exp`（社区 JWT 5 天有效期、没有 refresh 接口）：
     * 已过期的会话直接清掉，避免冷启动时拿死 token 再打一轮 401。
     */
    fun isLoggedIn(): Boolean = synchronized(loginLock) {
        val session = store.load() ?: return@synchronized false
        if (session.token.isEmpty()) return@synchronized false
        if (session.isExpired) {
            JetDeskLog.i("登录已过期（JWT exp 已过），清除本地会话")
            store.clear()
            transport.cookieJar.clear()
            return@synchronized false
        }
        true
    }

    /** 退出登录：只清本地会话。社区侧 token 会自然过期，不影响别的设备。 */
    fun signOut() {
        store.clear()
        transport.cookieJar.clear()
        JetDeskLog.i("已退出登录")
    }

    /**
     * 应用内密码登录（阻塞，**必须在后台线程调用**）。
     *
     * @throws JetDeskAuthException 文案已可直接展示给用户
     */
    fun loginWithPassword(username: String, password: String): JetDeskSession = synchronized(loginLock) {
        val account = username.trim()
        if (account.isEmpty() || password.isEmpty()) {
            throw JetDeskAuthException("请填写捷兔统一账号和密码")
        }

        // 每次登录都从干净的 Cookie 开始：上一次的 Casdoor 会话可能属于别的账号
        transport.cookieJar.clear()
        val authz = requestAuthorization()
        casdoorLogin(authz, account, password)

        val state = newState()
        // 这里不会真的去连这个端口：只是让社区拼出一个合法的回调地址，
        // 我们在重定向链里截住它直接取票据（省掉一次明文回环请求）。
        val port = reserveEphemeralPort()
        val authorizeUrl = buildCommunityAuthorizeUrl(port, state)

        val result = try {
            transport.execute(
                method = "GET",
                url = authorizeUrl,
                followRedirects = true,
                stopAtLoopbackCallback = true,
                timeoutMs = config.httpTimeoutMs,
            )
        } catch (e: TransportException) {
            throw JetDeskAuthException("执行社区统一登录失败：${e.message}", e)
        }

        val callbackUrl = result.finalUrl
        if (!looksLikeLoopbackCallback(callbackUrl)) {
            throw JetDeskAuthException(describeNonCallbackExit(callbackUrl, authz, result.code))
        }
        val query = UrlQuery.parse(callbackUrl.substringAfter('?', ""))
        return finishLogin(
            state = state,
            callbackState = query["state"],
            ticket = query["ticket"],
            error = query["error"],
        )
    }

    /**
     * 启动浏览器登录：返回待打开的地址和等待器。
     *
     * 用法（App 侧）：
     * ```kotlin
     * val flow = discovery.sso.startBrowserLogin()
     * openCustomTab(flow.authorizeUrl)          // 或系统浏览器
     * val session = flow.await()                 // 后台线程；记得 finally { flow.close() }
     * ```
     */
    fun startBrowserLogin(): BrowserLoginSession = synchronized(loginLock) {
        transport.cookieJar.clear()
        // 端口被占等情况在这里就会抛：统一包成可展示的登录失败，而不是裸 BindException
        val server = try {
            LoopbackCallbackServer()
        } catch (e: Exception) {
            throw JetDeskAuthException("无法启动本地登录回调端口：${e.message}", e)
        }
        val state = newState()
        val url = buildCommunityAuthorizeUrl(server.port, state)
        BrowserLoginSession(
            authorizeUrl = url,
            state = state,
            server = server,
            manager = this,
        )
    }

    /** 一站式浏览器登录：打开地址（回调里做），然后等回环回调换 token（阻塞）。 */
    fun loginWithBrowser(
        openUrl: (String) -> Unit,
        timeoutMs: Long = config.browserLoginTimeoutMs,
    ): JetDeskSession {
        val flow = startBrowserLogin()
        try {
            openUrl(flow.authorizeUrl)
            return flow.await(timeoutMs)
        } finally {
            flow.close()
        }
    }

    /**
     * 用一次性票据换 JWT 并落盘。
     *
     * 票据是**单次消费**的（服务端取出即删，见 `app-login.md §5`），
     * 所以兑换失败时不要拿同一个 ticket 重试，要重新走一遍登录。
     * [state] 必须与发起登录时用的一致——服务端允许省略，但省略就放弃了唯一的绑定校验。
     *
     * 只在「外部已有票据」（例如宿主 App 自己接管了浏览器登录）时才直接调它；
     * 正常登录路径请用 [loginWithPassword] / [loginWithBrowser]。
     */
    fun exchangeTicket(ticket: String, state: String): JetDeskSession = synchronized(loginLock) {
        if (ticket.isBlank()) {
            throw JetDeskAuthException("统一账号登录没有拿到票据，请重试")
        }
        val exchanged = try {
            api.exchangeTicket(ticket, state)
        } catch (e: JetDeskApiException) {
            throw JetDeskAuthException(e.message ?: "换取登录令牌失败，请重试", e)
        }
        // 换回来的可能是会话 token；以 `GET /vapi/user/user/info` 的 `data.token`
        // 为准（社区 JWT，5 天有效），后面所有请求都用这一份。换不到就退回原 token。
        val session = runCatching { api.userInfo(exchanged.token) }.getOrDefault(exchanged)
        store.save(session)
        JetDeskLog.i(
            "捷兔统一账号登录成功：${session.user.loginName ?: "?"}（${session.user.displayName}）"
        )
        session
    }

    /**
     * 问社区要授权参数：`GET /oauth2/authorization/casdoor` 会 302 到 Casdoor 的
     * `/login/oauth/authorize`，从 Location 里拿到 organization / client_id / Casdoor 地址。
     *
     * 好处：换环境（测试社区、私有部署）时 App 一行都不用改。
     */
    internal fun requestAuthorization(): CasdoorAuthorization {
        val url = config.communityUrl + "/oauth2/authorization/casdoor"
        val result = try {
            transport.execute(
                method = "GET",
                url = url,
                followRedirects = false,
                timeoutMs = config.httpTimeoutMs,
            )
        } catch (e: TransportException) {
            throw JetDeskAuthException("连接捷兔社区失败：${e.message}", e)
        }

        val location = result.headers["location"]
        if (result.code !in 300..399 || location.isNullOrEmpty()) {
            throw JetDeskAuthException(
                "社区统一登录入口返回 HTTP ${result.code}，请确认社区地址是否正确"
            )
        }
        val parsed = try {
            URL(URL(config.communityUrl), location)
        } catch (e: MalformedURLException) {
            throw JetDeskAuthException("社区统一登录入口没有给出有效的 Casdoor 地址", e)
        }
        val query = UrlQuery.parse(parsed.query)
        val organization = query["organization"]
        val clientId = query["client_id"]
        if (organization.isNullOrEmpty() || clientId.isNullOrEmpty()) {
            throw JetDeskAuthException("社区授权地址缺少 organization / client_id 参数")
        }
        val ssoBase = config.ssoUrlOverride ?: buildOrigin(parsed)
        JetDeskLog.d("统一账号授权入口：Casdoor=$ssoBase organization=$organization")
        return CasdoorAuthorization(organization = organization, clientId = clientId, ssoBaseUrl = ssoBase)
    }

    /** 校验回调参数并换取 token；两条登录路径共用。 */
    internal fun finishLogin(
        state: String,
        callbackState: String?,
        ticket: String?,
        error: String?,
    ): JetDeskSession {
        if (callbackState != state) {
            throw JetDeskAuthException("登录回调校验失败（state 不匹配），请重试")
        }
        if (!error.isNullOrEmpty()) {
            throw JetDeskAuthException(ssoErrorMessage(error))
        }
        if (ticket.isNullOrEmpty()) {
            throw JetDeskAuthException("统一账号登录没有拿到票据，请重试")
        }
        return exchangeTicket(ticket, state)
    }

    private fun casdoorLogin(authz: CasdoorAuthorization, username: String, password: String) {
        val payload = org.json.JSONObject().apply {
            put("application", authz.clientId)
            put("organization", authz.organization)
            put("username", username)
            put("password", password)
            put("autoSignin", true)
            put("type", "login")
        }.toString().toByteArray(Charsets.UTF_8)

        val result = try {
            transport.execute(
                method = "POST",
                url = authz.ssoBaseUrl + "/api/login",
                body = payload,
                contentType = "application/json",
                followRedirects = false,
                timeoutMs = maxOf(config.httpTimeoutMs, 45_000),
            )
        } catch (e: TransportException) {
            throw JetDeskAuthException("连接统一账号服务失败：${e.message}", e)
        }

        val body = Json.parseObject(result.body)
        val status = body?.str("status")
        if (result.code !in 200..299 || status == null || !status.equals("ok", ignoreCase = true)) {
            throw JetDeskAuthException(
                casdoorLoginError(body?.str("code"), body?.str("msg"), result.code)
            )
        }
        JetDeskLog.d("Casdoor 登录成功，开始走社区授权码链路")
    }

    private fun buildCommunityAuthorizeUrl(port: Int, state: String): String =
        config.communityUrl + "/oauth2/sso/client" +
            "?port=" + port +
            "&state=" + UrlQuery.encode(state)

    private fun looksLikeLoopbackCallback(url: String): Boolean {
        return try {
            val parsed = URL(url)
            isLoopbackHost(parsed.host) && (parsed.path ?: "").startsWith("/sso/callback")
        } catch (_: MalformedURLException) {
            false
        }
    }

    /**
     * 没走到回调时的原因分析。最常见的两种：Casdoor 会话没生效（停在登录页）、
     * 社区入口本身返回了 4xx/5xx。
     */
    private fun describeNonCallbackExit(finalUrl: String, authz: CasdoorAuthorization, status: Int): String {
        val path = try {
            URL(finalUrl).path ?: ""
        } catch (_: MalformedURLException) {
            ""
        }
        val host = try {
            URL(finalUrl).host?.lowercase(Locale.US) ?: ""
        } catch (_: MalformedURLException) {
            ""
        }
        val casdoorHost = try {
            URL(authz.ssoBaseUrl).host?.lowercase(Locale.US) ?: ""
        } catch (_: MalformedURLException) {
            ""
        }
        if (host.isNotEmpty() && host == casdoorHost && (path.contains("/login") || path.isEmpty())) {
            return "统一账号登录未生效：Casdoor 没有保持登录状态，请检查账号密码或联系管理员"
        }
        if (status !in 200..399) {
            return "社区统一登录失败：返回 HTTP $status（${finalUrl.withoutQuery()}）"
        }
        return "统一账号登录失败：没有拿到社区回调（最后停留在 ${finalUrl.withoutQuery()}）"
    }

    private fun newState(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    private fun reserveEphemeralPort(): Int = try {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    } catch (e: Exception) {
        throw JetDeskAuthException("无法申请本地登录回调端口：${e.message}", e)
    }

    private fun buildOrigin(url: URL): String {
        val port = url.port
        return if (port > 0 && port != url.defaultPort) {
            "${url.protocol}://${url.host}:$port"
        } else {
            "${url.protocol}://${url.host}"
        }
    }

    /**
     * 服务端回传的错误码 → 给用户看的中文（与桌面端 `ssoErrorMessage` 一致）。
     */
    private fun ssoErrorMessage(code: String): String = when (code.trim()) {
        "noLocalAccount" -> "统一账号登录成功，但捷兔社区没有对应账号，请联系管理员开通"
        "access_denied" -> "已取消登录"
        else -> "统一账号登录失败：$code"
    }

    /** Casdoor `/api/login` 的错误码 → 中文（与桌面端 `casdoorLoginError` 一致）。 */
    private fun casdoorLoginError(code: String?, msg: String?, httpStatus: Int): String {
        when (code?.trim()) {
            "user-not-found" -> return "统一账号不存在，请检查用户名"
            "invalid-password", "password-error", "invalid-user" -> return "统一账号或密码不正确"
            "captcha-required", "invalid-captcha" ->
                return "统一账号登录需要图形验证码，请改用「浏览器登录」重新登录"
        }
        if (!msg.isNullOrBlank()) return "统一账号登录失败：$msg"
        if (!code.isNullOrBlank()) return "统一账号登录失败：$code"
        return "统一账号登录失败（HTTP $httpStatus），请重试"
    }
}

/**
 * 浏览器登录流程句柄：拿着 [authorizeUrl] 去打开浏览器，然后 [await] 等回环回调。
 * 用完必须 [close]（释放本机监听端口）。
 */
class BrowserLoginSession internal constructor(
    /** 要打开的登录地址（`{社区}/oauth2/sso/client?port=..&state=..`）。 */
    val authorizeUrl: String,
    /** 本次登录的 state，回调里会校验。 */
    val state: String,
    private val server: LoopbackCallbackServer,
    private val manager: SsoLoginManager,
) : Closeable {

    /** 本机回调端口（诊断信息用）。 */
    val callbackPort: Int
        get() = server.port

    /**
     * 阻塞等待用户完成登录（**必须在后台线程调用**）。
     *
     * @throws JetDeskAuthException 超时、state 不匹配、社区没账号等
     */
    fun await(timeoutMs: Long = 180_000): JetDeskSession {
        val callback = server.awaitCallback(timeoutMs)
            ?: throw JetDeskAuthException("登录超时：没有完成登录，请重试")
        // 换票与落盘与另一条登录路径互斥，避免并发时互清 Cookie
        return synchronized(manager.loginLock) {
            manager.finishLogin(
                state = state,
                callbackState = callback.state,
                ticket = callback.ticket,
                error = callback.error,
            )
        }
    }

    override fun close() {
        server.close()
    }
}
