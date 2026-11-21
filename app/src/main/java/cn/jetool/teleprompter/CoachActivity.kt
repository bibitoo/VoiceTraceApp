package cn.jetool.teleprompter

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 实时陪练：16kHz PCM 每 2.5 秒切片上传，服务端逐片转写并给即时提醒，
 * 结束后汇总语速稳定性 / 填充词 / 语调变化。
 *
 * 延迟约一个分片（2.5 秒），不是逐字实时——手机端无法稳定做到逐字级 ASR。
 */
class CoachActivity : AppCompatActivity() {

    private lateinit var screen: Screen
    private lateinit var transcriptBox: LinearLayout
    private lateinit var tipsText: TextView
    private lateinit var toggleBtn: android.widget.Button

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())
    // 从练声计划进入时带上的任务 id；完成一次练习后回调打卡（只报一次）
    private val planTaskId by lazy { TaskReporter.from(intent) }
    private var taskReported = false

    private fun reportTask(score: Double? = null, duration: Double? = null, note: String = "") {
        if (taskReported) return
        taskReported = true
        TaskReporter.finish(this, planTaskId, score = score, duration = duration, note = note)
    }

    private val uploader = Executors.newSingleThreadExecutor()
    private val chunkRecorder = ChunkRecorder(sampleRate = 16000, chunkMillis = 3500)

    private var coachToken: String? = null
    private var scriptId: Int? = null
    private var scriptContent = ""
    private var scriptTitle = ""
    private lateinit var scriptPanel: ScriptPanel
    private lateinit var titleView: TextView

    private var elapsed = 0
    private var ticker: Runnable? = null
    private val pending = AtomicBoolean(false)

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCoach() else toast("需要麦克风权限才能陪练")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screen = UiKit.build(this, getString(R.string.coach_title)) { finish() }
        resolveScript()
        buildUi()
    }

    private fun resolveScript() {
        val id = prefs.getString("currentScriptId", null)
        val script = id?.let { ScriptStore.get(this, it) }
        if (script != null) {
            scriptTitle = script.title
            scriptContent = script.content
        } else {
            scriptContent = prefs.getString("lastText", "").orEmpty()
            scriptTitle = ScriptStore.guessTitle(scriptContent)
        }
    }

    private fun buildUi() {
        val pickerRow = UiKit.hbox(this)
        pickerRow.addView(android.widget.TextView(this).apply {
            text = getString(R.string.label_script_pick)
            textSize = 14f
        })
        pickerRow.addView(UiKit.scriptPicker(this, prefs.getString("currentScriptId", null)) { id ->
            switchScript(id)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        screen.content.addView(pickerRow)

        titleView = UiKit.body(this, scriptTitle.ifBlank { "自由表达（未选稿件）" }, 16f)
        screen.content.addView(titleView)
        scriptPanel = UiKit.scriptPanel(this, scriptContent, collapsedHeightDp = 200)
        scriptPanel.visibility = if (scriptContent.isNotBlank()) android.view.View.VISIBLE
        else android.view.View.GONE
        screen.content.addView(scriptPanel)
        screen.content.addView(UiKit.hint(this,
            if (scriptContent.isNotBlank())
                "开始后会每 3.5 秒上传一段音频，按上面正文朗读，返回转写与即时提醒"
            else
                "当前没有稿件，将按自由表达分析；开始后会每 3.5 秒返回转写与提醒"))

        toggleBtn = UiKit.button(this, "● 开始陪练") { if (coachToken != null) stopCoach() else ensureMic() }
        screen.content.addView(toggleBtn)

        tipsText = UiKit.hint(this, "")
        screen.content.addView(tipsText)

        screen.content.addView(UiKit.sectionTitle(this, "实时转写"))
        transcriptBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        screen.content.addView(transcriptBox)

        screen.content.addView(UiKit.sectionTitle(this, "陪练总结"))
        summaryBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        screen.content.addView(summaryBox)
    }

    private lateinit var summaryBox: LinearLayout

    /** 页面内切换稿件；选「当前草稿」且草稿为空时自动变为自由表达 */
    private fun switchScript(id: String?) {
        if (coachToken != null) {
            toast("请先结束本次陪练再换稿")
            return
        }
        if (id == null) {
            scriptContent = prefs.getString("lastText", "").orEmpty()
            scriptTitle = ScriptStore.guessTitle(scriptContent)
            prefs.edit().remove("currentScriptId").apply()
        } else {
            val script = ScriptStore.get(this, id) ?: return
            scriptContent = script.content
            scriptTitle = script.title
            prefs.edit().putString("currentScriptId", id).apply()
        }
        titleView.text = scriptTitle.ifBlank { "自由表达（未选稿件）" }
        scriptPanel.setContent(scriptContent)
        scriptPanel.visibility = if (scriptContent.isNotBlank()) android.view.View.VISIBLE
        else android.view.View.GONE
        screen.status.text = "已切换稿件：${scriptTitle.ifBlank { "自由表达" }}"
    }

    private fun backendUrl(): String = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
    private fun backendToken(): String = prefs.getString("analysisToken", "").orEmpty().trim()

    private fun ensureMic() {
        if (backendUrl().isEmpty()) {
            toast(getString(R.string.training_need_backend))
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) startCoach() else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startCoach() {
        if (coachToken != null) return
        val base = backendUrl()
        val token = backendToken()
        screen.status.text = "创建陪练会话…"
        toggleBtn.isEnabled = false
        transcriptBox.removeAllViews()
        summaryBox.removeAllViews()
        tipsText.text = ""

        // 有稿件时先同步到后台，便于按稿件比对（可选失败不阻塞）
        Thread {
            var sid: Int? = null
            if (scriptContent.isNotBlank()) {
                val s = AnalysisClient.ensureScript(
                    base, token, scriptTitle, "news_broadcast", "chinese", scriptContent
                )
                if (s.ok) sid = s.value
            }
            val r = AnalysisClient.coachStart(base, token, sid)
            ui.post {
                toggleBtn.isEnabled = true
                if (!r.ok) {
                    screen.status.text = "创建会话失败：${r.error}"
                    return@post
                }
                scriptId = sid
                coachToken = r.value
                toggleBtn.text = "■ 结束陪练"
                elapsed = 0
                startTicker()
                beginCapture()
            }
        }.start()
    }

    private fun startTicker() {
        stopTicker()
        val r = object : Runnable {
            override fun run() {
                elapsed += 1
                screen.status.text = "陪练中… ${RecordingStore.formatDuration(elapsed * 1000L)}"
                ui.postDelayed(this, 1000)
            }
        }
        ticker = r
        ui.post(r)
    }

    private fun stopTicker() {
        ticker?.let { ui.removeCallbacks(it) }
        ticker = null
    }

    private fun beginCapture() {
        val ok = chunkRecorder.start(object : ChunkRecorder.Listener {
            override fun onChunk(pcm: ByteArray, elapsedSeconds: Double) {
                uploadChunk(pcm, elapsedSeconds)
            }

            override fun onLevel(level: Float) {
                // 电平可用于后续画条，这里先只更新状态文字强度
            }

            override fun onError(message: String) {
                ui.post { screen.status.text = message }
            }
        })
        if (!ok) {
            coachToken = null
            toggleBtn.text = "● 开始陪练"
            stopTicker()
        }
    }

    private fun uploadChunk(pcm: ByteArray, elapsedSeconds: Double) {
        val token = coachToken ?: return
        if (pending.get()) return
        pending.set(true)
        val base = backendUrl()
        val apiToken = backendToken()
        uploader.execute {
            val r = AnalysisClient.coachChunk(base, apiToken, token, pcm, 16000, elapsedSeconds)
            pending.set(false)
            ui.post {
                if (r.ok) {
                    val o = r.value!!
                    if (o.optBoolean("skipped", false)) return@post
                    appendSegment(o)
                } else {
                    tipsText.text = "分片失败：${r.error}"
                }
            }
        }
    }

    private fun appendSegment(o: JSONObject) {
        val text = o.optString("text")
        val rate = o.optDouble("rate", 0.0)
        val start = o.optDouble("start", 0.0)
        // org.json 的 optString 会把 JSON null 转成字符串 "null"，这里过滤掉
        val asrError = o.optString("asr_error").takeIf { it != "null" } ?: ""
        val energy = o.optDouble("energy", 0.0)

        // 转写失败时显示真实原因，避免让人误以为"没说话"
        val shown = when {
            text.isNotBlank() -> text
            asrError.isNotBlank() -> "（转写失败：$asrError）"
            energy < 0.005 -> "（这段几乎没有声音：能量 $energy）"
            else -> "（有声音但未识别出文字）"
        }
        val line = UiKit.body(this,
            String.format("【%.1fs】%s  ·  %.0f 字/分", start, shown, rate),
            13f)
        transcriptBox.addView(line)

        val tips = o.optJSONArray("tips")
        if (tips != null && tips.length() > 0) {
            val sb = StringBuilder()
            for (i in 0 until tips.length()) {
                if (sb.isNotEmpty()) sb.append("   ")
                sb.append("· ").append(tips.optString(i))
            }
            tipsText.text = sb.toString()
            tipsText.setTextColor(UiKit.warn())
        }
    }

    private fun stopCoach() {
        val token = coachToken ?: return
        coachToken = null
        stopTicker()
        chunkRecorder.stop()
        toggleBtn.text = "● 开始陪练"
        toggleBtn.isEnabled = false
        screen.status.text = "正在汇总…"
        val base = backendUrl()
        val apiToken = backendToken()
        Thread {
            val r = AnalysisClient.coachFinish(base, apiToken, token)
            ui.post {
                toggleBtn.isEnabled = true
                if (r.ok) {
                    screen.status.text = "陪练结束"
                    renderSummary(r.value!!)
                    reportTask(
                        score = (r.value!!.optDouble("score", 0.0) * 100).takeIf { it > 0 },
                        note = "实时陪练完成"
                    )
                } else {
                    screen.status.text = "汇总失败：${r.error}"
                }
            }
        }.start()
    }

    private fun renderSummary(o: JSONObject) {
        summaryBox.removeAllViews()
        summaryBox.addView(UiKit.metricRow(this, "综合分",
            String.format("%.0f", o.optDouble("score", 0.0) * 100)))
        summaryBox.addView(UiKit.metricRow(this, "平均语速",
            String.format("%.0f 字/分", o.optDouble("avg_rate", 0.0))))
        summaryBox.addView(UiKit.metricRow(this, "语速稳定性",
            String.format("%.0f%%", o.optDouble("rate_stability", 0.0) * 100)))
        summaryBox.addView(UiKit.metricRow(this, "填充词", "${o.optInt("filler_count")} 个"))
        summaryBox.addView(UiKit.metricRow(this, "语调变化",
            String.format("%.0f%%", o.optDouble("pitch_variety", 0.0) * 100)))
        summaryBox.addView(UiKit.metricRow(this, "片段数", "${o.optInt("utterance_count")}"))

        val moments = o.optJSONArray("moments")
        if (moments != null && moments.length() > 0) {
            summaryBox.addView(UiKit.sectionTitle(this, "关键时刻"))
            for (i in 0 until minOf(moments.length(), 10)) {
                val m = moments.optJSONObject(i) ?: continue
                summaryBox.addView(UiKit.body(this,
                    String.format("%.1fs %s %s", m.optDouble("time"), m.optString("icon"),
                        m.optString("detail")), 13f))
            }
        }

        // AI 建议可能是数组也可能是分点文本，统一成文本再逐行渲染
        val suggestText = UiKit.textOf(o, "suggestions")
        if (suggestText.isNotBlank()) {
            summaryBox.addView(UiKit.sectionTitle(this, "建议"))
            suggestText.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                summaryBox.addView(UiKit.body(this, if (it.startsWith("·")) it else "· $it", 13f))
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onPause() {
        super.onPause()
        if (coachToken != null) stopCoach()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopTicker()
        chunkRecorder.stop()
        uploader.shutdown()
    }
}
