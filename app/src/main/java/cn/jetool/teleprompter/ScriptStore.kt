package cn.jetool.teleprompter

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** 一篇提词文稿 */
data class Script(
    val id: String,
    val title: String,
    val content: String,
    val updatedAt: Long
)

/**
 * 文稿本地存储：应用私有目录下的 scripts.json。
 * 结构简单、便于阅读与备份，文稿数量级不大，整体读写即可。
 */
object ScriptStore {

    private const val FILE_NAME = "scripts.json"

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    @Synchronized
    fun list(context: Context): List<Script> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                if (id.isBlank()) {
                    null
                } else {
                    Script(
                        id = id,
                        title = o.optString("title", "未命名文稿"),
                        content = o.optString("content", ""),
                        updatedAt = o.optLong("updatedAt", 0L)
                    )
                }
            }.sortedByDescending { it.updatedAt }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun get(context: Context, id: String): Script? = list(context).firstOrNull { it.id == id }

    @Synchronized
    fun save(context: Context, script: Script): Boolean {
        val all = list(context).toMutableList()
        val index = all.indexOfFirst { it.id == script.id }
        if (index >= 0) all[index] = script else all.add(script)
        return write(context, all)
    }

    /** 批量写入（拆分文稿时用），一次落盘避免多次读写 */
    @Synchronized
    fun addAll(context: Context, scripts: List<Script>): Boolean {
        if (scripts.isEmpty()) return true
        val all = list(context).toMutableList()
        scripts.forEach { incoming ->
            val index = all.indexOfFirst { it.id == incoming.id }
            if (index >= 0) all[index] = incoming else all.add(incoming)
        }
        return write(context, all)
    }

    /**
     * 按段落切分文本。
     *
     * 优先用空行分段（真正的段落边界）；整篇没有空行时退回到单换行；
     * 再不济按句号切，保证长稿也能拆出多篇。
     */
    fun splitParagraphs(content: String): List<String> {
        val text = content.replace("\r\n", "\n").trim()
        if (text.isEmpty()) return emptyList()

        fun clean(parts: List<String>) =
            parts.map { it.trim() }.filter { it.isNotEmpty() }

        var parts = clean(text.split(Regex("\n\\s*\n+")))
        if (parts.size <= 1) parts = clean(text.split("\n"))
        if (parts.size <= 1) {
            parts = clean(text.split(Regex("(?<=[。！？!?])")))
                .chunked(3).map { it.joinToString("") }   // 三句一段，避免碎成一条条
        }
        return parts
    }

    @Synchronized
    fun rename(context: Context, id: String, title: String): Boolean {
        val all = list(context).toMutableList()
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return false
        all[index] = all[index].copy(title = title)
        return write(context, all)
    }

    @Synchronized
    fun delete(context: Context, id: String): Boolean {
        val all = list(context).filterNot { it.id == id }
        return write(context, all)
    }

    private fun write(context: Context, scripts: List<Script>): Boolean = try {
        val arr = JSONArray()
        scripts.sortedByDescending { it.updatedAt }.forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("title", s.title)
                    put("content", s.content)
                    put("updatedAt", s.updatedAt)
                }
            )
        }
        file(context).writeText(arr.toString(), Charsets.UTF_8)
        true
    } catch (e: Exception) {
        false
    }

    fun newId(): String = UUID.randomUUID().toString()

    /** 取首行正文作为默认标题 */
    fun guessTitle(content: String): String {
        val first = content.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?: return "未命名文稿"
        val cleaned = first.trimStart('#', '*', '-', '·', ' ', '　', '“', '"', '「')
            .trimEnd('”', '"', '」')
        return when {
            cleaned.isBlank() -> "未命名文稿"
            cleaned.length <= 16 -> cleaned
            else -> cleaned.take(16) + "…"
        }
    }

    /** 列表里显示的一行摘要 */
    fun summary(content: String): String {
        val text = content.replace(Regex("\\s+"), " ").trim()
        return when {
            text.isEmpty() -> "（空白文稿）"
            text.length <= 60 -> text
            else -> text.take(60) + "…"
        }
    }

    fun formatTime(millis: Long): String {
        if (millis <= 0L) return ""
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
    }
}
