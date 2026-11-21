package cn.jetool.teleprompter

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * 角色扮演 · 语音对话（整段手动提交，不做连续对话）。
 *
 * 交互按「一段一段说」设计：
 * 1. 选场景 → 点「开始对话」，AI 先开场，然后停下等你；
 * 2. 点麦克风开始录音，说完整段后再点一次「说完了，提交」；
 * 3. 这一整段 WAV **一次性整段**上传 `/api/asr` 转写，再把文本作为本回合发言发给 AI；
 * 4. AI 回复显示成气泡，并按「自动朗读」开关决定是否用 TTS 念出来；
 * 5. 一回合结束就停下，等你再点麦克风——**不自动断句、不自动续听**。
 *
 * 录音与朗读严格互斥：说话前先停掉播放，避免把 AI 的声音录进去。
 * 打字输入仍然保留（「⌨ 打字」），便于嘈杂环境或不想出声时使用。
 */
class RoleplayActivity : AppCompatActivity() {

    private companion object {
        /** 单段录音安全上限：整段上传，防止误触点开后一直录下去 */
        const val MAX_RECORD_MS = 180_000L
        /** 44 字节是 WAV 头，小于等于它等于没录到东西 */
        const val MIN_WAV_BYTES = 44L

        const val KEY_AUTO_SPEAK = "roleplayAutoSpeak"
    }

    private enum class Phase { IDLE, LISTENING, RECOGNIZING, THINKING, SPEAKING }

    private lateinit var screen: Screen
    private lateinit var chatBox: LinearLayout
    private lateinit var sceneBox: LinearLayout
    private lateinit var sceneScroll: HorizontalScrollView
    private lateinit var sceneHint: TextView
    private lateinit var orb: TextView
    private lateinit var orbHint: TextView
    private lateinit var talkBtn: android.widget.Button
    private lateinit var endBtn: android.widget.Button
    private lateinit var inputRow: LinearLayout
    private lateinit var input: EditText
    private lateinit var autoSpeakBox: CheckBox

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
    private val sender = Executors.newSingleThreadExecutor()
    private val ttsExec = Executors.newSingleThreadExecutor()
    private var player: MediaPlayer? = null

    private var sessionId: Int? = null
    private var selectedScene: String? = null
    private var selectedSceneName: String = ""
    private val sceneChips = mutableListOf<Pair<TextView, String>>()

    private var busy = false
    private var phase = Phase.IDLE
    private var pendingListen = false

    // 当前这段录音
    private var segmentStartedAt = 0L
    /** 已提交过语音的累计时长，结束时作为练习时长上报 */
    private var spokenMs = 0L
    private var recordTicker: Runnable? = null

    /** 识别中已等待的秒数：后台 ASR 是整段上传，不给数字会像卡死 */
    private var recognizeStartedAt = 0L
    private var recognizeTicker: Runnable? = null

    // 朗读：speakToken 一变，在途的合成/播放结果全部作废
    private var speakToken = 0

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (pendingListen) {
                    pendingListen = false
                    startListening()
                }
            } else {
                toast("需要麦克风权限才能语音对话")
                pendingListen = false
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screen = UiKit.build(this, getString(R.string.roleplay_title)) { finish() }
        buildUi()
        setPhase(Phase.IDLE)
        loadScenes()
    }

    private fun dp(v: Int): Int = UiKit.dp(this, v)

    private fun backendUrl(): String = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
    private fun backendToken(): String = prefs.getString("analysisToken", "").orEmpty().trim()

    // ---------------- UI ----------------

    private fun buildUi() {
        sceneHint = UiKit.hint(
            this,
            "选好场景 → 点「开始对话」→ 点麦克风录音，说完整段再点一次提交（整段上传识别）"
        )
        screen.content.addView(sceneHint)

        sceneScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        sceneBox = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sceneScroll.addView(sceneBox)
        screen.content.addView(sceneScroll)

        val orbWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        orb = TextView(this).apply {
            text = "🎙"
            textSize = 44f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFEDE7F6.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(dp(132), dp(132)).apply {
                topMargin = dp(16)
            }
        }
        orbHint = UiKit.hint(this, "点下面按钮开始对话")
        orbHint.gravity = Gravity.CENTER_HORIZONTAL
        orbWrap.addView(orb)
        orbWrap.addView(orbHint)
        screen.content.addView(orbWrap)

        chatBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        screen.content.addView(chatBox)

        val switchRow = UiKit.hbox(this)
        autoSpeakBox = CheckBox(this).apply {
            text = "自动朗读 AI 回复"
            textSize = 13f
            isChecked = prefs.getBoolean(KEY_AUTO_SPEAK, true)
            setTextColor(UiKit.secondary(this@RoleplayActivity))
            setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean(KEY_AUTO_SPEAK, v).apply() }
        }
        val modeHint = UiKit.hint(this, "每段手动提交")
        modeHint.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        switchRow.addView(autoSpeakBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        switchRow.addView(modeHint, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        screen.content.addView(switchRow)

        talkBtn = UiKit.button(this, "🎙 开始对话") { onTalkClicked() }
        talkBtn.textSize = 16f
        talkBtn.setTextColor(Color.WHITE)
        talkBtn.backgroundTintList =
            android.content.res.ColorStateList.valueOf(0xFF6200EE.toInt())
        talkBtn.setPadding(0, dp(14), 0, dp(14))
        screen.content.addView(talkBtn)

        val row = UiKit.hbox(this)
        val textToggle = UiKit.smallButton(this, "⌨ 打字") { toggleInput() }
        textToggle.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        endBtn = UiKit.smallButton(this, "■ 结束并评估") { endSession() }
        endBtn.isEnabled = false
        endBtn.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(textToggle)
        row.addView(endBtn)
        screen.content.addView(row)

        inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        input = UiKit.edit(this, "也可以打字发言…")
        inputRow.addView(input)
        inputRow.addView(UiKit.button(this, "发送文字") { sendTypedText() })
        screen.content.addView(inputRow)
    }

    private fun onTalkClicked() {
        when (phase) {
            // 这一段说完了：整段提交
            Phase.LISTENING -> stopListening(send = true)
            // 只想打断 AI 的朗读，回到等待状态，不自动开麦
            Phase.SPEAKING -> {
                stopSpeaking()
                screen.status.text = "已停止朗读 · 点麦克风开始下一段"
            }
            Phase.RECOGNIZING -> toast("正在识别这一段，稍等一下")
            Phase.THINKING -> toast("AI 正在回应，稍等一下")
            Phase.IDLE -> if (sessionId == null) startSession() else startListening()
        }
    }

    private fun toggleInput() {
        inputRow.visibility = if (inputRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (inputRow.visibility == View.VISIBLE) input.requestFocus()
    }

    /** 大圆球 + 主按钮 + 提示语随状态切换，让当前在「听 / 想 / 说」一眼可见 */
    private fun setPhase(p: Phase) {
        phase = p
        if (p != Phase.RECOGNIZING) stopRecognizeTicker()
        if (p != Phase.LISTENING) stopRecordTicker()
        val bgColor: Int
        val orbEmoji: String
        val hint: String
        when (p) {
            Phase.IDLE -> {
                bgColor = 0xFFEDE7F6.toInt()
                orbEmoji = "🎙"
                hint = if (sessionId == null) {
                    "选好场景后点下面开始"
                } else {
                    "点麦克风开始录这一段，说完再点一次提交"
                }
            }
            Phase.LISTENING -> {
                bgColor = 0xFFFFE0D6.toInt()
                orbEmoji = "🎧"
                hint = "正在录音… 说完整段再点下面的按钮提交"
            }
            Phase.RECOGNIZING -> {
                bgColor = 0xFFFFF3E0.toInt()
                orbEmoji = "📝"
                hint = "正在识别这一段…"
            }
            Phase.THINKING -> {
                bgColor = 0xFFE3F2FD.toInt()
                orbEmoji = "💭"
                hint = "AI 正在回应…"
            }
            Phase.SPEAKING -> {
                bgColor = 0xFFE8F5E9.toInt()
                orbEmoji = "🔊"
                hint = "AI 正在说话，点一下可停止"
            }
        }
        orb.text = orbEmoji
        (orb.background as? GradientDrawable)?.setColor(bgColor)
        orbHint.text = hint
        orb.scaleX = 1f
        orb.scaleY = 1f

        talkBtn.text = when (p) {
            Phase.IDLE -> if (sessionId == null) "🎙 开始对话" else "🎙 点一下录音"
            Phase.LISTENING -> "■ 说完了，提交"
            Phase.RECOGNIZING -> "… 识别中"
            Phase.THINKING -> "… AI 正在回应"
            Phase.SPEAKING -> "🔊 点一下停止朗读"
        }
        talkBtn.isEnabled = p != Phase.THINKING && p != Phase.RECOGNIZING
        endBtn.isEnabled = sessionId != null && p != Phase.THINKING && p != Phase.RECOGNIZING
    }

    private fun appendBubble(text: String, fromAi: Boolean) {
        if (text.isBlank()) return
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (fromAi) Gravity.START else Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = dp(8) }
        }
        val who = TextView(this).apply {
            this.text = if (fromAi) "AI" else "我"
            textSize = 11f
            setTextColor(UiKit.secondary(this@RoleplayActivity))
            setPadding(dp(4), 0, dp(4), dp(2))
        }
        val bubble = TextView(this).apply {
            this.text = text
            textSize = 14.5f
            // 深色主题下 UiKit.primary() 是白色，而气泡底是浅灰，必须显式给深色字
            setTextColor(if (fromAi) 0xFF1B1B1F.toInt() else Color.WHITE)
            setBackgroundColor(if (fromAi) 0xFFF1F3F6.toInt() else 0xFF6200EE.toInt())
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setLineSpacing(dp(3).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).also {
                it.marginStart = if (fromAi) 0 else dp(36)
                it.marginEnd = if (fromAi) dp(36) else 0
            }
        }
        wrap.addView(who)
        wrap.addView(bubble)
        chatBox.addView(wrap)
        scrollToBottom()
    }

    private fun scrollToBottom() {
        ui.postDelayed({
            var v: View? = chatBox
            while (v != null && v !is ScrollView) v = v.parent as? View
            (v as? ScrollView)?.fullScroll(View.FOCUS_DOWN)
        }, 60)
    }

    // ---------------- 场景 ----------------

    private fun loadScenes() {
        if (backendUrl().isEmpty()) {
            screen.status.text = getString(R.string.training_need_backend)
            return
        }
        screen.status.text = "加载场景…"
        val base = backendUrl()
        val token = backendToken()
        thread(name = "rp-scenes") {
            val r = AnalysisClient.roleplayScenes(base, token)
            ui.post {
                if (!r.ok) {
                    screen.status.text = "加载场景失败：${r.error}"
                    return@post
                }
                val scenes = r.value!!
                renderScenes(scenes)
                screen.status.text = "已加载 ${scenes.length()} 个场景 · 点「开始对话」"
            }
        }
    }

    private fun renderScenes(scenes: JSONArray) {
        sceneBox.removeAllViews()
        sceneChips.clear()
        for (i in 0 until scenes.length()) {
            val s = scenes.optJSONObject(i) ?: continue
            val code = s.optString("code")
            val name = s.optString("name")
            val desc = s.optString("description")
            val chip = TextView(this).apply {
                text = name
                textSize = 14f
                // 场景胶囊固定用浅底，文字要显式给深色，否则深色主题下会变成白字白底
                setTextColor(0xFF2B2B2B.toInt())
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = chipBg(false)
                setOnClickListener {
                    if (sessionId != null) {
                        toast("请先结束当前对话再换场景")
                    } else {
                        selectScene(code, name, desc)
                    }
                }
            }
            sceneBox.addView(chip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.marginEnd = dp(8) })
            sceneChips.add(chip to code)
        }
        // 默认选中第一个场景，进页面点一下就能开始
        scenes.optJSONObject(0)?.let {
            selectScene(it.optString("code"), it.optString("name"), it.optString("description"))
        }
    }

    private fun chipBg(selected: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat()
        if (selected) {
            setColor(0xFFFFE3D9.toInt())
            setStroke(dp(1), 0xFFD97757.toInt())
        } else {
            setColor(0xFFF2F3F5.toInt())
            setStroke(dp(1), 0xFFE0E0E0.toInt())
        }
    }

    private fun selectScene(code: String, name: String, desc: String) {
        selectedScene = code
        selectedSceneName = name
        sceneChips.forEach { (chip, c) -> chip.background = chipBg(c == code) }
        sceneHint.text = if (desc.isBlank()) "场景：$name" else "场景：$name · $desc"
        screen.status.text = "已选择「$name」，点下方「开始对话」"
    }

    // ---------------- 会话流程 ----------------

    private fun startSession() {
        val scene = selectedScene
        if (scene == null) {
            toast("请先选择一个场景")
            return
        }
        if (backendUrl().isEmpty()) {
            toast(getString(R.string.training_need_backend))
            return
        }
        if (busy) return
        busy = true
        talkBtn.isEnabled = false
        screen.status.text = "正在开始对话…"
        val base = backendUrl()
        val token = backendToken()
        thread(name = "rp-start") {
            val r = AnalysisClient.roleplayStart(base, token, scene)
            ui.post {
                busy = false
                if (!r.ok) {
                    screen.status.text = "开始失败：${r.error}"
                    talkBtn.isEnabled = true
                    return@post
                }
                val o = r.value!!
                sessionId = o.optInt("session_id", -1).takeIf { it > 0 }
                spokenMs = 0L
                chatBox.removeAllViews()
                appendBubble(o.optString("opening"), true)
                val llm = if (o.optBoolean("llm_available", false)) "AI 在线" else "未配置 AI（降级模式）"
                screen.status.text = "对话中 · $llm · 点麦克风录这一段"
                sceneHint.text = "场景：$selectedSceneName · 对话中"
                sceneScroll.visibility = View.GONE
                endBtn.isEnabled = true
                setPhase(Phase.IDLE)
                // 开场白照常朗读，但读完就停，不自动开麦
                speakOnly(o.optString("opening"))
            }
        }
    }

    private fun startListening() {
        if (sessionId == null) {
            toast("请先开始对话")
            return
        }
        if (phase == Phase.LISTENING || phase == Phase.THINKING ||
            phase == Phase.RECOGNIZING || busy
        ) return
        if (!hasMicPermission()) {
            pendingListen = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        // 先停掉正在播放的 AI 语音，避免把扬声器的声音录进去
        stopSpeaking()
        if (recorder.running) recorder.stop()

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(cacheDir, "rp_${stamp}_${System.currentTimeMillis() % 1000}.wav")
        segmentStartedAt = System.currentTimeMillis()

        recorder.onLevel = { level ->
            ui.post {
                if (phase != Phase.LISTENING) return@post
                // 圆球跟着音量轻微放大，给「正在录」的反馈
                val s = 1f + level.coerceIn(0f, 1f) * 0.22f
                orb.scaleX = s
                orb.scaleY = s
            }
        }

        setPhase(Phase.LISTENING)
        screen.status.text = "录音中… 0s（说完整段再点按钮提交）"
        if (!recorder.start(file)) {
            setPhase(Phase.IDLE)
            screen.status.text = "麦克风启动失败，请检查是否被其他应用占用"
            return
        }
        startRecordTicker()
    }

    /** 录音计时：只用于显示时长和 3 分钟兜底，不参与断句 */
    private fun startRecordTicker() {
        stopRecordTicker()
        val r = object : Runnable {
            override fun run() {
                if (phase != Phase.LISTENING) return
                val elapsed = System.currentTimeMillis() - segmentStartedAt
                if (elapsed >= MAX_RECORD_MS) {
                    stopListening(send = true, note = "已到单段最长 3 分钟，自动提交")
                    return
                }
                screen.status.text = "录音中… ${elapsed / 1000}s（说完整段，点「说完了，提交」）"
                ui.postDelayed(this, 500)
            }
        }
        recordTicker = r
        ui.postDelayed(r, 300)
    }

    private fun stopRecordTicker() {
        recordTicker?.let { ui.removeCallbacks(it) }
        recordTicker = null
    }

    /**
     * 「识别中」计时。后台 `/api/asr` 是**整段 WAV 上传 → 服务端 faster-whisper 转写**，
     * 没有流式结果，段落越长等得越久。不给秒数用户会以为卡死。
     */
    private fun startRecognizeTicker() {
        stopRecognizeTicker()
        recognizeStartedAt = System.currentTimeMillis()
        screen.status.text = "识别中…"
        val r = object : Runnable {
            override fun run() {
                if (phase != Phase.RECOGNIZING) return
                val sec = (System.currentTimeMillis() - recognizeStartedAt) / 1000
                screen.status.text = if (sec < 3) {
                    "识别中…"
                } else {
                    "识别中… ${sec}s（后台整段转写，段落越长越久）"
                }
                ui.postDelayed(this, 1000)
            }
        }
        recognizeTicker = r
        ui.postDelayed(r, 1000)
    }

    private fun stopRecognizeTicker() {
        recognizeTicker?.let { ui.removeCallbacks(it) }
        recognizeTicker = null
    }

    /**
     * 结束这一段录音。send=true 走「整段识别 → 发送给 AI」，send=false 只丢弃。
     * 录音线程的 join 放在后台线程，避免卡住界面。
     */
    private fun stopListening(send: Boolean, note: String? = null) {
        if (phase != Phase.LISTENING) return
        stopRecordTicker()
        val durationMs = System.currentTimeMillis() - segmentStartedAt
        setPhase(if (send) Phase.RECOGNIZING else Phase.IDLE)
        if (send) {
            startRecognizeTicker()
        } else {
            screen.status.text = note ?: "已取消录音"
        }
        thread(name = "rp-stop") {
            val file = recorder.stop()
            ui.post { onUtterance(file, send, durationMs) }
        }
    }

    private fun onUtterance(file: File?, shouldSend: Boolean, durationMs: Long) {
        if (!shouldSend) {
            try { file?.delete() } catch (_: Exception) {}
            if (!busy) {
                setPhase(Phase.IDLE)
                screen.status.text = "已取消这一段录音"
            }
            return
        }
        if (file == null || file.length() <= MIN_WAV_BYTES) {
            setPhase(Phase.IDLE)
            screen.status.text = "没有录到声音，点麦克风重录这一段"
            return
        }
        val base = backendUrl()
        val token = backendToken()
        sender.execute {
            // 整段一次上传，不做分片/流式
            val r = AnalysisClient.transcribe(base, token, file)
            try { file.delete() } catch (_: Exception) {}
            ui.post {
                val text = if (r.ok) r.value?.trim().orEmpty() else ""
                if (text.length < 2) {
                    setPhase(Phase.IDLE)
                    screen.status.text = "没听清（${r.error ?: "识别为空"}），点麦克风重录这一段"
                } else {
                    if (durationMs > 0) spokenMs += durationMs
                    appendBubble(text, false)
                    sendTurn(text)
                }
            }
        }
    }

    private fun sendTurn(text: String) {
        val sid = sessionId ?: return
        if (busy) return
        busy = true
        setPhase(Phase.THINKING)
        screen.status.text = "AI 正在回应…"
        val base = backendUrl()
        val token = backendToken()
        sender.execute {
            val r = AnalysisClient.roleplayTurn(base, token, sid, text)
            ui.post {
                busy = false
                if (!r.ok) {
                    appendBubble("（回应失败：${r.error}）", true)
                    screen.status.text = "发送失败"
                    setPhase(Phase.IDLE)
                    return@post
                }
                val o = r.value!!
                val reply = o.optString("reply").ifBlank { "（AI 没有返回内容）" }
                appendBubble(reply, true)
                screen.status.text =
                    "第 ${o.optInt("user_turn_count")} 回合 · 点麦克风开始下一段"
                speakOnly(reply)
            }
        }
    }

    private fun sendTypedText() {
        if (sessionId == null) {
            toast("请先开始对话")
            return
        }
        val text = input.text.toString().trim()
        if (text.isEmpty() || busy) return
        input.setText("")
        if (phase == Phase.LISTENING) stopListening(send = false)
        stopSpeaking()
        appendBubble(text, false)
        sendTurn(text)
    }

    /** AI 回完这一段就停：按开关朗读回复，读完回到等待，不自动开麦 */
    private fun speakOnly(text: String) {
        if (!autoSpeakBox.isChecked) {
            setPhase(Phase.IDLE)
            afterAiSpoke()
            return
        }
        speak(text) { afterAiSpoke() }
    }

    private fun afterAiSpoke() {
        if (sessionId == null) {
            setPhase(Phase.IDLE)
            return
        }
        setPhase(Phase.IDLE)
        screen.status.text = "点麦克风开始下一段，说完再点一次提交"
    }

    private fun endSession() {
        val sid = sessionId ?: return
        if (busy) return
        if (phase == Phase.LISTENING) stopListening(send = false)
        stopSpeaking()
        busy = true
        endBtn.isEnabled = false
        talkBtn.isEnabled = false
        screen.status.text = "正在生成评估…"
        val base = backendUrl()
        val token = backendToken()
        val durationSec = spokenMs / 1000.0
        thread(name = "rp-end") {
            val r = AnalysisClient.roleplayEnd(base, token, sid)
            ui.post {
                busy = false
                sessionId = null
                if (r.ok) {
                    val o = r.value!!
                    appendBubble(o.optString("evaluation"), true)
                    screen.status.text = "评估完成（共 ${o.optInt("user_turn_count")} 回合）"
                    reportTask(
                        score = o.optDouble("overall_score", 0.0).takeIf { it > 0 },
                        duration = durationSec.takeIf { it > 0 },
                        note = "角色扮演完成"
                    )
                } else {
                    screen.status.text = "评估失败：${r.error}"
                }
                endBtn.isEnabled = false
                sceneHint.text = "场景：$selectedSceneName · 已结束，可重新开始"
                sceneScroll.visibility = View.VISIBLE
                setPhase(Phase.IDLE)
            }
        }
    }

    // ---------------- 语音合成 / 播放 ----------------

    private fun speak(text: String, onDone: () -> Unit) {
        val clean = cleanForTts(text)
        if (clean.isBlank()) {
            onDone()
            return
        }
        val token = ++speakToken
        setPhase(Phase.SPEAKING)
        speakSegment(token, splitForTts(clean), 0, onDone)
    }

    /**
     * 逐句合成再播放：第一句先出声（比整段合成快），
     * 句子播完自动接下一句，全部播完才回调 [onDone]。
     */
    private fun speakSegment(token: Int, segments: List<String>, index: Int, onDone: () -> Unit) {
        if (token != speakToken) return
        if (index >= segments.size) {
            setPhase(Phase.IDLE)
            onDone()
            return
        }
        val out = File(File(cacheDir, "rp_tts"), "rp_${token}_$index.wav")
        out.parentFile?.mkdirs()
        val sentence = segments[index]
        ttsExec.execute {
            var r = TtsEngine.synthesize(this, sentence, 1.0, out)
            if (!r.ok && TtsEngine.load(this).useCosyVoice) {
                // CosyVoice 掉线时退回系统 TTS，保证「AI 一定有声音」
                r = TtsEngine.synthesize(this, sentence, 1.0, out, forceSystem = true)
            }
            ui.post {
                if (token != speakToken) {
                    try { out.delete() } catch (_: Exception) {}
                    return@post
                }
                if (!r.ok) {
                    screen.status.text = "朗读失败：${r.error}（可继续用文字对话）"
                    setPhase(Phase.IDLE)
                    onDone()
                    return@post
                }
                try {
                    player?.release()
                    player = MediaPlayer().apply {
                        setDataSource(out.absolutePath)
                        setOnCompletionListener {
                            ui.post {
                                try { out.delete() } catch (_: Exception) {}
                                speakSegment(token, segments, index + 1, onDone)
                            }
                        }
                        setOnErrorListener { _, _, _ ->
                            ui.post {
                                screen.status.text = "播放失败"
                                setPhase(Phase.IDLE)
                                onDone()
                            }
                            true
                        }
                        prepare()
                        start()
                    }
                } catch (e: Exception) {
                    screen.status.text = "播放失败：${e.message}"
                    setPhase(Phase.IDLE)
                    onDone()
                }
            }
        }
    }

    private fun stopSpeaking() {
        speakToken++
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        if (phase == Phase.SPEAKING) setPhase(Phase.IDLE)
    }

    /** 去掉 Markdown 记号，避免 TTS 把 * # ` 之类念出来 */
    private fun cleanForTts(text: String): String =
        text.replace(Regex("[*_`#>\\[\\]]"), " ")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex("\\n{2,}"), "\n")
            .trim()

    /** 按句切分，长句再按逗号切，单段不超过约 60 字 */
    private fun splitForTts(text: String): List<String> {
        val sentences = text.split(Regex("(?<=[。！？!?；;\\n])"))
            .map { it.trim() }.filter { it.isNotEmpty() }
        val out = mutableListOf<String>()
        val buf = StringBuilder()
        fun flush() {
            if (buf.isNotEmpty()) {
                out.add(buf.toString())
                buf.clear()
            }
        }
        for (sentence in sentences) {
            if (sentence.length <= 60) {
                if (buf.length + sentence.length > 60) flush()
                buf.append(sentence)
            } else {
                for (part in sentence.split(Regex("(?<=[，,、])"))) {
                    if (buf.length + part.length > 60) flush()
                    buf.append(part)
                }
            }
        }
        flush()
        return out.ifEmpty { listOf(text) }
    }

    // ---------------- 权限 / 生命周期 ----------------

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onPause() {
        super.onPause()
        if (phase == Phase.LISTENING) stopListening(send = false, note = "已暂停录音")
        stopSpeaking()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopRecordTicker()
        speakToken++
        try { player?.release() } catch (_: Exception) {}
        player = null
        recorder.release()
        sender.shutdown()
        ttsExec.shutdown()
    }
}
