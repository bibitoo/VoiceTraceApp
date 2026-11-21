package cn.jetool.teleprompter

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * VoiceTrace 后台客户端（所有训练业务都在这里）。
 *
 * 语音识别、评分、训练计划、执行跟踪都由 VoiceTrace 提供；
 * CosyVoice 只负责 TTS 示范音（见 [CosyVoiceClient]）。
 *
 * 与 [AnalysisClient] 一致：HttpURLConnection + org.json，不引入新依赖，
 * 所有方法阻塞，需在工作线程调用。
 */
object VoiceTraceClient {

    class ApiResult<T>(val ok: Boolean, val value: T? = null, val error: String? = null) {
        companion object {
            fun <T> ok(v: T) = ApiResult(true, v)
            fun <T> fail(msg: String) = ApiResult<T>(false, null, msg)
        }
    }

    private const val CONNECT_TIMEOUT = 10_000
    private const val READ_TIMEOUT = 180_000

    /** 只保留 scheme://host:port（同 AnalysisClient.normalizeBase） */
    fun normalizeBase(url: String): String {
        val raw = url.trim()
        if (raw.isEmpty()) return ""
        return try {
            val u = java.net.URI(raw)
            val host = u.host
            if (u.scheme != null && host != null) {
                val port = if (u.port > 0) ":" + u.port else ""
                u.scheme + "://" + host + port
            } else raw.substringBefore('?').trimEnd('/')
        } catch (e: Exception) {
            raw.substringBefore('?').trimEnd('/')
        }
    }

    private fun open(base: String, path: String, method: String): HttpURLConnection =
        (URL(normalizeBase(base) + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT
            readTimeout = READ_TIMEOUT
            setRequestProperty("Accept", "application/json")
        }

    private fun readBody(conn: HttpURLConnection): String =
        (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""

    private fun errorText(code: Int, body: String): String {
        val detail = try {
            JSONObject(body).optString("detail", "")
        } catch (_: Exception) {
            ""
        }
        return "HTTP $code · " + detail.ifBlank { body.take(240) }
    }

    private fun networkError(e: Exception): String = when (e) {
        is java.net.SocketTimeoutException -> "超时：手机与后台不在同一网络，或后台在忙"
        is java.net.ConnectException -> "连不上后台（${e.message}），检查地址与 Wi-Fi"
        is java.net.UnknownHostException -> "地址解析失败：${e.message}"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun getJson(base: String, path: String): ApiResult<JSONObject> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(base, path, "GET")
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

    private fun getArray(base: String, path: String): ApiResult<JSONArray> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(base, path, "GET")
            val code = conn.responseCode
            val body = readBody(conn)
            if (code !in 200..299) return ApiResult.fail(errorText(code, body))
            ApiResult.ok(JSONArray(body))
        } catch (e: Exception) {
            ApiResult.fail(networkError(e))
        } finally {
            conn?.disconnect()
        }
    }

    private fun postForm(
        base: String,
        path: String,
        fields: Map<String, String>
    ): ApiResult<JSONObject> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(base, path, "POST").apply {
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            }
            val form = fields.entries.joinToString("&") { (k, v) ->
                "$k=" + URLEncoder.encode(v, "UTF-8")
            }
            conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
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

    // ---------------- 训练计划 ----------------

    fun plans(base: String, status: String? = null): ApiResult<JSONArray> {
        val q = if (status.isNullOrBlank()) "" else "?status=$status"
        return getArray(base, "/api/plans$q")
    }

    fun createPlan(
        base: String,
        title: String,
        goal: String = "",
        cadence: String = "daily",
        targetMinutes: Int = 10,
        durationDays: Int = 21,
        startDate: String,
        language: String = "chinese",
        scriptId: Int? = null,
        items: String = "",
    ): ApiResult<JSONObject> {
        val fields = mutableMapOf(
            "title" to title,
            "goal" to goal,
            "cadence" to cadence,
            "target_minutes" to targetMinutes.toString(),
            "duration_days" to durationDays.toString(),
            "start_date" to startDate,
            "language" to language,
        )
        if (scriptId != null) fields["script_id"] = scriptId.toString()
        if (items.isNotBlank()) fields["items"] = items
        return postForm(base, "/api/plans", fields)
    }

    fun planDetail(base: String, planId: Int): ApiResult<JSONObject> =
        getJson(base, "/api/plans/$planId")

    fun setPlanStatus(base: String, planId: Int, status: String): ApiResult<JSONObject> =
        postForm(base, "/api/plans/$planId/status", mapOf("status" to status))

    fun deletePlan(base: String, planId: Int): ApiResult<JSONObject> {
        var conn: HttpURLConnection? = null
        return try {
            conn = open(base, "/api/plans/$planId", "DELETE")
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

    // ---------------- 任务 / 跟踪 ----------------

    fun todayTasks(base: String): ApiResult<JSONObject> = getJson(base, "/api/tasks/today")

    fun completeTask(
        base: String,
        taskId: Int,
        score: Double? = null,
        duration: Double? = null,
        note: String = "",
    ): ApiResult<JSONObject> {
        val fields = mutableMapOf("note" to note)
        if (score != null) fields["score"] = score.toString()
        if (duration != null) fields["duration"] = duration.toString()
        return postForm(base, "/api/tasks/$taskId/complete", fields)
    }

    fun skipTask(base: String, taskId: Int, note: String = ""): ApiResult<JSONObject> =
        postForm(base, "/api/tasks/$taskId/skip", mapOf("note" to note))

    /**
     * 把 App 的合成设置同步给后台，让网页端「听标准」与 App 用同一套 TTS。
     * 后台写入 data/tts_config.json，优先于 .env，无需重启。
     */
    fun updateTtsSettings(
        base: String,
        backend: String,
        cosyUrl: String,
        voice: String,
    ): ApiResult<JSONObject> = postForm(
        base, "/api/settings/tts",
        mapOf("backend" to backend, "cosy_url" to cosyUrl, "cosy_voice" to voice)
    )

    fun ttsSettings(base: String): ApiResult<JSONObject> = getJson(base, "/api/settings/tts")

    fun trackingSummary(base: String, days: Int = 14): ApiResult<JSONObject> =
        getJson(base, "/api/tracking/summary?days=$days")

    fun logs(base: String, limit: Int = 10): ApiResult<JSONArray> =
        getArray(base, "/api/tracking/logs?limit=$limit")

    // ---------------- 跟读评分 ----------------

    fun readAlongScore(
        base: String,
        text: String,
        language: String,
        audio: File,
        category: String = "",
        planId: Int? = null,
        taskId: Int? = null,
        writeLog: Boolean = true,
    ): ApiResult<JSONObject> {
        if (!audio.exists() || audio.length() <= 44) return ApiResult.fail("录音文件不存在或为空")
        val boundary = "----VTReadAlong${System.currentTimeMillis()}"
        var conn: HttpURLConnection? = null
        return try {
            conn = open(base, "/api/readalong/score?write_log=$writeLog", "POST").apply {
                doOutput = true
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            conn.outputStream.use { out ->
                writeField(out, boundary, "text", text)
                writeField(out, boundary, "language", language)
                if (category.isNotBlank()) writeField(out, boundary, "category", category)
                if (planId != null) writeField(out, boundary, "plan_id", planId.toString())
                if (taskId != null) writeField(out, boundary, "task_id", taskId.toString())
                writeFile(out, boundary, "file", audio.name, "audio/wav", audio)
                out.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }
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

    private fun writeField(out: OutputStream, boundary: String, name: String, value: String) {
        val sb = StringBuilder()
        sb.append("--").append(boundary).append("\r\n")
        sb.append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n")
        sb.append("Content-Type: text/plain; charset=utf-8\r\n\r\n")
        sb.append(value).append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeFile(
        out: OutputStream,
        boundary: String,
        name: String,
        fileName: String,
        mime: String,
        file: File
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
}

/**
 * CosyVoice 能力服务客户端：只做 TTS 与音色列表。
 *
 * /tts 返回裸 PCM(s16le, 单声道) + 响应头 X-Sample-Rate，
 * 这里把它包成标准 WAV 落盘，方便 MediaPlayer 播放和时长解析。
 */
object CosyVoiceClient {

    class Result<T>(val ok: Boolean, val value: T? = null, val error: String? = null) {
        companion object {
            fun <T> ok(v: T) = Result(true, v)
            fun <T> fail(msg: String) = Result<T>(false, null, msg)
        }
    }

    data class Voices(val model: String, val sampleRate: Int, val ids: List<String>, val defaultId: String)

    /** 只保留 scheme://host:port（同 AnalysisClient.normalizeBase） */
    fun normalizeBase(url: String): String {
        val raw = url.trim()
        if (raw.isEmpty()) return ""
        return try {
            val u = java.net.URI(raw)
            val host = u.host
            if (u.scheme != null && host != null) {
                val port = if (u.port > 0) ":" + u.port else ""
                u.scheme + "://" + host + port
            } else raw.substringBefore('?').trimEnd('/')
        } catch (e: Exception) {
            raw.substringBefore('?').trimEnd('/')
        }
    }

    fun voices(base: String): Result<Voices> {
        if (normalizeBase(base).isEmpty()) return Result.fail("未配置 CosyVoice 地址")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(normalizeBase(base) + "/voices").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 10_000
            }
            val code = conn.responseCode
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            if (code !in 200..299) return Result.fail("HTTP $code")
            val o = JSONObject(body)
            val arr = o.optJSONArray("voices") ?: JSONArray()
            val ids = (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
            }
            Result.ok(
                Voices(
                    model = o.optString("model", ""),
                    sampleRate = o.optInt("sampleRate", 24000),
                    ids = ids,
                    defaultId = if (ids.contains("test")) "test" else ids.firstOrNull() ?: "",
                )
            )
        } catch (e: Exception) {
            Result.fail(e.message ?: "连接失败")
        } finally {
            conn?.disconnect()
        }
    }

    /** 合成示范音 → 写成 WAV，返回实际采样率 */
    fun synthesize(
        base: String,
        text: String,
        voice: String,
        speed: Double,
        out: File,
    ): Result<Int> {
        if (normalizeBase(base).isEmpty()) return Result.fail("未配置 CosyVoice 地址")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(normalizeBase(base) + "/tts").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 120_000
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            }
            val form = listOf(
                "tts_text" to text,
                "voice" to voice,
                "stream" to "0",
                "speed" to speed.toString(),
            ).joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }
            conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                return Result.fail("HTTP $code · " + err.take(200))
            }
            val sr = conn.getHeaderField("X-Sample-Rate")?.toIntOrNull() ?: 24000
            val pcm = conn.inputStream.use { it.readBytes() }
            if (pcm.size <= 2) return Result.fail("合成结果为空")

            out.parentFile?.mkdirs()
            out.outputStream().use { it.write(wrapWav(pcm, sr)) }
            Result.ok(sr)
        } catch (e: Exception) {
            Result.fail(e.message ?: "合成失败")
        } finally {
            conn?.disconnect()
        }
    }

    /** 裸 PCM(s16le 单声道) 包成 44 字节头的标准 WAV */
    private fun wrapWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val header = ByteArray(44)
        fun putInt(off: Int, v: Int) {
            header[off] = (v and 0xFF).toByte()
            header[off + 1] = ((v shr 8) and 0xFF).toByte()
            header[off + 2] = ((v shr 16) and 0xFF).toByte()
            header[off + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun putShort(off: Int, v: Int) {
            header[off] = (v and 0xFF).toByte()
            header[off + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val dataLen = pcm.size
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(header, 0)
        putInt(4, 36 + dataLen)
        "WAVE".toByteArray(Charsets.US_ASCII).copyInto(header, 8)
        "fmt ".toByteArray(Charsets.US_ASCII).copyInto(header, 12)
        putInt(16, 16)          // PCM 子块大小
        putShort(20, 1)         // PCM
        putShort(22, 1)         // 单声道
        putInt(24, sampleRate)
        putInt(28, sampleRate * 2)
        putShort(32, 2)         // block align
        putShort(34, 16)        // bits
        "data".toByteArray(Charsets.US_ASCII).copyInto(header, 36)
        putInt(40, dataLen)
        return header + pcm
    }
}
