package cn.jetool.teleprompter

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 音素诊断：录音 → 上传 → 字级对齐 + 音素混淆 + 发音评分 + 纠正计划。
 *
 * 音频只用于本次检测，不上传后保留在后台历史里由用户管理。
 */
class AccentActivity : AppCompatActivity() {

    private lateinit var screen: Screen
    private lateinit var resultBox: LinearLayout
    private lateinit var recordBtn: android.widget.Button
    /** 未配置后台服务时的警告提示（页脚） */
    private var backendWarn: TextView? = null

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

    private val recorder by lazy { TrainingRecorder(this) }

    private var scriptTitle = ""
    private var scriptContent = ""
    private lateinit var scriptPanel: ScriptPanel
    private lateinit var titleView: TextView
    private var recording = false
    private var busy = false
    private var startedAt = 0L
    private var ticker: Runnable? = null

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startRecording() else toast("需要麦克风权限才能录音")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screen = UiKit.build(this, getString(R.string.accent_title)) { finish() }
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
        // 页面内换稿
        val pickerRow = UiKit.hbox(this)
        pickerRow.addView(android.widget.TextView(this).apply {
            text = getString(R.string.label_script_pick)
            textSize = 14f
        })
        pickerRow.addView(UiKit.scriptPicker(this, prefs.getString("currentScriptId", null)) { id ->
            switchScript(id)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        screen.content.addView(pickerRow)

        titleView = UiKit.body(this, scriptTitle.ifBlank { "未命名文稿" }, 16f)
        screen.content.addView(titleView)
        // 口音检测必须照稿朗读，正文始终可见
        scriptPanel = UiKit.scriptPanel(this, scriptContent, collapsedHeightDp = 240)
        screen.content.addView(scriptPanel)
        screen.content.addView(UiKit.hint(this,
            "音素诊断需要对照稿件做字级对齐：请按上面正文逐字朗读，不要自由发挥"))
        screen.content.addView(UiKit.divider(this))

        recordBtn = UiKit.button(this, "● 开始录音") { if (recording) stopAndAnalyze() else ensureMic() }
        screen.content.addView(recordBtn)

        screen.content.addView(UiKit.hint(this,
            "建议朗读 20–40 秒；录音会先上传，再由后台对齐、测声调与韵母混淆"))

        backendWarn = UiKit.body(this, getString(R.string.accent_no_backend), 13f, UiKit.warn())
        screen.content.addView(backendWarn)
        refreshBackendWarn()

        resultBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        screen.content.addView(resultBox)
    }

    /**
     * 页脚的后台状态提示（警告色），三种情况：
     * 1. 没填分析服务地址 → 直接提示去设置里填；
     * 2. 填了但 /api/health 探测不通（服务没起、端口不对、不在同一网络）→ 提示连不上；
     * 3. 探测通过 → 隐藏。
     *
     * 只按「地址是否为空」判断是不够的：服务停了页面却没有任何提示，用户会以为一切正常。
     */
    private fun refreshBackendWarn() {
        val warn = backendWarn ?: return
        val url = backendUrl()
        if (url.isEmpty()) {
            warn.text = getString(R.string.accent_no_backend)
            warn.setTextColor(UiKit.warn())
            warn.visibility = View.VISIBLE
            return
        }
        // 探测期间先收起，避免旧结论闪一下；结果回来再定
        warn.visibility = View.GONE
        val token = backendToken()
        thread(name = "accent-health") {
            val r = AnalysisClient.health(url, token)
            ui.post {
                if (isFinishing || isDestroyed) return@post
                if (backendUrl().trim().trimEnd('/') != url) return@post   // 期间改过地址，以新的一次为准
                if (r.ok) {
                    warn.visibility = View.GONE
                } else {
                    val why = (r.error ?: "连接失败").trim().trimEnd('。')
                    warn.text = getString(R.string.accent_backend_unreachable, url, why)
                    warn.setTextColor(UiKit.warn())
                    warn.visibility = View.VISIBLE
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBackendWarn()
    }

    /** 页面内切换稿件 */
    private fun switchScript(id: String?) {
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
        titleView.text = scriptTitle.ifBlank { "未命名文稿" }
        scriptPanel.setContent(scriptContent)
        resultBox.removeAllViews()
        screen.status.text = "已切换稿件：${scriptTitle.ifBlank { "当前草稿" }}"
    }

    private fun backendUrl(): String = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
    private fun backendToken(): String = prefs.getString("analysisToken", "").orEmpty().trim()

    private fun ensureMic() {
        if (scriptContent.isBlank()) {
            toast("当前没有文稿内容，无法做音素诊断")
            return
        }
        if (backendUrl().isEmpty()) {
            toast(getString(R.string.training_need_backend))
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) startRecording() else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startRecording() {
        if (recording || busy) return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(RecordingStore.dir(this), "accent_$stamp.wav")
        if (!recorder.start(file)) {
            toast("录音启动失败（检查麦克风权限）")
            return
        }
        recording = true
        startedAt = System.currentTimeMillis()
        recordBtn.text = "■ 停止并检测"
        resultBox.removeAllViews()
        startTicker()
    }

    private fun startTicker() {
        stopTicker()
        val r = object : Runnable {
            override fun run() {
                if (!recording) return
                val sec = (System.currentTimeMillis() - startedAt) / 1000
                screen.status.text = "录音中… ${RecordingStore.formatDuration(sec * 1000)}"
                ui.postDelayed(this, 300)
            }
        }
        ticker = r
        ui.post(r)
    }

    private fun stopTicker() {
        ticker?.let { ui.removeCallbacks(it) }
        ticker = null
    }

    private fun stopAndAnalyze() {
        if (!recording) return
        recording = false
        stopTicker()
        recordBtn.text = "● 开始录音"
        val file = recorder.stop()
        if (file == null || file.length() <= 44) {
            toast("没有录到音频")
            screen.status.text = "就绪"
            return
        }
        if (RecordingStore.durationMillis(file.length()) < 3000) {
            toast("录音太短（建议 20 秒以上才能测出音素问题）")
            screen.status.text = "就绪"
            return
        }
        analyze(file)
    }

    private fun analyze(file: File) {
        if (busy) return
        busy = true
        recordBtn.isEnabled = false
        screen.status.text = "同步文稿并上传…"
        resultBox.removeAllViews()
        val base = backendUrl()
        val token = backendToken()

        thread(name = "accent-analyze") {
            val scriptRes = AnalysisClient.ensureScript(
                base, token, scriptTitle, "news_broadcast", "chinese", scriptContent
            )
            if (!scriptRes.ok) {
                finishWithError(scriptRes.error ?: "同步文稿失败")
                return@thread
            }
            val up = AnalysisClient.uploadRecording(base, token, scriptRes.value!!, file)
            if (!up.ok) {
                finishWithError(up.error ?: "上传失败")
                return@thread
            }
            postStatus("正在做字级对齐 / 声调 / 音素分析（约 5–15 秒）…")
            val res = AnalysisClient.accentAnalyze(base, token, up.value!!, false, 4)
            ui.post {
                busy = false
                recordBtn.isEnabled = true
                if (res.ok) {
                    screen.status.text = "检测完成"
                    render(res.value!!)
                    reportTask(
                        score = res.value!!.optDouble("overall", 0.0).takeIf { it > 0 },
                        note = "音素诊断完成"
                    )
                } else {
                    screen.status.text = "检测失败：${res.error}"
                    resultBox.addView(UiKit.body(this, "检测失败：${res.error}", 14f, UiKit.danger()))
                }
            }
        }
    }

    private fun finishWithError(msg: String) {
        ui.post {
            busy = false
            recordBtn.isEnabled = true
            screen.status.text = msg
        }
    }

    private fun postStatus(msg: String) {
        ui.post { screen.status.text = msg }
    }

    private fun render(result: JSONObject) {
        resultBox.removeAllViews()
        val summary = result.optJSONObject("summary") ?: JSONObject()
        val overall = summary.optDouble("overall", 0.0)
        val grade = summary.optString("grade", "—")

        resultBox.addView(UiKit.sectionTitle(this, "发音评分"))
        val scoreView = UiKit.body(this, String.format(Locale.US, "%.0f 分 · %s", overall, grade), 34f)
        scoreView.setTextColor(if (overall >= 75) UiKit.ok() else if (overall >= 60) UiKit.warn() else UiKit.danger())
        resultBox.addView(scoreView)
        summary.optString("summary").takeIf { it.isNotBlank() }?.let {
            resultBox.addView(UiKit.body(this, it, 14f))
        }
        summary.optString("top_dialect").takeIf { it.isNotBlank() }?.let {
            resultBox.addView(UiKit.hint(this, "最接近的方言画像：$it"))
        }
        resultBox.addView(UiKit.metricRow(this, "漏读率",
            String.format(Locale.US, "%.1f%%", summary.optDouble("missing_rate", 0.0) * 100)))

        // 维度
        val scoreObj = result.optJSONObject("pronunciation_score")
        val dims = scoreObj?.optJSONArray("dimensions")
        if (dims != null && dims.length() > 0) {
            resultBox.addView(UiKit.sectionTitle(this, "评分维度"))
            for (i in 0 until dims.length()) {
                val d = dims.optJSONObject(i) ?: continue
                val name = d.optString("name")
                val score = d.optDouble("score", 0.0)
                val available = d.optBoolean("available", true)
                resultBox.addView(UiKit.metricRow(this, name,
                    if (available) String.format(Locale.US, "%.0f", score) else "不可用"))
                if (available) {
                    resultBox.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                        progress = score.toInt().coerceIn(0, 100)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this@AccentActivity, 6)
                        )
                    })
                }
                d.optString("detail").takeIf { it.isNotBlank() }?.let {
                    resultBox.addView(UiKit.hint(this, it))
                }
            }
        }

        // 音素混淆
        val cats = result.optJSONArray("confusion_categories")
        if (cats != null && cats.length() > 0) {
            resultBox.addView(UiKit.sectionTitle(this, "音素混淆"))
            for (i in 0 until cats.length()) {
                val c = cats.optJSONObject(i) ?: continue
                val name = c.optString("name").ifBlank { c.optString("code") }
                resultBox.addView(UiKit.metricRow(this, name, "${c.optInt("count")} 次"))
            }
        }

        // 纠正计划
        val plan = result.optJSONObject("correction_plan")
        val tasks = plan?.optJSONArray("tasks")
        if (tasks != null && tasks.length() > 0) {
            val weeks = plan.optInt("weeks", 4)
            resultBox.addView(UiKit.sectionTitle(this, "纠正练习计划（${weeks} 周 / ${tasks.length()} 个任务）"))
            plan.optString("dialect_hint").takeIf { it.isNotBlank() }?.let {
                resultBox.addView(UiKit.hint(this, it))
            }
            val perWeek = (tasks.length() + weeks - 1) / weeks
            for (w in 0 until weeks) {
                val start = w * perWeek
                val end = minOf((w + 1) * perWeek, tasks.length())
                if (start >= end) continue
                resultBox.addView(UiKit.body(this, "第 ${w + 1} 周", 14f, UiKit.accent()))
                for (i in start until end) {
                    val t = tasks.optJSONObject(i) ?: continue
                    val type = t.optString("task_type").ifBlank { t.optString("type") }
                    val content = t.optString("content").ifBlank { t.optString("text") }
                    resultBox.addView(UiKit.body(this, "· [$type] $content", 13f))
                }
            }
        }

        result.optString("llm_report").takeIf { it.isNotBlank() }?.let {
            resultBox.addView(UiKit.sectionTitle(this, "AI 诊断"))
            resultBox.addView(UiKit.body(this, it, 14f))
        }

        val warns = result.optJSONArray("warnings")
        if (warns != null && warns.length() > 0) {
            resultBox.addView(UiKit.sectionTitle(this, "提示"))
            for (i in 0 until minOf(warns.length(), 3)) {
                resultBox.addView(UiKit.hint(this, "· ${warns.optString(i)}"))
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onPause() {
        super.onPause()
        if (recording) {
            recording = false
            stopTicker()
            recorder.stop()
            recordBtn.text = "● 开始录音"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopTicker()
        recorder.release()
    }
}
