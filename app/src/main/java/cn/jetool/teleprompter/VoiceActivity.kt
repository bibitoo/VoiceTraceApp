package cn.jetool.teleprompter

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.jetool.cosyvoice.CosyVoiceEndpoint
import com.jetool.cosyvoice.CosyVoiceException
import com.jetool.cosyvoice.ResultCallback
import com.jetool.cosyvoice.Speech
import com.jetool.cosyvoice.VoiceInfo
import com.jetool.cosyvoice.VoiceList
import com.jetool.cosyvoice.internal.AudioPlayer
import java.io.File
import kotlin.concurrent.thread

/**
 * 音色管理页：全部能力来自 app/libs 里的音色管理包（见 [VoiceCenter]）。
 *
 * 页面上能做的事：看服务地址（可手填 / 自动发现）、看音色列表（内置 / 克隆 / 当前）、
 * 试听、设为当前音色、删除克隆音色、录一段参考音频 + 逐字文本克隆新音色。
 *
 * 两个刻意的选择：
 * - 列表/克隆/删除只动「音色服务」，不碰本地文件；证据（参考音频）留在 cacheDir/voice 下。
 * - 克隆用**页内录音**（AudioRecord + [WavWriter] 写 16k 单声道 WAV），不跳系统录音机：
 *   跳页会离开本 Activity，回到页面状态全丢。
 */
class VoiceActivity : AppCompatActivity() {

    companion object {
        /** 参考音频采样率：CosyVoice 内部统一重采样到 16k，录 16k 既省流量又不失真 */
        private const val RECORD_RATE = 16_000
        private const val MAX_RECORD_MS = 15_000L
        private const val MIN_RECORD_MS = 800L

        /** 推荐朗读句：预填成参考文本，用户改了录音内容就必须一起改 */
        private const val RECOMMEND_PROMPT = "大家好，我是今天的口播主播，很高兴和大家见面。"
    }

    private lateinit var screen: Screen
    private lateinit var tvAddr: TextView
    private lateinit var etAddr: EditText
    private lateinit var btnRefresh: Button
    private lateinit var tvEngine: TextView
    private lateinit var btnUseCosy: Button
    private lateinit var tvCurrent: TextView
    private lateinit var tvListHint: TextView
    private lateinit var listBox: LinearLayout
    private lateinit var etName: EditText
    private lateinit var etPrompt: EditText
    private lateinit var tvRecord: TextView
    private lateinit var btnRecord: Button
    private lateinit var btnPlayRef: Button
    private lateinit var btnClone: Button

    private val ui = Handler(Looper.getMainLooper())
    private var lastList: VoiceList? = null
    private var loading = false

    // 试听状态：同一时刻只允许一个音色在响，按钮文案跟着它变
    private var previewingId: String? = null
    private var previewingButton: Button? = null

    // 参考音频录音状态
    @Volatile
    private var recording = false
    private var recordStartedAt = 0L
    private var recordFile: File? = null
    private var refPlayer: MediaPlayer? = null

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startRecording() else toast(getString(R.string.voice_need_mic))
        }

    /** 录音计时（每 200ms 刷一次状态行，到 15 秒自动收尾） */
    private val tick = object : Runnable {
        override fun run() {
            if (!recording) return
            val secs = (System.currentTimeMillis() - recordStartedAt) / 1000.0
            tvRecord.text = getString(R.string.voice_recording, secs, MAX_RECORD_MS / 1000)
            ui.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screen = UiKit.build(this, getString(R.string.voice_title)) { finish() }
        buildUi()
        // 库的播放回调：播完/出错都要把「停止」按钮还原，否则界面一直停在播放态
        VoiceCenter.sdk().setPlaybackListener(object : AudioPlayer.Listener {
            override fun onFinished() {
                resetPreview()
                if (!isFinishing && !isDestroyed) {
                    screen.status.text = getString(R.string.voice_preview_finished)
                }
            }

            override fun onError(message: String) {
                resetPreview()
                screen.status.text = getString(R.string.voice_play_failed, message ?: "")
            }
        })
        VoiceCenter.applyAddress(this)
        renderEngineAndCurrent()
        refreshList(force = true)
    }

    // ---------------------------------------------------------------- UI

    private fun buildUi() {
        val c = screen.content
        val ctx = this

        c.addView(UiKit.sectionTitle(ctx, getString(R.string.voice_section_service)))
        tvAddr = UiKit.body(ctx, "", 13f, UiKit.secondary(ctx))
        c.addView(tvAddr)
        c.addView(UiKit.hint(ctx, getString(R.string.voice_addr_hint)))

        val addrRow = UiKit.hbox(ctx)
        etAddr = UiKit.edit(ctx, getString(R.string.voice_addr_placeholder)).apply {
            setText(VoiceCenter.storedUrl(ctx))
            setSelection(text.length)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        addrRow.addView(etAddr)
        addrRow.addView(
            UiKit.smallButton(ctx, getString(R.string.voice_addr_save)) { saveAddress() }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.marginStart = UiKit.dp(ctx, 8) }
            }
        )
        c.addView(addrRow)

        val actionRow = UiKit.hbox(ctx)
        btnRefresh = rowButton(getString(R.string.voice_refresh)) { refreshList(force = true) }
        actionRow.addView(btnRefresh)
        actionRow.addView(rowButton(getString(R.string.voice_discover)) { autoDiscover() })
        c.addView(actionRow)

        c.addView(UiKit.sectionTitle(ctx, getString(R.string.voice_section_current)))
        tvEngine = UiKit.body(ctx, "", 13f, UiKit.secondary(ctx))
        c.addView(tvEngine)
        tvCurrent = UiKit.body(ctx, "", 15f)
        c.addView(tvCurrent)
        btnUseCosy = UiKit.button(ctx, getString(R.string.voice_use_cosy)) { useCosyEngine() }
        c.addView(btnUseCosy)

        c.addView(UiKit.sectionTitle(ctx, getString(R.string.voice_section_list)))
        tvListHint = UiKit.hint(ctx, getString(R.string.voice_list_loading))
        c.addView(tvListHint)
        listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        c.addView(listBox)

        c.addView(UiKit.sectionTitle(ctx, getString(R.string.voice_section_clone)))
        c.addView(UiKit.hint(ctx, getString(R.string.voice_clone_hint)))

        etName = UiKit.edit(ctx, getString(R.string.voice_clone_name_hint))
        c.addView(etName)
        etPrompt = UiKit.edit(ctx, getString(R.string.voice_clone_text_hint)).apply {
            setText(RECOMMEND_PROMPT)
        }
        c.addView(etPrompt)
        c.addView(UiKit.hint(ctx, getString(R.string.voice_clone_text_hint2)))

        tvRecord = UiKit.body(ctx, getString(R.string.voice_record_idle), 13f, UiKit.secondary(ctx))
        c.addView(tvRecord)

        val recRow = UiKit.hbox(ctx)
        btnRecord = rowButton(getString(R.string.voice_record_start)) { toggleRecord() }
        recRow.addView(btnRecord)
        btnPlayRef = rowButton(getString(R.string.voice_record_play)) { playReference() }.apply {
            isEnabled = false
        }
        recRow.addView(btnPlayRef)
        c.addView(recRow)

        btnClone = UiKit.button(ctx, getString(R.string.voice_clone_action)) { doClone() }.apply {
            isEnabled = false
        }
        c.addView(btnClone)

        screen.status.text = getString(R.string.voice_status_idle)
    }

    /** 一行里等宽的小按钮（左右各留 4dp 间隔） */
    private fun rowButton(text: String, onClick: () -> Unit): Button =
        UiKit.smallButton(this, text, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .also { it.marginStart = UiKit.dp(this@VoiceActivity, 4) }
        }

    private fun renderEngineAndCurrent() {
        val cfg = TtsEngine.load(this)
        val cur = VoiceCenter.currentVoice(this)
        tvEngine.text = if (cfg.useCosyVoice) {
            getString(R.string.voice_engine_cosy)
        } else {
            getString(R.string.voice_engine_system)
        }
        btnUseCosy.visibility = if (cfg.useCosyVoice) View.GONE else View.VISIBLE
        tvCurrent.text = if (cur.isBlank()) {
            getString(R.string.voice_current_none)
        } else {
            getString(R.string.voice_current_value, cur)
        }
        tvAddr.text = addressText()
    }

    private fun addressText(): String {
        val base = VoiceCenter.baseUrl()
        if (base.isBlank()) return getString(R.string.voice_addr_none)
        val key = VoiceCenter.accessKey()
        return if (key.isBlank()) {
            getString(R.string.voice_addr_value, base)
        } else {
            getString(R.string.voice_addr_value_key, base, key)
        }
    }

    // ---------------------------------------------------------------- 地址

    private fun saveAddress() {
        val raw = etAddr.text.toString().trim()
        if (raw.isNotEmpty() && !raw.startsWith("http://") && !raw.startsWith("https://")) {
            toast(getString(R.string.voice_addr_invalid))
            return
        }
        VoiceCenter.saveAddress(this, raw)
        etAddr.setText(VoiceCenter.storedUrl(this))
        renderEngineAndCurrent()
        screen.status.text = if (raw.isEmpty()) {
            getString(R.string.voice_addr_back_to_auto)
        } else {
            getString(R.string.voice_addr_saved, VoiceCenter.baseUrl())
        }
        syncToBackend()
        refreshList(force = true)
    }

    /**
     * 自动发现：清掉手填标记 → 局域网扫描 → 把结果写回设置（下次启动直接用）。
     *
     * 注意库的一个语义：所有手段都失败时它仍会返回「内置默认地址」兜底（SOURCE_DEFAULT），
     * 那不是找到了服务。所以这里按来源区分，兜底地址不落库、只提示，避免把错地址钉死。
     */
    private fun autoDiscover() {
        screen.status.text = getString(R.string.voice_discovering)
        VoiceCenter.sdk().useAutoDiscovery()
        VoiceCenter.sdk().discover(true, object : ResultCallback<CosyVoiceEndpoint> {
            override fun onSuccess(endpoint: CosyVoiceEndpoint) {
                if (endpoint.source == CosyVoiceEndpoint.SOURCE_DEFAULT) {
                    // 库在「全部手段失败」时会拿内置默认地址兜底，那不是找到服务：
                    // 不落库、也不刷新列表（地址没变），只把失败原因留在状态行
                    val msg = getString(R.string.voice_discover_none, endpoint.baseUrl)
                    screen.status.text = msg
                    toast(msg)
                    return
                }
                val key = endpoint.accessKey
                val entry = if (key.isNullOrBlank()) {
                    endpoint.baseUrl
                } else {
                    endpoint.baseUrl + "/?key=" + key
                }
                VoiceCenter.saveAddress(this@VoiceActivity, entry)
                etAddr.setText(VoiceCenter.storedUrl(this@VoiceActivity))
                etAddr.setSelection(etAddr.text.length)
                renderEngineAndCurrent()
                toast(getString(R.string.voice_discovered, endpoint.baseUrl))
                screen.status.text = getString(R.string.voice_discovered, endpoint.baseUrl)
                syncToBackend()
                refreshList(force = true)
            }

            override fun onError(e: CosyVoiceException) {
                val msg = e.toUserMessage()
                screen.status.text = msg
                toast(msg)
            }
        })
    }

    /**
     * 把「引擎 + 地址 + 当前音色」同步给 VoiceTrace，网页端「听标准」才和 App 一致。
     * 地址用规范化后的基址：`?key=` 是 App 侧的口令，后台不吃。
     */
    private fun syncToBackend() {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val vt = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
        if (vt.isEmpty()) return
        val cfg = TtsEngine.load(this)
        val base = CosyVoiceClient.normalizeBase(cfg.cosyBase)
        val voice = VoiceCenter.currentVoice(this)
        thread(name = "voice-sync") {
            val r = VoiceTraceClient.updateTtsSettings(vt, cfg.engine, base, voice)
            if (!r.ok) android.util.Log.w("voice-sync", "同步 TTS 设置失败: ${r.error}")
        }
    }

    private fun useCosyEngine() {
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putString(TtsEngine.KEY_ENGINE, TtsEngine.ENGINE_COSY)
            .apply()
        renderEngineAndCurrent()
        toast(getString(R.string.voice_engine_switched))
        syncToBackend()
    }

    // ---------------------------------------------------------------- 音色列表

    private fun refreshList(force: Boolean) {
        if (loading) return
        loading = true
        btnRefresh.isEnabled = false
        btnRefresh.text = getString(R.string.voice_refreshing)
        tvListHint.text = getString(R.string.voice_list_loading)
        screen.status.text = getString(R.string.voice_list_loading)
        thread(name = "voice-list") {
            val outcome = try {
                Result.success(VoiceCenter.listBlockingWithRetry(force))
            } catch (e: CosyVoiceException) {
                Result.failure<VoiceList>(e)
            } catch (e: Exception) {
                Result.failure<VoiceList>(e)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                loading = false
                btnRefresh.isEnabled = true
                btnRefresh.text = getString(R.string.voice_refresh)
                tvAddr.text = addressText()
                outcome.onSuccess { list ->
                    lastList = list
                    renderList(list)
                    screen.status.text = getString(R.string.voice_list_loaded, list.voices.size)
                }.onFailure { e ->
                    lastList = null
                    listBox.removeAllViews()
                    val msg = userMessage(e)
                    tvListHint.text = msg
                    screen.status.text = msg
                }
            }
        }
    }

    private fun renderList(list: VoiceList) {
        listBox.removeAllViews()
        if (list.voices.isEmpty()) {
            tvListHint.text = getString(R.string.voice_list_empty)
            listBox.addView(UiKit.hint(this, getString(R.string.voice_list_empty_guide)))
            return
        }
        tvListHint.text = getString(R.string.voice_list_count, list.voices.size, list.sampleRate)
        val current = VoiceCenter.currentVoice(this)
        list.voices.forEach { voice -> listBox.addView(voiceRow(voice, voice.id == current)) }
    }

    private fun voiceRow(voice: VoiceInfo, isCurrent: Boolean): LinearLayout {
        val ctx = this
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.card(ctx))
            setPadding(UiKit.dp(ctx, 10), UiKit.dp(ctx, 8), UiKit.dp(ctx, 10), UiKit.dp(ctx, 6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = UiKit.dp(ctx, 8) }
        }

        val titleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(ctx).apply {
            text = voice.id
            textSize = 15f
            setTextColor(UiKit.primary(ctx))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (isCurrent) titleRow.addView(badge(getString(R.string.voice_badge_current), UiKit.accent()))
        // 注意：服务端克隆出来的音色 type 仍写 builtin，所以「内置」只能按 deletable 判定
        if (voice.isDeletable) {
            titleRow.addView(badge(getString(R.string.voice_badge_cloned), UiKit.secondary(ctx)))
        } else {
            titleRow.addView(badge(getString(R.string.voice_badge_builtin), UiKit.secondary(ctx)))
        }
        card.addView(titleRow)

        val btnRow = UiKit.hbox(ctx)
        // 先把按钮变量声明出来，回调里才能拿到它改文案（试听 ↔ 停止）
        lateinit var previewBtn: Button
        previewBtn = rowButton(getString(R.string.voice_preview)) {
            togglePreview(voice.id, previewBtn)
        }
        btnRow.addView(previewBtn)
        if (!isCurrent) {
            btnRow.addView(rowButton(getString(R.string.voice_set_current)) {
                VoiceCenter.setCurrentVoice(ctx, voice.id)
                renderEngineAndCurrent()
                lastList?.let { renderList(it) }
                screen.status.text = getString(R.string.voice_current_set, voice.id)
                syncToBackend()
            })
        }
        if (voice.isDeletable) {
            btnRow.addView(rowButton(getString(R.string.voice_delete)) { confirmDelete(voice.id) })
        }
        card.addView(btnRow)
        return card
    }

    private fun badge(text: String, color: Int): TextView = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(color)
        setPadding(UiKit.dp(this@VoiceActivity, 6), 0, 0, 0)
    }

    // ---------------------------------------------------------------- 试听

    private fun togglePreview(id: String, btn: Button) {
        if (previewingId == id) {
            stopPreview()
            screen.status.text = getString(R.string.voice_preview_stopped)
            return
        }
        stopPreview()
        previewingId = id
        previewingButton = btn
        btn.text = getString(R.string.voice_preview_stop)
        screen.status.text = getString(R.string.voice_previewing, id)
        VoiceCenter.sdk().preview(id, object : ResultCallback<Speech> {
            override fun onSuccess(speech: Speech) {
                // 真正开始播放；结束由 setPlaybackListener.onFinished 收尾
                screen.status.text = getString(
                    R.string.voice_preview_playing,
                    speech.byteLength / 1024,
                    speech.sampleRate
                )
            }

            override fun onError(e: CosyVoiceException) {
                resetPreview()
                val msg = e.toUserMessage()
                screen.status.text = msg
                toast(msg)
            }
        })
    }

    private fun stopPreview() {
        if (previewingId == null) return
        try {
            VoiceCenter.sdk().stop()
        } catch (_: Exception) {
        }
        resetPreview()
    }

    private fun resetPreview() {
        previewingButton?.text = getString(R.string.voice_preview)
        previewingButton = null
        previewingId = null
    }

    // ---------------------------------------------------------------- 删除

    private fun confirmDelete(id: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.voice_delete_title)
            .setMessage(getString(R.string.voice_delete_message, id))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.voice_delete_confirm) { _, _ -> doDelete(id) }
            .show()
    }

    private fun doDelete(id: String) {
        screen.status.text = getString(R.string.voice_deleting, id)
        VoiceCenter.sdk().deleteVoice(id, object : ResultCallback<Boolean> {
            override fun onSuccess(ok: Boolean) {
                // 删的是当前音色：库内已清空，这里把 App 的 ttsVoice 一起清掉，避免播报还带旧 id
                if (VoiceCenter.currentVoice(this@VoiceActivity) == id) {
                    VoiceCenter.setCurrentVoice(this@VoiceActivity, "")
                }
                renderEngineAndCurrent()
                toast(getString(R.string.voice_deleted, id))
                screen.status.text = getString(R.string.voice_deleted, id)
                syncToBackend()
                refreshList(force = true)
            }

            override fun onError(e: CosyVoiceException) {
                val msg = e.toUserMessage()
                screen.status.text = msg
                toast(msg)
            }
        })
    }

    // ---------------------------------------------------------------- 克隆（页内录音）

    private fun toggleRecord() {
        if (recording) {
            stopRecording()
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) startRecording() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startRecording() {
        // 克隆录音时先把正在响的都停掉，别把试听音录进参考音频
        stopPreview()
        stopReferencePlayback()

        val out = File(File(cacheDir, "voice"), "ref_${System.currentTimeMillis()}.wav")
        val minBuf = AudioRecord.getMinBufferSize(
            RECORD_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            toast(getString(R.string.voice_record_failed))
            return
        }
        val bufBytes = maxOf(minBuf, RECORD_RATE / 5 * 2)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, RECORD_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes
            )
        } catch (e: Exception) {
            android.util.Log.w("voice-ref", "AudioRecord 创建失败: ${e.message}")
            null
        }
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            try {
                record?.release()
            } catch (_: Exception) {
            }
            toast(getString(R.string.voice_record_failed))
            return
        }

        out.parentFile?.mkdirs()
        recording = true
        recordFile = null
        recordStartedAt = System.currentTimeMillis()
        btnRecord.text = getString(R.string.voice_record_stop)
        btnRecord.isEnabled = true
        btnPlayRef.isEnabled = false
        btnClone.isEnabled = false
        ui.post(tick)

        thread(name = "voice-ref-record") {
            var wav: WavWriter? = null
            try {
                wav = WavWriter(out, RECORD_RATE, 1)
                record.startRecording()
                val buf = ShortArray(bufBytes / 2)
                while (recording && System.currentTimeMillis() - recordStartedAt < MAX_RECORD_MS) {
                    val n = record.read(buf, 0, buf.size)
                    if (n > 0) wav.write(buf, n) else if (n < 0) break
                }
            } catch (e: Exception) {
                android.util.Log.w("voice-ref", "录音失败: ${e.message}")
            } finally {
                try {
                    record.stop()
                } catch (_: Exception) {
                }
                record.release()
                try {
                    wav?.close(out)
                } catch (_: Exception) {
                }
                val ms = System.currentTimeMillis() - recordStartedAt
                runOnUiThread {
                    recording = false
                    ui.removeCallbacks(tick)
                    btnRecord.text = getString(R.string.voice_record_start)
                    btnRecord.isEnabled = true
                    val ok = out.exists() && out.length() > 44 && ms >= MIN_RECORD_MS
                    if (ok) {
                        recordFile = out
                        btnPlayRef.isEnabled = true
                        btnClone.isEnabled = true
                        tvRecord.text = getString(
                            R.string.voice_record_ready, ms / 1000.0, out.length() / 1024
                        )
                    } else {
                        recordFile = null
                        tvRecord.text = getString(R.string.voice_record_too_short)
                    }
                }
            }
        }
    }

    private fun stopRecording() {
        recording = false
        ui.removeCallbacks(tick)
        btnRecord.isEnabled = false
        btnRecord.text = getString(R.string.voice_record_stopping)
    }

    private fun playReference() {
        val file = recordFile ?: return
        stopPreview()
        stopReferencePlayback()
        refPlayer = try {
            MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                setOnCompletionListener { stopReferencePlayback() }
                start()
            }
        } catch (e: Exception) {
            toast(getString(R.string.voice_play_failed, e.message ?: ""))
            null
        }
    }

    private fun stopReferencePlayback() {
        try {
            refPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            refPlayer?.release()
        } catch (_: Exception) {
        }
        refPlayer = null
    }

    private fun doClone() {
        val name = etName.text.toString().trim()
        val prompt = etPrompt.text.toString().trim()
        val wav = recordFile
        when {
            name.isBlank() -> {
                toast(getString(R.string.voice_clone_need_name))
                return
            }
            // 服务端会把名字里的字母数字以外的字符全部丢掉（空格、标点、emoji），
            // 与其克隆完发现 id 变了，不如先拦下来
            name.any { !it.isLetterOrDigit() && it != '-' && it != '_' } -> {
                toast(getString(R.string.voice_clone_name_invalid))
                return
            }
            prompt.isBlank() -> {
                toast(getString(R.string.voice_clone_need_text))
                return
            }
            wav == null || !wav.exists() -> {
                toast(getString(R.string.voice_clone_need_audio))
                return
            }
        }
        btnClone.isEnabled = false
        screen.status.text = getString(R.string.voice_cloning, name)
        VoiceCenter.sdk().addVoice(name, prompt, wav, null, object : ResultCallback<VoiceInfo> {
            override fun onSuccess(voice: VoiceInfo) {
                btnClone.isEnabled = true
                // 克隆完直接设为当前音色：用户刚录的就是他想用的那个
                VoiceCenter.setCurrentVoice(this@VoiceActivity, voice.id)
                renderEngineAndCurrent()
                etName.setText("")
                val msg = getString(R.string.voice_cloned, voice.id)
                toast(msg)
                screen.status.text = msg
                syncToBackend()
                refreshList(force = true)
            }

            override fun onError(e: CosyVoiceException) {
                btnClone.isEnabled = true
                val msg = getString(R.string.voice_clone_failed, e.toUserMessage())
                screen.status.text = msg
                toast(msg)
            }
        })
    }

    // ---------------------------------------------------------------- 生命周期

    private fun userMessage(e: Throwable): String =
        (e as? CosyVoiceException)?.toUserMessage() ?: e.message ?: getString(R.string.voice_error_unknown)

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        super.onDestroy()
        recording = false
        ui.removeCallbacks(tick)
        stopReferencePlayback()
        try {
            VoiceCenter.sdk().stop()
        } catch (_: Exception) {
        }
        VoiceCenter.sdk().setPlaybackListener(null)
    }
}
