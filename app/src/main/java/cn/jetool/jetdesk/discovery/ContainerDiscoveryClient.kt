package cn.jetool.jetdesk.discovery

/**
 * 容器分级发现（`desktop-container.md §5.4`）：先 `GET /api/discover` 认身份，
 * 再按它给的 `endpoints_path` + `auth_header` 带上访问密钥调 `/api/endpoints` 取地址与推流口令。
 *
 * 为什么要两级：`/api/discover` 面向整个局域网（免鉴权可扫），
 * 一旦它顺手返回 `publish_key` / `rtmp_base` / `hostPort`，等于把「能推流」的权限与内网拓扑公开。
 * 所以地址与口令**只能**走需鉴权的那一层。
 *
 * 结果怎么用：
 *  - [Outcome.Success] → 业务请求地址取 `endpoints[]`，推流用 `publishUrl`；
 *  - [Outcome.NeedKey] → 缺访问密钥（或口令被改过），状态进 [DiscoveryState.NeedKey]，
 *    **不要**把服务显示成「不可用」、也不要从列表里藏掉；
 *  - [Outcome.NotSupported] → 老后端没有分级发现，按探测到的地址直接用（完全兼容）；
 *  - [Outcome.Failed] → 后端异常，保留上次结果，不清空。
 */
internal class ContainerDiscoveryClient(
    private val transport: HttpTransport,
    private val config: JetDeskConfig,
) {

    sealed class Outcome {
        data class Success(
            val identity: ContainerIdentity?,
            val endpoints: ContainerEndpoints,
        ) : Outcome()

        /** 需要访问密钥：没带、带错、或口令被用户改过。 */
        data class NeedKey(val identity: ContainerIdentity?) : Outcome()

        /** 后端没有分级发现接口（老版本）：调用方按「探测地址即入口」处理。 */
        data object NotSupported : Outcome()

        data class Failed(val message: String) : Outcome()
    }

    fun fetch(baseUrl: String, accessKey: String?): Outcome {
        val base = baseUrl.trimEnd('/')
        val discover = try {
            transport.execute(
                method = "GET",
                url = base + config.containerDiscoverPath.withLeadingSlash(),
                followRedirects = false,
                timeoutMs = config.httpTimeoutMs,
            )
        } catch (e: TransportException) {
            return Outcome.Failed("读取后端发现信息失败：${e.message}")
        }

        // 老后端：没有 /api/discover 就完全退回旧行为（探测地址就是入口）
        if (discover.code == 404 || discover.code == 405) return Outcome.NotSupported
        if (discover.code in 500..599) {
            return Outcome.Failed("后端发现接口返回 HTTP ${discover.code}")
        }
        if (discover.code !in 200..299) return Outcome.NotSupported
        val discoverJson = Json.parseObject(discover.body) ?: return Outcome.NotSupported

        val identity = ContainerIdentity.fromJson(
            json = discoverJson,
            defaultEndpointsPath = config.containerEndpointsPath,
            defaultAuthHeader = config.accessKeyHeader,
        )

        val key = accessKey?.trim().orEmpty()
        // 规范：auth_required 为 true 而手上没密钥 → 直接进 NEED_KEY，不必白跑一次
        if (identity.authRequired && key.isEmpty()) return Outcome.NeedKey(identity)

        val headers = HashMap<String, String>(1)
        // 头名来自服务端下发（auth_header），不写死：客户端要能自动跟随
        if (key.isNotEmpty()) headers[identity.authHeader] = key

        val endpointsPath = identity.endpointsPath.withLeadingSlash()
        val result = try {
            transport.execute(
                method = "GET",
                url = base + endpointsPath,
                headers = headers,
                followRedirects = false,
                timeoutMs = config.httpTimeoutMs,
            )
        } catch (e: TransportException) {
            return Outcome.Failed("读取后端端口信息失败：${e.message}")
        }

        if (result.code == 401 || result.code == 403) return Outcome.NeedKey(identity)
        if (result.code == 404) return Outcome.NotSupported
        if (result.code !in 200..299) {
            return Outcome.Failed("后端端口接口返回 HTTP ${result.code}")
        }
        val root = Json.parseObject(result.body)
            ?: return Outcome.Failed("后端端口接口返回的内容不是 JSON")
        return Outcome.Success(identity, ContainerEndpoints.fromJson(root, identity))
    }
}

/** 允许配置里写成 `api/endpoints` 这种不带前导斜杠的写法。 */
private fun String.withLeadingSlash(): String = if (startsWith("/")) this else "/$this"
