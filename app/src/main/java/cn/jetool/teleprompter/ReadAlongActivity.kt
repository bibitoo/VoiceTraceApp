package cn.jetool.teleprompter

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.jetool.cosyvoice.CosyVoiceException
import com.jetool.cosyvoice.VoiceList
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 跟读评分（业务前端）。
 *
 * 分工：
 * - 示范音：音色管理包（见 [VoiceCenter]）把文本合成成 WAV，音色就是「当前音色」
 * - 评分：VoiceTrace `/api/readalong/score`（faster-whisper + 对齐，业务都在这边）
 * - 记入计划：评分请求带 task_id / plan_id，后台自动写执行跟踪
 *
 * 三种进入方式：
 * 1. 首页「跟读评分」→ 自由练习
 * 2. 计划详情「去练习」→ 带 task_id，评完自动完成该任务
 * 3. 今日任务「去练习」→ 同上
 */
class ReadAlongActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TASK_ID = "extra_task_id"
        const val EXTRA_PLAN_ID = "extra_plan_id"
        const val EXTRA_TEXT = "extra_text"

        private const val MAX_CHARS = 300
        private const val MAX_RECORD_MS = 60_000L

        private val SPEED_LABELS = arrayOf("0.8× 慢", "1.0× 正常", "1.2× 快")
        private val SPEED_VALUES = doubleArrayOf(0.8, 1.0, 1.2)
        private val LANG_LABELS = arrayOf("中文", "英文")
        private val LANG_VALUES = arrayOf("chinese", "english")
        // 稿件分类决定语速标准（与 VoiceTrace standards.py 一致）
        private val CATEGORY_LABELS = arrayOf("自定义", "新闻播报", "即兴评述", "模拟主持")
        private val CATEGORY_VALUES = arrayOf("", "news_broadcast", "improv_commentary", "mock_host")

        private val METRIC_KEYS = arrayOf(
            "accuracy" to R.string.readalong_metric_accuracy,
            "completeness" to R.string.readalong_metric_completeness,
            "fluency" to R.string.readalong_metric_fluency,
            "rhythm" to R.string.readalong_metric_rhythm,
            "volume" to R.string.readalong_metric_volume
        )
    }

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())
    private val recorder by lazy { TrainingRecorder(this) }

    private lateinit var etText: EditText
    private lateinit var tvCount: TextView
    private lateinit var spVoice: Spinner
    private lateinit var spSpeed: Spinner
    private lateinit var spLang: Spinner
    private lateinit var spCategory: Spinner
    private lateinit var btnDemo: Button
    private lateinit var btnPlayDemo: Button
    private lateinit var btnPlayMine: Button
    private lateinit var tvDemoInfo: TextView
    private lateinit var btnRecord: Button
    private lateinit var levelBar: ProgressBar
    private lateinit var results: LinearLayout
    private lateinit var historyBox: LinearLayout
    private lateinit var statusBar: TextView

    private var voiceIds = listOf<String>()
    /** 恢复下拉选中项时置 true：避免把「程序设置」当成「用户改音色」 */
    private var restoringVoiceSelection = false
    private var refFile: File? = null
    private var refDurationMs = 0L
    private var userFile: File? = null
    private var taskId: Int? = null
    private var planId: Int? = null

    private var recording = false
    private var busy = false
    private var startedAt = 0L
    private var ticker: Runnable? = null
    private var player: MediaPlayer? = null

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startRecording() else toast(getString(R.string.training_mic_permission))
        }

    // ---------------- 生命周期 ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val screen = UiKit.build(this, getString(R.string.readalong_title)) { finish() }
        statusBar = screen.status
        statusBar.text = getString(R.string.readalong_demo_idle)

        taskId = intent.getIntExtra(EXTRA_TASK_ID, 0).takeIf { it > 0 }
        planId = intent.getIntExtra(EXTRA_PLAN_ID, 0).takeIf { it > 0 }

        buildUi(screen.content)

        val preset = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        if (preset.isNotBlank()) etText.setText(preset) else resolveScript()

        loadVoices()
        loadHistory()

        recorder.onLevel = { level -> ui.post { levelBar.progress = (level * 100).toInt() } }
        recorder.onStatus = { msg -> ui.post { if (recording) statusBar.text = msg } }
    }

    override fun onPause() {
        super.onPause()
        if (recording) {
            recording = false
            stopTicker()
            recorder.stop()
            btnRecord.text = getString(R.string.readalong_btn_record)
        }
        stopPlayer()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopTicker()
        recorder.release()
        stopPlayer()
    }

    // ---------------- 后端地址 ----------------

    /** 评分/计划：VoiceTrace；示范音：走 TtsEngine（内置 TTS 或 CosyVoice） */
    private fun vtBase(): String = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
    private fun ttsConfig(): TtsEngine.Config = TtsEngine.load(this)

    private fun requireVt(): Boolean {
        if (vtBase().isNotEmpty()) return true
        toast(getString(R.string.readalong_need_vt_backend))
        return false
    }

    // ---------------- UI ----------------

    private fun buildUi(c: LinearLayout) {
        if (taskId != null) {
            c.addView(UiKit.hint(this, getString(R.string.readalong_from_task, taskId ?: 0)))
        }
        c.addView(
            UiKit.scriptPicker(this, prefs.getString("currentScriptId", null)) { id -> switchScript(id) }
        )

        c.addView(UiKit.sectionTitle(this, getString(R.string.readalong_section_sentence)))
        tvCount = UiKit.hint(this, getString(R.string.readalong_char_count, 0))
        etText = UiKit.edit(this, getString(R.string.readalong_text_hint)).apply {
            minLines = 2
            maxLines = 5
            setTextSize(16f)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        etText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val n = s?.length ?: 0
                tvCount.text = getString(R.string.readalong_char_count, n)
                if (n > MAX_CHARS) {
                    etText.setText(s?.subSequence(0, MAX_CHARS))
                    etText.setSelection(etText.text.length)
                }
            }
        })
        c.addView(etText)
        c.addView(tvCount)

        // 示范音
        c.addView(UiKit.sectionTitle(this, getString(R.string.readalong_section_demo)))
        spCategory = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@ReadAlongActivity, android.R.layout.simple_spinner_item, CATEGORY_LABELS.toList()
            ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        c.addView(labelledRow(getString(R.string.readalong_category), spCategory))

        spVoice = Spinner(this)
        spVoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                if (restoringVoiceSelection) return
                // 系统 TTS 模式下下拉里只有一项「系统内置」，那不是音色 id，别写进 ttsVoice
                if (!ttsConfig().useCosyVoice) return
                val picked = voiceIds.getOrNull(position) ?: return
                if (picked == VoiceCenter.currentVoice(this@ReadAlongActivity)) return
                // 选了就落成「当前音色」：示范音、提词播报、角色扮演都读同一个值
                VoiceCenter.setCurrentVoice(this@ReadAlongActivity, picked)
                tvDemoInfo.text = getString(R.string.readalong_voice_selected, picked)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        c.addView(labelledRow(getString(R.string.readalong_voice), spVoice))

        spSpeed = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@ReadAlongActivity, android.R.layout.simple_spinner_item, SPEED_LABELS.toList()
            ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(1, false)
        }
        spLang = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@ReadAlongActivity, android.R.layout.simple_spinner_item, LANG_LABELS.toList()
            ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(0, false)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = marginTop()
        }
        row.addView(labelledBlock(getString(R.string.readalong_speed), spSpeed, 0f, 1f))
        row.addView(labelledBlock(getString(R.string.readalong_lang), spLang, 10f, 1f))
        c.addView(row)

        btnDemo = UiKit.button(this, getString(R.string.readalong_btn_demo)) { generateDemo() }
        c.addView(btnDemo)

        val playRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = marginTop()
        }
        btnPlayDemo = UiKit.smallButton(this, getString(R.string.readalong_btn_play_demo)) {
            refFile?.let { playFile(it) } ?: toast(getString(R.string.readalong_demo_idle))
        }.apply {
            isEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnPlayMine = UiKit.smallButton(this, getString(R.string.readalong_btn_play_mine)) {
            userFile?.let { playFile(it) } ?: toast(getString(R.string.readalong_no_recording))
        }.apply {
            isEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .also { it.marginStart = dp(8) }
        }
        playRow.addView(btnPlayDemo)
        playRow.addView(btnPlayMine)
        c.addView(playRow)

        tvDemoInfo = UiKit.hint(this, getString(R.string.readalong_demo_idle))
        c.addView(tvDemoInfo)

        // 录音
        c.addView(UiKit.sectionTitle(this, getString(R.string.readalong_section_record)))
        btnRecord = UiKit.button(this, getString(R.string.readalong_btn_record)) { onRecordClick() }
        c.addView(btnRecord)

        levelBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8)
            ).also { it.topMargin = dp(4) }
        }
        c.addView(levelBar)
        c.addView(UiKit.hint(this, getString(R.string.readalong_record_hint)))

        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(results)

        c.addView(UiKit.sectionTitle(this, getString(R.string.readalong_section_history)))
        historyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(historyBox)
    }

    private fun labelledRow(label: String, spinner: Spinner): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = marginTop()
        }
        row.addView(labelledBlock(label, spinner, 0f, 1f))
        return row
    }

    private fun labelledBlock(
        label: String, spinner: Spinner, startDp: Float, weight: Float
    ): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
                .also { it.marginStart = dp(startDp.toInt()) }
        }
        box.addView(TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(UiKit.secondary(this@ReadAlongActivity))
        })
        box.addView(spinner)
        return box
    }

    // ---------------- 稿件 ----------------

    private fun resolveScript() {
        val id = prefs.getString("currentScriptId", null)
        val script = id?.let { ScriptStore.get(this, it) }
        val content = script?.content ?: prefs.getString("lastText", "").orEmpty()
        etText.setText(firstSentence(content))
        etText.setSelection(etText.text.length)
    }

    private fun firstSentence(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length <= MAX_CHARS) return trimmed
        val cut = trimmed.take(MAX_CHARS)
        val idx = cut.indexOfLast { it in "。！？!?；;\n" }
        return if (idx > 20) cut.substring(0, idx + 1) else cut
    }

    private fun switchScript(id: String?) {
        val content = if (id == null) {
            prefs.edit().remove("currentScriptId").apply()
            prefs.getString("lastText", "").orEmpty()
        } else {
            val script = ScriptStore.get(this, id) ?: return
            prefs.edit().putString("currentScriptId", id).apply()
            script.content
        }
        etText.setText(firstSentence(content))
        etText.setSelection(etText.text.length)
        refFile = null
        results.removeAllViews()
        btnPlayDemo.isEnabled = false
        tvDemoInfo.text = getString(R.string.readalong_demo_idle)
    }

    // ---------------- 音色（音色管理包） ----------------

    private fun loadVoices() {
        val cfg = ttsConfig()
        if (!cfg.useCosyVoice) {
            voiceIds = listOf(getString(R.string.readalong_voice_system))
            spVoice.isEnabled = false
            spVoice.adapter = voiceAdapter(voiceIds)
            tvDemoInfo.text = getString(R.string.readalong_demo_idle_system)
            return
        }
        spVoice.isEnabled = true
        // 读缓存即可（3 分钟）：进页面不该先卡一次网络，最新列表在音色管理页刷新
        thread(name = "ra-voices") {
            val outcome = try {
                Result.success(VoiceCenter.listBlockingWithRetry(false))
            } catch (e: CosyVoiceException) {
                Result.failure<VoiceList>(e)
            } catch (e: Exception) {
                Result.failure<VoiceList>(e)
            }
            ui.post {
                if (isFinishing || isDestroyed) return@post
                outcome.onSuccess { list ->
                    val ids = list.voices.map { it.id }
                    if (ids.isEmpty()) {
                        voiceIds = emptyList()
                        spVoice.isEnabled = false
                        spVoice.adapter = voiceAdapter(emptyList())
                        tvDemoInfo.text = getString(R.string.readalong_voice_empty)
                        return@onSuccess
                    }
                    voiceIds = ids
                    val current = VoiceCenter.currentVoice(this@ReadAlongActivity)
                    val fallback = list.firstUsable()?.id ?: ""
                    val idx = listOf(current, fallback)
                        .map { ids.indexOf(it) }
                        .firstOrNull { it >= 0 } ?: 0
                    // 换 adapter / setSelection 都会回调 onItemSelected(0)，那不代表用户改音色：
                    // 全程用 restoringVoiceSelection 屏蔽，否则一进页面就把当前音色改成列表第一项
                    restoringVoiceSelection = true
                    spVoice.adapter = voiceAdapter(ids)
                    spVoice.setSelection(idx, false)
                    restoringVoiceSelection = false
                }.onFailure { e ->
                    val msg = (e as? CosyVoiceException)?.toUserMessage() ?: e.message.orEmpty()
                    tvDemoInfo.text = getString(R.string.readalong_tts_unavailable, msg)
                }
            }
        }
    }

    private fun voiceAdapter(ids: List<String>) =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, ids)
            .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

    private fun currentVoice(): String {
        val pos = spVoice.selectedItemPosition
        return if (pos in voiceIds.indices) voiceIds[pos] else ""
    }

    // ---------------- 示范音（音色管理包 /tts） ----------------

    private fun generateDemo() {
        if (busy) return
        val text = etText.text.toString().trim()
        if (text.isEmpty()) {
            toast(getString(R.string.readalong_demo_need_text))
            return
        }
        busy = true
        btnDemo.isEnabled = false
        tvDemoInfo.text = getString(R.string.readalong_demo_loading)
        statusBar.text = getString(R.string.readalong_demo_loading)

        // 下拉里选中的音色立刻落成当前音色：TtsEngine 合成时读的就是它
        currentVoice().takeIf { it.isNotBlank() }?.let { VoiceCenter.setCurrentVoice(this, it) }

        val speed = SPEED_VALUES[spSpeed.selectedItemPosition.coerceIn(0, SPEED_VALUES.size - 1)]
        val out = File(File(cacheDir, "readalong"), "ref_${System.currentTimeMillis()}.wav")

        thread(name = "ra-demo") {
            val r = TtsEngine.synthesize(this, text, speed, out)
            ui.post {
                busy = false
                btnDemo.isEnabled = true
                val file = if (r.ok) out else null
                if (file == null) {
                    tvDemoInfo.text = getString(R.string.readalong_demo_failed, r.error ?: "")
                    statusBar.text = getString(R.string.readalong_demo_failed, r.error ?: "")
                    return@post
                }
                refFile = file
                btnDemo.text = getString(R.string.readalong_btn_demo_again)
                val info = parseWav(file)
                refDurationMs = if (info != null) wavDurationMs(info) else 0
                val secs = refDurationMs / 1000.0
                tvDemoInfo.text = getString(R.string.readalong_demo_ready, secs, secs)
                statusBar.text = getString(R.string.readalong_demo_ready, secs, secs)
                btnPlayDemo.isEnabled = true
                playFile(file)
            }
        }
    }

    // ---------------- 录音 ----------------

    private fun onRecordClick() {
        if (busy) return
        if (recording) stopRecordingAndAnalyze() else ensurePermissionThenRecord()
    }

    private fun ensurePermissionThenRecord() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) startRecording() else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startRecording() {
        if (recording || busy) return
        if (etText.text.toString().trim().isEmpty()) {
            toast(getString(R.string.readalong_need_text))
            return
        }
        stopPlayer()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(File(cacheDir, "readalong"), "user_$stamp.wav")
        levelBar.progress = 0
        if (!recorder.start(file)) {
            toast(getString(R.string.readalong_record_failed, "麦克风不可用"))
            return
        }
        userFile = file
        recording = true
        startedAt = System.currentTimeMillis()
        btnRecord.text = getString(R.string.readalong_btn_record_stop)
        btnPlayMine.isEnabled = false
        startTicker()
    }

    private fun startTicker() {
        stopTicker()
        val r = object : Runnable {
            override fun run() {
                if (!recording) return
                val elapsed = System.currentTimeMillis() - startedAt
                statusBar.text = getString(R.string.readalong_status_recording, fmtSeconds(elapsed))
                if (elapsed >= MAX_RECORD_MS) {
                    stopRecordingAndAnalyze()
                    return
                }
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
        btnRecord.text = getString(R.string.readalong_btn_record)
        levelBar.progress = 0

        val file = recorder.stop()
        if (file == null || file.length() <= 44) {
            toast(getString(R.string.readalong_record_failed, "没有录到音频"))
            return
        }
        userFile = file
        btnPlayMine.isEnabled = true
        val info = parseWav(file)
        val duration = if (info != null) wavDurationMs(info) else 0
        if (duration < 1000) {
            toast(getString(R.string.readalong_too_short))
            return
        }
        analyzeFile(file)
    }

    // ---------------- 评分（VoiceTrace） ----------------

    private fun analyzeFile(file: File) {
        if (busy) return
        val text = etText.text.toString().trim()
        if (text.isEmpty()) {
            toast(getString(R.string.readalong_need_text))
            return
        }
        if (!requireVt()) return

        busy = true
        btnRecord.isEnabled = false
        btnDemo.isEnabled = false
        statusBar.text = getString(R.string.readalong_status_analyzing)

        val base = vtBase()
        val lang = LANG_VALUES[spLang.selectedItemPosition.coerceIn(0, LANG_VALUES.size - 1)]
        val category = CATEGORY_VALUES[spCategory.selectedItemPosition.coerceIn(0, CATEGORY_VALUES.size - 1)]
        val task = taskId
        val plan = planId

        thread(name = "ra-score") {
            val r = VoiceTraceClient.readAlongScore(
                base = base, text = text, language = lang, audio = file,
                category = category, planId = plan, taskId = task, writeLog = true,
            )
            ui.post {
                busy = false
                btnRecord.isEnabled = true
                btnDemo.isEnabled = true
                val o = r.value
                if (!r.ok || o == null) {
                    statusBar.text = getString(R.string.readalong_status_failed, r.error ?: "")
                    return@post
                }
                renderResult(o)
                statusBar.text = getString(R.string.readalong_status_done, o.optInt("overall", 0))
                loadHistory()
            }
        }
    }

    // ---------------- 结果渲染 ----------------

    private fun renderResult(o: JSONObject) {
        results.removeAllViews()
        results.addView(UiKit.sectionTitle(this, getString(R.string.readalong_section_result)))

        val overall = o.optInt("overall", 0)
        val grade = o.optString("grade", "—")
        val color = scoreColor(overall)

        val scoreRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = marginTop()
        }
        scoreRow.addView(TextView(this).apply {
            text = getString(R.string.readalong_score_fmt, overall)
            textSize = 34f
            setTextColor(color)
            typeface = Typeface.DEFAULT_BOLD
        })
        scoreRow.addView(TextView(this).apply {
            text = grade
            textSize = 18f
            setTextColor(color)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), 0, 0, 0)
        })
        results.addView(scoreRow)

        val diff = o.optString("diff_summary", "")
        if (diff.isNotBlank()) results.addView(UiKit.body(this, diff, 13f, UiKit.secondary(this)))

        val transcript = o.optString("transcript", "")
        if (transcript.isNotBlank()) {
            results.addView(
                UiKit.body(this, getString(R.string.readalong_transcript, transcript), 13f)
            )
        }

        o.optJSONObject("metrics")?.let { m ->
            for ((key, labelRes) in METRIC_KEYS) addMetricBar(m.optInt(key, 0), getString(labelRes))
        }

        val tokens = o.optJSONArray("tokens")
        if (tokens != null && tokens.length() > 0) {
            results.addView(UiKit.sectionTitle(this, getString(R.string.readalong_section_tokens)))
            results.addView(buildTokenView(tokens))
        }

        // 语速 / 停顿
        val rate = o.optJSONObject("rate")
        val pause = o.optJSONObject("pause")
        if (rate != null || pause != null) {
            results.addView(UiKit.sectionTitle(this, getString(R.string.readalong_section_stats)))
            if (rate != null) {
                results.addView(
                    UiKit.metricRow(
                        this, getString(R.string.readalong_stat_rate),
                        String.format(
                            Locale.US, "%.0f %s（%s %.0f~%.0f）",
                            rate.optDouble("value"), rate.optString("unit"),
                            o.optString(
                                "category_label",
                                getString(R.string.readalong_rate_band)
                            ),
                            rate.optDouble("min"), rate.optDouble("max")
                        )
                    )
                )
            }
            if (pause != null) {
                results.addView(
                    UiKit.metricRow(
                        this, getString(R.string.readalong_stat_pause),
                        String.format(
                            Locale.US, "%d 次 · 占比 %.0f%%",
                            pause.optInt("count"), pause.optDouble("ratio") * 100
                        )
                    )
                )
            }
        }

        // 播报质量（声学）：从 VoiceTrace 的 prosody 里取，和原来的「播音训练」同一套指标
        val prosody = o.optJSONObject("prosody")
        if (prosody != null && prosody.optDouble("f0_mean", 0.0) > 0) {
            results.addView(UiKit.sectionTitle(this, getString(R.string.readalong_section_acoustics)))
            results.addView(
                UiKit.metricRow(
                    this, getString(R.string.readalong_stat_f0),
                    String.format(
                        Locale.US, "%.0f Hz（%.0f~%.0f）",
                        prosody.optDouble("f0_mean"), prosody.optDouble("f0_min"),
                        prosody.optDouble("f0_max")
                    )
                )
            )
            val f0std = prosody.optDouble("f0_std", 0.0)
            val f0hint = when {
                f0std <= 0 -> ""
                f0std < 15 -> getString(R.string.readalong_f0_flat)
                f0std > 45 -> getString(R.string.readalong_f0_wide)
                else -> getString(R.string.readalong_f0_natural)
            }
            results.addView(
                UiKit.metricRow(
                    this, getString(R.string.readalong_stat_f0std),
                    String.format(Locale.US, "%.1f Hz（%s）", f0std, f0hint)
                )
            )
            val hnr = prosody.optDouble("hnr_mean", 0.0)
            if (hnr > 0) {
                results.addView(
                    UiKit.metricRow(
                        this, getString(R.string.readalong_stat_hnr),
                        String.format(Locale.US, "%.1f dB", hnr)
                    )
                )
            }
            val tone = prosody.optDouble("tone_score", -1.0)
            if (tone >= 0) {
                results.addView(
                    UiKit.metricRow(
                        this, getString(R.string.readalong_stat_tone),
                        String.format(Locale.US, "%.0f", tone),
                        if (tone >= 80) UiKit.ok() else UiKit.warn()
                    )
                )
            }
            val jitter = prosody.optDouble("jitter", 0.0)
            val shimmer = prosody.optDouble("shimmer", 0.0)
            if (jitter > 0 || shimmer > 0) {
                results.addView(
                    UiKit.metricRow(
                        this, getString(R.string.readalong_stat_perturb),
                        String.format(Locale.US, "jitter %.2f%% / shimmer %.2f%%", jitter, shimmer)
                    )
                )
            }
        }

        val advice = o.optJSONArray("advice")
        if (advice != null && advice.length() > 0) {
            results.addView(UiKit.sectionTitle(this, getString(R.string.readalong_section_advice)))
            for (i in 0 until advice.length()) {
                val line = advice.optString(i)
                if (line.isNotBlank()) results.addView(UiKit.body(this, "· $line", 13.5f))
            }
        }

        val log = o.optJSONObject("log")
        if (log != null) {
            results.addView(
                UiKit.hint(this, getString(R.string.readalong_logged))
            )
        }
    }

    private fun addMetricBar(value: Int, label: String) {
        val v = value.coerceIn(0, 100)
        val color = when {
            v >= 82 -> UiKit.ok()
            v >= 65 -> UiKit.warn()
            else -> UiKit.danger()
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = marginTop()
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        head.addView(TextView(this).apply {
            text = label
            textSize = 12.5f
            setTextColor(UiKit.secondary(this@ReadAlongActivity))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        head.addView(TextView(this).apply {
            text = "$v%"
            textSize = 12.5f
            setTextColor(color)
            typeface = Typeface.DEFAULT_BOLD
        })
        box.addView(head)
        box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = v
            progressTintList = android.content.res.ColorStateList.valueOf(color)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6)
            ).also { it.topMargin = dp(2) }
        })
        results.addView(box)
    }

    /** 逐字对照：读到的绿色，漏读灰色+删除线，点字看详情 */
    private fun buildTokenView(tokens: JSONArray): TextView {
        val sb = SpannableStringBuilder()
        for (i in 0 until tokens.length()) {
            val t = tokens.optJSONObject(i) ?: continue
            val word = t.optString("text", "")
            if (word.isEmpty()) continue
            val punct = t.optBoolean("punct", false)
            val missing = t.optBoolean("missing", false)
            val begin = sb.length
            sb.append(word)
            if (punct) {
                sb.setSpan(
                    ForegroundColorSpan(0xFF9E9E9E.toInt()), begin, sb.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                continue
            }
            if (missing) {
                sb.setSpan(
                    ForegroundColorSpan(0xFF9E9E9E.toInt()), begin, sb.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.setSpan(
                    StrikethroughSpan(), begin, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.setSpan(
                    BackgroundColorSpan(0x14C62828), begin, sb.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            } else {
                sb.setSpan(
                    ForegroundColorSpan(0xFF2E7D32.toInt()), begin, sb.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            val tip = if (missing) "「$word」没读到" else "「$word」读到"
            sb.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) {
                    toast(tip)
                }

                override fun updateDrawState(ds: TextPaint) {
                    ds.isUnderlineText = false
                }
            }, begin, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return TextView(this).apply {
            text = sb
            textSize = 20f
            setLineSpacing(dp(8).toFloat(), 1f)
            movementMethod = LinkMovementMethod.getInstance()
            highlightColor = 0x00000000
            layoutParams = marginTop()
        }
    }

    private fun scoreColor(score: Int): Int = when {
        score >= 85 -> 0xFF2E7D32.toInt()
        score >= 70 -> 0xFFD97706.toInt()
        else -> 0xFFC62828.toInt()
    }

    // ---------------- 最近记录（VoiceTrace 执行跟踪） ----------------

    private fun loadHistory() {
        val base = vtBase()
        if (base.isEmpty()) {
            historyBox.removeAllViews()
            historyBox.addView(UiKit.hint(this, getString(R.string.readalong_need_vt_backend)))
            return
        }
        thread(name = "ra-history") {
            val r = VoiceTraceClient.logs(base, 6)
            ui.post {
                historyBox.removeAllViews()
                if (!r.ok) {
                    historyBox.addView(UiKit.hint(this, r.error ?: ""))
                    return@post
                }
                val arr = r.value ?: JSONArray()
                if (arr.length() == 0) {
                    historyBox.addView(UiKit.hint(this, getString(R.string.readalong_history_empty)))
                    return@post
                }
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val score = item.optDouble("score", 0.0)
                    val line = TextView(this).apply {
                        text = String.format(
                            Locale.US, "%.0f 分 · %s · %s",
                            score,
                            item.optString("completed_at", "").take(16),
                            item.optString("source", "")
                        )
                        textSize = 13f
                        setTextColor(if (score >= 70) UiKit.ok() else UiKit.warn())
                        setPadding(0, dp(6), 0, dp(6))
                    }
                    historyBox.addView(line)
                }
            }
        }
    }

    // ---------------- 播放 ----------------

    private fun playFile(file: File) {
        if (!file.exists()) {
            toast(getString(R.string.readalong_play_failed, "文件不存在"))
            return
        }
        stopPlayer()
        try {
            player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnPreparedListener { start() }
                setOnCompletionListener { stopPlayer() }
                setOnErrorListener { _, _, _ ->
                    toast(getString(R.string.readalong_play_failed, "解码失败"))
                    true
                }
                prepare()
            }
        } catch (e: Exception) {
            toast(getString(R.string.readalong_play_failed, e.message ?: "未知错误"))
        }
    }

    private fun stopPlayer() {
        try {
            player?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Exception) {
        }
        player = null
    }

    // ---------------- WAV 解析 ----------------

    private data class WavInfo(
        val sampleRate: Int,
        val channels: Int,
        val bits: Int,
        val dataOffset: Long,
        val dataSize: Int
    )

    private fun parseWav(file: File): WavInfo? {
        if (file.length() < 44) return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(12)
                raf.readFully(header)
                if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF") return null
                var pos = 12L
                var sampleRate = 0
                var channels = 1
                var bits = 16
                var dataOffset = -1L
                var dataSize = 0
                val chunk = ByteArray(8)
                while (raf.read(chunk) == 8) {
                    val id = String(chunk, 0, 4, Charsets.US_ASCII)
                    val size = leInt(chunk, 4)
                    pos += 8
                    when (id) {
                        "fmt " -> {
                            val fmt = ByteArray(size)
                            raf.readFully(fmt)
                            channels = max(1, leShort(fmt, 2))
                            sampleRate = leInt(fmt, 4)
                            bits = if (size >= 16) leShort(fmt, 14) else 16
                            pos += size
                        }

                        "data" -> {
                            dataOffset = pos
                            dataSize = size
                            break
                        }

                        else -> {
                            val skip = (size + (size and 1)).toLong()
                            raf.seek(pos + skip)
                            pos += skip
                        }
                    }
                }
                if (dataOffset < 0 || sampleRate <= 0 || dataSize <= 0) null
                else WavInfo(sampleRate, channels, bits, dataOffset, dataSize)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun wavDurationMs(info: WavInfo): Long {
        val bytesPerSec = info.sampleRate * info.channels * (info.bits / 8)
        if (bytesPerSec <= 0) return 0
        return info.dataSize.toLong() * 1000 / bytesPerSec
    }

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun leShort(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    // ---------------- 小工具 ----------------

    private fun marginTop(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = dp(6) }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun fmtSeconds(ms: Long): String =
        String.format(Locale.US, "%d:%02d", ms / 1000 / 60, ms / 1000 % 60)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
