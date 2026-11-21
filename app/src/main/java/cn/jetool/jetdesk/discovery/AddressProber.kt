package cn.jetool.jetdesk.discovery

import java.net.MalformedURLException
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 地址探测（§6.3）。
 *
 * 规则按文档逐条落地：
 *  1. **收到任意 HTTP 状态码就算可达**，包括 401/403/404 —— 那说明地址通、只是没带鉴权或路径不对；
 *     连接超时 / 连接被拒绝 / DNS 失败才算不可达。
 *  2. 探测**并发**做，总超时 1.5 秒；串行探 6 个地址会让用户等 9 秒。
 *  3. 排序：`updatedAt` 新的实例优先，同一实例内 `lan` → `public` → `loopback`。
 *  4. 5xx 说明地址通但服务本身坏了：仍然保留为候选，只是排在 `< 500` 的后面
 *     （这就是 §3 里「取第一个返回 < 500 的地址」的含义）。
 */
internal class AddressProber(
    private val transport: HttpTransport,
    private val config: JetDeskConfig,
) {

    private data class Attempt(
        val app: RemoteApp,
        val address: RemoteAddress,
        val healthUrl: String,
    )

    /** 探测一批实例，返回可达候选（已排序，第一个就是 [pick]）。 */
    fun probe(apps: List<RemoteApp>): List<BackendCandidate> {
        val attempts = buildAttempts(apps)
        if (attempts.isEmpty()) {
            JetDeskLog.d("没有可探测的地址（候选实例 ${apps.size} 个）")
            return emptyList()
        }

        val parallel = attempts.size.coerceIn(1, 8)
        val pool = Executors.newFixedThreadPool(parallel) { runnable ->
            Thread(runnable, "jetdesk-probe").apply { isDaemon = true }
        }
        try {
            val completion = ExecutorCompletionService<BackendCandidate?>(pool)
            for (attempt in attempts) {
                completion.submit(
                    Callable {
                        val code = transport.probe(attempt.healthUrl, config.probeTimeoutMs)
                        JetDeskLog.d("探测 ${attempt.healthUrl} → ${code ?: "不可达"}")
                        if (code == null) {
                            null
                        } else {
                            BackendCandidate(
                                app = attempt.app,
                                baseUrl = attempt.address.url.trimEnd('/'),
                                scope = attempt.address.scope,
                                httpStatus = code,
                            )
                        }
                    }
                )
            }

            // 总超时：超出后不再等剩下的（它们的线程自己会因读超时结束，daemon 不阻塞进程）
            val deadline = System.currentTimeMillis() + config.probeTimeoutMs + 200
            val reachable = ArrayList<BackendCandidate>(attempts.size)
            for (index in attempts.indices) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    JetDeskLog.d("探测总超时，${attempts.size - index} 个地址未等到结果")
                    break
                }
                val future = completion.poll(remaining, TimeUnit.MILLISECONDS) ?: break
                future.get()?.let(reachable::add)
            }
            return reachable.sortedWith(comparator())
        } finally {
            pool.shutdownNow()
        }
    }

    /** 首选候选；没有可达地址返回 null。 */
    fun pick(candidates: List<BackendCandidate>): BackendCandidate? =
        candidates.firstOrNull()

    private fun buildAttempts(apps: List<RemoteApp>): List<Attempt> {
        val seen = HashSet<String>()
        val attempts = ArrayList<Attempt>()
        val orderedApps = apps.sortedWith(
            compareByDescending<RemoteApp> { it.updatedAtEpochMs ?: Long.MIN_VALUE }
                .thenBy { it.instanceId }
        )
        for (app in orderedApps) {
            val orderedAddresses = app.addresses.sortedBy { config.scopeRank(it.scope) }
            for (address in orderedAddresses) {
                if (!isHttpUrl(address.url)) {
                    JetDeskLog.w("跳过非 http(s) 地址：${address.url.withoutQuery()}")
                    continue
                }
                val healthUrl = address.url.trimEnd('/') + app.effectiveHealthPath
                if (!seen.add(healthUrl)) continue
                attempts.add(Attempt(app = app, address = address, healthUrl = healthUrl))
            }
        }
        return attempts
    }

    private fun isHttpUrl(raw: String): Boolean = try {
        val url = URL(raw)
        (url.protocol.equals("http", true) || url.protocol.equals("https", true)) && !url.host.isNullOrEmpty()
    } catch (_: MalformedURLException) {
        false
    }

    /**
     * 健康（<500）优先 → 实例更新优先 → scope 顺序（lan → public → loopback）→ 地址字典序。
     *
     * 最后那两个排序键只是为了让结果**稳定**：同一批候选每次排出来一样，
     * 用户不会看到「这次连的 192.168.1.23，下次连 10.0.0.5」这种漂移。
     */
    private fun comparator(): Comparator<BackendCandidate> = Comparator { left, right ->
        if (left.healthy != right.healthy) {
            return@Comparator if (left.healthy) -1 else 1
        }
        val leftUpdated = left.app.updatedAtEpochMs ?: Long.MIN_VALUE
        val rightUpdated = right.app.updatedAtEpochMs ?: Long.MIN_VALUE
        if (leftUpdated != rightUpdated) {
            return@Comparator if (leftUpdated > rightUpdated) -1 else 1
        }
        val leftRank = config.scopeRank(left.scope)
        val rightRank = config.scopeRank(right.scope)
        if (leftRank != rightRank) return@Comparator leftRank.compareTo(rightRank)
        left.baseUrl.compareTo(right.baseUrl)
    }
}

/** 候选 → 最终入口。 */
internal fun BackendCandidate.toEndpoint(): BackendEndpoint = BackendEndpoint(
    instanceId = app.instanceId,
    name = app.name,
    deviceName = app.device?.name,
    baseUrl = baseUrl,
    scope = scope,
    healthPath = app.effectiveHealthPath,
    models = app.models,
    applicationIds = app.applicationIds,
    updatedAtEpochMs = app.updatedAtEpochMs,
    version = app.version,
    hasAccessKey = app.accessKeyEnc != null,
)
