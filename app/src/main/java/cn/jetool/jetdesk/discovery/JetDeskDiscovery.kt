package cn.jetool.jetdesk.discovery

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** 触发一次发现的原因（只用于日志与节流判断）。 */
enum class RefreshReason {
    /** 冷启动 / 调了 [JetDeskDiscovery.start]。 */
    START,

    /** 回到前台。 */
    FOREGROUND,

    /** 前台常驻的 60 秒轮询。 */
    POLL,

    /** App 主动调用。 */
    MANUAL,

    /** 业务请求连续失败达到阈值（§6.5）。 */
    BUSINESS_FAILURE,
}

/**
 * 换模型配置失败（后端没配 / 后端异常且没有历史配置）。
 */
class JetDeskModelsException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 应用发现与配置传递的**唯一入口**（App 侧）。
 *
 * ```kotlin
 * val discovery = JetDeskDiscovery.builder(context, "songgen-apk")
 *     .config(JetDeskConfig(applicationId = "songgen-apk", backendDisplayName = "云端音乐生成"))
 *     .build()
 *
 * discovery.addListener(object : JetDeskDiscovery.Listener {
 *     override fun onStateChanged(state: DiscoveryState) {
 *         when (state) {
 *             is DiscoveryState.Connected -> startUsing(state.backend)
 *             else -> showHint(state.message)
 *         }
 *     }
 * })
 *
 * discovery.attach(application)   // 自动处理回到前台/切到后台
 * discovery.start()               // 冷启动查一次，之后前台每 60 秒一次
 * ```
 *
 * 线程模型：
 *  - 网络与探测全在内部后台线程，**不会**阻塞调用方；
 *  - [Listener] 回调在主线程（构造时没有 Looper 的场景直接同步回调，方便写测试）；
 *  - 标注「阻塞」的方法必须自己放到后台线程，或者直接用 `xxxAwait` 的挂起版本。
 */
class JetDeskDiscovery private constructor(
    private val config: JetDeskConfig,
    /** 读同签名共享登录要用（纯逻辑测试传 null）。 */
    private val appContext: Context?,
    private val store: SessionStore,
    private val transport: HttpTransport,
    private val api: CommunityApi,
    private val prober: AddressProber,
    private val modelsClient: BackendModelsClient,
    private val notifier: Notifier,
    private val tokenRefresher: (() -> String?)?,
    private val containerClient: ContainerDiscoveryClient = ContainerDiscoveryClient(transport, config),
) {

    /** 统一账号登录（密码 / 浏览器两条路径）。 */
    val sso: SsoLoginManager = SsoLoginManager(config, transport, api, store)

    private val exec: ScheduledExecutorService = Executors.newScheduledThreadPool(2) { runnable ->
        Thread(runnable, "jetdesk-discovery").apply { isDaemon = true }
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val refreshing = AtomicBoolean(false)

    @Volatile
    private var stateSnapshot: DiscoveryState = DiscoveryState.Idle

    @Volatile
    private var lastBackend: BackendEndpoint? = null

    @Volatile
    private var lastRefreshAtMs: Long = 0L

    @Volatile
    private var foreground: Boolean = false

    @Volatile
    private var started: Boolean = false

    @Volatile
    private var scheduled: ScheduledFuture<*>? = null

    /** 退避阶梯的下标；成功后归零。 */
    private var backoffIndex: Int = 0

    /** 业务请求连续失败次数（§6.5：连续 3 次立刻重查）。 */
    @Volatile
    private var businessFailures: Int = 0

    /** 主动退出后置 false：内存里也不再"补共享登录"，避免在途刷新把刚退掉的会话写回来 */
    @Volatile
    private var sharedLoginAllowed: Boolean = true

    @Volatile
    private var cachedModels: Map<String, ModelConfig> = emptyMap()

    @Volatile
    private var cachedModelsForInstance: String? = null

    /** 访问密钥明文：只在内存，绑定 token 指纹（见 [AccessKeyStore]）。 */
    private val accessKeys = AccessKeyStore()

    /** 当前缓存里的密钥是按哪个 token 指纹解出来的（换 token 要作废重解）。 */
    @Volatile
    private var accessKeyFingerprint: String? = null

    /** 最近一次取到的容器端口表（含推流口令，只放内存）。 */
    @Volatile
    private var cachedContainerEndpoints: ContainerEndpoints? = null

    /** 上面那份端口表属于哪个实例。 */
    @Volatile
    private var containerEndpointsFor: String? = null

    /** 最近一次 `/api/discover` 的身份信息。 */
    @Volatile
    private var cachedContainerIdentity: ContainerIdentity? = null

    private var foregroundTracker: JetDeskForegroundTracker? = null

    /** [attach] 时登记的 Application，用于 [detach] 注销回调（没附过就是 null）。 */
    private var applicationRef: Application? = null

    // ───────────────────────────── 对外状态

    /** 当前状态快照（随时可取，不会阻塞）。 */
    fun state(): DiscoveryState = stateSnapshot

    /** 当前连接的后端；未连接返回 null。 */
    fun backend(): BackendEndpoint? = stateSnapshot.backend

    /**
     * 上一次连上的后端——即使现在「后端未启动」也保留。
     *
     * 文档 §6.5 要求「查到 0 条时保留上次的地址但不使用」：
     * 用户可能只是关了一下后端，等他再打开就能立刻用上，不必等重查。
     * **不要**拿它发请求，业务请求请用 [url]。
     */
    fun lastKnownBackend(): BackendEndpoint? = lastBackend

    /** 当前登录会话（含 token，**不要**打日志或上传）。 */
    fun session(): JetDeskSession? = store.load()

    /**
     * 是否处于有效登录态。
     *
     * 两道判定：
     * 1. 本地会话必须是**社区 JWT**（三段）。旧版本把社区 App 的 Casdoor 会话 token
     *    （五段 JWE）直接当访问凭证存下来，既解不出 `exp` 也换不到模型配置
     *    （服务端回查社区时被 302 挡住），遇到就清掉、重新走共享登录或登录页；
     * 2. 与 [SsoLoginManager.isLoggedIn] 一致：`exp` 已过同样清掉并返回 false，
     *    免得拿死 token 去发现 / 换模型配置（表现是「已登录却一直 401」）。
     */
    fun isLoggedIn(): Boolean {
        val session = store.load() ?: return false
        if (session.token.count { it == '.' } != 2) {
            JetDeskLog.i("本地会话不是社区 JWT（旧版共享登录留下的会话 token），已清除")
            store.clear()
            return false
        }
        return sso.isLoggedIn()
    }

    /** 本实例的 applicationId（登录页要从 Activity 反查实例时用）。 */
    val applicationId: String get() = config.applicationId

    // ───────────────────────────── 同签名共享登录

    /**
     * 读一次社区 App（同签名）的登录态；没有就返回 null。
     *
     * **阻塞调用**（要跨进程查 ContentProvider，通常几毫秒）；UI 线程上不要直接用，
     * 用 [loginWithSharedSession]，或者干脆什么都不做——[start] 会自动尝试。
     */
    fun sharedSession(): JetDeskSession? {
        val context = appContext ?: return null
        val authority = config.sharedSessionAuthority?.trim().orEmpty()
        if (authority.isEmpty()) return null
        return JetDeskSharedSession.readUsable(context, authority)
    }

    /**
     * 尝试用社区 App 的登录态直接登入（异步，回调在主线程，参数是拿到的会话或 null）。
     *
     * 拿到了就写进会话存储、自动开始发现；拿不到回调 null，调用方按「没登录」处理。
     * `jetdesk-login` 界面在打开时就是这么做的。
     */
    fun loginWithSharedSession(callback: ((JetDeskSession?) -> Unit)? = null) {
        sharedLoginAllowed = true
        exec.execute {
            val adopted = adoptSharedSession()
            notifier.post { callback?.invoke(adopted) }
            if (adopted != null) refresh(RefreshReason.START)
        }
    }

    /** 社区 App 是否提供了可用的登录态（阻塞，见 [sharedSession]）。 */
    fun hasSharedSession(): Boolean = sharedSession() != null

    /**
     * 拼业务地址：`discovery.url("/api/songgen")` → `http://192.168.1.23:8200/api/songgen`。
     * 未连接时返回 null（调用方据此提示「后端未启动」，而不是请求一个旧地址）。
     */
    fun url(path: String): String? = stateSnapshot.backend?.url(path)

    /** 最近一次成功换到的完整模型配置（含密钥，只在内存里）。 */
    fun models(): Map<String, ModelConfig> = cachedModels

    // ───────────────────────────── 访问密钥（X-Access-Key）

    /**
     * 当前后端的**用户级访问密钥**明文，登录后自动从社区的 `accessKeyEnc` 解出来
     * （`apk.md §3.1`）。**只放内存**，不落盘、不进日志、不进 `diagnostics()`。
     *
     * 返回 null 的三种情况：后端没设访问口令、桌面版本太旧没上报、解密失败。
     * 前两种直接不带 `X-Access-Key` 调用即可；第三种看 [state] 是不是
     * [DiscoveryState.NeedKey]。
     */
    fun accessKey(): String? {
        val backend = stateSnapshot.backend ?: return null
        return keyFor(backend, currentToken())
    }

    fun hasAccessKey(): Boolean = !accessKey().isNullOrEmpty()

    /**
     * 拿来直接发的请求头：`requestHeaders()` → `X-Access-Key: <解密出的密钥>`。
     *
     * 容器 `/api/` 下的接口只认这一个头（`desktop-container.md §5.0`）；
     * 不要在业务代码里自己拼 `X-API-Key` / `X-JetDesk-Key` / `?key=`。
     *
     * ```kotlin
     * val url = discovery.url("/api/songgen") ?: return
     * val headers = discovery.requestHeaders(mapOf("Content-Type" to "application/json"))
     * ```
     */
    fun requestHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> {
        val headers = LinkedHashMap<String, String>(extra.size + 1)
        headers.putAll(extra)
        val key = accessKey()
        if (!key.isNullOrEmpty()) {
            val exists = headers.keys.any { it.equals(config.accessKeyHeader, ignoreCase = true) }
            if (!exists) headers[config.accessKeyHeader] = key
        }
        return headers
    }

    /**
     * 兜底入口：让用户**手输一次**访问密钥。
     *
     * 正常路径是「登录 → 自动解密」，这里只在前两步（解密、重新登录）都失败时用，
     * 而且不该做成常驻界面（见 `docs/界面规范.md`）。传空串等于忽略。
     */
    fun submitAccessKey(accessKey: String) {
        val key = accessKey.trim()
        if (key.isEmpty()) return
        val backend = stateSnapshot.visibleBackend ?: lastBackend
        val token = currentToken()
        if (backend == null || token.isNullOrEmpty()) {
            JetDeskLog.w("还没有可用的后端/会话，访问密钥先不保存")
            return
        }
        val fingerprint = AccessKeyCrypto.tokenFingerprint(token)
        accessKeyFingerprint = fingerprint
        accessKeys.put(fingerprint, backend.instanceId, key)
        JetDeskLog.i("已手动录入访问密钥（instanceId=${backend.instanceId}）")
        refresh(RefreshReason.MANUAL)
    }

    /** 最近一次取到的容器端口表（`/api/endpoints`）；老后端或没取到为 null。 */
    fun containerEndpoints(): ContainerEndpoints? = cachedContainerEndpoints

    /** 最近一次 `/api/discover` 的身份信息；老后端为 null。 */
    fun containerIdentity(): ContainerIdentity? = cachedContainerIdentity

    /**
     * 重新取一次容器端口表（换端口、改口令后用）。
     *
     * **内部机制，不要做成界面按钮**——每轮轮询本来就会自动取一次。
     */
    fun fetchContainerEndpoints(callback: ((Result<ContainerEndpoints>) -> Unit)? = null) {
        exec.execute {
            val backend = stateSnapshot.visibleBackend ?: lastBackend
            val token = currentToken()
            val outcome = if (backend == null) {
                ContainerDiscoveryClient.Outcome.Failed(JetDeskMessages.noBackend(config))
            } else {
                containerClient.fetch(backend.baseUrl, keyFor(backend, token))
            }
            val result = when (outcome) {
                is ContainerDiscoveryClient.Outcome.Success -> Result.success(outcome.endpoints)
                is ContainerDiscoveryClient.Outcome.NeedKey ->
                    Result.failure(JetDeskModelsException(JetDeskMessages.ACCESS_KEY_REQUIRED))
                is ContainerDiscoveryClient.Outcome.NotSupported ->
                    Result.failure(JetDeskModelsException("这套后端没有分级发现接口（版本较旧）"))
                is ContainerDiscoveryClient.Outcome.Failed ->
                    Result.failure(JetDeskModelsException(outcome.message))
            }
            result.onSuccess { applyContainerEndpoints(backend?.instanceId, it) }
            callback?.let { cb -> notifier.post { cb(result) } }
        }
    }

    private fun currentToken(): String? = store.load()?.token?.takeIf { it.isNotEmpty() }

    private fun keyFor(backend: BackendEndpoint, token: String?): String? {
        if (token.isNullOrEmpty()) return null
        return accessKeys.get(AccessKeyCrypto.tokenFingerprint(token), backend.instanceId)
    }

    /** 缓存端口表；换实例时由调用方先清掉（旧机器的地址与口令不能用在新机器上）。 */
    private fun applyContainerEndpoints(instanceId: String?, endpoints: ContainerEndpoints) {
        cachedContainerEndpoints = endpoints
        containerEndpointsFor = instanceId
        cachedContainerIdentity = endpoints.identity
    }

    // ───────────────────────────── 监听器

    interface Listener {
        /** 状态变化（主线程）。 */
        fun onStateChanged(state: DiscoveryState) {}

        /**
         * 已连接的后端变了（换了地址 / 换了电脑 / 从未连接变为已连接）。
         *
         * 内网 IP 换 WiFi 后会变（§9 已知边界），收到这个回调时 App 应该
         * 丢掉指向旧地址的长连接、重新建立。[backend] 为 null 表示断开。
         */
        fun onBackendChanged(backend: BackendEndpoint?) {}

        /** 换到了新的模型配置（含密钥）。 */
        fun onModelsChanged(models: Map<String, ModelConfig>) {}

        /** 需要重新登录（token 失效，且没有可用的静默续期手段）。 */
        fun onAuthRequired() {}
    }

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    // ───────────────────────────── 生命周期

    /**
     * 开始工作：立刻查一次，之后前台每 [JetDeskConfig.pollIntervalMs] 一次。
     *
     * 默认认为 App 已经在前台（大多数调用都发生在 Activity.onCreate/onStart）。
     * 如果明确在后台初始化，随后调 [onBackground] 即可。
     */
    fun start() {
        if (started) {
            refresh(RefreshReason.START)
            return
        }
        started = true
        foreground = true
        JetDeskLog.i("启动发现：applicationId=${config.applicationId} community=${config.communityUrl}")
        refresh(RefreshReason.START)
    }

    /** 停止自动轮询（退出登录 / 用户主动「断开」时调；进程退出无需调用）。 */
    fun stop() {
        started = false
        scheduled?.cancel(false)
        scheduled = null
        JetDeskLog.i("停止发现")
    }

    /**
     * 回到前台：30 秒内不重复查（§6.5）。超过就直接查一次。
     */
    fun onForeground() {
        foreground = true
        if (!started) return
        val since = System.currentTimeMillis() - lastRefreshAtMs
        if (since >= config.minRefreshIntervalMs) {
            refresh(RefreshReason.FOREGROUND)
        } else {
            scheduled?.cancel(false)
            scheduleNext(config.minRefreshIntervalMs - since)
        }
    }

    /** 切到后台：停止轮询（省电，也避免后台打扰社区）。 */
    fun onBackground() {
        foreground = false
        scheduled?.cancel(false)
        scheduled = null
    }

    /**
     * 绑定 App 的前后台切换（用 `ActivityLifecycleCallbacks` 计数，**不依赖 AndroidX**）。
     *
     * 绑上之后就不用自己调 [onForeground] / [onBackground] 了。
     * 重复调用会先注销上一次的回调，不会叠加计数。
     */
    fun attach(application: Application) {
        detach()
        val tracker = JetDeskForegroundTracker(
            onForeground = { onForeground() },
            onBackground = { onBackground() },
        )
        // 先记账再注册：detach() 必须能凭这份引用把回调摘掉
        applicationRef = application
        application.registerActivityLifecycleCallbacks(tracker)
        foregroundTracker = tracker
    }

    fun detach() {
        val tracker = foregroundTracker ?: return
        foregroundTracker = null
        try {
            applicationRef?.unregisterActivityLifecycleCallbacks(tracker)
        } catch (_: Throwable) {
            // Application 已经没了（测试/进程收尾），忽略
        }
        applicationRef = null
    }

    // ───────────────────────────── 发现

    /**
     * 立即重查（异步，回调在主线程）。[callback] 拿到本次的结果状态。
     *
     * 「回到前台 30 秒内不重复查」只约束自动触发；这里是手动触发，一律真的去查。
     */
    fun refreshNow(callback: ((DiscoveryState) -> Unit)? = null) {
        exec.execute {
            val state = runRefresh(RefreshReason.MANUAL)
            callback?.let { cb -> notifier.post { cb(state) } }
        }
    }

    /** 挂起版本：[refreshNow] 的协程写法（不需要 kotlinx-coroutines）。 */
    suspend fun refreshAwait(): DiscoveryState = suspendCoroutine { continuation ->
        refreshNow { state -> continuation.resume(state) }
    }

    /**
     * 业务请求失败时调一次。连续 [JetDeskConfig.businessFailureThreshold] 次会立刻重查地址集
     * （§6.5：换 WiFi 后内网 IP 会变，这是唯一能自愈的机制）。
     */
    fun reportBusinessFailure() {
        val failures = ++businessFailures
        JetDeskLog.d("业务请求失败 $failures 次")
        if (failures >= config.businessFailureThreshold) {
            businessFailures = 0
            JetDeskLog.i("业务连续失败 $failures 次，立即重查地址集")
            refresh(RefreshReason.BUSINESS_FAILURE)
        }
    }

    /** 业务请求成功时调一次，清零失败计数。 */
    fun reportBusinessSuccess() {
        businessFailures = 0
    }

    // ───────────────────────────── 登录

    /**
     * 应用内密码登录（异步，回调在主线程）。成功后自动查一次后端。
     */
    fun loginWithPassword(
        username: String,
        password: String,
        callback: (Result<JetDeskSession>) -> Unit,
    ) {
        exec.execute {
            val result = runCatching { sso.loginWithPassword(username, password) }
            // 先落状态（onLoggedIn 可能把 started 置真），再回调、再查一次
            result.onSuccess { onLoggedIn(it) }
            notifier.post { callback(result) }
            if (result.isSuccess) refresh(RefreshReason.START)
        }
    }

    /** 挂起版本的应用内密码登录。 */
    suspend fun loginWithPasswordAwait(username: String, password: String): JetDeskSession =
        suspendCoroutine { continuation ->
            loginWithPassword(username, password) { result ->
                result.onSuccess { continuation.resume(it) }
                    .onFailure { continuation.resumeWithException(it) }
            }
        }

    /**
     * 浏览器 / Custom Tabs 登录：先拿 [BrowserLoginSession]，打开它的 `authorizeUrl`，
     * 再在后台线程 `await()`（或直接用 [loginWithBrowserAwait]）。
     *
     * 适用于有图形验证码、第三方登录等必须渲染登录页的情况。
     */
    fun startBrowserLogin(): BrowserLoginSession = sso.startBrowserLogin()

    /** 一站式浏览器登录（阻塞；打开浏览器由 [openUrl] 完成）。 */
    fun loginWithBrowser(openUrl: (String) -> Unit): JetDeskSession {
        val session = sso.loginWithBrowser(openUrl)
        onLoggedIn(session)
        refresh(RefreshReason.START)
        return session
    }

    /** 退出登录：清会话、停轮询、清状态（含内存里的访问密钥与端口表）。 */
    fun logout() {
        sharedLoginAllowed = false
        sso.signOut()
        stop()
        cachedModels = emptyMap()
        cachedModelsForInstance = null
        accessKeys.clear()
        accessKeyFingerprint = null
        cachedContainerEndpoints = null
        cachedContainerIdentity = null
        containerEndpointsFor = null
        lastBackend = null
        lastRefreshAtMs = 0
        publish(DiscoveryState.NotLoggedIn())
        notifier.post { listeners.forEach { it.onBackendChanged(null) } }
    }

    /**
     * 本轮查询前补一次登录态：本地没有（或已过期）、社区 App 有 → 直接采用。
     * 放在后台线程里做，跨进程查询不会卡 UI。
     */
    private fun adoptSharedSessionIfNeeded() {
        if (!sharedLoginAllowed) return
        if (sso.isLoggedIn()) return
        adoptSharedSession()
    }

    /**
     * 采用社区 App 的登录态，并把它**升级成社区 JWT** 再落盘。
     *
     * 共享出来的是社区 App 的 Casdoor 会话 token（五段 JWE，几十分钟就过期），
     * 只能当"换票凭证"；打一次 `GET /vapi/user/user/info` 换到的 `data.token`
     * 才是 5 天有效的访问凭证。换不到（会话已失效）就当作没有共享登录。
     *
     * 阻塞（跨进程查 Provider + 一次网络请求），只在后台线程调用。
     */
    private fun adoptSharedSession(): JetDeskSession? {
        val shared = runCatching { sharedSession() }.getOrNull() ?: return null
        val session = upgradeToCommunityJwt(shared)
        if (session == null) {
            JetDeskLog.i("社区 App 的会话已失效，需要重新登录")
            return null
        }
        store.save(session)
        onLoggedIn(session)
        JetDeskLog.i("已复用社区 App 的登录态：${session.user.displayName}")
        return session
    }

    /**
     * 把会话换成社区 JWT。
     *
     * 换不到时退回原会话——本地能解出 `exp` 且没过期就还能试一次；
     * 解不出 `exp` 的（JWE）只能判为失效，否则会拿死 token 反复 401。
     */
    private fun upgradeToCommunityJwt(shared: JetDeskSession): JetDeskSession? {
        runCatching { api.userInfo(shared.token) }.getOrNull()?.let { return it }
        if (shared.token.count { it == '.' } == 2) {
            return shared.takeIf { !it.isExpired }
        }
        return null
    }

    private fun onLoggedIn(session: JetDeskSession) {
        JetDeskLog.i("已登录：${session.user.displayName}")
        // 换 token 后旧密文解不出新密钥：内存里的明文必须作废、等下一轮重新解
        syncTokenFingerprint(session.token)
        lastRefreshAtMs = 0
        if (!started) {
            started = true
            foreground = true
        }
    }

    /** 保证内存里的访问密钥只对「当前这个 token」有效。 */
    private fun syncTokenFingerprint(token: String) {
        val fingerprint = AccessKeyCrypto.tokenFingerprint(token)
        if (fingerprint == accessKeyFingerprint) return
        if (accessKeyFingerprint != null) {
            JetDeskLog.d("登录态换了，已作废内存里的访问密钥（等待重新解密）")
        }
        accessKeys.clear()
        accessKeyFingerprint = fingerprint
    }

    // ───────────────────────────── 模型配置

    /**
     * 向后端换完整模型配置（异步，回调在主线程）。
     *
     * 失败语义按 §6.4：401 重新登录后重试一次；404 提示去桌面配置；
     * 5xx/超时**沿用上次成功的配置**，不清空。
     */
    fun fetchModels(callback: (Result<BackendModels>) -> Unit) {
        exec.execute {
            val result = runCatching { fetchModelsBlocking() }
            notifier.post { callback(result) }
        }
    }

    /** 挂起版本的 [fetchModels]。 */
    suspend fun fetchModelsAwait(): BackendModels = suspendCoroutine { continuation ->
        fetchModels { result ->
            result.onSuccess { continuation.resume(it) }
                .onFailure { continuation.resumeWithException(it) }
        }
    }

    private fun fetchModelsBlocking(): BackendModels {
        val backend = stateSnapshot.backend ?: run {
            // 只是缺访问密钥时，别把文案说成「后端没启动」
            (stateSnapshot as? DiscoveryState.NeedKey)?.let {
                throw JetDeskModelsException(it.message ?: JetDeskMessages.ACCESS_KEY_REQUIRED)
            }
            throw JetDeskModelsException(JetDeskMessages.noBackend(config))
        }
        val token = store.load()?.token
        var outcome = modelsClient.fetch(backend.baseUrl, token)
        if (outcome is BackendModelsClient.Outcome.Unauthorized) {
            val refreshed = tryRefreshToken()
            if (!refreshed.isNullOrEmpty()) {
                outcome = modelsClient.fetch(backend.baseUrl, refreshed)
            }
        }
        return when (outcome) {
            is BackendModelsClient.Outcome.Success -> {
                cachedModels = outcome.models
                cachedModelsForInstance = backend.instanceId
                notifier.post { listeners.forEach { it.onModelsChanged(outcome.models) } }
                BackendModels(outcome.models)
            }

            BackendModelsClient.Outcome.Unauthorized -> {
                // 后端判 token 无效 = 会话已死，清掉再让上层重新登录
                sso.signOut()
                notifier.post { listeners.forEach { it.onAuthRequired() } }
                if (cachedModels.isEmpty()) {
                    throw JetDeskModelsException(JetDeskMessages.AUTH_REQUIRED)
                }
                BackendModels(cachedModels, fromCache = true)
            }

            BackendModelsClient.Outcome.NotConfigured -> {
                if (cachedModels.isNotEmpty()) {
                    BackendModels(cachedModels, fromCache = true)
                } else {
                    throw JetDeskModelsException(JetDeskMessages.MODELS_NOT_CONFIGURED)
                }
            }

            is BackendModelsClient.Outcome.Failed -> {
                // 后端异常：保留上次成功的配置，不要清空（§6.4）
                if (cachedModels.isNotEmpty()) {
                    BackendModels(cachedModels, fromCache = true)
                } else {
                    throw JetDeskModelsException(outcome.message)
                }
            }
        }
    }

    // ───────────────────────────── 内部：一次完整发现

    private fun refresh(reason: RefreshReason) {
        // 注意：这里**不**要求 started。业务失败触发的重查、手动刷新都应该真的去查；
        // 「是否继续轮询」由 scheduleAfterRefresh 里的 started 判断控制。
        exec.execute { runRefresh(reason) }
    }

    private fun runRefresh(reason: RefreshReason): DiscoveryState {
        // 同一时刻只跑一轮；轮询撞上手动刷新时直接复用当前结果
        if (!refreshing.compareAndSet(false, true)) {
            return stateSnapshot
        }
        try {
            // 没登录时先问一次社区 App：装了就白拿登录态，没装就继续按未登录走
            adoptSharedSessionIfNeeded()
            val state = try {
                doRefresh(reason)
            } catch (e: JetDeskApiException) {
                handleApiFailure(e)
            } catch (e: JetDeskAuthException) {
                val state = DiscoveryState.NotLoggedIn(e.message ?: JetDeskMessages.AUTH_REQUIRED)
                publish(state)
                state
            } catch (e: Throwable) {
                // 兜底：任何意外都变成「可重试的失败」，绝不让后台线程静默死掉
                JetDeskLog.e("发现过程出错：${e.message}", e)
                val state = DiscoveryState.Failed(
                    message = "发现后端失败：${e.message ?: e.javaClass.simpleName}",
                    retryInMs = nextBackoffMs(),
                )
                publish(state)
                state
            }
            scheduleAfterRefresh(state, reason)
            return state
        } finally {
            refreshing.set(false)
        }
    }

    private fun doRefresh(reason: RefreshReason): DiscoveryState {
        // 后台不自动查询（省电、也别打扰社区）。但「手动刷新」和「业务失败自愈」照查不误：
        // 后者本来就是用户正在用 App 却连不上，正是最需要重查地址的时刻。
        val userDriven = reason == RefreshReason.MANUAL ||
            reason == RefreshReason.START ||
            reason == RefreshReason.BUSINESS_FAILURE
        if (!foreground && !userDriven) {
            JetDeskLog.d("后台不自动查询（reason=$reason）")
            return stateSnapshot
        }

        val session = store.load()
        if (session?.token.isNullOrEmpty()) {
            val state = DiscoveryState.NotLoggedIn()
            publish(state)
            return state
        }

        // 先记住本轮开始前的状态：publish(Discovering) 之后就判断不出「上一轮是否可用」了
        val stateBeforeRefresh = stateSnapshot
        publish(DiscoveryState.Discovering)
        JetDeskLog.d("开始发现：reason=$reason applicationId=${config.applicationId}")

        var apps: List<RemoteApp> = emptyList()
        try {
            apps = api.listApps(session!!.token, config.applicationId)
        } catch (e: JetDeskApiException) {
            if (e.unauthorized) {
                val refreshed = tryRefreshToken()
                if (!refreshed.isNullOrEmpty()) {
                    try {
                        apps = api.listApps(refreshed, config.applicationId)
                    } catch (retryError: JetDeskApiException) {
                        return handleApiFailure(retryError)
                    }
                } else {
                    // 续不上就**清掉会话**：只切状态不清 token，会让 isLoggedIn() 继续返回 true，
                    // 冷启动时再拿死 token 打一轮 401（见 app-login.md §7）
                    sso.signOut()
                    val state = DiscoveryState.NotLoggedIn(JetDeskMessages.AUTH_REQUIRED)
                    publish(state)
                    notifier.post { listeners.forEach { it.onAuthRequired() } }
                    return state
                }
            } else {
                return handleApiFailure(e)
            }
        }

        lastRefreshAtMs = System.currentTimeMillis()
        // 社区正常响应了，退避阶梯归零
        backoffIndex = 0

        if (apps.isEmpty()) {
            // 0 条：保留上次地址但不用（§6.5）
            val state = DiscoveryState.NoBackend(JetDeskMessages.noBackend(config))
            publish(state)
            return state
        }

        val candidates = prober.probe(apps)
        if (candidates.isEmpty()) {
            val state = DiscoveryState.Unreachable(JetDeskMessages.UNREACHABLE, apps)
            publish(state)
            return state
        }

        val selected = candidates.first()
        val endpoint = selected.toEndpoint()
        val previous = lastBackend
        val previousState = stateBeforeRefresh
        lastBackend = endpoint

        // 换了后端（或换了电脑）就先丢掉上一台的端口表与口令
        if (containerEndpointsFor != null && containerEndpointsFor != endpoint.instanceId) {
            cachedContainerEndpoints = null
            cachedContainerIdentity = null
            containerEndpointsFor = null
        }

        val state = resolveAfterConnect(selected, endpoint, candidates, apps, session!!.token)
        publish(state)

        val endpointChanged = previous == null ||
            previous.baseUrl != endpoint.baseUrl ||
            previous.instanceId != endpoint.instanceId
        val usabilityChanged = (previousState is DiscoveryState.Connected) != (state is DiscoveryState.Connected)
        if (endpointChanged || usabilityChanged) {
            JetDeskLog.i("后端入口：${endpoint.display()}")
            // NeedKey 时传 null：地址暂时不可用，宿主应该停掉指向它的长连接
            notifier.post { listeners.forEach { it.onBackendChanged(state.backend) } }
            // 换了后端就意味着模型配置要重新换（旧配置可能指向另一台电脑）
            if (state is DiscoveryState.Connected && cachedModelsForInstance != endpoint.instanceId) {
                exec.execute {
                    runCatching { fetchModelsBlocking() }
                        .onFailure { JetDeskLog.d("自动换取模型配置未完成：${it.message}") }
                }
            }
        } else {
            JetDeskLog.d("后端入口未变：${endpoint.display()}")
        }
        return state
    }

    /**
     * 连上之后还差最后一步：拿到**用户级访问密钥**，再用它去容器取端口表。
     *
     * 三种结局：
     *  - 社区下发了 `accessKeyEnc` 却解不出来 → `NeedKey`（不许当「不可用」处理）；
     *  - 容器 `/api/endpoints` 回 401/403（没密钥 / 口令被改过）→ `NeedKey`，并作废旧密钥；
     *  - 老后端没有分级发现、或这一趟读取失败 → 保持 `Connected`（探测地址就是入口）。
     */
    private fun resolveAfterConnect(
        selected: BackendCandidate,
        endpoint: BackendEndpoint,
        candidates: List<BackendCandidate>,
        apps: List<RemoteApp>,
        token: String,
    ): DiscoveryState {
        syncTokenFingerprint(token)
        val app = selected.app
        val accessKey = resolveAccessKey(app, token)

        if (app.accessKeyEnc != null && accessKey == null) {
            // 有密文却解不出：多半是桌面刚改了口令、社区还没更新，或 token 已换
            return DiscoveryState.NeedKey(endpoint, apps, JetDeskMessages.ACCESS_KEY_REQUIRED)
        }

        return when (val outcome = containerClient.fetch(endpoint.baseUrl, accessKey)) {
            is ContainerDiscoveryClient.Outcome.Success -> {
                applyContainerEndpoints(endpoint.instanceId, outcome.endpoints)
                JetDeskLog.d("容器端口表：${outcome.endpoints}")
                DiscoveryState.Connected(endpoint, candidates)
            }

            is ContainerDiscoveryClient.Outcome.NeedKey -> {
                // 拿不到可用口令就别留着旧端口表（旧地址 + 旧口令可能都是别的实例的）
                cachedContainerEndpoints = null
                // 带着密钥仍被拒 = 口令被改过；忘掉旧值，不做无限重试
                if (!accessKey.isNullOrEmpty()) {
                    accessKeys.forget(endpoint.instanceId)
                    JetDeskLog.w("访问密钥被拒（可能用户改了口令），已作废内存里的旧值")
                }
                DiscoveryState.NeedKey(
                    backend = endpoint,
                    apps = apps,
                    message = if (accessKey.isNullOrEmpty()) {
                        JetDeskMessages.ACCESS_KEY_REQUIRED
                    } else {
                        JetDeskMessages.ACCESS_KEY_INVALID
                    },
                )
            }

            is ContainerDiscoveryClient.Outcome.NotSupported -> {
                // 老后端：探测到的地址就用，不因为「没有新接口」把可用后端判成不可用
                DiscoveryState.Connected(endpoint, candidates)
            }

            is ContainerDiscoveryClient.Outcome.Failed -> {
                JetDeskLog.w("取容器端口表失败，沿用探测地址：${outcome.message}")
                DiscoveryState.Connected(endpoint, candidates)
            }
        }
    }

    /**
     * 解出并缓存访问密钥；条目里没有 `accessKeyEnc` 时返回 null（= 这套后端没设口令）。
     */
    private fun resolveAccessKey(app: RemoteApp, token: String): String? {
        val fingerprint = AccessKeyCrypto.tokenFingerprint(token)
        accessKeys.get(fingerprint, app.instanceId)?.let { return it }
        val envelope = app.accessKeyEnc ?: return null
        val key = AccessKeyCrypto.decrypt(envelope, token, app.instanceId)
        if (key == null) {
            JetDeskLog.w("访问密钥解密失败（instanceId=${app.instanceId}），等下次登录重取")
            return null
        }
        accessKeys.put(fingerprint, app.instanceId, key)
        JetDeskLog.d("已解出访问密钥（instanceId=${app.instanceId}）")
        return key
    }

    private fun handleApiFailure(error: JetDeskApiException): DiscoveryState {
        // 续期后仍然 401：会话真的死了，不能只算「一次失败」然后按退避重试
        if (error.unauthorized) {
            sso.signOut()
            val state = DiscoveryState.NotLoggedIn(JetDeskMessages.AUTH_REQUIRED)
            publish(state)
            notifier.post { listeners.forEach { it.onAuthRequired() } }
            return state
        }
        val delay = nextBackoffMs()
        val state = DiscoveryState.Failed(
            message = error.message ?: JetDeskMessages.AUTH_REQUIRED,
            retryInMs = delay,
        )
        publish(state)
        JetDeskLog.w("查询后端列表失败（${delay}ms 后重试）：${error.message}")
        return state
    }

    private fun publish(state: DiscoveryState) {
        if (stateSnapshot == state) return
        stateSnapshot = state
        JetDeskLog.i("状态：${state.describe()}")
        notifier.post { listeners.forEach { it.onStateChanged(state) } }
    }

    private fun scheduleAfterRefresh(state: DiscoveryState, reason: RefreshReason) {
        if (!started) return
        if (state is DiscoveryState.NotLoggedIn) {
            // 没登录就不轮询了，等 App 登录后重新 start/refresh
            return
        }
        val delay = when (state) {
            is DiscoveryState.Failed -> state.retryInMs ?: nextBackoffMs()
            else -> {
                if (!foreground &&
                    reason != RefreshReason.START &&
                    reason != RefreshReason.MANUAL &&
                    reason != RefreshReason.BUSINESS_FAILURE
                ) {
                    return
                }
                config.pollIntervalMs
            }
        }
        scheduleNext(delay)
    }

    private fun scheduleNext(delayMs: Long) {
        if (!started) return
        scheduled?.cancel(false)
        scheduled = exec.schedule(
            { runCatching { runRefresh(RefreshReason.POLL) } },
            delayMs.coerceAtLeast(1),
            TimeUnit.MILLISECONDS,
        )
    }

    private fun nextBackoffMs(): Long {
        val steps = config.backoffStepsMs
        val index = backoffIndex.coerceIn(0, steps.size - 1)
        val delay = steps[index].coerceAtMost(config.backoffMaxMs)
        if (backoffIndex < steps.size - 1) backoffIndex++
        return delay
    }

    private fun tryRefreshToken(): String? {
        val refresher = tokenRefresher ?: return null
        return try {
            refresher()
        } catch (e: Throwable) {
            JetDeskLog.w("刷新登录状态失败：${e.message}")
            null
        }
    }

    // ───────────────────────────── 诊断

    /**
     * 一行行的人类可读快照，用于「用户反馈连不上」时的排查。
     *
     * **绝不包含 token / apiKey**：只显示「已登录」和「含密钥」这类布尔信息。
     */
    fun diagnostics(): String {
        val session = store.load()
        val state = stateSnapshot
        return buildString {
            appendLine(
                "jetdesk-discovery ${JetDeskDiscoveryInfo.VERSION}" +
                    " (${JetDeskDiscoveryInfo.PROTOCOL}, ${JetDeskDiscoveryInfo.CONTAINER_PROTOCOL})"
            )
            appendLine("applicationId: ${config.applicationId}")
            appendLine("community: ${config.communityUrl}")
            appendLine("state: ${state.describe()}")
            appendLine(
                "session: " + if (session == null) {
                    "未登录"
                } else {
                    "已登录 ${session.user.loginName ?: session.user.id ?: "?"}（${session.user.displayName}）"
                }
            )
            appendLine("backend: ${state.backend?.display() ?: "无"}")
            appendLine("lastBackend: ${lastBackend?.display() ?: "无"}")
            val candidates = (state as? DiscoveryState.Connected)?.candidates.orEmpty()
            appendLine("candidates: ${candidates.size}")
            candidates.forEach { candidate ->
                appendLine(
                    "  - ${candidate.baseUrl} [${candidate.scope}] HTTP ${candidate.httpStatus}" +
                        " instance=${candidate.app.instanceId}"
                )
            }
            val models = cachedModels
            appendLine(
                "models: " + if (models.isEmpty()) {
                    "未换取"
                } else {
                    models.values.joinToString("、") { it.safeDescription }
                }
            )
            // 只报「有没有」，绝不打印访问密钥 / 推流口令本身
            val endpoint = state.visibleBackend
            val key = if (endpoint == null) null else keyFor(endpoint, session?.token)
            appendLine(
                "accessKey: " + when {
                    !key.isNullOrEmpty() -> "有（instance=${endpoint?.instanceId}）"
                    endpoint?.hasAccessKey == true -> "无（社区下发了密文，但当前解不出来）"
                    else -> "无（后端没设访问口令或桌面版本较旧）"
                }
            )
            val container = cachedContainerEndpoints
            appendLine(
                "container: " + if (container == null) {
                    "未取到端口表（老后端或接口不可用）"
                } else {
                    buildString {
                        append(container.service ?: "?")
                        append("，端点 ${container.endpoints.size} 个")
                        if (container.endpoints.isNotEmpty()) {
                            append("（")
                            append(container.endpoints.joinToString("、") { it.name + ":" + it.protocol })
                            append("）")
                        }
                        append("，推流口令 ").append(if (container.publishKey.isNullOrEmpty()) "无" else "有")
                    }
                }
            )
            appendLine("poll: ${config.pollIntervalMs}ms, probeTimeout: ${config.probeTimeoutMs}ms")
            append("lastRefresh: " + if (lastRefreshAtMs == 0L) "从未" else Rfc3339.formatNow(lastRefreshAtMs))
        }
    }

    // ───────────────────────────── Builder

    class Builder internal constructor(
        private val context: Context,
    ) {
        private var config: JetDeskConfig? = null
        private var store: SessionStore? = null
        private var tokenRefresher: (() -> String?)? = null
        private var initialListeners: List<Listener> = emptyList()

        /** 必填：本 App 的 applicationId（与 jdconfig 里逐字一致）。 */
        fun applicationId(applicationId: String): Builder {
            this.config = JetDeskConfig(applicationId = applicationId)
            return this
        }

        fun config(config: JetDeskConfig): Builder {
            this.config = config
            return this
        }

        fun sessionStore(store: SessionStore): Builder {
            this.store = store
            return this
        }

        /**
         * token 失效时的静默续期钩子（例如用 App 自己保存的刷新凭据换新 token）。
         * 返回 null 表示无法静默续期，组件会回调 [Listener.onAuthRequired]。
         */
        fun tokenRefresher(refresher: () -> String?): Builder {
            this.tokenRefresher = refresher
            return this
        }

        fun listener(listener: Listener): Builder {
            initialListeners = initialListeners + listener
            return this
        }

        fun verboseLogging(enabled: Boolean = true): Builder {
            JetDeskLog.verbose = enabled
            return this
        }

        fun build(): JetDeskDiscovery {
            val cfg = config ?: throw IllegalStateException("必须先调用 applicationId(...) 或 config(...)")
            val sessionStore = store ?: SharedPreferencesSessionStore(context)
            val transport = HttpTransport(userAgent = cfg.userAgent, defaultTimeoutMs = cfg.httpTimeoutMs)
            val api = CommunityApi(cfg, transport)
            val discovery = JetDeskDiscovery(
                config = cfg,
                appContext = context.applicationContext,
                store = sessionStore,
                transport = transport,
                api = api,
                prober = AddressProber(transport, cfg),
                modelsClient = BackendModelsClient(transport, cfg),
                notifier = MainThreadNotifier(),
                tokenRefresher = tokenRefresher,
            )
            // applicationRef 由 attach(application) 登记，这里不预置
            initialListeners.forEach { discovery.addListener(it) }
            return discovery
        }
    }

    companion object {

        /** 建一个新的实例（同一个 App 内通常只需要一个，见 [get]）。 */
        @JvmStatic
        fun builder(context: Context, applicationId: String): Builder =
            Builder(context.applicationContext).applicationId(applicationId)

        /**
         * **App 接入的唯一推荐入口**：只有「自己是谁」和「后端叫什么名字」两个参数，
         * 其余（社区地址、SSO 地址、超时、轮询间隔、探测超时）一律用默认值。
         *
         * ```kotlin
         * val discovery = JetDeskDiscovery.app(this, "songgen-apk", "云端音乐生成")
         * discovery.attach(this)
         * discovery.start()
         * ```
         *
         * 为什么专门提供这个入口：这些默认值都是**开发者配置**，不是运行时开关。
         * 终端用户界面**不应该**出现社区地址、SSO 地址、轮询间隔、探测超时、
         * token 或任何「高级设置」——用户只需要账号密码和一个登录按钮。
         * 需要接测试环境时，仍然可以走 [builder] + [JetDeskConfig]。
         *
         * @param backendDisplayName 只影响提示文案（「请在捷兔桌面打开「云端音乐生成」」），可留空
         */
        @JvmStatic
        @JvmOverloads
        fun app(
            context: Context,
            applicationId: String,
            backendDisplayName: String? = null,
        ): JetDeskDiscovery = builder(context, applicationId)
            .config(
                JetDeskConfig(
                    applicationId = applicationId,
                    backendDisplayName = backendDisplayName,
                )
            )
            .build()
            .also { register(applicationId, it) }

        /**
         * 纯逻辑测试用的构造入口（不走 Context / SharedPreferences）。
         * 生产代码请用 [builder] 或 [get]。
         */
        internal fun createForTest(
            config: JetDeskConfig,
            store: SessionStore,
            tokenRefresher: (() -> String?)? = null,
        ): JetDeskDiscovery {
            val transport = HttpTransport(userAgent = config.userAgent, defaultTimeoutMs = config.httpTimeoutMs)
            val api = CommunityApi(config, transport)
            return JetDeskDiscovery(
                config = config,
                appContext = null,
                store = store,
                transport = transport,
                api = api,
                prober = AddressProber(transport, config),
                modelsClient = BackendModelsClient(transport, config),
                notifier = MainThreadNotifier(),
                tokenRefresher = tokenRefresher,
            )
        }

        private val instances = HashMap<String, JetDeskDiscovery>()

        /** 进程内最后创建的实例：内置登录页在拿不到 applicationId 时用它兜底。 */
        @Volatile
        private var latestInstance: JetDeskDiscovery? = null

        private fun register(applicationId: String, discovery: JetDeskDiscovery) {
            synchronized(instances) {
                instances[applicationId] = discovery
                latestInstance = discovery
            }
        }

        /**
         * 进程内最后创建 / 取用的实例；没有任何实例时为 null。
         *
         * 内置登录页 [JetDeskLoginActivity] 用它找到宿主已经建好的那个实例——
         * 所以宿主只要在 `Application.onCreate` 里调过一次 [app]，登录页就能直接打开。
         */
        @JvmStatic
        fun latest(): JetDeskDiscovery? = latestInstance

        /**
         * 进程内单例，按 `applicationId + SharedPreferences` 区分。
         *
         * 多个 Activity / 前台服务共用同一个发现结果，避免各自轮询、各自探测。
         */
        @JvmStatic
        fun get(context: Context, applicationId: String): JetDeskDiscovery = synchronized(instances) {
            instances.getOrPut(applicationId) {
                builder(context, applicationId).build()
            }.also { latestInstance = it }
        }
    }
}

// ───────────────────────────── 内部工具

/** 回调线程策略：主线程串行；没有 Looper 时同步执行（单元测试友好）。 */
internal interface Notifier {
    fun post(block: () -> Unit)
}

internal class MainThreadNotifier : Notifier {
    private val handler: Handler? = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()

    override fun post(block: () -> Unit) {
        val mainHandler = handler
        if (mainHandler == null || Looper.getMainLooper() == null) {
            block()
        } else if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}

/** 诊断信息里的后端展示。 */
internal fun BackendEndpoint.display(): String =
    "$name${if (deviceName.isNullOrBlank()) "" else "（$deviceName）"} @ $baseUrl [$scope] instance=$instanceId"

/** 状态的可读描述（日志/诊断用，不面向最终用户）。 */
internal fun DiscoveryState.describe(): String = when (this) {
    is DiscoveryState.Idle -> "Idle"
    is DiscoveryState.Discovering -> "Discovering"
    is DiscoveryState.NotLoggedIn -> "NotLoggedIn: $message"
    is DiscoveryState.Connected -> "Connected: ${backend.display()}（候选 ${candidates.size}）"
    is DiscoveryState.NoBackend -> "NoBackend: $message"
    is DiscoveryState.NeedKey -> "NeedKey: ${backend.display()}（$message）"
    is DiscoveryState.Unreachable -> "Unreachable: $message（记录 ${apps.size} 条）"
    is DiscoveryState.Failed -> "Failed: $message（${retryInMs}ms 后重试）"
}
