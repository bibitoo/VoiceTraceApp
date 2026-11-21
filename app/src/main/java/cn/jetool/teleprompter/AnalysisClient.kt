package cn.jetool.teleprompter

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * VoiceTrace 分析后台客户端（REST）。
 *
 * 与 LlmClient 一样使用 HttpURLConnection，不引入 OkHttp/协程，
 * 保持项目零额外依赖。所有方法都是阻塞调用，需在工作线程执行。
 *
 * 后台接口约定（VoiceTrace webapp）：
 *   GET  /api/health
 *   GET  /api/scripts                     → 稿件列表
 *   POST /api/scripts (form)              → 新建稿件，返回 {id,...}
 *   POST /api/recordings (multipart)      → 上传录音，返回 {id,duration,...}
 *   POST /api/recordings/{id}/analyze     → ?async=true 返回 {job_id}
 *   GET  /api/jobs/{job_id}               → {status, position, elapsed, result, error}
 *   POST /api/recordings/{id}/feedback    → {summary, suggestions, drills, source}
 *   GET  /api/jobs                        → 队列状态（用于提示）
 */
object AnalysisClient {

    class ApiResult<T>(val ok: Boolean, val value: T? = null, val error: String? = null) {
        companion object {
            fun <T> ok(v: T) = ApiResult(true, v)
            fun <T> fail(msg: String) = ApiResult<T>(false, null, msg)
        }
    }

    /** 分析结果的轮询快照 */
    data class JobState(
        val status: String,
        val position: Int,
        val elapsed: Double,
        val result: JSONObject?,
        val error: String?
    ) {
        val isDone: Boolean get() = status == "succeeded" || status == "failed"
    }

    private const val CONNECT_TIMEOUT = 12_000
    private const val READ_TIMEOUT = 300_000

    /** 只保留 scheme://host:port。
     *  JetDesk 复制来的入口常带路径与口令（如 http://192.168.0.16:39300/?key=jetool），
     *  直接当基址拼会变成 …/?key=jetool/api/health，拿到首页 HTML，表现为「连接错误」。 */
    fun normalizeBase(url: String): String {
        val raw = url.trim()
        if (raw.isEmpty()) return ""
        return try {
            val u = java.net.URI(raw)
            val host = u.host
            if (u.scheme != null && host != null) {
                val port = if (u.port > 0) ":" + u.port else ""
                u.scheme + "://" + host + port
            } else {
                raw.substringBefore('?').trimEnd('/')
            }
        } catch (e: Exception) {
            raw.substringBefore('?').trimEnd('/')
        }
    }

    /** 从入口地址里取出 ?key=（桌面给的无头客户端口令），没有就返回空串 */
    fun keyFromUrl(url: String): String = try {
        val q = java.net.URI(url.trim()).rawQuery ?: ""
        val hit = q.split("&").firstOrNull { it.startsWith("key=") }
        if (hit == null) "" else java.net.URLDecoder.decode(hit.substringAfter("key="), "UTF-8")
    } catch (e: Exception) {
        ""
    }

    private fun open(
        baseUrl: String,
        path: String,
        method: String,
        token: String,
        contentType: String? = null
    ): HttpURLConnection {
        val conn = (URL(normalizeBase(baseUrl) + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT
            readTimeout = READ_TIMEOUT
            setRequestProperty("Accept", "application/json")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
            if (contentType != null) setRequestProperty("Content-Type", contentType)
        }
        return conn
    }

    private fun readBody(conn: HttpURLConnection): String =
        (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""

    private fun errorText(code: Int, body: String): String {
        // 优先取后台的 {"detail": "..."}，否则截断原始响应
        val detail = try {
            JSONObject(body).optString("detail", "")
        } catch (_: Exception) {
            ""
        }
        val msg = detail.ifBlank { body.take(300) }
        return "HTTP $code · $msg"
    }

    // ---------------- 健康检查 ----------------

    data class Health(
        val version: String,
        val asrBackend: String,
        val asrDetail: String,
        val llmConfigured: Boolean,
        val https: Boolean,
        val maxRecordSeconds: Int
    )

    fun health(baseUrl: String, token: String): ApiResult<Health> {
        if (normalizeBase(baseUrl).isEmpty()) return ApiResult.fail("未配置分析后台地址")
        var conn: HttpURLConnection? = null
        return try {
            // 健康检查不该等太久
            conn = (URL(normalizeBase(baseUrl) + "/api/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("Accept", "application/json")
                if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
            }
            val code = conn.responseCode
            val body = readBody(conn)
            if (code !in 200..299) return ApiResult.fail(errorText(code, body))
            val o = JSONObject(body)
            val asr = o.optJSONObject("asr")
            ApiResult.ok(
                Health(
                    version = o.optString("version", "?"),
                    asrBackend = asr?.optString("backend", "?") ?: "?",
                    asrDetail = asr?.optString("detail", "") ?: "",
                    llmConfigured = o.optBoolean("llm_configured", false),
                    https = o.optBoolean("https", false),
                    maxRecordSeconds = o.optInt("max_record_seconds", 300)
                )
            )
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    // ---------------- 稿件同步 ----------------

    /**
     * 确保后台存在与本地文稿内容一致的稿件，返回后台 script_id。
     * 先按标题+正文匹配，避免重复创建。
     */
    fun ensureScript(
        baseUrl: String,
        token: String,
        title: String,
        category: String,
        language: String,
        content: String
    ): ApiResult<Int> {
        if (content.isBlank()) return ApiResult.fail("文稿内容为空，无法分析")

        // 1) 先查已有
        var conn: HttpURLConnection? = null
        try {
            conn = open(baseUrl, "/api/scripts", "GET", token)
            val code = conn.responseCode
            val body = readBody(conn)
            if (code in 200..299) {
                val arr = JSONArray(body)
                var sameContentId = -1
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val sameTitle = o.optString("title") == title
                    val sameContent = o.optString("content") == content
                    val id = o.optInt("id", -1)
                    if (id <= 0) continue
                    // 标题+正文都相同 → 直接复用
                    if (sameTitle && sameContent) return ApiResult.ok(id)
                    // 正文完全相同但标题改过 → 也复用，避免同一篇稿子生成多份后台记录
                    if (sameContent && sameContentId < 0) sameContentId = id
                }
                if (sameContentId > 0) return ApiResult.ok(sameContentId)
            }
        } catch (_: Exception) {
            // 查询失败不致命，继续尝试创建
        } finally {
            conn?.disconnect()
        }

        // 2) 创建
        return try {
            conn = open(
                baseUrl, "/api/scripts", "POST", token,
                "application/x-www-form-urlencoded; charset=utf-8"
            ).apply { doOutput = true }
            val form = listOf(
                "title" to title.ifBlank { "未命名稿件" },
                "category" to category,
                "language" to language,
                "content" to content
            ).joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
            conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val body = readBody(conn)
            if (code !in 200..299) return ApiResult.fail(errorText(code, body))
            val id = JSONObject(body).optInt("id", -1)
            if (id <= 0) ApiResult.fail("后台未返回稿件 ID") else ApiResult.ok(id)
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    // ---------------- 上传录音 ----------------

    fun uploadRecording(
        baseUrl: String,
        token: String,
        scriptId: Int,
        file: File
    ): ApiResult<Int> {
        if (!file.exists() || file.length() <= 44) {
            return ApiResult.fail("录音文件不存在或内容为空")
        }
        val boundary = "----VTBoundary${System.currentTimeMillis()}"
        var conn: HttpURLConnection? = null
        return try {
            conn = open(
                baseUrl,
                "/api/recordings?analyze=false",
                "POST",
                token,
                "multipart/form-data; boundary=$boundary"
            ).apply { doOutput = true }

            conn.outputStream.use { out ->
                writeField(out, boundary, "script_id", scriptId.toString())
                writeFile(out, boundary, "file", file.name, "audio/wav", file)
                out.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }

            val code = conn.responseCode
            val body = readBody(conn)
            if (code !in 200..299) return ApiResult.fail(errorText(code, body))
            val id = JSONObject(body).optInt("id", -1)
            if (id <= 0) ApiResult.fail("后台未返回录音 ID") else ApiResult.ok(id)
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    private fun writeField(out: OutputStream, boundary: String, name: String, value: String) {
        val sb = StringBuilder()
        sb.append("--").append(boundary).append("\r\n")
        sb.append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n")
        sb.append("Content-Type: text/plain; charset=utf-8\r\n\r\n")
        sb.append(value).append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeFile(
        out: OutputStream, boundary: String, name: String,
        fileName: String, mime: String, file: File
    ) {
        val head = StringBuilder()
        head.append("--").append(boundary).append("\r\n")
        head.append("Content-Disposition: form-data; name=\"").append(name)
            .append("\"; filename=\"").append(fileName).append("\"\r\n")
        head.append("Content-Type: ").append(mime).append("\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        file.inputStream().use { it.copyTo(out, 64 * 1024) }
        out.write("\r\n".toByteArray(Charsets.UTF_8))
    }

    // ---------------- 触发分析 / 轮询 ----------------

    fun startAnalyze(
        baseUrl: String,
        token: String,
        recordingId: Int,
        denoise: Boolean
    ): ApiResult<String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(
                baseUrl,
                "/api/recordings/$recordingId/analyze?async=true&denoise=$denoise",
                "POST",
                token
            )
            val code = conn.responseCode
            val body = readBody(conn)
            if (code !in 200..299) return ApiResult.fail(errorText(code, body))
            val jobId = JSONObject(body).optString("job_id", "")
            if (jobId.isBlank()) ApiResult.fail("后台未返回任务 ID") else ApiResult.ok(jobId)
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    fun job(baseUrl: String, token: String, jobId: String): ApiResult<JobState> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(baseUrl, "/api/jobs/$jobId", "GET", token)
            val code = conn.responseCode
            val body = readBody(conn)
            if (code !in 200..299) return ApiResult.fail(errorText(code, body))
            val o = JSONObject(body)
            val status = o.optString("status", "pending")
            ApiResult.ok(
                JobState(
                    status = status,
                    position = o.optInt("position", 0),
                    elapsed = o.optDouble("elapsed", 0.0),
                    result = o.optJSONObject("result"),
                    error = if (o.isNull("error")) null else o.optString("error")
                )
            )
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    // ---------------- AI 建议 ----------------

    fun feedback(baseUrl: String, token: String, recordingId: Int): ApiResult<JSONObject> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(
                baseUrl,
                "/api/recordings/$recordingId/feedback?use_llm=true",
                "POST",
                token
            )
            val code = conn.responseCode
            val body = readBody(conn)
            if (code !in 200..299) return ApiResult.fail(errorText(code, body))
            ApiResult.ok(JSONObject(body))
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }


    // ---------------- 通用请求辅助 ----------------

    private fun postForm(
        baseUrl: String,
        path: String,
        token: String,
        fields: Map<String, String>
    ): ApiResult<JSONObject> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(
                baseUrl, path, "POST", token,
                "application/x-www-form-urlencoded; charset=utf-8"
            ).apply { doOutput = true }
            val body = fields.entries.joinToString("&") { (k, v) ->
                "$k=" + URLEncoder.encode(v, "UTF-8")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = readBody(conn)
            if (code !in 200..299) ApiResult.fail(errorText(code, text))
            else ApiResult.ok(JSONObject(text.ifBlank { "{}" }))
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    private fun postMultipart(
        baseUrl: String,
        path: String,
        token: String,
        fields: Map<String, String>,
        fileField: String? = null,
        fileName: String? = null,
        mime: String = "application/octet-stream",
        bytes: ByteArray? = null,
        readTimeoutMs: Int = READ_TIMEOUT
    ): ApiResult<JSONObject> {
        val boundary = "----VTBoundary${System.currentTimeMillis()}"
        var conn: HttpURLConnection? = null
        return try {
            conn = open(
                baseUrl, path, "POST", token,
                "multipart/form-data; boundary=$boundary"
            ).apply {
                doOutput = true
                this.readTimeout = readTimeoutMs
            }
            conn.outputStream.use { out ->
                for ((k, v) in fields) writeField(out, boundary, k, v)
                if (fileField != null && bytes != null) {
                    writeBytes(out, boundary, fileField, fileName ?: "blob.bin", mime, bytes)
                }
                out.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }
            val code = conn.responseCode
            val text = readBody(conn)
            if (code !in 200..299) ApiResult.fail(errorText(code, text))
            else ApiResult.ok(JSONObject(text.ifBlank { "{}" }))
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    private fun writeBytes(
        out: OutputStream, boundary: String, name: String,
        fileName: String, mime: String, bytes: ByteArray
    ) {
        val head = StringBuilder()
        head.append("--").append(boundary).append("\r\n")
        head.append("Content-Disposition: form-data; name=\"").append(name)
            .append("\"; filename=\"").append(fileName).append("\"\r\n")
        head.append("Content-Type: ").append(mime).append("\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.write("\r\n".toByteArray(Charsets.UTF_8))
    }

    private fun getJson(baseUrl: String, path: String, token: String): ApiResult<JSONObject> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(baseUrl, path, "GET", token)
            val code = conn.responseCode
            val text = readBody(conn)
            if (code !in 200..299) ApiResult.fail(errorText(code, text))
            else ApiResult.ok(JSONObject(text.ifBlank { "{}" }))
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    private fun getArray(baseUrl: String, path: String, token: String): ApiResult<JSONArray> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(baseUrl, path, "GET", token)
            val code = conn.responseCode
            val text = readBody(conn)
            if (code !in 200..299) ApiResult.fail(errorText(code, text))
            else ApiResult.ok(JSONArray(text.ifBlank { "[]" }))
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    // ---------------- 运行时设置：把 App 的 LLM 配置下发给后台 ----------------

    /**
     * 把「设置 → 大模型」的配置同步给分析后台。
     *
     * 后台收到后，训练分析的 AI 点评 / 角色扮演 / 台风点评都会优先用这套配置，
     * 没下发时才用后台自己的 .env。传空字符串表示清除（回落到 .env）。
     */
    fun syncLlmSettings(
        baseUrl: String, token: String,
        llmBaseUrl: String, llmApiKey: String, llmModel: String
    ): ApiResult<JSONObject> = postForm(
        baseUrl, "/api/settings/llm", token,
        mapOf(
            "base_url" to llmBaseUrl.trim(),
            "api_key" to llmApiKey.trim(),
            "model" to llmModel.trim()
        )
    )

    fun llmSettingsStatus(baseUrl: String, token: String): ApiResult<JSONObject> =
        getJson(baseUrl, "/api/settings/llm", token)

    // ---------------- 背诵训练（FSRS） ----------------

    fun memoryStats(baseUrl: String, token: String, scriptId: Int?): ApiResult<JSONObject> {
        val q = if (scriptId != null) "?script_id=$scriptId" else ""
        return getJson(baseUrl, "/api/memory/stats$q", token)
    }

    fun memoryCards(baseUrl: String, token: String, scriptId: Int?): ApiResult<JSONArray> {
        val q = if (scriptId != null) "?script_id=$scriptId" else ""
        return getArray(baseUrl, "/api/memory/cards$q", token)
    }

    fun generateCards(
        baseUrl: String, token: String, scriptId: Int, scenario: String
    ): ApiResult<JSONObject> = postForm(
        baseUrl, "/api/memory/cards/generate", token,
        mapOf("script_id" to scriptId.toString(), "scenario" to scenario, "replace" to "false")
    )

    fun reviewCard(
        baseUrl: String, token: String, cardId: String, rating: Int, durationSec: Double
    ): ApiResult<JSONObject> = postForm(
        baseUrl, "/api/memory/cards/${URLEncoder.encode(cardId, "UTF-8")}/review", token,
        mapOf("rating" to rating.toString(), "duration" to String.format("%.1f", durationSec))
    )

    // ---------------- 口音 / 方言检测 ----------------

    fun accentAnalyze(
        baseUrl: String, token: String, recordingId: Int, useLlm: Boolean, weeks: Int
    ): ApiResult<JSONObject> = postForm(
        baseUrl, "/api/accent/analyze", token,
        mapOf(
            "recording_id" to recordingId.toString(),
            "use_llm" to useLlm.toString(),
            "weeks" to weeks.toString()
        )
    )

    // ---------------- 角色扮演 ----------------

    fun roleplayScenes(baseUrl: String, token: String): ApiResult<JSONArray> =
        getArray(baseUrl, "/api/roleplay/scenes", token)

    fun roleplayStart(baseUrl: String, token: String, sceneCode: String): ApiResult<JSONObject> =
        postForm(baseUrl, "/api/roleplay/sessions", token, mapOf("scene_code" to sceneCode))

    fun roleplayTurn(baseUrl: String, token: String, sessionId: Int, text: String):
        ApiResult<JSONObject> = postForm(
        baseUrl, "/api/roleplay/sessions/$sessionId/turn", token, mapOf("text" to text)
    )

    fun roleplayEnd(baseUrl: String, token: String, sessionId: Int): ApiResult<JSONObject> =
        postForm(baseUrl, "/api/roleplay/sessions/$sessionId/end", token, emptyMap())

    // ---------------- 语音识别（录音转文字） ----------------

    fun transcribe(baseUrl: String, token: String, wav: File): ApiResult<String> {
        if (!wav.exists()) return ApiResult.fail("录音文件不存在")
        val bytes = wav.readBytes()
        val r = postMultipart(
            baseUrl, "/api/asr?language=chinese", token,
            fields = emptyMap(),
            fileField = "file", fileName = wav.name, mime = "audio/wav", bytes = bytes,
            readTimeoutMs = 180_000
        )
        return if (r.ok) ApiResult.ok(r.value!!.optString("text", "")) else ApiResult.fail(r.error!!)
    }

    // ---------------- 实时陪练（分片） ----------------

    fun coachStart(baseUrl: String, token: String, scriptId: Int?): ApiResult<String> {
        val fields = mutableMapOf("language" to "chinese")
        if (scriptId != null) fields["script_id"] = scriptId.toString()
        val r = postForm(baseUrl, "/api/coach/session/start", token, fields)
        return if (r.ok) ApiResult.ok(r.value!!.optString("token", "")) else ApiResult.fail(r.error!!)
    }

    fun coachChunk(
        baseUrl: String, token: String, coachToken: String,
        pcm: ByteArray, sampleRate: Int, elapsedSec: Double
    ): ApiResult<JSONObject> = postMultipart(
        baseUrl, "/api/coach/chunk", token,
        fields = mapOf(
            "token" to coachToken,
            "sample_rate" to sampleRate.toString(),
            "elapsed" to String.format("%.1f", elapsedSec)
        ),
        fileField = "file", fileName = "chunk.pcm",
        mime = "application/octet-stream", bytes = pcm,
        readTimeoutMs = 120_000
    )

    fun coachFinish(baseUrl: String, token: String, coachToken: String): ApiResult<JSONObject> =
        postForm(baseUrl, "/api/coach/session/finish", token, mapOf("token" to coachToken))

    // ---------------- 台风训练 ----------------

    fun postureStatus(baseUrl: String, token: String): ApiResult<JSONObject> =
        getJson(baseUrl, "/api/posture/status", token)

    fun postureStart(baseUrl: String, token: String, mode: String): ApiResult<JSONObject> =
        postForm(baseUrl, "/api/posture/session/start?mode=$mode", token, emptyMap())

    fun postureFrame(
        baseUrl: String, token: String, sessionToken: String,
        jpeg: ByteArray, important: Boolean
    ): ApiResult<JSONObject> = postMultipart(
        baseUrl, "/api/posture/session/frame", token,
        fields = mapOf("token" to sessionToken, "important" to important.toString()),
        fileField = "file", fileName = "frame.jpg", mime = "image/jpeg", bytes = jpeg,
        readTimeoutMs = 30_000
    )

    fun postureFinish(baseUrl: String, token: String, sessionToken: String): ApiResult<JSONObject> =
        postForm(baseUrl, "/api/posture/session/finish", token, mapOf("token" to sessionToken))

    fun postureComment(baseUrl: String, token: String, payloadJson: String): ApiResult<JSONObject> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(
                baseUrl, "/api/posture/comment", "POST", token,
                "application/json; charset=utf-8"
            ).apply {
                doOutput = true
                readTimeout = 120_000
            }
            conn.outputStream.use { it.write(payloadJson.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = readBody(conn)
            if (code !in 200..299) ApiResult.fail(errorText(code, text))
            else ApiResult.ok(JSONObject(text.ifBlank { "{}" }))
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    private fun networkError(e: Exception): String = when (e) {
        is java.net.UnknownHostException -> "找不到后台主机，请检查设置里的后台地址"
        is java.net.ConnectException -> "无法连接后台（地址或端口不通），请确认后台已启动"
        is java.net.SocketTimeoutException -> "连接后台超时，请检查网络"
        else -> "${e.javaClass.simpleName}: ${e.message}"
    }
}
