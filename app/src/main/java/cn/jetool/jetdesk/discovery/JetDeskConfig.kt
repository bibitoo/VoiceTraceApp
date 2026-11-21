package cn.jetool.jetdesk.discovery

/**
 * 组件配置。**每个 App 一份**，唯一必须自己填的是 [applicationId]。
 *
 * `applicationId` 由 App 方定，写死在 APK 里，同时由后端包作者写进
 * `jdconfig.applicationIds`，两边**逐字一致**（大小写、连字符都算）。
 * 它是公开标识不是密钥：拿到它只能查到「在线实例的地址」，查不到任何人的凭据。
 *
 * ⚠️ **这里所有字段都是「开发者配置」，不是运行时开关。**
 * 终端用户界面不应该出现本类的任何一个字段——不提供社区地址输入框、
 * 不提供 SSO 地址输入框、不暴露轮询间隔 / 探测超时 / 退避阶梯，
 * 也不允许让用户手工粘贴 token。用户只需要账号密码（或浏览器登录按钮）。
 * 换测试环境时由开发者在代码里改，或走 [JetDeskDiscovery.builder] 传入。
 *
 * 时间单位统一用毫秒，且默认值与 `docs/应用发现与配置传递.md` 的约定一一对应：
 *  - 探测总超时 1.5 秒（§6.3）
 *  - 前台常驻每 60 秒重查、回到前台 30 秒内不重复查（§6.5）
 *  - 查询接口 5xx 时退避 5s → 15s → 45s，上限 3 分钟（§6.5）
 *  - HTTP 超时 30 秒（§5.0）
 */
data class JetDeskConfig(

    /** 本 App 的 `applicationId`，例如 `songgen-apk`。规则：小写字母/数字/`.`/`-`/`_`，1-64 字符，以字母或数字开头。 */
    val applicationId: String,

    /** 捷兔社区地址。桌面用 `https://soft.jetool.net`，这里保持一致。 */
    val communityBaseUrl: String = DEFAULT_COMMUNITY_BASE_URL,

    /**
     * 统一账号（Casdoor）地址，正式环境是 `https://sso.jetool.net`。
     *
     * **一般留 null（推荐）**：登录时会先问社区要授权参数（`GET {community}/oauth2/authorization/casdoor`），
     * 由社区 302 到 Casdoor 时把 `organization` / `client_id` / Casdoor 地址一起告诉我们，
     * 避免把环境写死在 App 里——换测试社区、私有部署时一行都不用改。
     * 只有在社区入口不可用、需要临时指到别处调试时才显式填。
     */
    val ssoBaseUrl: String? = null,

    /** 发现接口路径。 */
    val discoveryPath: String = "/vapi/agent/apps",

    /** 后端换完整模型配置的路径（§6.4）。 */
    val modelsPath: String = "/jetdesk/models",

    /**
     * 容器分级发现的**身份**接口路径（`desktop-container.md §5.4`，免鉴权）。
     *
     * 它只返回身份与「去哪拿细节」，**不返回地址与口令**；地址与口令走
     * [containerEndpointsPath]。后端没有这个接口（老版本）时自动退回旧行为：
     * 探测到的地址就是入口。
     */
    val containerDiscoverPath: String = DEFAULT_DISCOVER_PATH,

    /**
     * 容器分级发现的**地址与口令**接口路径（要 `X-Access-Key`）。
     *
     * 实际使用的路径以 `/api/discover` 下发的 `endpoints_path` 为准，这里只是兜底默认值。
     */
    val containerEndpointsPath: String = DEFAULT_ENDPOINTS_PATH,

    /**
     * 用户访问密钥的请求头名（全平台唯一）。实际以 `auth_header` 下发值为准。
     *
     * ⚠️ `X-API-Key` / `X-JetDesk-Key` / `X-Auth-Token` 都**不再发送**，别加回来。
     */
    val accessKeyHeader: String = DEFAULT_ACCESS_KEY_HEADER,

    /** `healthPath` 为空时退化成打 `/`（§6.2）。 */
    val healthPathFallback: String = "/",

    /** 单个地址的探测超时，也是整轮探测的总超时（并发探测，§6.3）。 */
    val probeTimeoutMs: Long = 1_500,

    /** 普通 HTTP 请求超时（§5.0 客户端 30 秒）。 */
    val httpTimeoutMs: Long = 30_000,

    /** 前台常驻时的重查间隔（§6.5）。 */
    val pollIntervalMs: Long = 60_000,

    /** 回到前台时，距上次查询不足这个时间就不重复查（§6.5）。 */
    val minRefreshIntervalMs: Long = 30_000,

    /** 查询接口 5xx 的退避阶梯（§6.5）。 */
    val backoffStepsMs: List<Long> = listOf(5_000, 15_000, 45_000),

    /** 退避上限。 */
    val backoffMaxMs: Long = 180_000,

    /** 业务请求连续失败多少次触发立刻重查（§6.5）。 */
    val businessFailureThreshold: Int = 3,

    /** 地址探测顺序：`lan` 优先、`public` 次之、`loopback` 最后（§6.2）。 */
    val scopeOrder: List<String> = listOf(SCOPE_LAN, SCOPE_PUBLIC, SCOPE_LOOPBACK),

    /**
     * 后端产品名，只用于提示文案：
     * 「后端未启动：请在捷兔桌面打开「云端音乐生成」」（§6.6）。
     * 留空则用 `applicationId` 兜底。
     */
    val backendDisplayName: String? = null,

    /** 登录等待用户在浏览器里完成的最长时间。 */
    val browserLoginTimeoutMs: Long = 180_000,

    /**
     * 同签名共享登录：社区 App 暴露登录态的 ContentProvider authority。
     *
     * 装了捷兔社区 App（同一个签名）时，用户在那里登录过，本 App 就能**直接复用**
     * 登录态，不弹登录页；没有社区 App 或签名不同时，读取返回 null，自动回到登录页。
     * 这正是「装了社区 App 就不登录，否则走登录页」的实现。
     *
     * 默认值对应社区 App（包名 `cn.jetool.commune`）发布的
     * `content://cn.jetool.commune.jetdesk.session`。
     * 置为 `null` 或空串表示**不尝试**共享登录。
     */
    val sharedSessionAuthority: String? = DEFAULT_SHARED_SESSION_AUTHORITY,

    /** User-Agent，默认带组件版本。 */
    val userAgent: String = JetDeskDiscoveryInfo.USER_AGENT,
) {

    init {
        require(isValidApplicationId(applicationId)) {
            "applicationId 不合法：'$applicationId'。规则：小写字母/数字/./-/_，1-64 字符，以字母或数字开头（例：songgen-apk）"
        }
        require(communityBaseUrl.isNotBlank()) { "communityBaseUrl 不能为空" }
        require(probeTimeoutMs > 0) { "probeTimeoutMs 必须大于 0" }
        require(httpTimeoutMs > 0) { "httpTimeoutMs 必须大于 0" }
        require(pollIntervalMs > 0) { "pollIntervalMs 必须大于 0" }
        require(backoffStepsMs.all { it > 0 }) { "backoffStepsMs 每一项都必须大于 0" }
        require(backoffMaxMs > 0) { "backoffMaxMs 必须大于 0" }
        require(businessFailureThreshold > 0) { "businessFailureThreshold 必须大于 0" }
    }

    /** 去掉末尾斜杠的社区地址，便于拼路径。 */
    val communityUrl: String
        get() = communityBaseUrl.trimEnd('/')

    /** 显式配置的 Casdoor 地址（可能为 null）。 */
    val ssoUrlOverride: String?
        get() = ssoBaseUrl?.trim()?.takeIf { it.isNotEmpty() }?.trimEnd('/')

    /** 探测顺序里 scope 的名次，未列出的排最后。 */
    fun scopeRank(scope: String): Int {
        val index = scopeOrder.indexOf(scope.lowercase())
        return if (index >= 0) index else scopeOrder.size
    }

    /** 提示文案里用的后端名字。 */
    internal val backendLabel: String
        get() = backendDisplayName?.trim()?.takeIf { it.isNotEmpty() } ?: applicationId

    companion object {
        const val DEFAULT_COMMUNITY_BASE_URL: String = "https://soft.jetool.net"

        /** 社区 App 的共享登录 authority 默认值（`cn.jetool.commune` + `.jetdesk.session`）。 */
        const val DEFAULT_SHARED_SESSION_AUTHORITY: String = "cn.jetool.commune.jetdesk.session"

        /** 容器分级发现：免身份接口。 */
        const val DEFAULT_DISCOVER_PATH: String = "/api/discover"

        /** 容器分级发现：地址与口令接口。 */
        const val DEFAULT_ENDPOINTS_PATH: String = "/api/endpoints"

        /** 用户访问密钥请求头（全平台唯一，见 `desktop-container.md §5.0`）。 */
        const val DEFAULT_ACCESS_KEY_HEADER: String = "X-Access-Key"

        const val SCOPE_LAN: String = "lan"
        const val SCOPE_PUBLIC: String = "public"
        const val SCOPE_LOOPBACK: String = "loopback"

        private val APPLICATION_ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")

        /**
         * `applicationId` 校验：与桌面端 `jdconfig` 的写法约束保持同一套规则。
         *
         * 注意这里**不做规范化**——大小写、连字符都是语义的一部分，
         * 一旦「帮你修正」就会出现「明明配了却查不到」的经典问题。
         */
        fun isValidApplicationId(value: String?): Boolean {
            if (value.isNullOrEmpty()) return false
            return APPLICATION_ID_REGEX.matches(value)
        }
    }
}
