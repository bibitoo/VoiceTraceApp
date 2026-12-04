package cn.jetool.teleprompter

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.TypedValue
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale
import kotlin.concurrent.thread

class TeleprompterActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var scrollView: ScrollView
    private lateinit var tvScript: TextView
    private lateinit var controlsPanel: android.view.View
    private lateinit var btnPlayPause: Button
    private lateinit var btnRead: Button

    private val handler = Handler(Looper.getMainLooper())
    // 从练声计划进入时带上的任务 id；完成一次练习后回调打卡（只报一次）
    private val planTaskId by lazy { TaskReporter.from(intent) }
    private var taskReported = false

    private fun reportTask(score: Double? = null, duration: Double? = null, note: String = "") {
        if (taskReported) return
        taskReported = true
        TaskReporter.finish(this, planTaskId, score = score, duration = duration, note = note)
    }

    private var scrolling = false
    private var pxPerSec = 0f
    private var residualPx = 0f
    private var speedProgress = DEFAULT_SPEED_PROGRESS

    private lateinit var tts: TextToSpeech
    private var ttsReady = false
    private val ttsEngineCfg by lazy { TtsEngine.load(this) }
    private var cosyPlayer: android.media.MediaPlayer? = null
    private var cosySeq = 0
    private var ttsFailed = false
    private var startReadingWhenReady = false
    private var ttsReading = false
    private var ttsPaused = false
    private var currentUnit = 0
    private var readingUnits: List<ReadingUnit> = emptyList()
    private var pausedByScroll = false
    private var lastSeenScrollY = 0

    private val scrollIdleRunnable = Runnable {
        if (ttsReading && pausedByScroll && !ttsPaused) {
            pausedByScroll = false
            speakUnit(firstVisibleUnitIndex(readingUnits))
        }
    }

    private class ReadingUnit(val text: String, val startOffset: Int)

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!scrolling) return
            residualPx += pxPerSec * TICK_MS / 1000f
            val whole = residualPx.toInt()
            if (whole > 0) {
                scrollView.scrollBy(0, whole)
                residualPx -= whole
            }
            if (atBottom()) {
                scrolling = false
                btnPlayPause.text = getString(R.string.btn_replay)
                return
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContentView(R.layout.activity_teleprompter)

        scrollView = findViewById(R.id.scrollView)
        tvScript = findViewById(R.id.tvScript)
        controlsPanel = findViewById(R.id.controlsPanel)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnRead = findViewById(R.id.btnRead)
        tts = TextToSpeech(this, this)
        val speedSeekBar = findViewById<SeekBar>(R.id.speedSeekBar)
        val fontSeekBar = findViewById<SeekBar>(R.id.fontSeekBar)
        val tvSpeed = findViewById<TextView>(R.id.tvSpeed)
        val tvFont = findViewById<TextView>(R.id.tvFont)

        tvScript.text = intent.getStringExtra(EXTRA_TEXT) ?: ""

        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val speed = prefs.getInt("speed", DEFAULT_SPEED_PROGRESS)
        val font = prefs.getInt("font", 44)
        speedSeekBar.progress = speed
        fontSeekBar.progress = font
        applySpeed(speed, tvSpeed)
        applyFont(font, tvFont)

        speedSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                applySpeed(progress, tvSpeed)
                prefs.edit().putInt("speed", progress).apply()
                if (fromUser) showControls(autoHide = true)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        fontSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                applyFont(progress.coerceAtLeast(sb?.min ?: 20), tvFont)
                prefs.edit().putInt("font", progress).apply()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnPlayPause.setOnClickListener {
            if (ttsReading) {
                toggleReadingPause()
                return@setOnClickListener
            }
            if (atBottom()) scrollView.scrollTo(0, 0)
            scrolling = !scrolling
            btnPlayPause.text = getString(if (scrolling) R.string.btn_pause else R.string.btn_play)
            if (scrolling) handler.post(tickRunnable)
            showControls(autoHide = true)
        }

        btnRead.setOnClickListener {
            when {
                ttsReading -> stopReading()
                ttsFailed && !ttsEngineCfg.useCosyVoice ->
                    Toast.makeText(this, R.string.tts_unavailable, Toast.LENGTH_SHORT).show()
                !ttsReady && !ttsEngineCfg.useCosyVoice -> {
                    startReadingWhenReady = true
                    Toast.makeText(this, R.string.tts_loading, Toast.LENGTH_SHORT).show()
                }
                else -> startReading()
            }
        }

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }

        tvScript.setOnClickListener { toggleControls() }

        // 进页面先亮 3 秒，之后自动收起，把屏幕让给正文
        showControls(autoHide = true)

        scrollView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (pausedByScroll) {
                scheduleScrollIdleResume()
            } else {
                lastSeenScrollY = scrollY
            }
        }

        Toast.makeText(this, R.string.tap_hint, Toast.LENGTH_SHORT).show()
    }

    /** 控制条显隐：收起时同步减小底部 padding，正文区域更大 */
    private fun showControls(autoHide: Boolean = true) {
        controlsPanel.visibility = android.view.View.VISIBLE
        applyBodyPadding(bottomDp = CONTROL_PANEL_HEIGHT_DP)
        handler.removeCallbacks(hideControlsRunnable)
        if (autoHide) handler.postDelayed(hideControlsRunnable, 4000L)
    }

    private fun hideControls() {
        controlsPanel.visibility = android.view.View.GONE
        applyBodyPadding(bottomDp = 48)
    }

    private fun toggleControls() {
        if (controlsPanel.visibility == android.view.View.VISIBLE) {
            hideControls()
        } else {
            showControls(autoHide = true)
        }
    }

    private fun applyBodyPadding(bottomDp: Int) {
        val side = (24 * resources.displayMetrics.density).toInt()
        tvScript.setPadding(side, (48 * resources.displayMetrics.density).toInt(), side,
            (bottomDp * resources.displayMetrics.density).toInt())
    }

    private val hideControlsRunnable = Runnable { hideControls() }

    private fun applySpeed(progress: Int, label: TextView) {
        speedProgress = progress
        // 滚动速度按 dp/s 算：滑块 50% = 24dp/s，正好是旧版滑块 10% 的速度（旧版满格 240dp/s）。
        // 旧版稍微滑一点就「飞」，是因为 10% 就有 24dp/s；现在把这条曲线整体压到 1/5，
        // 50% 才是「中等」，100% 也只有旧版 20% 的速度（48dp/s ≈ 1.5 行/秒），够用不失控。
        pxPerSec = progress / 100f * MAX_SCROLL_DP_PER_SEC * resources.displayMetrics.density
        label.text = getString(R.string.tv_speed_label, progress)
        if (progress == 0 && scrolling) {
            scrolling = false
            btnPlayPause.text = getString(R.string.btn_play)
            handler.removeCallbacks(tickRunnable)
        }
    }

    private fun applyFont(sizeSp: Int, label: TextView) {
        tvScript.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp.toFloat())
        label.text = getString(R.string.tv_font_label, sizeSp)
    }

    private fun atBottom(): Boolean {
        val child = scrollView.getChildAt(0) ?: return true
        return scrollView.scrollY >= child.height - scrollView.height - 2
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        ttsFailed = !ttsReady
        if (ttsReady) {
            tts.language = Locale.getDefault()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onError(utteranceId: String?) {
                    handler.post {
                        if (ttsReading && !ttsPaused && !pausedByScroll) stopReading()
                    }
                }
                override fun onDone(utteranceId: String?) {
                    handler.post {
                        if (ttsReading && !ttsPaused && !pausedByScroll) {
                            speakUnit(currentUnit + 1)
                        }
                    }
                }
            })
            if (startReadingWhenReady) {
                startReadingWhenReady = false
                startReading()
            }
        } else if (startReadingWhenReady) {
            startReadingWhenReady = false
            Toast.makeText(this, R.string.tts_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startReading() {
        val units = buildReadingUnits(tvScript.text.toString())
        if (units.isEmpty()) return
        readingUnits = units
        ttsReading = true
        ttsPaused = false
        scrolling = false
        handler.removeCallbacks(tickRunnable)
        btnRead.text = getString(R.string.btn_read_stop)
        btnPlayPause.text = getString(R.string.btn_pause_read)
        speakUnit(firstVisibleUnitIndex(units))
    }

    private fun speakUnit(index: Int) {
        if (!ttsReading) return
        if (index >= readingUnits.size) {
            stopReading()
            btnPlayPause.text = getString(R.string.btn_replay)
            return
        }
        currentUnit = index
        val unit = readingUnits[index]
        scrollToUnit(unit)
        if (ttsEngineCfg.useCosyVoice) {
            speakUnitWithCosy(unit, index)
        } else {
            tts.setSpeechRate(0.6f + speedProgress / 100f * 0.8f)
            tts.speak(unit.text, TextToSpeech.QUEUE_FLUSH, null, "unit$index")
        }
    }

    /**
     * CosyVoice 逐句朗读：先合成到缓存 wav，再交给 MediaPlayer 播放，
     * 播完推进下一句（等价于系统 TTS 的 onDone 回调）。
     */
    private fun speakUnitWithCosy(unit: ReadingUnit, index: Int) {
        val seq = ++cosySeq
        val speed = 0.6 + speedProgress / 100.0 * 0.8
        val out = java.io.File(
            java.io.File(cacheDir, "tts"), "unit_${System.currentTimeMillis()}.wav"
        )
        thread(name = "tv-tts") {
            val r = TtsEngine.synthesize(this, unit.text, speed, out)
            handler.post {
                if (seq != cosySeq) return@post          // 已被新的句子取代
                if (!ttsReading || ttsPaused || pausedByScroll) return@post
                if (!r.ok) {
                    Toast.makeText(
                        this, getString(R.string.tts_failed, r.error ?: ""), Toast.LENGTH_SHORT
                    ).show()
                    stopReading()
                    return@post
                }
                try {
                    cosyPlayer?.release()
                    cosyPlayer = android.media.MediaPlayer().apply {
                        setDataSource(out.absolutePath)
                        setOnCompletionListener {
                            if (ttsReading && !ttsPaused && !pausedByScroll) speakUnit(index + 1)
                        }
                        setOnErrorListener { _, _, _ ->
                            stopReading()
                            true
                        }
                        prepare()
                        start()
                    }
                } catch (e: Exception) {
                    Toast.makeText(
                        this, getString(R.string.tts_failed, e.message ?: ""), Toast.LENGTH_SHORT
                    ).show()
                    stopReading()
                }
            }
        }
    }

    private fun stopCosyPlayer() {
        cosySeq++   // 让在途的合成结果失效
        try {
            cosyPlayer?.release()
        } catch (_: Exception) {
        }
        cosyPlayer = null
    }

    private fun scrollToUnit(unit: ReadingUnit) {
        val layout = tvScript.layout ?: return
        val textLength = tvScript.text.length
        val offset = unit.startOffset.coerceIn(0, textLength)
        val line = layout.getLineForOffset(offset)
        val yTop = layout.getLineTop(line) + tvScript.totalPaddingTop
        if (yTop >= scrollView.scrollY + scrollView.height) {
            val target = (yTop - scrollView.height / 3).coerceAtLeast(0)
            scrollView.smoothScrollTo(0, target)
        }
    }

    private fun firstVisibleUnitIndex(units: List<ReadingUnit>): Int {
        val layout = tvScript.layout ?: return 0
        val top = scrollView.scrollY - tvScript.totalPaddingTop
        var offset = tvScript.text.length
        for (line in 0 until layout.lineCount) {
            if (layout.getLineBottom(line) > top) {
                offset = layout.getLineStart(line)
                break
            }
        }
        for (i in units.indices) {
            if (units[i].startOffset + units[i].text.length > offset) return i
        }
        return units.lastIndex.coerceAtLeast(0)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ttsReading && !ttsPaused && ev.actionMasked == MotionEvent.ACTION_MOVE) {
            if (scrollView.scrollY != lastSeenScrollY) {
                if (!pausedByScroll) {
                    pausedByScroll = true
                    tts.stop()
                }
                scheduleScrollIdleResume()
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun scheduleScrollIdleResume() {
        handler.removeCallbacks(scrollIdleRunnable)
        handler.postDelayed(scrollIdleRunnable, SCROLL_IDLE_MS)
    }

    private fun toggleReadingPause() {
        if (ttsPaused) {
            ttsPaused = false
            pausedByScroll = false
            btnPlayPause.text = getString(R.string.btn_pause_read)
            speakUnit(firstVisibleUnitIndex(readingUnits))
        } else {
            ttsPaused = true
            pausedByScroll = false
            handler.removeCallbacks(scrollIdleRunnable)
            tts.stop()
            btnPlayPause.text = getString(R.string.btn_resume_read)
        }
    }

    private fun stopReading() {
        if (ttsReading) reportTask(note = "提词播报完成")
        ttsReading = false
        ttsPaused = false
        pausedByScroll = false
        handler.removeCallbacks(scrollIdleRunnable)
        tts.stop()
        stopCosyPlayer()
        btnRead.text = getString(R.string.btn_read)
        if (!scrolling) btnPlayPause.text = getString(R.string.btn_play)
    }

    private fun buildReadingUnits(text: String): List<ReadingUnit> {
        val units = mutableListOf<ReadingUnit>()
        var paraStart = -1
        for (i in 0..text.length) {
            val ch = if (i == text.length) '\n' else text[i]
            if (ch != '\n' && paraStart < 0) paraStart = i
            if (ch == '\n' && paraStart >= 0) {
                val para = text.substring(paraStart, i)
                if (para.isNotBlank()) appendUnits(units, para, paraStart)
                paraStart = -1
            }
        }
        return units
    }

    private fun appendUnits(units: MutableList<ReadingUnit>, para: String, base: Int) {
        if (para.length <= MAX_UNIT_LEN) {
            units.add(ReadingUnit(para, base))
            return
        }
        val chunk = StringBuilder()
        var chunkStart = -1
        for (match in sentenceRegex.findAll(para)) {
            if (chunkStart < 0) chunkStart = match.range.first
            chunk.append(match.value)
            if (chunk.length >= MIN_CHUNK_LEN) {
                units.add(ReadingUnit(chunk.toString(), base + chunkStart))
                chunk.setLength(0)
                chunkStart = -1
            }
        }
        if (chunk.isNotEmpty()) units.add(ReadingUnit(chunk.toString(), base + chunkStart))
    }

    override fun onPause() {
        super.onPause()
        scrolling = false
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(scrollIdleRunnable)
        if (ttsReading) stopReading()
        btnPlayPause.text = getString(R.string.btn_play)
    }

    override fun onDestroy() {
        handler.removeCallbacks(hideControlsRunnable)
        super.onDestroy()
        handler.removeCallbacks(tickRunnable)
        tts.stop()
        tts.shutdown()
    }

    companion object {
        /** 要提词的正文 */
        const val EXTRA_TEXT = "text"

        private const val CONTROL_PANEL_HEIGHT_DP = 190
        private const val TICK_MS = 40L
        private const val SCROLL_IDLE_MS = 3000L

        /**
         * 提词滚动速度的标尺：滑块 100% = 48dp/s，也就是 50% = 24dp/s。
         * 24dp/s 正是旧版滑块 10% 的速度（旧版满格 240dp/s），所以「中等 = 旧版 10%」。
         * 提词弹层（TeleprompterOverlay）也用这两个常量，别各写各的。
         */
        const val MAX_SCROLL_DP_PER_SEC = 48f

        /** 滑块出厂默认值：50% = 中等速度 */
        const val DEFAULT_SPEED_PROGRESS = 50
        private const val MAX_UNIT_LEN = 80
        private const val MIN_CHUNK_LEN = 24
        private val sentenceRegex = Regex("[^。！？!?;；…]+[。！？!?;；…]?\\s*")
    }
}
