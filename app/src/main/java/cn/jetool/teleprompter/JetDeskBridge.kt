package cn.jetool.teleprompter

import android.os.Handler
import android.os.Looper
import cn.jetool.jetdesk.discovery.DiscoveryState
import cn.jetool.jetdesk.discovery.JetDeskDiscovery
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors

/**
 * 把捷兔「应用发现」组件的连接结果翻译成 App 需要的三项配置：
 *
 * - **VoiceTrace**（播音训练服务，默认端口 39300）→ 分析后台地址
 * - **CosyVoice**（语音克隆服务，默认端口 50000）→ 语音合成地址
 * - **桌面配置的大模型**（`GET /jetdesk/models`，要用社区 token 换）
 *
 * 两个 .jet 包的 jdconfig 都把 `applicationIds` 写成 `cn.jetool.teleprompter`，
 * 所以同一个发现实例的候选列表里会同时出现两台后端；这里按名字 / 端口区分。
 *
 * 线程：网络在内部单线程池，结果回调到主线程；不打印 token / apiKey。
 */
object JetDeskBridge {

    data class LlmConfig(val baseUrl: String, val apiKey: String, val model: String)

    data class SyncResult(
        val statusText: String,
        val loggedIn: Boolean,
        val connected: Boolean,
        val voiceTraceUrl: String? = null,
        val cosyVoiceUrl: String? = null,
        val llm: LlmConfig? = null,
        val note: String? = null,
        /** 已登录时的社区昵称（昵称 → 登录名 → id，都取不到就是 null） */
        val userName: String? = null,
    )

    private data class Endpoint(val name: String, val url: String)

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "jetdesk-bridge").apply { isDaemon = true }
    }

    /** 读取当前状态并（已连接时）去后端换一次大模型配置。 */
    fun sync(discovery: JetDeskDiscovery, callback: (SyncResult) -> Unit) {
        val base = describe(discovery)
        if (!base.connected) {
            ui.post { callback(base) }
            return
        }
        val token = discovery.session()?.token
        val vt = base.voiceTraceUrl
        if (token.isNullOrBlank() || vt == null) {
            ui.post {
                callback(base.copy(note = "尚未登录捷兔账号（或登录已过期），未读取桌面大模型配置"))
            }
            return
        }
        io.execute {
            val fetched = fetchLlm(vt, token)
            ui.post {
                callback(base.copy(llm = fetched.config, note = fetched.note))
            }
        }
    }

    /** 只做纯本地判断，不发网络请求（用于状态展示）。 */
    fun describe(discovery: JetDeskDiscovery): SyncResult {
        val loggedIn = discovery.isLoggedIn()
        val result = when (val state = discovery.state()) {
            is DiscoveryState.Idle ->
                SyncResult("未开始发现（登录后在捷兔桌面打开对应服务）", loggedIn, false)

            is DiscoveryState.Discovering ->
                SyncResult("正在发现捷兔桌面上的服务…", loggedIn, false)

            is DiscoveryState.NotLoggedIn ->
                SyncResult(state.message ?: "请先用捷兔社区账号登录", false, false)

            is DiscoveryState.NoBackend ->
                SyncResult(state.message ?: "没有发现后端", loggedIn, false)

            is DiscoveryState.Unreachable ->
                SyncResult(state.message ?: "后端地址不可达", loggedIn, false)

            is DiscoveryState.Failed ->
                SyncResult(state.message ?: "发现失败", loggedIn, false)

            is DiscoveryState.NeedKey ->
                SyncResult(
                    "已发现后端，但需要访问密钥：请重新登录捷兔账号后重试",
                    loggedIn,
                    false
                )

            is DiscoveryState.Connected -> connectedResult(state, loggedIn)
        }
        if (!result.loggedIn) return result
        // 已登录就把昵称带上，设置页状态行要显示「已登录：昵称」
        val name = runCatching { discovery.session()?.user?.displayName }.getOrNull()
        return result.copy(userName = name?.takeIf { it.isNotBlank() })
    }

    private fun connectedResult(state: DiscoveryState.Connected, loggedIn: Boolean): SyncResult {
        val endpoints = endpointsOf(state)
        val audio = endpoints.filterNot(::isCosyVoice)
        val voiceTrace = endpoints.firstOrNull(::isVoiceTrace) ?: audio.firstOrNull()
        val cosy = endpoints.firstOrNull(::isCosyVoice)

        val found = mutableListOf<String>()
        if (voiceTrace != null) found.add("VoiceTrace")
        if (cosy != null) found.add("声音克隆服务")

        val device = state.backend.deviceName?.takeIf { it.isNotBlank() }
        val where = device ?: state.backend.name
        val status = buildString {
            append("已连接捷兔桌面（").append(where).append("）")
            if (found.isEmpty()) {
                append(" · 暂未发现训练/合成服务")
            } else {
                append(" · 已同步 ").append(found.joinToString(" 与 "))
            }
        }

        return SyncResult(
            statusText = status,
            loggedIn = loggedIn,
            connected = true,
            voiceTraceUrl = voiceTrace?.url,
            cosyVoiceUrl = cosy?.url,
            note = if (cosy == null) "桌面上没有发现声音克隆服务（语音仍可用系统 TTS）" else null
        )
    }

    /** 候选里同一实例可能有多张网卡，按 URL 去重并保留组件排好的优先顺序。 */
    private fun endpointsOf(state: DiscoveryState.Connected): List<Endpoint> {
        val list = state.candidates.map { Endpoint(it.app.name, it.baseUrl) }
            .ifEmpty { listOf(Endpoint(state.backend.name, state.backend.baseUrl)) }
        val seen = HashSet<String>()
        return list.filter { seen.add(it.url.trimEnd('/')) }
    }

    private fun isCosyVoice(e: Endpoint): Boolean =
        e.name.contains("cosy", ignoreCase = true) ||
            e.name.contains("语音克隆") ||
            portOf(e.url) == 50000

    private fun isVoiceTrace(e: Endpoint): Boolean =
        e.name.contains("训练") ||
            e.name.contains("voice", ignoreCase = true) ||
            portOf(e.url) == 39300

    private fun portOf(url: String): Int? = try {
        val port = URI(url).port
        if (port > 0) port else null
    } catch (_: Exception) {
        null
    }

    /**
     * 一次 `/jetdesk/models` 的结果：要么拿到配置，要么带一句**能定位问题**的原因。
     *
     * 以前失败一律显示「桌面还没有给这套后端下发大模型配置」，把「token 失效」
     * 「账号/机器不匹配」都算到桌面头上，排查时会带偏方向。
     */
    private data class LlmFetch(val config: LlmConfig?, val note: String?)

    /**
     * 按契约从 `GET {baseUrl}/jetdesk/models` 取大模型配置。
     * 只带社区 token（容器会拿它回查归属），失败返回原因，绝不覆盖已有配置。
     */
    private fun fetchLlm(baseUrl: String, token: String): LlmFetch {
        var conn: HttpURLConnection? = null
        // 发现结果里的入口地址常带 `/?key=xxx`——直接拼会把 query 吞掉、打到首页 HTML 上，
        // 表现是「HTTP 200 但解析 JSON 失败」。统一先规范成 scheme://host:port。
        val base = AnalysisClient.normalizeBase(baseUrl)
        if (base.isBlank()) return LlmFetch(null, "分析服务地址为空，无法读取桌面大模型配置")
        return try {
            conn = (URL(base.trimEnd('/') + "/jetdesk/models").openConnection() as HttpURLConnection)
                .apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = 15_000
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Authorization", "Bearer ${token.trim()}")
                }
            val code = conn.responseCode
            if (code !in 200..299) {
                val body = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                return LlmFetch(null, failureNote(code, body))
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = runCatching { JSONObject(body) }.getOrNull()
                ?: return LlmFetch(null, "桌面返回的不是 JSON（HTTP $code，${body.length} 字节）")
            val llm = json.optJSONObject("models")?.optJSONObject("llm")
                ?: return LlmFetch(null, "桌面下发的配置里没有 llm 段")
            val base = llm.optString("baseUrl").ifBlank {
                llm.optJSONArray("baseUrls")?.optString(0).orEmpty()
            }
            val key = llm.optString("apiKey")
            val model = llm.optString("model")
            if (base.isBlank() && model.isBlank()) {
                LlmFetch(null, "桌面下发的 llm 配置是空的（缺 baseUrl / model）")
            } else {
                LlmFetch(LlmConfig(base, key, model), null)
            }
        } catch (e: Exception) {
            LlmFetch(null, "读取桌面大模型配置失败：${e.javaClass.simpleName}")
        } finally {
            conn?.disconnect()
        }
    }

    /** 把容器返回的失败翻成一句人话（错误体是 `{"error": "..."}`）。 */
    private fun failureNote(code: Int, body: String): String {
        val error = runCatching { JSONObject(body).optString("error") }.getOrDefault("")
        return when {
            code == 404 -> "桌面还没有给这套后端下发大模型配置"
            code == 401 && error.contains("不在该账号名下") ->
                "App 登录的社区账号与这台桌面不是同一个（桌面要在同一账号下登录过）"
            code == 401 && error.contains("缺少社区 token") ->
                "缺少社区登录凭证，请重新登录捷兔账号"
            code == 401 && error.contains("连不上社区") ->
                "社区登录已失效（换取模型时社区拒绝），请重新登录捷兔账号"
            code == 401 -> "社区登录已过期，请重新登录捷兔账号"
            code in 500..599 -> "播音训练服务读取模型配置出错（HTTP $code），看服务日志"
            else -> "读取桌面大模型配置失败（HTTP $code）"
        }
    }
}
