package cn.jetool.jetdesk.discovery

/**
 * 发现状态。App 只要照着 [message] 显示提示，就不会把「明明通着」说成「连不上」。
 *
 * 状态流转（§6.5）：
 * ```
 * Idle → Discovering → Connected / NoBackend / Unreachable / Failed / NotLoggedIn
 *                    ↑                                    │
 *                    └────────── 60 秒轮询 / 回到前台 ──────┘
 * ```
 */
sealed class DiscoveryState {

    /** 给用户看的中文文案；已连接时为 null。 */
    abstract val message: String?

    /** 还没开始（没调 [JetDeskDiscovery.start]）。 */
    data object Idle : DiscoveryState() {
        override val message: String? = null
    }

    /** 正在查询 / 探测。 */
    data object Discovering : DiscoveryState() {
        override val message: String? = null
    }

    /** 没登录，或 token 已失效（此时应引导用户登录）。 */
    data class NotLoggedIn(
        override val message: String = JetDeskMessages.NOT_LOGGED_IN,
    ) : DiscoveryState()

    /**
     * 已连上一个可达后端。
     *
     * [candidates] 是全部可达候选（可能有多个）：只有一个时直接用；
     * 多个时按 §6.6 提示「检测到 N 台电脑在运行，选择要连接的那台」。
     */
    data class Connected(
        val backend: BackendEndpoint,
        val candidates: List<BackendCandidate> = emptyList(),
    ) : DiscoveryState() {
        override val message: String? = null

        /** 是否有多台电脑都在跑同一套后端。 */
        val hasMultipleDevices: Boolean
            get() = candidates.map { it.app.instanceId }.distinct().size > 1
    }

    /** 查到了 0 条：后端没启动（或桌面没登录同一账号）。 */
    data class NoBackend(
        override val message: String,
    ) : DiscoveryState()

    /**
     * 后端可达，但缺**用户级访问密钥**（`X-Access-Key`）。
     *
     * 出现条件（`desktop-container.md §5.4.2`）：社区下发的 `accessKeyEnc` 解不出来，
     * 或容器 `/api/endpoints` 返回 401/403。
     *
     * 使用要求：
     *  - **照常显示这套服务**（置「需要访问密钥」），不要显示成「不可用」，更不要从列表里藏掉；
     *  - 先引导重新登录（换 token 后组件自动重新解密）；仍不行才允许用户手输一次
     *    （[JetDeskDiscovery.submitAccessKey]），不要把输入框做成常规界面；
     *  - [backend] 只是「哪台后端」，业务地址此时不可用（`url()` 返回 null）。
     */
    data class NeedKey(
        val backend: BackendEndpoint,
        val apps: List<RemoteApp> = emptyList(),
        override val message: String = JetDeskMessages.ACCESS_KEY_REQUIRED,
    ) : DiscoveryState()

    /** 有记录但一个地址都不通：多半是手机和电脑不在同一个 WiFi。 */
    data class Unreachable(
        override val message: String,
        val apps: List<RemoteApp> = emptyList(),
    ) : DiscoveryState()

    /** 查询本身失败（社区 5xx / 网络不通），[retryInMs] 是下次自动重试的等待时间。 */
    data class Failed(
        override val message: String,
        val retryInMs: Long? = null,
    ) : DiscoveryState()

    val isConnected: Boolean
        get() = this is Connected

    /** 只差一把访问密钥：服务是活的，别当成「不可用」。 */
    val isAccessKeyRequired: Boolean
        get() = this is NeedKey
}

/** 当前可用的后端；未连接时为 null。 */
val DiscoveryState.backend: BackendEndpoint?
    get() = (this as? DiscoveryState.Connected)?.backend

/**
 * 能拿去展示的后端：`Connected` 与 `NeedKey` 都有。
 *
 * 与 [backend] 的区别：`NeedKey` 时后端确实在跑（探测通过、身份可信），只是缺口令，
 * 列表里要照常显示它；但**不能**拿它的地址发业务请求。
 */
val DiscoveryState.visibleBackend: BackendEndpoint?
    get() = when (this) {
        is DiscoveryState.Connected -> backend
        is DiscoveryState.NeedKey -> backend
        else -> null
    }

/** 统一的提示文案（§6.6）。多 App 复用时文案一致，用户不会以为换了套东西。 */
object JetDeskMessages {

    const val NOT_LOGGED_IN: String = "请先用捷兔社区账号登录（与捷兔桌面同一个账号）"

    /** 「后端未启动：请在捷兔桌面打开「云端音乐生成」」。 */
    fun noBackend(config: JetDeskConfig): String =
        "后端未启动：请在捷兔桌面打开「${config.backendLabel}」"

    /** 内网地址最常见的失败原因就是不在同一个 WiFi，文案必须点出来（§6.3）。 */
    const val UNREACHABLE: String = "找不到后端：请确认手机和电脑连的是同一个 WiFi"

    fun multipleDevices(count: Int): String = "检测到 $count 台电脑在运行，选择要连接的那台"

    const val MODELS_NOT_CONFIGURED: String = "后端还没有配置大模型：请在捷兔桌面「设置 → 大模型」里添加"

    const val MODELS_FAILED: String = "获取模型配置失败，已沿用上次的配置"

    /** 需要重新登录（token 失效）。 */
    const val AUTH_REQUIRED: String = "登录已失效，请重新登录捷兔社区"

    /**
     * 后端需要访问密钥。
     *
     * 文案必须引导「先重新登录」——密钥是登录后从社区自动取回来的，
     * 让用户一上来就手输口令是把内部实现暴露给他。
     */
    const val ACCESS_KEY_REQUIRED: String = "后端需要访问密钥：请重新登录捷兔社区后重试"

    /** 带着密钥仍被拒（用户改过口令）。 */
    const val ACCESS_KEY_INVALID: String = "访问密钥已失效：请重新登录捷兔社区后重试"

    /** 后端版本太旧，没有声明本 App 需要的能力（§6.2）。 */
    fun missingCapability(capability: String): String =
        "该后端版本太旧，缺少「$capability」能力，请在捷兔桌面升级后再试"
}

/** 换取模型配置的结果。 */
data class BackendModels(
    val models: Map<String, ModelConfig>,
    /** true 表示本次后端异常，沿用了上次成功拿到的配置（§6.4：不要清空）。 */
    val fromCache: Boolean = false,
) {
    fun llm(): ModelConfig? = models["llm"]
    fun tts(): ModelConfig? = models["tts"]
    fun stt(): ModelConfig? = models["stt"]
    operator fun get(kind: String): ModelConfig? = models[kind]
}
