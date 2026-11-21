package cn.jetool.jetdesk.discovery

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale

/** 网络层失败（连不上、超时、DNS 失败、重定向异常）。区别于「连上了但返回非 2xx」。 */
internal class TransportException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** 一次 HTTP 往返的结果。 */
internal class HttpResult(
    val code: Int,
    val body: String,
    /** 跟随重定向后的最终地址。 */
    val finalUrl: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * 极简 HTTP 客户端：`HttpURLConnection` + 手动跟随重定向 + 自带 Cookie 罐。
 *
 * 为什么不用 OkHttp：
 *  - 这个组件要被多个 App 依赖，OkHttp 版本冲突是真实存在的踩坑点（OkHttp 3/4 混用会崩）；
 *  - 我们只需要 GET/POST、跟随 302、保存 Cookie —— 系统自带的能力足够。
 *
 * 为什么自己跟随重定向：
 *  1. 需要把 Cookie 跟着每一跳带上（`instanceFollowRedirects` 内部跳转不给挂 Cookie 的机会）；
 *  2. 密码登录那条链路要在「跳到 127.0.0.1/sso/callback」这一步**停下并直接取票据**，
 *     不真的去连本机端口（见 [stopAtLoopbackCallback]）。
 */
internal class HttpTransport(
    private val userAgent: String,
    private val defaultTimeoutMs: Long,
    val cookieJar: SimpleCookieJar = SimpleCookieJar(),
) {

    private val maxBodyBytes = 4 * 1024 * 1024

    /**
     * 发一次请求。
     *
     * @param followRedirects 为 true 时手动跟随 3xx（最多 [maxRedirects] 跳）。
     * @param stopAtLoopbackCallback 为 true 时，一旦重定向目标是本机 `/sso/callback`，
     *        就把该地址作为 [HttpResult.finalUrl] 返回而不去连接它——调用方自己解析票据。
     * @param readBody 探测地址时置 false，避免把大响应体读下来。
     */
    fun execute(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        contentType: String? = null,
        followRedirects: Boolean = false,
        maxRedirects: Int = 8,
        readBody: Boolean = true,
        stopAtLoopbackCallback: Boolean = false,
        timeoutMs: Long = defaultTimeoutMs,
    ): HttpResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        var currentUrl = url
        var currentMethod = method.uppercase(Locale.US)
        var currentBody = body
        var currentContentType = contentType
        var hops = 0

        while (true) {
            val result = singleRequest(
                method = currentMethod,
                url = currentUrl,
                headers = headers,
                body = currentBody,
                contentType = currentContentType,
                readBody = readBody,
                deadline = deadline,
            )

            if (!followRedirects) return result
            val location = result.headers["location"]
            val isRedirect = result.code in 300..399
            if (!isRedirect || location.isNullOrEmpty()) return result
            if (hops >= maxRedirects) {
                throw TransportException("重定向次数过多（超过 $maxRedirects 次）：$url")
            }

            val nextUrl = try {
                URL(URL(currentUrl), location).toString()
            } catch (e: MalformedURLException) {
                throw TransportException("重定向地址不合法：$location", e)
            }

            if (stopAtLoopbackCallback && isLoopbackCallbackUrl(nextUrl)) {
                // 关键：不连本机端口，直接把带 ticket 的地址交回调用方。
                JetDeskLog.d("命中本机回调 ${safeUrl(nextUrl)}（不再发起连接）")
                return HttpResult(code = result.code, body = "", finalUrl = nextUrl, headers = result.headers)
            }

            JetDeskLog.d("重定向 ${result.code} → ${safeUrl(nextUrl)}")
            // 浏览器行为：301/302/303 把 POST 降级成 GET，307/308 保持原方法。
            if (result.code != 307 && result.code != 308) {
                currentMethod = "GET"
                currentBody = null
                currentContentType = null
            }
            currentUrl = nextUrl
            hops++
        }
    }

    /**
     * 探活：收到**任意 HTTP 状态码**都算可达（§6.3），只有网络层失败才返回 null。
     *
     * 这条规则写错就会出现「明明通着却提示连不上」——401/403/404 恰恰说明地址是通的。
     */
    fun probe(url: String, timeoutMs: Long = defaultTimeoutMs): Int? {
        return try {
            execute(
                method = "GET",
                url = url,
                followRedirects = false,
                readBody = false,
                timeoutMs = timeoutMs,
            ).code
        } catch (_: TransportException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private fun singleRequest(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
        contentType: String?,
        readBody: Boolean,
        deadline: Long,
    ): HttpResult {
        val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
        // 本次 deadline 已经包含调用方给的 timeoutMs，直接用它（Casdoor 登录会放宽到 45 秒）
        val timeout = remaining.toInt().coerceAtLeast(1)

        val connection = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: MalformedURLException) {
            throw TransportException("地址不合法：${safeUrl(url)}", e)
        }

        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = timeout
            connection.readTimeout = timeout
            connection.requestMethod = method
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", userAgent)
            cookieJar.header(url)?.let { connection.setRequestProperty("Cookie", it) }
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }

            if (body != null && method != "GET" && method != "HEAD") {
                connection.doOutput = true
                contentType?.let { connection.setRequestProperty("Content-Type", it) }
                // 刻意不用 setFixedLengthStreamingMode：HttpURLConnection 在固定长度流模式下
                // 遇到 401 会把 errorStream 置空（登录换票失败时拿不到社区给的错误文案）。
                // 我们的请求体都是几百字节的 JSON，普通缓冲输出没有性能问题。
                connection.outputStream.use { it.write(body) }
            }

            val code = connection.responseCode
            val setCookies = collectSetCookies(connection)
            if (setCookies.isNotEmpty()) cookieJar.store(url, setCookies)

            val text = if (readBody && method != "HEAD") {
                truncate(readStreamIfPresent(connection, code), maxBodyBytes)
            } else {
                ""
            }

            val responseHeaders = HashMap<String, String>()
            connection.headerFields?.forEach { (name, values) ->
                if (name != null && values != null && values.isNotEmpty()) {
                    responseHeaders[name.lowercase(Locale.US)] = values.joinToString(", ")
                }
            }
            return HttpResult(code = code, body = text, finalUrl = url, headers = responseHeaders)
        } catch (e: TransportException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw TransportException("连接 ${hostOf(url)} 超时", e)
        } catch (e: UnknownHostException) {
            throw TransportException("无法解析地址 ${hostOf(url)}（可能是网络不可用）", e)
        } catch (e: IOException) {
            throw TransportException("连接 ${hostOf(url)} 失败：${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            try {
                connection.disconnect()
            } catch (_: Throwable) {
                // 忽略
            }
        }
    }

    private fun collectSetCookies(connection: HttpURLConnection): List<String> {
        val raw = connection.headerFields ?: return emptyList()
        val out = ArrayList<String>(4)
        raw.forEach { (name, values) ->
            if (name != null && values != null && name.equals("Set-Cookie", ignoreCase = true)) {
                out.addAll(values)
            }
        }
        return out
    }

    private fun readStreamIfPresent(connection: HttpURLConnection, code: Int): String {
        val stream: InputStream? = try {
            if (code >= 400) connection.errorStream else connection.inputStream
        } catch (_: IOException) {
            null
        }
        if (stream == null) return ""
        return stream.use { input ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var total = 0
            while (total < maxBodyBytes) {
                val read = input.read(chunk)
                if (read <= 0) break
                val allowed = minOf(read, maxBodyBytes - total)
                buffer.write(chunk, 0, allowed)
                total += allowed
            }
            String(buffer.toByteArray(), Charsets.UTF_8).removePrefix("\uFEFF")
        }
    }

    private fun truncate(text: String, max: Int): String = if (text.length <= max) text else text.substring(0, max)

    private fun hostOf(url: String): String = try {
        URL(url).host ?: url
    } catch (_: MalformedURLException) {
        url
    }

    private fun isLoopbackCallbackUrl(url: String): Boolean {
        val host: String
        val path: String
        try {
            val parsed = URL(url)
            host = parsed.host?.lowercase(Locale.US) ?: return false
            path = parsed.path ?: return false
        } catch (_: MalformedURLException) {
            return false
        }
        val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
        return isLoopback && path.startsWith("/sso/callback")
    }

    /** 日志里不打印查询串：里面带 ticket。 */
    private companion object {
        fun safeUrl(url: String): String = url.substringBefore('?')
    }
}

/**
 * 极简 Cookie 罐：按 host 存 `name=value`，不处理 Domain/Path/Secure。
 *
 * 只服务于「Casdoor 登录会话」这一种用途：同一轮登录里 Cookie 要在
 * `sso.jetool.net` 和 `soft.jetool.net` 之间分别携带，所以按 host 分开存、各自带上。
 * 进程内短生命周期，不落盘。
 */
internal class SimpleCookieJar {

    private val byHost = HashMap<String, MutableMap<String, String>>()

    @Synchronized
    fun header(url: String): String? {
        val host = hostOf(url) ?: return null
        val jar = byHost[host] ?: return null
        if (jar.isEmpty()) return null
        return jar.entries.joinToString("; ") { (name, value) -> "$name=$value" }
    }

    @Synchronized
    fun store(url: String, setCookieHeaders: List<String>) {
        val host = hostOf(url) ?: return
        val jar = byHost.getOrPut(host) { LinkedHashMap() }
        for (raw in setCookieHeaders) {
            val firstSegment = raw.substringBefore(';').trim()
            if (firstSegment.isEmpty()) continue
            val name = firstSegment.substringBefore('=', "").trim()
            val value = firstSegment.substringAfter('=', "").trim()
            if (name.isEmpty()) continue
            if (isDeletion(raw, value)) {
                jar.remove(name)
            } else {
                jar[name] = value
            }
        }
    }

    @Synchronized
    fun clear() {
        byHost.clear()
    }

    /** `Max-Age=0` 或值的过期时间在过去，视为删除。 */
    private fun isDeletion(raw: String, value: String): Boolean {
        val lower = raw.lowercase(Locale.US)
        if (lower.contains("max-age=0")) return true
        if (value.isEmpty() && lower.contains("expires=thu, 01 jan 1970")) return true
        return false
    }

    private fun hostOf(url: String): String? = try {
        URL(url).host?.lowercase(Locale.US)
    } catch (_: MalformedURLException) {
        null
    }
}
