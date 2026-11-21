package cn.jetool.teleprompter

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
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
 * 播音训练页：录音 → 上传 VoiceTrace 后台 → 分析 → 结果可视化。
 *
 * 后台地址等配置来自「设置 → 语音分析后台」，保存在 SharedPreferences("settings")。
 * 所有网络与轮询都在工作线程，UI 更新通过 runOnUiThread / Handler 回主线程。
 */
class TrainingActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_CONTENT = "extra_content"

        /** 与后台 standards.py 的分类 key 一致 */
        private val CATEGORY_KEYS = arrayOf("news_broadcast", "improv_commentary", "mock_host")
    }

    private lateinit var tvGoalTitle: TextView
    private lateinit var tvGoalMeta: TextView
    private lateinit var spCategory: Spinner
    private lateinit var waveform: WaveformView
    private lateinit var tvStatus: TextView
    private lateinit var btnRecord: Button
    private lateinit var btnReanalyze: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var resultsContainer: LinearLayout

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())
    private val recorder by lazy { TrainingRecorder(this) }

    private var scriptTitle: String = ""
    private var scriptContent: String = ""
    private lateinit var scriptPanel: ScriptPanel

    private var recording = false
    private var busy = false
    private var startedAt = 0L
    private var ticker: Runnable? = null

    private var lastFile: File? = null
    private var lastRecordingId: Int? = null

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startRecording() else toast(getString(R.string.training_mic_permission))
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_training)

        tvGoalTitle = findViewById(R.id.tvGoalTitle)
        tvGoalMeta = findViewById(R.id.tvGoalMeta)
        spCategory = findViewById(R.id.spCategory)
        waveform = findViewById(R.id.waveform)
        tvStatus = findViewById(R.id.tvStatus)
        btnRecord = findViewById(R.id.btnRecord)
        btnReanalyze = findViewById(R.id.btnReanalyze)
        progressBar = findViewById(R.id.progressBar)
        resultsContainer = findViewById(R.id.resultsContainer)

        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }

        spCategory.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            listOf(
                getString(R.string.training_cat_news),
                getString(R.string.training_cat_improv),
                getString(R.string.training_cat_host)
            )
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

        // 稿件正文面板 + 页面内换稿（不必回主页）
        scriptPanel = UiKit.scriptPanel(this, "", 220)
        findViewById<LinearLayout>(R.id.scriptPanelHost).addView(scriptPanel)
        findViewById<LinearLayout>(R.id.scriptPickerHost).addView(
            UiKit.scriptPicker(this, prefs.getString("currentScriptId", null)) { id -> switchScript(id) }
        )
        resolveScript()

        btnRecord.setOnClickListener {
            if (recording) stopRecordingAndAnalyze() else ensurePermissionThenRecord()
        }
        btnReanalyze.setOnClickListener {
            val id = lastRecordingId
            if (id != null) analyzeRecording(id) else lastFile?.let { analyzeFile(it) }
        }

        recorder.onLevel = { level -> ui.post { waveform.push(level) } }
        recorder.onStatus = { msg -> ui.post { if (recording) tvStatus.text = msg } }
    }

    // ---------------- 文稿 ----------------

    private fun resolveScript() {
        scriptTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        scriptContent = intent.getStringExtra(EXTRA_CONTENT).orEmpty()

        if (scriptContent.isBlank()) {
            // 回退：读取主界面当前文稿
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
        renderScriptInfo()
    }

    /** 页面内切换稿件：null 表示未保存的当前草稿 */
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
        renderScriptInfo()
        clearResults()
        tvStatus.text = getString(R.string.training_status_idle)
        btnReanalyze.visibility = View.GONE
        lastRecordingId = null
    }

    private fun renderScriptInfo() {
        if (scriptTitle.isBlank() && scriptContent.isNotBlank()) {
            scriptTitle = ScriptStore.guessTitle(scriptContent)
        }
        tvGoalTitle.text = scriptTitle.ifBlank { getString(R.string.script_untitled) }
        val chars = scriptContent.count { !it.isWhitespace() }
        val meta = when {
            scriptContent.isBlank() -> getString(R.string.training_meta_placeholder)
            chars >= 260 -> getString(R.string.training_meta_fmt, chars, Math.round(chars / 280f * 60), 280)
            chars >= 200 -> getString(R.string.training_meta_fmt, chars, Math.round(chars / 240f * 60), 240)
            else -> getString(R.string.training_meta_fmt, chars, Math.round(chars / 200f * 60), 200)
        }
        tvGoalMeta.text = meta

        scriptPanel.setContent(scriptContent)

        // 按字数粗猜分类：低于 150 字更像通讯/专题，默认新闻播报
        spCategory.setSelection(0)
        if (scriptContent.isBlank()) {
            tvStatus.text = getString(R.string.msg_need_text)
            btnRecord.isEnabled = false
        }
    }

    // ---------------- 录音 ----------------

    private fun ensurePermissionThenRecord() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) startRecording() else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startRecording() {
        if (recording || busy) return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(RecordingStore.dir(this), "train_$stamp.wav")
        waveform.reset()
        clearResults()
        lastRecordingId = null
        btnReanalyze.visibility = View.GONE

        if (!recorder.start(file)) {
            toast(getString(R.string.training_record_failed, "麦克风不可用"))
            return
        }
        recording = true
        startedAt = System.currentTimeMillis()
        btnRecord.text = getString(R.string.training_btn_stop_analyze)
        btnRecord.isEnabled = true
        startTicker()
    }

    private fun startTicker() {
        stopTicker()
        val r = object : Runnable {
            override fun run() {
                if (!recording) return
                val elapsed = System.currentTimeMillis() - startedAt
                tvStatus.text = getString(
                    R.string.training_status_recording,
                    RecordingStore.formatDuration(elapsed)
                )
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

    private fun stopRecordingAndAnalyze() {
        if (!recording) return
        recording = false
        stopTicker()
        btnRecord.text = getString(R.string.training_btn_start)

        val file = recorder.stop()
        if (file == null || file.length() <= 44) {
            toast(getString(R.string.training_record_failed, "没有录到音频"))
            tvStatus.text = getString(R.string.training_status_idle)
            return
        }
        lastFile = file
        val durationMs = RecordingStore.durationMillis(file.length())
        if (durationMs < 1000) {
            toast(getString(R.string.training_too_short))
            tvStatus.text = getString(R.string.training_status_idle)
            return
        }
        analyzeFile(file)
    }

    // ---------------- 上传与分析 ----------------

    private fun backendUrl(): String = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
    private fun backendToken(): String = prefs.getString("analysisToken", "").orEmpty().trim()

    private fun requireBackend(): Boolean {
        if (backendUrl().isNotEmpty()) return true
        AlertDialog.Builder(this)
            .setTitle(R.string.section_analysis)
            .setMessage(R.string.training_need_backend)
            .setPositiveButton(R.string.header_settings) { _, _ ->
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
        return false
    }

    private fun analyzeFile(file: File) {
        if (busy) return
        if (!requireBackend()) return

        busy = true
        btnRecord.isEnabled = false
        btnReanalyze.isEnabled = false
        progressBar.visibility = View.VISIBLE
        tvStatus.text = getString(R.string.training_status_uploading)
        val base = backendUrl()
        val token = backendToken()
        val category = CATEGORY_KEYS[spCategory.selectedPositionSafe()]

        thread(name = "vt-analyze") {
            // 1) 同步稿件到后台
            val script = AnalysisClient.ensureScript(
                base, token, scriptTitle, category, "chinese", scriptContent
            )
            if (!script.ok) {
                finishWithError(script.error ?: "同步文稿失败")
                return@thread
            }
            // 2) 上传录音
            val upload = AnalysisClient.uploadRecording(base, token, script.value!!, file)
            if (!upload.ok) {
                finishWithError(upload.error ?: "上传录音失败")
                return@thread
            }
            val recordingId = upload.value!!
            lastRecordingId = recordingId
            // 3) 触发分析并轮询
            analyzeRecordingInternal(base, token, recordingId, fromFile = true)
        }
    }

    /** 已有的后台录音直接重新分析（不重复上传） */
    private fun analyzeRecording(recordingId: Int) {
        if (busy) return
        if (!requireBackend()) return
        busy = true
        btnRecord.isEnabled = false
        btnReanalyze.isEnabled = false
        progressBar.visibility = View.VISIBLE
        tvStatus.text = getString(R.string.training_status_uploading)
        val base = backendUrl()
        val token = backendToken()
        thread(name = "vt-reanalyze") {
            analyzeRecordingInternal(base, token, recordingId, fromFile = false)
        }
    }

    private fun analyzeRecordingInternal(
        base: String,
        token: String,
        recordingId: Int,
        fromFile: Boolean
    ) {
        val started = AnalysisClient.startAnalyze(base, token, recordingId, denoise = false)
        if (!started.ok) {
            finishWithError(started.error ?: "启动分析失败")
            return
        }
        val jobId = started.value!!
        val deadline = System.currentTimeMillis() + 5 * 60 * 1000L
        while (System.currentTimeMillis() < deadline) {
            val jr = AnalysisClient.job(base, token, jobId)
            if (!jr.ok) {
                finishWithError(jr.error ?: "查询任务失败")
                return
            }
            val st = jr.value!!
            when (st.status) {
                "pending" -> postStatus(getString(R.string.training_status_queueing, st.position))
                "running" -> postStatus(
                    getString(
                        R.string.training_status_analyzing,
                        String.format(Locale.US, "%.1f", st.elapsed)
                    )
                )
                "succeeded" -> {
                    val result = st.result
                    if (result == null) finishWithError("后台返回结果为空") else finishWithResult(result)
                    return
                }
                "failed" -> {
                    finishWithError(st.error ?: "分析失败")
                    return
                }
            }
            try {
                Thread.sleep(700)
            } catch (_: InterruptedException) {
                finishWithError("已取消")
                return
            }
        }
        finishWithError("等待分析结果超时（5 分钟）")
    }

    private fun postStatus(text: String) {
        ui.post { tvStatus.text = text }
    }

    private fun finishWithError(message: String) {
        ui.post {
            busy = false
            progressBar.visibility = View.GONE
            btnRecord.isEnabled = scriptContent.isNotBlank()
            btnReanalyze.isEnabled = true
            btnReanalyze.visibility = View.VISIBLE
            tvStatus.text = getString(R.string.training_status_failed, message)
            // 失败时把已录到的波形留在界面上，便于确认麦克风是否工作
        }
    }

    private fun finishWithResult(result: JSONObject) {
        ui.post {
            busy = false
            progressBar.visibility = View.GONE
            btnRecord.isEnabled = true
            btnReanalyze.isEnabled = true
            btnReanalyze.visibility = View.VISIBLE
            tvStatus.text = getString(R.string.training_status_done)
            renderResult(result)
        }
    }

    // ---------------- 结果渲染 ----------------

    private fun clearResults() {
        resultsContainer.removeAllViews()
    }

    private fun renderResult(o: JSONObject) {
        clearResults()

        addSectionTitle(getString(R.string.training_result_title))

        val unit = o.optString("unit", "CPM")
        val rate = o.optDouble("speech_rate", 0.0)
        val standard = o.optJSONObject("standard")
        val pass = standard?.optString("status") == "pass"

        // 语速（大字号 + 标准判定颜色）
        val rateColor = if (pass) 0xFF2E7D32.toInt() else 0xFFD97706.toInt()
        val bigRate = TextView(this).apply {
            text = String.format(Locale.US, "%.0f %s", rate, unit)
            textSize = 34f
            setTextColor(rateColor)
            typeface = Typeface.DEFAULT_BOLD
        }
        resultsContainer.addView(bigRate)
        standard?.optString("message")?.takeIf { it.isNotBlank() }?.let { msg ->
            resultsContainer.addView(labelView(
                (if (pass) "✓ " else "✗ ") + msg,
                13f,
                rateColor
            ))
        }

        // 指标网格
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = marginTop()
        }
        resultsContainer.addView(grid)

        val pauseRatio = o.optDouble("pause_ratio", 0.0)
        addMetricRow(grid, "停顿", String.format(Locale.US, "%d 次 · 占比 %.1f%%",
            o.optInt("pause_count", 0), pauseRatio * 100))
        addMetricRow(grid, "音量能量", String.format(Locale.US, "%.3f", o.optDouble("rms_energy", 0.0)))
        o.optDouble("duration", 0.0).takeIf { it > 0 }?.let {
            addMetricRow(grid, "时长", String.format(Locale.US, "%.1f 秒", it))
        }

        val prosody = o.optJSONObject("prosody")
        if (prosody != null) {
            prosody.optDoubleOrNull("f0_mean")?.let {
                addMetricRow(grid, "基频 F0", String.format(Locale.US, "%.0f Hz", it))
            }
            prosody.optDoubleOrNull("f0_std")?.let {
                val hint = when {
                    it < 15 -> "偏平"
                    it > 45 -> "起伏过大"
                    else -> "自然"
                }
                addMetricRow(grid, "语调起伏 F0σ", String.format(Locale.US, "%.1f Hz（%s）", it, hint))
            }
            prosody.optDoubleOrNull("hnr_mean")?.let {
                addMetricRow(grid, "谐噪比 HNR", String.format(Locale.US, "%.1f dB", it))
            }
            prosody.optDoubleOrNull("tone_score")?.let {
                addMetricRow(grid, "声调得分", String.format(Locale.US, "%.0f", it))
            }
        }

        // 波形（服务端返回 -1..1 降采样点）
        val wave = o.optJSONArray("waveform")
        if (wave != null && wave.length() > 0) {
            addSectionTitle("波形")
            val wf = WaveformView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(72)
                ).also { it.topMargin = dp(4) }
                setBackgroundColor(0xFFF1F3F6.toInt())
            }
            val arr = FloatArray(wave.length()) { i -> wave.optDouble(i, 0.0).toFloat() }
            wf.setSamples(arr)
            resultsContainer.addView(wf)
        }

        // 漏读摘要 / 朗读内容
        o.optString("diff_summary").takeIf { it.isNotBlank() }?.let {
            addSectionTitle("与原稿差异")
            resultsContainer.addView(labelView(it, 14f))
        }
        o.optString("transcript_text").takeIf { it.isNotBlank() }?.let {
            addSectionTitle(getString(R.string.training_transcript))
            resultsContainer.addView(labelView(it, 14f, textSecondary()))
        }

        // 问题句
        val problems = o.optJSONArray("problem_sentences")
        if (problems != null && problems.length() > 0) {
            addSectionTitle(getString(R.string.training_section_problems))
            for (i in 0 until problems.length()) {
                val p = problems.optJSONObject(i) ?: continue
                val reasons = p.optJSONArray("reasons")?.let { arr ->
                    (0 until arr.length()).joinToString("、") { arr.optString(it) }
                } ?: ""
                resultsContainer.addView(labelView(
                    String.format(Locale.US, "第 %d 句（%s）：%s",
                        p.optInt("index", i + 1), reasons, p.optString("text", "")),
                    14f, 0xFFD97706.toInt()
                ))
            }
        }

        // 逐句语速
        val sentences = o.optJSONArray("sentences")
        if (sentences != null && sentences.length() > 0) {
            addSectionTitle(getString(R.string.training_section_sentences))
            for (i in 0 until sentences.length()) {
                val s = sentences.optJSONObject(i) ?: continue
                val line = String.format(
                    Locale.US, "#%d  %.0f 字/分 · 停顿 %d 次 · %s",
                    s.optInt("index", i + 1),
                    s.optDouble("rate", 0.0),
                    s.optInt("pause_count", 0),
                    s.optString("sentence", "")
                )
                resultsContainer.addView(labelView(line, 13f, textSecondary()))
            }
        }

        // 字级对齐
        val alignment = o.optJSONObject("alignment")
        val alignSentences = alignment?.optJSONArray("sentences")
        if (alignSentences != null && alignSentences.length() > 0) {
            val missing = alignment.optInt("missing_count", 0)
            addSectionTitle(getString(R.string.training_section_alignment) + " · 漏读 $missing 字")
            resultsContainer.addView(buildAlignmentView(alignSentences))
        } else {
            addSectionTitle(getString(R.string.training_section_alignment))
            resultsContainer.addView(labelView(getString(R.string.training_no_alignment), 13f, textSecondary()))
        }

        // AI 反馈
        val btnAi = Button(this).apply {
            text = getString(R.string.training_ai_button)
            layoutParams = marginTop()
        }
        resultsContainer.addView(btnAi)
        val aiOut = labelView("", 14f)
        aiOut.visibility = View.GONE
        resultsContainer.addView(aiOut)

        val recordingId = lastRecordingId
        btnAi.setOnClickListener {
            if (recordingId == null) {
                toast("请先完成一次分析")
                return@setOnClickListener
            }
            btnAi.isEnabled = false
            aiOut.visibility = View.VISIBLE
            aiOut.text = getString(R.string.training_ai_running)
            val base = backendUrl()
            val token = backendToken()
            thread(name = "vt-feedback") {
                val r = AnalysisClient.feedback(base, token, recordingId)
                ui.post {
                    btnAi.isEnabled = true
                    if (r.ok) {
                        val fb = r.value!!
                        val source = if (fb.optString("source") == "llm") "AI 模型" else "本地规则"
                        aiOut.text = buildString {
                            append("【").append(source).append("】\n")
                            fb.optString("summary").takeIf { it.isNotBlank() }?.let {
                                append("总结：").append(it).append("\n\n")
                            }
                            UiKit.textOf(fb, "suggestions").takeIf { it.isNotBlank() }?.let {
                                append("建议：").append(it).append("\n\n")
                            }
                            UiKit.textOf(fb, "drills").takeIf { it.isNotBlank() }?.let {
                                append("练习：").append(it)
                            }
                        }
                    } else {
                        aiOut.text = "AI 反馈失败：${r.error}"
                    }
                }
            }
        }
    }

    /** 字级对齐：漏读字标红+删除线+深红底 */
    private fun buildAlignmentView(sentences: JSONArray): TextView {
        val sb = SpannableStringBuilder()
        for (i in 0 until sentences.length()) {
            val sent = sentences.optJSONObject(i) ?: continue
            val start = sent.optDouble("start", 0.0)
            sb.append(String.format(Locale.US, "%.1fs ", start))
            val tokens = sent.optJSONArray("tokens")
            if (tokens != null) {
                for (j in 0 until tokens.length()) {
                    val t = tokens.optJSONObject(j) ?: continue
                    val begin = sb.length
                    sb.append(t.optString("text", ""))
                    if (t.optBoolean("missing", false)) {
                        sb.setSpan(
                            ForegroundColorSpan(0xFFC62828.toInt()),
                            begin, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        sb.setSpan(
                            StrikethroughSpan(),
                            begin, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        sb.setSpan(
                            BackgroundColorSpan(0xFFFFDDD8.toInt()),
                            begin, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
            }
            sb.append("\n")
        }
        return TextView(this).apply {
            text = sb
            textSize = 16f
            setLineSpacing(dp(6).toFloat(), 1f)
            layoutParams = marginTop()
        }
    }

    // ---------------- 小组件 ----------------

    private fun addSectionTitle(text: String) {
        resultsContainer.addView(TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(0xFFD97757.toInt())
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = dp(16) }
        })
    }

    private fun labelView(text: String, sizeSp: Float, color: Int = textPrimary()): TextView =
        TextView(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            layoutParams = marginTop()
            setLineSpacing(dp(4).toFloat(), 1f)
        }

    private fun addMetricRow(parent: LinearLayout, label: String, value: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = dp(4) }
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(textSecondary())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(this).apply {
            text = value
            textSize = 14f
            setTextColor(textPrimary())
            gravity = Gravity.END
        })
        parent.addView(row)
    }

    private fun marginTop(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = dp(6) }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 从当前主题取色（避免硬编码浅色文字在白底上看不见） */
    private fun themeColor(attr: Int, fallback: Int): Int {
        val value = android.util.TypedValue()
        return if (theme.resolveAttribute(attr, value, true) && value.resourceId != 0) {
            ContextCompat.getColor(this, value.resourceId)
        } else {
            fallback
        }
    }

    private fun textPrimary(): Int =
        themeColor(android.R.attr.textColorPrimary, 0xFF1B1B1F.toInt())

    private fun textSecondary(): Int =
        themeColor(android.R.attr.textColorSecondary, 0xFF6B7280.toInt())

    private fun Spinner.selectedPositionSafe(): Int =
        selectedItemPosition.coerceIn(0, CATEGORY_KEYS.size - 1)

    private fun JSONObject.optDoubleOrNull(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val d = optDouble(key, Double.NaN)
        return if (d.isNaN()) null else d
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------- 生命周期 ----------------

    override fun onPause() {
        super.onPause()
        // 离开页面时停止录音（避免后台占用麦克风）
        if (recording) {
            recording = false
            stopTicker()
            recorder.stop()
            btnRecord.text = getString(R.string.training_btn_start)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopTicker()
        recorder.release()
    }
}
