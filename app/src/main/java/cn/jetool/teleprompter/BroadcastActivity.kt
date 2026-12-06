package cn.jetool.teleprompter

import android.content.Intent
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.jetool.cosyvoice.CosyVoiceException
import com.jetool.cosyvoice.VoiceList
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sin

/**
 * 数字人播报：选好若干篇文稿 → 数字人用指定音色一篇接一篇地念，念完从头循环。
 *
 * 「播什么」的两处区别：
 * - **原文直读**：把 `ScriptStore` 里的正文原样送去合成；
 * - **每轮用大模型重新整理**：每轮到某篇稿子时，都拿**原稿**重新生成一版新的口播稿再播，
 *   上一版只在 prompt 里当「别再说一遍同样的话」的反例，不会被复用、也不会被念第二遍。
 *
 * 队列是**实时**的：播报过程中改勾选、调顺序都立刻生效——
 * 当前这篇照常念完，然后按新顺序接着念；想立刻换篇就点「▶ 从这里播」，
 * 会打断正在念的这一篇，直接从指定那篇开始（这是「中断」的唯一入口）。
 *
 * 播报是阻塞式的顺序流程（整理 → 合成 → 播放 → 下一篇），跑在单独的工作线程；
 * 播放与口型动画在主线程，屏幕常亮。页面销毁（返回/被回收）后停止播报，
 * 切到后台则继续念（`onPause` 不停）。
 */
class BroadcastActivity : AppCompatActivity() {

    companion object {
        /** 上次的播报清单（逗号分隔的文稿 id，顺序即播报顺序） */
        private const val PREF_PLAYLIST = "digitalPlaylist"

        /** 上次选的播报方式：true = 每轮大模型重新整理 */
        private const val PREF_REWRITE = "digitalRewrite"

        private const val TTS_SPEED = 1.0

        /** 两篇之间留一点气口；音频已经预取好，这里不需要再等合成 */
        private const val GAP_MS = 400L

        /** 备稿线程最多提前准备几篇（当前之后） */
        private const val PREFETCH_AHEAD = 3

        /** 分段合成：一段最多几句 / 最多几个字（先出这一小段，后面的同时合成） */
        private const val SEG_MAX_SENTENCES = 3
        private const val SEG_MAX_CHARS = 90

        private const val MOUTH_TICK_MS = 40L

        /** 「本次播报内容」默认高度；点「展开」放大到 [NOW_EXPANDED_DP] */
        private const val NOW_HEIGHT_DP = 140
        private const val NOW_EXPANDED_DP = 380

        /** 手动滑动后暂停自动跟随的时长 */
        private const val PROMPT_HOLD_MS = 3000L
    }

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())

    // 视图
    private lateinit var avatar: DigitalHumanView
    private lateinit var tvStageTitle: TextView
    private lateinit var tvStageSub: TextView
    private lateinit var tvNowText: TextView
    private lateinit var nowScroll: ScrollView
    private lateinit var btnNowExpand: Button
    private lateinit var btnNowPrompt: Button
    private var nowExpanded = false

    /** 当前这段真正在念的文字（提词层用它，换篇自动换稿） */
    @Volatile private var nowTextRaw = ""

    /** 当前进度 0~1（提词层按它滚） */
    @Volatile private var lastProgressFrac = 0f

    /** 当前这一段在全篇里的字位置（按字数算进度，比按时间更贴） */
    @Volatile private var curCharStart = 0
    @Volatile private var curChars = 0
    @Volatile private var curTotalChars = 0

    /** 用户手动滑动播报文本后，暂停自动跟随的时间点（3 秒后自动恢复） */
    @Volatile private var promptHoldUntil = 0L
    private lateinit var tvSelected: TextView
    private lateinit var listBox: LinearLayout
    private lateinit var orderBox: LinearLayout
    private lateinit var spVoice: Spinner
    private lateinit var tvVoiceHint: TextView
    private lateinit var rgMode: RadioGroup
    private lateinit var rbPlain: RadioButton
    private lateinit var rbRewrite: RadioButton
    private lateinit var tvModeHint: TextView
    private lateinit var btnStart: Button
    private lateinit var btnPause: Button
    private lateinit var btnStop: Button
    private lateinit var tvStatus: TextView

    /** 播报队列：LinkedHashMap 的插入顺序 = 播报顺序。主线程改、工作线程读，用 [listLock] 同步 */
    private val selected = LinkedHashMap<String, Script>()
    private val listLock = Any()
    private val checkboxes = LinkedHashMap<String, CheckBox>()

    // 音色
    private var voiceIds: List<String> = emptyList()
    private var restoringVoice = false

    // 播报状态
    @Volatile private var running = false
    @Volatile private var stopRequested = false
    /** 暂停：停止当前这句的播放；恢复后从这一句开头重新念（不跳句、不整篇重来） */
    @Volatile private var paused = false
    @Volatile private var rewriteEnabled = false

    /** 正在念的文稿 id；主线程据此在顺序列表里打标记 */
    @Volatile private var playingId: String? = null

    /** 用户点了「从这里播」：下一轮循环优先念它（消费一次即清空） */
    @Volatile private var pendingJumpTo: String? = null

    /** pickNext 刚消费掉一次插播：用来在界面上下一条「已切到…」的提示 */
    private var jumpedTargetId: String? = null

    /** 这次插播是不是「打断正在播的那一篇」；false = 还没开始播，只是选了个起点 */
    private var jumpWasInterrupt = false

    /** 上一篇念完的 id：决定「下一篇」是当前顺序里的哪一个 */
    private var lastFinishedId: String? = null
    private var roundNo = 1

    @Volatile private var worker: Thread? = null
    private var player: MediaPlayer? = null
    @Volatile private var playLatch: CountDownLatch? = null
    private var mouthRunnable: Runnable? = null
    private var mouthSmooth = 0f

    /** 每篇稿子上一次被 LLM 整理出来的版本，仅用于下一轮「别重复」 */
    private val lastVersions = HashMap<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 循环播报可能要连续跑很久，别让屏幕自己黑掉
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val screen = UiKit.build(this, getString(R.string.digital_title)) { finish() }
        tvStatus = screen.status
        tvStatus.text = getString(R.string.digital_stage_idle)
        buildUi(screen.content)
        bindScripts()
        bindVoice()
        updateButtons()
    }

    // ---------------------------------------------------------------- 界面

    private fun buildUi(content: LinearLayout) {
        avatar = DigitalHumanView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                UiKit.dp(this@BroadcastActivity, 268)
            )
        }
        content.addView(avatar)

        tvStageTitle = TextView(this).apply {
            text = ""
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(UiKit.primary(this@BroadcastActivity))
            setPadding(0, UiKit.dp(this@BroadcastActivity, 10), 0, 2)
        }
        content.addView(tvStageTitle)

        tvStageSub = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(UiKit.secondary(this@BroadcastActivity))
            minHeight = UiKit.dp(this@BroadcastActivity, 18)
        }
        content.addView(tvStageSub)

        // 本轮实际播报的文本：跟着播报自动滚动（提词），也能手动划、能展开
        val nowHeader = UiKit.hbox(this)
        nowHeader.addView(
            UiKit.sectionTitle(this, getString(R.string.digital_now_text)),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        btnNowPrompt = UiKit.smallButton(this, getString(R.string.digital_now_prompt)) { openPrompter() }
        nowHeader.addView(btnNowPrompt)
        btnNowExpand = UiKit.smallButton(this, getString(R.string.digital_now_expand)) { toggleNowHeight() }
        nowHeader.addView(btnNowExpand)
        content.addView(nowHeader)

        tvNowText = UiKit.body(this, getString(R.string.digital_now_empty), 12.5f, UiKit.secondary(this))
        nowScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this@BroadcastActivity, NOW_HEIGHT_DP)
            )
            setBackgroundColor(UiKit.card(this@BroadcastActivity))
            setPadding(UiKit.dp(this@BroadcastActivity, 10), UiKit.dp(this@BroadcastActivity, 6),
                UiKit.dp(this@BroadcastActivity, 10), UiKit.dp(this@BroadcastActivity, 6))
            addView(tvNowText)
            // 手动滑动时让自动跟随歇一会儿，不然会跟用户抢
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN ||
                    event.actionMasked == MotionEvent.ACTION_MOVE
                ) {
                    promptHoldUntil = SystemClock.uptimeMillis() + PROMPT_HOLD_MS
                }
                false
            }
        }
        content.addView(nowScroll)

        // ---- 播报清单（勾选 = 进队列） ----
        content.addView(UiKit.sectionTitle(this, getString(R.string.digital_section_scripts)))
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listBox)

        content.addView(
            actionRow(
                getString(R.string.digital_select_all) to { setAllChecked(true) },
                getString(R.string.digital_clear_all) to { setAllChecked(false) },
                getString(R.string.digital_refresh) to { bindScripts() }
            )
        )
        tvSelected = UiKit.hint(this, "")
        content.addView(tvSelected)

        // ---- 播报顺序（可随时调、可插播） ----
        content.addView(UiKit.sectionTitle(this, getString(R.string.digital_section_order)))
        content.addView(UiKit.hint(this, getString(R.string.digital_order_hint)))
        orderBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(orderBox)

        // ---- 音色 ----
        content.addView(UiKit.sectionTitle(this, getString(R.string.digital_section_voice)))
        val voiceRow = UiKit.hbox(this)
        spVoice = Spinner(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        voiceRow.addView(spVoice)
        val btnManage = UiKit.smallButton(this, getString(R.string.digital_voice_manage)) {
            startActivity(Intent(this, VoiceActivity::class.java))
        }
        btnManage.setPadding(UiKit.dp(this, 8), 0, UiKit.dp(this, 8), 0)
        voiceRow.addView(btnManage)
        content.addView(voiceRow)

        tvVoiceHint = UiKit.hint(this, getString(R.string.digital_voice_loading))
        content.addView(tvVoiceHint)

        // ---- 播报方式 ----
        content.addView(UiKit.sectionTitle(this, getString(R.string.digital_section_mode)))
        rgMode = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        rbPlain = RadioButton(this).apply {
            id = View.generateViewId()
            text = getString(R.string.digital_mode_plain)
            textSize = 14f
        }
        rbRewrite = RadioButton(this).apply {
            id = View.generateViewId()
            text = getString(R.string.digital_mode_rewrite)
            textSize = 14f
        }
        rgMode.addView(rbPlain)
        rgMode.addView(rbRewrite)
        content.addView(rgMode)

        tvModeHint = UiKit.hint(this, getString(R.string.digital_mode_plain_hint))
        content.addView(tvModeHint)

        val savedRewrite = prefs.getBoolean(PREF_REWRITE, false)
        rgMode.check(if (savedRewrite) rbRewrite.id else rbPlain.id)
        rgMode.setOnCheckedChangeListener { _, _ -> onModeChanged() }
        onModeChanged()

        // ---- 控制 ----
        val ctrl = UiKit.hbox(this)
        btnStart = UiKit.smallButton(this, getString(R.string.digital_start)) { startBroadcast() }
        btnPause = UiKit.smallButton(this, getString(R.string.digital_pause)) { togglePause() }
        btnStop = UiKit.smallButton(this, getString(R.string.digital_stop)) { stopBroadcast() }
        val third = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        ctrl.addView(btnStart, third)
        ctrl.addView(btnPause, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = UiKit.dp(this@BroadcastActivity, 8)
        })
        ctrl.addView(btnStop, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = UiKit.dp(this@BroadcastActivity, 8)
        })
        content.addView(ctrl)
    }

    private fun actionRow(vararg actions: Pair<String, () -> Unit>): LinearLayout {
        val row = UiKit.hbox(this)
        actions.forEachIndexed { index, (label, action) ->
            val b = UiKit.smallButton(this, label, action)
            b.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index > 0) marginStart = UiKit.dp(this@BroadcastActivity, 6)
            }
            row.addView(b)
        }
        return row
    }

    /**
     * 全屏提词：盖一层提词器，文字跟着当前播报换、滚动跟着音频进度走。
     *
     * 没在播报时也能打开，显示队列第一篇（或当前草稿），当普通提词器读。
     */
    private fun openPrompter() {
        val fallback = snapshot().firstOrNull()?.content?.trim().orEmpty()
            .ifBlank { prefs.getString("lastText", "").orEmpty().trim() }
        if (nowTextRaw.isBlank() && fallback.isBlank()) {
            toast(getString(R.string.digital_prompt_empty))
            return
        }
        TeleprompterOverlay.showFollowing(
            this,
            { nowTextRaw.ifBlank { fallback } },
            { lastProgressFrac }
        )
    }

    /** 「本次播报内容」展开 / 收起：展开只是把滚动区加高，方便当成提词器读 */
    private fun toggleNowHeight() {
        nowExpanded = !nowExpanded
        nowScroll.layoutParams = (nowScroll.layoutParams as LinearLayout.LayoutParams).apply {
            height = UiKit.dp(
                this@BroadcastActivity,
                if (nowExpanded) NOW_EXPANDED_DP else NOW_HEIGHT_DP
            )
        }
        nowScroll.requestLayout()
        btnNowExpand.text = getString(
            if (nowExpanded) R.string.digital_now_collapse else R.string.digital_now_expand
        )
    }

    /**
     * 播报时的提词跟随：按播放进度把正文滚到「正在念的那一句」附近。
     *
     * 没有逐字时间戳，就按「播放位置 / 总时长」线性映射整段文字——TTS 语速基本匀速，
     * 实际读起来足够跟得上。用户手动滑动后 3 秒内不抢滚动（见 [promptHoldUntil]）。
     */
    private fun followPlayback(positionMs: Int, wave: SpeechWave?) {
        if (!::nowScroll.isInitialized) return
        if (SystemClock.uptimeMillis() < promptHoldUntil) return
        val child = nowScroll.getChildAt(0) ?: return
        val max = (child.height - nowScroll.height).coerceAtLeast(0)
        if (max <= 0) return
        val total = wave?.durationMs?.takeIf { it > 0 }
            ?: runCatching { player?.duration?.toLong() }.getOrNull()?.takeIf { it > 0 }
            ?: return
        val inSegment = (positionMs.toFloat() / total).coerceIn(0f, 1f)
        val totalChars = curTotalChars
        val frac = if (totalChars > 0) {
            ((curCharStart + inSegment * curChars) / totalChars).coerceIn(0f, 1f)
        } else {
            inSegment
        }
        lastProgressFrac = frac
        val y = (child.height * frac - nowScroll.height * 0.35f).toInt().coerceIn(0, max)
        if (abs(nowScroll.scrollY - y) > 2) nowScroll.scrollTo(0, y)
    }

    private fun onModeChanged() {
        val rewrite = rbRewrite.isChecked
        tvModeHint.text = getString(
            if (rewrite) R.string.digital_mode_rewrite_hint else R.string.digital_mode_plain_hint
        )
        if (rewrite && !llmConfigured()) {
            tvModeHint.text = getString(R.string.digital_llm_missing)
            tvModeHint.setTextColor(UiKit.warn())
        } else {
            tvModeHint.setTextColor(UiKit.secondary(this))
        }
        // 播报中切方式：立刻换掉（正在念的这段不打断，下一篇按新模式重做）
        if (running && rewrite != rewriteEnabled) {
            rewriteEnabled = rewrite
            preparer.invalidate()
            tvStatus.text = getString(
                R.string.digital_mode_switched,
                getString(if (rewrite) R.string.digital_mode_rewrite else R.string.digital_mode_plain)
            )
        }
    }

    // ---------------------------------------------------------------- 清单与顺序

    private fun snapshot(): List<Script> = synchronized(listLock) { selected.values.toList() }

    private fun bindScripts() {
        val scripts = ScriptStore.list(this)
        listBox.removeAllViews()
        checkboxes.clear()

        if (scripts.isEmpty()) {
            listBox.addView(UiKit.hint(this, getString(R.string.digital_scripts_empty)))
            listBox.addView(UiKit.button(this, getString(R.string.digital_scripts_go)) {
                startActivity(Intent(this, ScriptsActivity::class.java))
            })
            synchronized(listLock) { selected.clear() }
            updateSelectedHint()
            updateButtons()
            renderOrder()
            return
        }

        // 播报中刷新：沿用当前队列与顺序；平时按上次保存的清单（没有就取当前正文）
        val wanted = if (running) {
            snapshot().map { it.id }
        } else {
            prefs.getString(PREF_PLAYLIST, "").orEmpty()
                .split(",").map { it.trim() }.filter { it.isNotBlank() }
                .ifEmpty { listOfNotNull(prefs.getString("currentScriptId", null)) }
        }

        val rebuilt = LinkedHashMap<String, Script>()
        wanted.forEach { id -> scripts.firstOrNull { it.id == id }?.let { rebuilt[id] = it } }
        synchronized(listLock) {
            selected.clear()
            selected.putAll(rebuilt)
        }

        scripts.forEach { script ->
            val cb = CheckBox(this).apply {
                text = "${script.title} · ${script.content.count { c -> !c.isWhitespace() }} 字"
                textSize = 14f
                isChecked = rebuilt.containsKey(script.id)
                setPadding(0, UiKit.dp(this@BroadcastActivity, 2), 0, UiKit.dp(this@BroadcastActivity, 2))
            }
            cb.setOnCheckedChangeListener { _, checked ->
                synchronized(listLock) {
                    if (checked) selected[script.id] = script else selected.remove(script.id)
                }
                persistPlaylist()
                updateSelectedHint()
                updateButtons()
                renderOrder()
            }
            checkboxes[script.id] = cb
            listBox.addView(cb)
        }

        updateSelectedHint()
        updateButtons()
        renderOrder()
        persistPlaylist()
    }

    private fun setAllChecked(checked: Boolean) {
        // 全选/清空在播报中也允许：队列是实时的，改完下一轮就生效
        checkboxes.values.forEach { it.isChecked = checked }
    }

    /** 队列顺序列表：↑↓ 调顺序，▶ 立即从这一篇开始 */
    private fun renderOrder() {
        if (!::orderBox.isInitialized) return
        orderBox.removeAllViews()
        val items = snapshot()
        if (items.isEmpty()) {
            orderBox.addView(UiKit.hint(this, getString(R.string.digital_order_empty)))
            return
        }
        items.forEachIndexed { index, script ->
            val row = UiKit.hbox(this)
            val playing = script.id == playingId
            val label = TextView(this).apply {
                text = if (playing) "🔊 ${index + 1}. ${script.title}" else "${index + 1}. ${script.title}"
                textSize = 14f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(if (playing) UiKit.accent() else UiKit.primary(this@BroadcastActivity))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(label)
            row.addView(orderAction("↑") { move(script.id, -1) })
            row.addView(orderAction("↓") { move(script.id, 1) })
            row.addView(orderAction(getString(R.string.digital_jump_short)) { jumpTo(script.id) })
            orderBox.addView(row)
        }
    }

    private fun orderAction(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(UiKit.dp(this@BroadcastActivity, 10), UiKit.dp(this@BroadcastActivity, 4),
            UiKit.dp(this@BroadcastActivity, 10), UiKit.dp(this@BroadcastActivity, 4))
        setTextColor(UiKit.accent())
        setBackgroundResource(android.R.drawable.list_selector_background)
        setOnClickListener { onClick() }
    }

    private fun move(id: String, delta: Int) {
        synchronized(listLock) {
            val from = selected.keys.indexOf(id)
            if (from < 0) return
            val to = (from + delta).coerceIn(0, selected.size - 1)
            if (to == from) return
            val entries = selected.entries.toMutableList()
            val entry = entries.removeAt(from)
            entries.add(to, entry)
            selected.clear()
            entries.forEach { selected[it.key] = it.value }
        }
        persistPlaylist()
        renderOrder()
    }

    /**
     * 从指定文稿开始播报。
     *
     * - 正在播报：打断当前这一篇，立刻改念指定那篇（「中断并从指定位置开始」）；
     * - 还没开始：把起点记下来再开播。
     */
    private fun jumpTo(scriptId: String) {
        if (!running) {
            jumpWasInterrupt = false
            pendingJumpTo = scriptId
            startBroadcast()
            // 没开起来（清单空了 / 大模型没配）：别把这个起点留到下次
            if (!running) pendingJumpTo = null
            return
        }
        val target = synchronized(listLock) { selected[scriptId] }
        val title = target?.title.orEmpty()
        jumpWasInterrupt = true
        pendingJumpTo = scriptId
        interruptCurrentPlayback()
        // 让备稿线程立刻改做这一段（正在做的那段做完就作废），少等一点
        if (target != null) {
            preparer.plan(listOf(target to roundNo) + upcoming(snapshot(), target, PREFETCH_AHEAD))
        }
        ui { tvStatus.text = getString(R.string.digital_jump_switching, title) }
    }

    private fun persistPlaylist() {
        val ids = snapshot().map { it.id }
        prefs.edit().putString(PREF_PLAYLIST, ids.joinToString(",")).apply()
    }

    private fun updateSelectedHint() {
        if (!::tvSelected.isInitialized) return
        tvSelected.text = getString(R.string.digital_selected_count, snapshot().size)
    }

    private fun updateButtons() {
        if (!::btnStart.isInitialized) return
        btnStart.isEnabled = !running && snapshot().isNotEmpty()
        btnStop.isEnabled = running
        if (::btnPause.isInitialized) {
            btnPause.isEnabled = running
            btnPause.text = getString(if (paused) R.string.digital_resume else R.string.digital_pause)
        }
    }

    /** 暂停 / 继续。暂停后继续时从当前这一句的开头重新念。 */
    private fun togglePause() {
        if (!running) return
        if (paused) {
            paused = false
            ui {
                avatar.setSpeaking(true)
                tvStatus.text = getString(R.string.digital_resumed)
                updateButtons()
            }
        } else {
            paused = true
            try {
                player?.pause()
            } catch (_: Exception) {
            }
            playLatch?.countDown()      // 让工作线程立即从 await 返回，识别为「暂停」
            ui {
                avatar.setSpeaking(false)
                avatar.setMouth(0f)
                tvStatus.text = getString(R.string.digital_paused)
                updateButtons()
            }
        }
    }

    // ---------------------------------------------------------------- 音色

    private fun bindVoice() {
        val cfg = TtsEngine.load(this)
        if (!cfg.useCosyVoice) {
            voiceIds = emptyList()
            spVoice.isEnabled = false
            spVoice.adapter = adapter(listOf(getString(R.string.digital_voice_system)))
            tvVoiceHint.text = getString(R.string.digital_voice_system_hint)
            return
        }
        spVoice.isEnabled = false
        tvVoiceHint.text = getString(R.string.digital_voice_loading)
        thread(name = "digital-voices") {
            val outcome = try {
                Result.success(VoiceCenter.listBlockingWithRetry(false))
            } catch (e: CosyVoiceException) {
                Result.failure<VoiceList>(e)
            } catch (e: Exception) {
                Result.failure<VoiceList>(e)
            }
            main.post {
                if (isFinishing || isDestroyed) return@post
                outcome.onSuccess { list ->
                    val ids = list.voices.map { it.id }
                    if (ids.isEmpty()) {
                        voiceIds = emptyList()
                        spVoice.isEnabled = false
                        spVoice.adapter = adapter(listOf(getString(R.string.digital_voice_system)))
                        tvVoiceHint.text = getString(R.string.digital_voice_none)
                        return@onSuccess
                    }
                    voiceIds = ids
                    val current = VoiceCenter.currentVoice(this@BroadcastActivity)
                    val idx = ids.indexOf(current).let { if (it >= 0) it else 0 }
                    // 换 adapter / setSelection 会触发 onItemSelected(0)，别把它当用户改音色
                    restoringVoice = true
                    spVoice.adapter = adapter(ids)
                    spVoice.setSelection(idx, false)
                    restoringVoice = false
                    spVoice.isEnabled = true
                    tvVoiceHint.text = if (current.isNotBlank() && !ids.contains(current)) {
                        // 存着的音色不在服务里（换机器/删掉了），退回第一个并说明
                        getString(R.string.digital_voice_missing, current, ids[idx])
                    } else {
                        getString(R.string.digital_voice_loaded, ids.size, ids[idx])
                    }
                    spVoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                        override fun onItemSelected(
                            parent: AdapterView<*>?, view: View?, position: Int, id: Long
                        ) {
                            if (restoringVoice) return
                            val voice = voiceIds.getOrNull(position) ?: return
                            if (voice.isBlank()) return
                            VoiceCenter.setCurrentVoice(this@BroadcastActivity, voice)
                            tvVoiceHint.text = getString(
                                R.string.digital_voice_loaded, voiceIds.size, voice
                            )
                        }

                        override fun onNothingSelected(parent: AdapterView<*>?) {}
                    }
                }.onFailure { e ->
                    val msg = (e as? CosyVoiceException)?.toUserMessage() ?: e.message.orEmpty()
                    voiceIds = emptyList()
                    spVoice.isEnabled = false
                    spVoice.adapter = adapter(listOf(getString(R.string.digital_voice_system)))
                    tvVoiceHint.text = getString(R.string.digital_voice_failed, msg)
                }
            }
        }
    }

    private fun adapter(items: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, items)
            .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

    private fun currentVoiceId(): String {
        val pos = spVoice.selectedItemPosition
        return voiceIds.getOrNull(pos).orEmpty()
    }

    // ---------------------------------------------------------------- 播报流程

    /**
     * 备好的一段音频（一篇稿子会被切成 2~3 句一段，边播边合成后面的）。
     *
     * [charStart]/[chars]/[totalChars] 用来算提词进度：这一篇念到第几个字，一目了然。
     */
    private class Prepared(
        val scriptId: String,
        val round: Int,
        val segmentIndex: Int,
        val totalSegments: Int,
        val segmentText: String,
        val fullText: String,
        val charStart: Int,
        val chars: Int,
        val totalChars: Int,
        val file: File,
        val wave: SpeechWave?,
        val usedRewrite: Boolean
    )

    /** 一篇稿子整理后的全文（是否用了大模型版本） */
    private class SourceText(val text: String, val usedRewrite: Boolean)

    private sealed class AwaitResult {
        class Ok(val prepared: Prepared) : AwaitResult()
        object Aborted : AwaitResult()
        class Failed(val message: String) : AwaitResult()
    }

    private val preparer = AudioPreparer()

    @Volatile private var lastPrepareError: String? = null

    /**
     * 后台「备稿」线程：**当前这段还在播的时候**，就把下一篇的大模型整理与语音合成做完，
     * 播完立刻能接上，不用再等十几秒的合成。
     *
     * - 同一时刻只做一段（CosyVoice 串行更稳，也避免两条请求互相拖慢）；
     * - 请求会被后到的覆盖：用户改队列/点「从这里播」时，做完的那段如果已经不需要就直接删掉；
     * - `ready` 里最多躺一段，被取走即清空，临时文件跟着删。
     */
    /**
     * 后台「备稿」线程：**边播边合成**，长稿不用等整篇。
     *
     * 一篇稿子先整理（需要时调大模型），再切成 2~3 句一段的小段；
     * 播第 i 段时，第 i+1、i+2 段已经在合成；一篇切完自动接着备下一篇。
     *
     * - 同一时刻只合成一段（CosyVoice 串行更稳，也避免两条请求互相拖慢）；
     * - 计划外的成品立刻删；切换播报方式时 generation+1，在途结果自然作废。
     */
    private inner class AudioPreparer {
        /** 一篇稿子的备稿状态：切好的段、已经合成到第几段 */
        private inner class ArticleState(val script: Script, val round: Int) {
            var segments: List<String>? = null
            var offsets: IntArray = IntArray(0)
            var totalChars = 0
            var cursor = 0
            var usedRewrite = false
            var fullText: String = ""

            val complete: Boolean get() = segments != null && cursor >= (segments?.size ?: 0)
        }

        private val lock = Object()

        /** 想准备好的顺序（第一个 = 马上要播的），key 见 [key] */
        private val desired = LinkedHashMap<String, ArticleState>()

        /** 已备好的成品，key = "articleKey#segIndex"（用完即删） */
        private val done = HashMap<String, Prepared>()

        /** 失败的（本轮不再重试，免得死循环） */
        private val failed = HashMap<String, String>()

        private var workingKey: String? = null

        @Volatile private var alive = false
        private var thread: Thread? = null

        /** 播报方式切换一次就 +1：旧模式备好的成品、在途结果自动作废 */
        private var generation = 0

        private fun key(script: Script, round: Int) = "$generation|$round|${script.id}"
        private fun segKey(articleKey: String, seg: Int) = "$articleKey#$seg"

        /** 播报方式变了：已备好的、失败的、在途的都作废，下一轮 plan() 重新做 */
        fun invalidate() {
            synchronized(lock) {
                generation++
                done.values.forEach { it.file.delete() }
                done.clear()
                failed.clear()
                desired.clear()
                lock.notifyAll()
            }
        }

        fun start() {
            if (thread != null) return
            alive = true
            thread = Thread({ loop() }, "digital-prepare").also { it.start() }
        }

        fun shutdown() {
            alive = false
            thread?.interrupt()
            thread = null
            synchronized(lock) {
                workingKey = null
                desired.clear()
                failed.clear()
                done.values.forEach { it.file.delete() }
                done.clear()
                lock.notifyAll()
            }
        }

        /**
         * 用最新的「接下来要播的几篇」替换备稿计划（[jobs] 第一个就是当前目标）。
         * 计划外的成品立刻删掉；计划内的保持原有先后（正在做的那篇不会被重做）。
         */
        fun plan(jobs: List<Pair<Script, Int>>) {
            synchronized(lock) {
                val keep = jobs.map { key(it.first, it.second) }.toHashSet()

                val d = desired.keys.iterator()
                while (d.hasNext()) if (d.next() !in keep) d.remove()

                val f = failed.keys.iterator()
                while (f.hasNext()) if (f.next() !in keep) f.remove()

                val it = done.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (e.key.substringBefore('#') !in keep) {
                        e.value.file.delete()
                        it.remove()
                    }
                }

                jobs.forEach { (script, round) ->
                    val k = key(script, round)
                    if (!desired.containsKey(k)) desired[k] = ArticleState(script, round)
                }
                lock.notifyAll()
            }
            start()
        }

        /** 取第 [seg] 段；还没备好返回 null（不阻塞） */
        fun take(script: Script, round: Int, seg: Int): Prepared? = synchronized(lock) {
            done.remove(segKey(key(script, round), seg))
        }

        fun failure(script: Script, round: Int): String? = synchronized(lock) {
            failed[key(script, round)]
        }

        private fun loop() {
            while (alive) {
                val job = synchronized(lock) {
                    val next = desired.entries.firstOrNull { (k, st) ->
                        k != workingKey && !st.complete && !failed.containsKey(k)
                    }
                    if (next == null) {
                        try {
                            lock.wait(150)
                        } catch (_: InterruptedException) {
                        }
                        null
                    } else {
                        workingKey = next.key
                        next
                    }
                } ?: continue

                val articleKey = job.key
                val state = job.value

                // 第一次轮到这篇：先整理（可能要调大模型）再切段，一次算好
                if (state.segments == null) {
                    val source = buildText(state.script)
                    if (!alive) break
                    synchronized(lock) {
                        if (source == null) {
                            // 空稿：标成完成，别让它占着队列
                            state.segments = emptyList()
                            state.totalChars = 0
                        } else {
                            val segs = splitIntoSegments(source.text)
                            val offsets = IntArray(segs.size)
                            var acc = 0
                            for (i in segs.indices) {
                                offsets[i] = acc
                                acc += segs[i].count { !it.isWhitespace() }
                            }
                            state.segments = segs
                            state.offsets = offsets
                            state.totalChars = acc
                            state.usedRewrite = source.usedRewrite
                            state.fullText = source.text
                        }
                        state.cursor = 0
                        lock.notifyAll()
                    }
                }

                val segs = synchronized(lock) { state.segments } ?: emptyList()
                val segIndex = synchronized(lock) { state.cursor }

                if (segIndex >= segs.size) {
                    synchronized(lock) {
                        if (workingKey == articleKey) workingKey = null
                        lock.notifyAll()
                    }
                    continue
                }

                val prepared = synthesizeSegment(state, segIndex, segs[segIndex])

                synchronized(lock) {
                    workingKey = null
                    if (prepared != null) {
                        if (desired.containsKey(articleKey)) {
                            done[segKey(articleKey, segIndex)] = prepared
                            state.cursor = segIndex + 1
                        } else {
                            prepared.file.delete()   // 计划已变（改队列/跳播），这段作废
                        }
                    } else if (alive && desired.containsKey(articleKey)) {
                        failed[articleKey] = lastPrepareError ?: "合成失败"
                        // 半篇残留在缓存里没意义，一起删掉
                        val prefix = "$articleKey#"
                        val it = done.entries.iterator()
                        while (it.hasNext()) {
                            val e = it.next()
                            if (e.key.startsWith(prefix)) {
                                e.value.file.delete()
                                it.remove()
                            }
                        }
                    }
                    lock.notifyAll()
                }
            }
        }

        /** 这一篇要念的全文：大模型模式先重新整理，失败/空稿退回原文 */
        private fun buildText(script: Script): SourceText? {
            var text = script.content.trim()
            if (text.isEmpty()) return null
            var usedRewrite = false
            if (rewriteEnabled) {
                val rewritten = rewriteWithLlm(script)
                if (!alive) return null
                if (!rewritten.isNullOrBlank()) {
                    text = rewritten.trim()
                    usedRewrite = true
                }
            }
            return SourceText(text, usedRewrite)
        }

        /** 合成第 [segIndex] 段，返回可直接播放的成品 */
        private fun synthesizeSegment(state: ArticleState, segIndex: Int, text: String): Prepared? {
            if (!alive || text.isBlank()) return null
            val ctx = applicationContext
            val out = File(
                File(cacheDir, "digital"),
                "tts_${state.script.id.take(8)}_${segIndex}_${System.currentTimeMillis()}.wav"
            )
            out.parentFile?.mkdirs()
            var result = TtsEngine.synthesize(ctx, text, TTS_SPEED, out)
            if (!result.ok && TtsEngine.load(ctx).useCosyVoice) {
                // 声音克隆服务掉线时别整段哑掉，兜底用系统 TTS 念出来
                result = TtsEngine.synthesize(ctx, text, TTS_SPEED, out, forceSystem = true)
                if (result.ok) ui { tvStatus.text = getString(R.string.digital_tts_fallback) }
            }
            if (!result.ok || !alive) {
                out.delete()
                lastPrepareError = result.error.orEmpty()
                return null
            }
            val segs = state.segments ?: return null
            return Prepared(
                scriptId = state.script.id,
                round = state.round,
                segmentIndex = segIndex,
                totalSegments = segs.size,
                segmentText = text,
                fullText = state.fullText,
                charStart = state.offsets.getOrElse(segIndex) { 0 },
                chars = text.count { !it.isWhitespace() },
                totalChars = state.totalChars,
                file = out,
                wave = SpeechWave.fromWav(out),
                usedRewrite = state.usedRewrite
            )
        }
    }

    /**
     * 把全文切成「2~3 句一段」，让第一段能尽快出声。
     *
     * 规则：先按句末标点断句，攒够 [SEG_MAX_SENTENCES] 句或超过 [SEG_MAX_CHARS] 字就切；
     * 单句本身太长的，再按逗号/顿号拆开，保证没有一段特别长。
     */
    private fun splitIntoSegments(text: String): List<String> {
        val sentences = Regex("[^。！？!?；;…\\n]+[。！？!?；;…]?")
            .findAll(text)
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (sentences.isEmpty()) return listOf(text.trim()).filter { it.isNotEmpty() }

        val out = ArrayList<String>()
        val buf = StringBuilder()
        var count = 0

        fun flush() {
            if (buf.isNotBlank()) out.add(buf.toString().trim())
            buf.setLength(0)
            count = 0
        }

        sentences.forEach { sentence ->
            val parts = if (sentence.length > SEG_MAX_CHARS) {
                sentence.split(Regex("(?<=[，,、：:])")).filter { it.isNotBlank() }
            } else {
                listOf(sentence)
            }
            parts.forEach { part ->
                if (buf.isNotEmpty() && buf.length + part.length > SEG_MAX_CHARS) flush()
                buf.append(part)
                count++
                if (count >= SEG_MAX_SENTENCES) flush()
            }
        }
        flush()
        return if (out.isEmpty()) listOf(text.trim()).filter { it.isNotEmpty() } else out
    }

    private fun startBroadcast() {
        if (running) return
        val items = snapshot()
        if (items.isEmpty()) {
            toast(getString(R.string.digital_need_script))
            return
        }
        val rewrite = rbRewrite.isChecked
        if (rewrite && !llmConfigured()) {
            toast(getString(R.string.digital_need_llm))
            return
        }

        // 记住这套配置，下次进来不用重选
        prefs.edit()
            .putString(PREF_PLAYLIST, items.map { it.id }.joinToString(","))
            .putBoolean(PREF_REWRITE, rewrite)
            .apply()

        // 「选用指定音色」：写进当前音色，合成时 TtsEngine/VoiceCenter 就读它
        if (TtsEngine.load(this).useCosyVoice) {
            val voice = currentVoiceId()
            if (voice.isNotBlank()) VoiceCenter.setCurrentVoice(this, voice)
        }

        running = true
        stopRequested = false
        paused = false
        rewriteEnabled = rewrite
        nowTextRaw = ""
        lastProgressFrac = 0f
        lastVersions.clear()
        lastFinishedId = null
        roundNo = 1
        playingId = null
        mouthSmooth = 0f
        avatar.setSpeaking(true)
        tvNowText.setTextColor(UiKit.secondary(this))
        tvNowText.text = getString(R.string.digital_now_empty)
        tvStageTitle.text = ""
        tvStageSub.text = ""
        tvStatus.text = getString(R.string.digital_started, items.size)
        updateButtons()
        renderOrder()
        // 清掉上次异常退出（被强杀/崩溃）留下的临时音频，再起备稿线程
        File(cacheDir, "digital").listFiles()?.forEach { it.delete() }
        preparer.shutdown()
        preparer.start()
        worker = thread(name = "digital-broadcast") { broadcastLoop() }
    }

    /**
     * 主循环：每圈都重新读一次队列，所以播报中增删/调序立刻生效。
     *
     * 「下一篇」= 当前这篇在**最新顺序**里的下一个（念完才跳）；
     * 只有 pendingJumpTo（点了「从这里播」）才会打断正在念的这一篇。
     */
    private fun broadcastLoop() {
        loop@ while (!stopRequested) {
            val items = snapshot()
            if (items.isEmpty()) {
                ui { tvStatus.text = getString(R.string.digital_list_empty_running) }
                stopRequested = true
                break@loop
            }

            val target = pickNext(items)
            val round = roundNo
            val index = items.indexOfFirst { it.id == target.id }
            playingId = target.id

            if (jumpedTargetId != null) {
                jumpedTargetId = null
                ui {
                    tvStatus.text = getString(
                        if (jumpWasInterrupt) R.string.digital_jump_switched else R.string.digital_jump_started,
                        target.title
                    )
                }
            }

            ui {
                tvStageTitle.text = getString(R.string.digital_stage_round, roundNo, index + 1, items.size)
                tvStageSub.text = ""
                tvNowText.setTextColor(UiKit.secondary(this@BroadcastActivity))
                tvNowText.text = getString(R.string.digital_now_empty)
                nowScroll.scrollTo(0, 0)
                renderOrder()
            }

            if (target.content.trim().isEmpty()) {
                lastFinishedId = target.id
                playingId = null
                continue@loop
            }

            // 计划里排上「当前这篇 + 后面几篇」：语音按段合成，播这段时后面几段已经在做
            preparer.plan(listOf(target to round) + upcoming(items, target, PREFETCH_AHEAD))

            var seg = 0
            var firstSegment = true
            var finishedArticle = false
            segLoop@ while (!stopRequested && pendingJumpTo == null) {
                when (val r = awaitPrepared(target, round, seg, items)) {
                    is AwaitResult.Aborted -> break@segLoop

                    is AwaitResult.Failed -> {
                        ui { tvStatus.text = getString(R.string.digital_tts_failed, r.message) }
                        break@segLoop
                    }

                    is AwaitResult.Ok -> {
                        val p = r.prepared
                        if (firstSegment) {
                            firstSegment = false
                            // 合成期间用户把这篇从队列里删掉了：还没开口，那就别念了
                            if (snapshot().none { it.id == target.id }) {
                                p.file.delete()
                                break@segLoop
                            }
                            ui {
                                tvNowText.setTextColor(UiKit.primary(this@BroadcastActivity))
                                tvNowText.text = p.fullText
                                nowTextRaw = p.fullText
                                lastProgressFrac = 0f
                                nowScroll.scrollTo(0, 0)
                            }
                        }
                        val segInfo = if (p.totalSegments > 1) {
                            getString(
                                R.string.digital_seg_progress,
                                p.segmentIndex + 1,
                                p.totalSegments
                            )
                        } else {
                            ""
                        }
                        ui {
                            tvStageSub.text = if (p.usedRewrite) {
                                getString(
                                    R.string.digital_stage_speaking3_rewrite,
                                    target.title, p.totalChars, segInfo
                                )
                            } else {
                                getString(
                                    R.string.digital_stage_speaking3,
                                    target.title, p.totalChars, segInfo
                                )
                            }
                        }
                        curCharStart = p.charStart
                        curChars = p.chars
                        curTotalChars = p.totalChars
                        val completed = playBlocking(p.file, p.wave)
                        p.file.delete()
                        if (!completed) break@segLoop
                        seg++
                        if (seg >= p.totalSegments) {
                            finishedArticle = true
                            break@segLoop
                        }
                    }
                }
            }

            playingId = null
            if (stopRequested) break@loop
            if (pendingJumpTo != null) continue@loop
            // 正常念完、或这一段失败：都算这篇过了，接着下一篇
            lastFinishedId = target.id
            ui { renderOrder() }
            if (finishedArticle) sleep(GAP_MS)
        }

        running = false
        playingId = null
        ui {
            avatar.setSpeaking(false)
            tvStageTitle.text = ""
            tvStageSub.text = ""
            if (stopRequested) tvStatus.text = getString(R.string.digital_stopped)
            updateButtons()
            renderOrder()
        }
    }

    /**
     * 等一段音频备好（后台 [AudioPreparer] 在准备时就是等它）。
     *
     * 期间每 50ms 查一次停止/跳播，保证「停止」「从这里播」随时能打断。
     */
    private fun awaitPrepared(target: Script, round: Int, seg: Int, items: List<Script>): AwaitResult {
        var toldPreparing = false
        while (true) {
            if (stopRequested || pendingJumpTo != null) return AwaitResult.Aborted
            // 播报方式可能刚被改过（preparer.invalidate 会清空计划），每一圈都补一次计划
            preparer.plan(listOf(target to round) + upcoming(items, target, PREFETCH_AHEAD))
            preparer.take(target, round, seg)?.let { return AwaitResult.Ok(it) }
            preparer.failure(target, round)?.let { return AwaitResult.Failed(it) }
            if (!toldPreparing) {
                toldPreparing = true
                if (seg == 0) ui { tvStageSub.text = getString(R.string.digital_stage_synthesizing) }
            }
            sleep(50)
        }
    }

    /**
     * 从 [current] 往后数 [count] 篇（不消费插播、不改轮次），给备稿线程排队用。
     * 走到队尾就绕回第一篇并把轮次 +1——和真正的 [pickNext] 口径一致。
     */
    private fun upcoming(
        items: List<Script>,
        current: Script,
        count: Int
    ): List<Pair<Script, Int>> {
        if (items.isEmpty() || count <= 0) return emptyList()
        val result = ArrayList<Pair<Script, Int>>(count)
        var index = items.indexOfFirst { it.id == current.id }
        var round = roundNo
        var guard = 0
        while (result.size < count && guard++ <= items.size * 2) {
            index++
            if (index >= items.size) {
                index = 0
                round++
            }
            result.add(items[index] to round)
        }
        return result
    }

    /**
     * 选下一篇：
     * 1. 有 pendingJumpTo（点了「从这里播」）→ 就是它；
     * 2. 否则取上一篇在**当前顺序**里的下一个；
     * 3. 上一篇已经是最后一条（或已不在队列里）→ 回到第一条，轮次 +1。
     */
    private fun pickNext(items: List<Script>): Script {
        val jump = pendingJumpTo
        if (jump != null) {
            pendingJumpTo = null
            val hit = items.firstOrNull { it.id == jump }
            if (hit != null) {
                jumpedTargetId = hit.id
                return hit
            }
        }
        val last = lastFinishedId ?: return items.first()
        val index = items.indexOfFirst { it.id == last }
        return when {
            index < 0 -> items.first()
            index + 1 < items.size -> items[index + 1]
            else -> {
                roundNo++
                items.first()
            }
        }
    }

    private fun stopBroadcast() {
        if (!running) return
        stopRequested = true
        paused = false
        running = false
        pendingJumpTo = null
        interruptCurrentPlayback()
        preparer.shutdown()
        worker?.interrupt()
        worker = null
        ui {
            avatar.setSpeaking(false)
            avatar.setMouth(0f)
            tvStageTitle.text = ""
            tvStageSub.text = ""
            tvStatus.text = getString(R.string.digital_stopped)
            updateButtons()
            renderOrder()
        }
    }

    /** 打断当前这一篇（停止播放、放行工作线程），但不结束整个播报 */
    private fun interruptCurrentPlayback() {
        try {
            player?.let { if (it.isPlaying) it.stop() }
        } catch (_: Exception) {
        }
        playLatch?.countDown()
        ui {
            releasePlayer()
            if (running) avatar.setSpeaking(true)
            avatar.setMouth(0f)
        }
    }

    /**
     * 播放一个合成好的 WAV 并阻塞到播完（工作线程调用）。
     *
     * 返回 true 表示正常播完；被打断/出错返回 false。
     */
    private enum class PlayOutcome { COMPLETED, PAUSED, ABORTED }

    /**
     * 播放一个合成好的 WAV 并阻塞到播完（工作线程调用）。
     *
     * 暂停语义：点暂停立刻打断本次播放；恢复后**从这一句的开头重新念**，
     * 既不跳到下一句，也不回到整篇开头。停止/跳播会立即返回 false。
     */
    private fun playBlocking(file: File, wave: SpeechWave?): Boolean {
        while (true) {
            if (stopRequested || pendingJumpTo != null) return false
            if (paused) {
                try {
                    Thread.sleep(120)
                } catch (_: InterruptedException) {
                    return false
                }
                continue
            }
            when (playOnce(file, wave)) {
                PlayOutcome.COMPLETED -> return true
                PlayOutcome.PAUSED -> continue      // 恢复后重播本句（从头）
                PlayOutcome.ABORTED -> return false
            }
        }
    }

    private fun playOnce(file: File, wave: SpeechWave?): PlayOutcome {
        val latch = CountDownLatch(1)
        playLatch = latch
        var completed = false
        main.post {
            if (stopRequested) {
                latch.countDown()
                return@post
            }
            try {
                releasePlayer()
                val mp = MediaPlayer()
                mp.setDataSource(file.absolutePath)
                mp.setOnPreparedListener {
                    if (stopRequested || paused) {
                        latch.countDown()
                        return@setOnPreparedListener
                    }
                    it.start()
                    startMouthTicker(wave)
                }
                mp.setOnCompletionListener {
                    completed = true
                    stopMouthTicker()
                    latch.countDown()
                }
                mp.setOnErrorListener { _, what, extra ->
                    stopMouthTicker()
                    tvStatus.text = getString(R.string.digital_audio_busy, "$what/$extra")
                    latch.countDown()
                    true
                }
                player = mp
                mp.prepareAsync()
            } catch (e: Exception) {
                tvStatus.text = getString(R.string.digital_audio_busy, e.message ?: "")
                latch.countDown()
            }
        }
        val waitMs = (wave?.durationMs ?: 60_000L) + 20_000L
        try {
            latch.await(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        playLatch = null
        return when {
            completed -> PlayOutcome.COMPLETED
            paused -> PlayOutcome.PAUSED
            else -> PlayOutcome.ABORTED
        }
    }

    private fun startMouthTicker(wave: SpeechWave?) {
        stopMouthTicker()
        val runnable = object : Runnable {
            override fun run() {
                val pos = try {
                    player?.currentPosition ?: 0
                } catch (_: Exception) {
                    0
                }
                val raw = wave?.at(pos)
                    ?: (0.30f + 0.35f * abs(sin(pos / 110.0))).toFloat()
                mouthSmooth = mouthSmooth * 0.5f + raw * 0.5f
                avatar.setMouth(mouthSmooth)
                followPlayback(pos, wave)   // 正文跟着播报滚动（提词）
                mouthRunnable = this
                main.postDelayed(this, MOUTH_TICK_MS)
            }
        }
        mouthRunnable = runnable
        main.post(runnable)
    }

    private fun stopMouthTicker() {
        mouthRunnable?.let { main.removeCallbacks(it) }
        mouthRunnable = null
        mouthSmooth = 0f
        if (::avatar.isInitialized) avatar.setMouth(0f)
    }

    private fun releasePlayer() {
        stopMouthTicker()
        try {
            player?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Exception) {
        }
        player = null
    }

    // ---------------------------------------------------------------- 大模型整理

    private fun llmConfigured(): Boolean {
        val base = prefs.getString("baseUrl", "").orEmpty().trim()
        val model = prefs.getString("model", "").orEmpty().trim()
        return base.isNotEmpty() && model.isNotEmpty()
    }

    /**
     * 用大模型把**原稿**重新整理成一版新的口播稿。
     *
     * 关键点：输入永远是原稿；上一轮整理出来的版本只作为「别再说一样的话」的参考塞进 prompt，
     * 不会被当成输入继续改写（那样会越改越偏），也不会被直接拿去播第二遍。
     */
    private fun rewriteWithLlm(script: Script): String? {
        val base = prefs.getString("baseUrl", "").orEmpty().trim()
        val key = prefs.getString("apiKey", "").orEmpty().trim()
        val model = prefs.getString("model", "").orEmpty().trim()
        if (base.isEmpty() || model.isEmpty()) {
            ui { tvStatus.text = getString(R.string.digital_need_llm) }
            return null
        }
        val prompt = buildRewritePrompt(script.content, lastVersions[script.id])
        val r = LlmClient.chatCompletion(base, key, model, prompt)
        if (!r.ok) {
            val msg = r.error.orEmpty().lineSequence().firstOrNull().orEmpty()
            ui { tvStatus.text = getString(R.string.digital_llm_failed, msg) }
            return null
        }
        val text = cleanLlmText(r.content)
        val originalChars = script.content.count { !it.isWhitespace() }
        if (text.count { !it.isWhitespace() } < maxOf(20, originalChars / 3)) {
            ui { tvStatus.text = getString(R.string.digital_llm_failed, "返回内容太短") }
            return null
        }
        lastVersions[script.id] = text
        return text
    }

    private fun buildRewritePrompt(original: String, previous: String?): String = buildString {
        append("你是资深播音员兼编辑。请把下面的「原稿」整理成本轮可以直接朗读的口播稿。\n\n")
        append("要求：\n")
        append("1. 事实、数字、人名、机构名、时间、地点必须与原稿一致，不要新增原稿没有的信息；\n")
        append("2. 口语化、适合朗读：短句为主，去掉书面语、重复和口水词，保持自然停顿；\n")
        append("3. 篇幅控制在原稿的 80%~110%；\n")
        append("4. 这一轮换一种开场和措辞，避免和「上一轮版本」雷同；上一轮版本只作反例，不要照抄，也不要在新版里提到它；\n")
        append("5. 只输出播报正文，不要标题、序号、括号说明、Markdown 或任何解释。\n\n")
        append("【原稿】\n")
        append(original.trim())
        append("\n\n【上一轮版本（可能为空）】\n")
        append(previous?.trim().orEmpty().ifEmpty { "（无）" })
    }

    private fun cleanLlmText(raw: String): String {
        var t = raw.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```")
            if (t.contains("\n")) t = t.substringAfter("\n")
            t = t.substringBefore("```").trim()
        }
        listOf("播报稿：", "播报稿:", "口播稿：", "口播稿:", "正文：", "正文:", "【播报稿】", "【口播稿】")
            .forEach { prefix -> if (t.startsWith(prefix)) t = t.removePrefix(prefix).trim() }
        return t.trim()
    }

    // ---------------------------------------------------------------- 杂项

    private fun ui(block: () -> Unit) {
        if (isFinishing || isDestroyed) return
        runOnUiThread {
            if (!isFinishing && !isDestroyed) block()
        }
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        stopRequested = true
        running = false
        playLatch?.countDown()
        worker?.interrupt()
        worker = null
        preparer.shutdown()
        releasePlayer()
        super.onDestroy()
    }
}
