package cn.jetool.jetdesk.discovery

/**
 * 换完整模型配置（含密钥）——方案 A 的客户端实现（§6.4）。
 *
 * 社区只给 `hasKey: true`，密钥在后端手里。App 连上后端后带**同一个社区 token**
 * 调 `GET {baseUrl}/jetdesk/models` 换一次：
 *
 * | 状态 | 含义 | 这里怎么处理 |
 * |---|---|---|
 * | 200 | 成功 | 覆盖本地配置 |
 * | 401 | token 无效/过期 | 交给上层重新登录后重试一次 |
 * | 404 | 这套后端没配模型 | 提示「后端还没有配置大模型」 |
 * | 5xx / 超时 | 后端异常 | **保留上次成功的配置**，不清空 |
 */
internal class BackendModelsClient(
    private val transport: HttpTransport,
    private val config: JetDeskConfig,
) {

    sealed class Outcome {
        data class Success(val models: Map<String, ModelConfig>) : Outcome()
        data object Unauthorized : Outcome()
        data object NotConfigured : Outcome()
        data class Failed(val message: String, val status: Int? = null) : Outcome()
    }

    /**
     * 换模型配置**只带社区 token**（`desktop-container.md §6`）：容器用这个 token 回查
     * `apps?applicationId=` 判断「这台机器是不是在你名下」。
     *
     * 刻意**不带** `X-Access-Key`：这条接口的契约是 token 鉴权，多带一个用户级口令
     * 会让「口令刚被改过」被误判成「登录失效」。
     */
    fun fetch(baseUrl: String, token: String?): Outcome {
        val url = baseUrl.trimEnd('/') +
            (if (config.modelsPath.startsWith("/")) config.modelsPath else "/" + config.modelsPath)
        val headers = HashMap<String, String>(1)
        if (!token.isNullOrEmpty()) headers["Authorization"] = "Bearer $token"

        val result = try {
            transport.execute(
                method = "GET",
                url = url,
                headers = headers,
                followRedirects = false,
                timeoutMs = config.httpTimeoutMs,
            )
        } catch (e: TransportException) {
            return Outcome.Failed("获取模型配置失败：${e.message}")
        }

        return when {
            result.code == 401 || result.code == 403 -> Outcome.Unauthorized
            result.code == 404 -> Outcome.NotConfigured
            result.code !in 200..299 -> Outcome.Failed("获取模型配置失败：后端返回 HTTP ${result.code}", result.code)
            else -> {
                val root = Json.parseObject(result.body)
                    ?: return Outcome.Failed("获取模型配置失败：后端返回的内容不是 JSON")
                val models = ModelConfig.parseAll(root)
                if (models.isEmpty()) Outcome.NotConfigured else Outcome.Success(models)
            }
        }
    }
}
