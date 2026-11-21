package cn.jetool.jetdesk.discovery

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** 查询串工具。 */
internal object UrlQuery {

    fun parse(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split("&")) {
            if (pair.isEmpty()) continue
            val name = decode(pair.substringBefore('='))
            val value = decode(pair.substringAfter('=', ""))
            if (name.isNotEmpty()) out[name] = value
        }
        return out
    }

    fun encode(value: String): String = try {
        URLEncoder.encode(value, "UTF-8")
    } catch (_: Exception) {
        value
    }

    private fun decode(value: String): String = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (_: Exception) {
        value
    }
}

/** 回环回调收到的一次结果（与社区 `sso/callback` 的查询参数同构）。 */
internal data class SsoCallback(
    val state: String?,
    val ticket: String?,
    val error: String?,
)

/**
 * 本机登录回调服务（`127.0.0.1:<随机端口>/sso/callback`）。
 *
 * 用在哪：**浏览器 / Custom Tabs 登录**那条路径。用户在浏览器里登录完，
 * 社区会 302 到 `http://127.0.0.1:<port>/sso/callback?state=..&ticket=..`，
 * 这里接住这一跳，把 ticket 交回调用方。
 *
 * 为什么不依赖 NanoHTTPD 之类的库：只接一跳 GET、只回一个静态页，
 * 用 `ServerSocket` 手写 40 行就够，还能保持组件零第三方依赖。
 *
 * 安全：只绑 `127.0.0.1`（不对外监听），端口随机，state 由调用方校验。
 * 应用内密码登录**不用**它——那条路径直接在重定向里取票据，见 [HttpTransport.execute]。
 */
internal class LoopbackCallbackServer(
    private val callbackPath: String = "/sso/callback",
    private val successHtml: String = successPage(),
) : Closeable {

    private val serverSocket: ServerSocket =
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))

    private val received = LinkedBlockingQueue<SsoCallback>(1)

    @Volatile
    private var closed = false

    private val acceptThread: Thread = Thread({ acceptLoop() }, "jetdesk-sso-loopback").apply {
        isDaemon = true
        start()
    }

    /** 监听端口，写进社区登录地址的 `port` 参数。 */
    val port: Int
        get() = serverSocket.localPort

    /** 阻塞等待回调；超时返回 null（不抛异常，让调用方决定提示文案）。 */
    fun awaitCallback(timeoutMs: Long): SsoCallback? = try {
        received.poll(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    }

    override fun close() {
        closed = true
        try {
            serverSocket.close()
        } catch (_: IOException) {
            // 忽略
        }
        try {
            acceptThread.join(500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun acceptLoop() {
        while (!closed) {
            val socket = try {
                serverSocket.accept()
            } catch (_: IOException) {
                return // close() 关掉监听后必然走到这里
            }
            try {
                handle(socket)
            } catch (_: Throwable) {
                // 单个连接出错不能影响后续（浏览器可能还会请求 favicon）
            } finally {
                try {
                    socket.close()
                } catch (_: IOException) {
                    // 忽略
                }
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 3_000
        val requestLine = readRequestLine(socket.getInputStream()) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val target = parts[1]
        val path = target.substringBefore('?')

        if (path != callbackPath) {
            // 浏览器顺手要的 /favicon.ico 之类，回 404 继续等真正的回调
            writeResponse(socket.getOutputStream(), 404, "text/plain; charset=utf-8", "not found")
            return
        }

        val query = UrlQuery.parse(target.substringAfter('?', ""))
        val error = query["error"]
        received.offer(
            SsoCallback(
                state = query["state"],
                ticket = query["ticket"],
                error = error,
            )
        )
        // 浏览器里看到的页面必须和 App 内的判定一致：
        // 社区回跳带 error 时（例如 noLocalAccount）不能还显示「登录成功」。
        val body = if (error.isNullOrBlank()) successHtml else errorPage(error)
        writeResponse(socket.getOutputStream(), 200, "text/html; charset=utf-8", body)
    }

    private fun readRequestLine(input: InputStream): String? {
        val buffer = StringBuilder()
        while (buffer.length < 4096) {
            val byte = input.read()
            if (byte == -1) return buffer.toString().ifEmpty { null }
            if (byte == '\n'.code) return buffer.toString().trimEnd('\r')
            buffer.append(byte.toChar())
        }
        return null
    }

    private fun writeResponse(output: OutputStream, status: Int, contentType: String, body: String) {
        val payload = body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ')
            append(if (status == 200) "OK" else "Not Found").append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(payload.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(head.toByteArray(Charsets.UTF_8))
            output.write(payload)
            output.flush()
        } catch (_: IOException) {
            // 浏览器提前断开时忽略
        }
    }

    private companion object {
        fun successPage(): String = pageOf(
            title = "登录成功",
            message = "已登录捷兔统一账号，可以回到应用继续使用。",
        )

        /** 社区回跳带 `error` 时的页面：文案与 App 内的 `ssoErrorMessage` 保持一致。 */
        fun errorPage(code: String): String {
            val message = when (code.trim()) {
                "noLocalAccount" -> "统一账号登录成功，但捷兔社区没有对应账号，请联系管理员开通。"
                "access_denied" -> "已取消登录。"
                else -> "统一账号登录未完成（$code），请回到应用重试。"
            }
            return pageOf(title = "登录未完成", message = message)
        }

        fun pageOf(title: String, message: String): String = """
            <!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>$title · 捷兔</title>
            <style>body{font-family:-apple-system,"Segoe UI",sans-serif;background:#f5f6f8;margin:0;
            display:flex;align-items:center;justify-content:center;min-height:100vh}
            .card{background:#fff;padding:32px 28px;border-radius:12px;
            box-shadow:0 4px 20px rgba(0,0,0,.08);text-align:center;max-width:320px}
            h1{font-size:19px;margin:0 0 10px}p{color:#555;margin:0;font-size:14px;line-height:1.6}</style>
            </head><body><div class="card"><h1>$title</h1>
            <p>$message</p></div></body></html>
        """.trimIndent()
    }
}

/** 供日志使用：把地址里的查询串去掉（ticket 在查询串里）。 */
internal fun String.withoutQuery(): String = substringBefore('?')

/** 端口是不是本机回环（判断社区回调是否已经回到本地）。 */
internal fun isLoopbackHost(host: String?): Boolean {
    val value = host?.lowercase(Locale.US) ?: return false
    return value == "127.0.0.1" || value == "localhost" || value == "::1" || value == "[::1]"
}
