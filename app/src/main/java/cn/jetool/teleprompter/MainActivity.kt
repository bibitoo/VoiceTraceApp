package cn.jetool.teleprompter

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    companion object {
        /** 从文稿管理页「新建文稿」直接进来：开一张空白稿 */
        const val EXTRA_NEW_SCRIPT = "newScriptFromList"
    }

    private lateinit var etPrompt: EditText
    private lateinit var etOutput: EditText
    private lateinit var btnGenerate: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var cbRecord: CheckBox
    private lateinit var btnMicToggle: Button
    private lateinit var tvAudioStatus: TextView
    private lateinit var tvScriptTitle: TextView
    private lateinit var tvScriptMeta: TextView

    private val engine = AudioMonitorEngine(this)
    // 从练声计划进入时带的 task_id，透传给提词播报页
    private val planTaskId by lazy { TaskReporter.from(intent) }
    private var generating = false

    // 当前文稿状态
    private var scriptId: String? = null
    private var scriptTitle: String = ""
    private var scriptUpdatedAt: Long = 0L
    private var dirty = false
    private var suppressDirty = false

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startMonitoring()
            } else {
                Toast.makeText(this, R.string.msg_need_mic_permission, Toast.LENGTH_SHORT).show()
            }
        }

    private val pickScriptLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            if (data.getBooleanExtra(ScriptsActivity.EXTRA_NEW, false)) {
                confirmDiscardThen { startNewScript() }
            } else {
                val id = data.getStringExtra(ScriptsActivity.EXTRA_SCRIPT_ID)
                    ?: return@registerForActivityResult
                // 先处理未保存确认（可能先保存当前文稿），再读取最新的文稿内容
                confirmDiscardThen {
                    val latest = ScriptStore.get(this, id)
                    if (latest != null) {
                        loadScript(latest)
                    } else {
                        Toast.makeText(this, R.string.msg_delete_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etPrompt = findViewById(R.id.etPrompt)
        etOutput = findViewById(R.id.etOutput)
        btnGenerate = findViewById(R.id.btnGenerate)
        progressBar = findViewById(R.id.progressBar)
        cbRecord = findViewById(R.id.cbRecord)
        btnMicToggle = findViewById(R.id.btnMicToggle)
        tvAudioStatus = findViewById(R.id.tvAudioStatus)
        tvScriptTitle = findViewById(R.id.tvScriptTitle)
        tvScriptMeta = findViewById(R.id.tvScriptMeta)

        cbRecord.isChecked = prefs.getBoolean("record", false)

        // 恢复上次编辑的文稿：优先按 id 恢复，否则用上次草稿内容
        val savedId = prefs.getString("currentScriptId", null)
        val savedScript = savedId?.let { ScriptStore.get(this, it) }
        if (intent.getBooleanExtra(EXTRA_NEW_SCRIPT, false)) {
            // 从文稿管理页点「新建文稿」进来：与页内「新建」一致，开一张空白稿
            suppressDirty = true
            etOutput.setText("")
            etPrompt.setText("")
            suppressDirty = false
            scriptId = null
            scriptTitle = ""
            scriptUpdatedAt = 0L
            dirty = false
            prefs.edit()
                .remove("currentScriptId")
                .putString("lastText", "")
                .apply()
            updateScriptHeader()
            etOutput.requestFocus()
        } else if (savedScript != null) {
            loadScript(savedScript)
        } else {
            val draft = prefs.getString("lastText", "").orEmpty()
            if (draft.isNotEmpty()) {
                suppressDirty = true
                etOutput.setText(draft)
                suppressDirty = false
            }
            dirty = false
            updateScriptHeader()
        }

        etOutput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressDirty) return
                dirty = true
                updateScriptHeader()
            }
        })

        btnGenerate.setOnClickListener { generate() }

        findViewById<Button>(R.id.btnStartTeleprompter).setOnClickListener {
            val text = etOutput.text.toString().trim()
            if (text.isEmpty()) {
                Toast.makeText(this, R.string.msg_need_text, Toast.LENGTH_SHORT).show()
            } else {
                val go = Intent(this, TeleprompterActivity::class.java)
                    .putExtra("text", text)
                    .putExtra("title", scriptTitle)
                planTaskId?.let { go.putExtra(TaskReporter.EXTRA_TASK_ID, it) }
                startActivity(go)
            }
        }

        findViewById<Button>(R.id.btnSaveScript).setOnClickListener { saveWithDialog() }
        findViewById<Button>(R.id.btnNewScript).setOnClickListener {
            confirmDiscardThen { startNewScript() }
        }
        findViewById<Button>(R.id.btnScriptList).setOnClickListener { openScriptList() }
        findViewById<TextView>(R.id.btnScripts).setOnClickListener { openScriptList() }
        // 录音/设置已移到首页，这里只保留返回
        findViewById<TextView>(R.id.btnHome).setOnClickListener { finish() }
        btnMicToggle.setOnClickListener { toggleMic() }
        engine.onStatus = { status ->
            runOnUiThread {
                tvAudioStatus.text = status
                updateMicButton()
            }
        }
        updateMicButton()
        updateScriptHeader()
        syncLlmSettingsQuietly()
    }

    /**
     * 后台的 LLM 覆盖只存在内存里，后台重启后会丢。
     * 每次进主页静默补同步一次，保证 AI 功能仍用 App 里配置的模型。
     */
    private fun syncLlmSettingsQuietly() {
        val analysisUrl = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
        if (analysisUrl.isEmpty()) return
        val token = prefs.getString("analysisToken", "").orEmpty().trim()
        val llmBase = prefs.getString("baseUrl", "").orEmpty().trim()
        val llmKey = prefs.getString("apiKey", "").orEmpty().trim()
        val llmModel = prefs.getString("model", "").orEmpty().trim()
        if (llmBase.isEmpty() && llmModel.isEmpty()) return
        // 云端服务缺 Key 时同步会被后台拒绝，没必要每次启动都发
        val needsKey = !llmBase.contains("127.0.0.1") && !llmBase.contains("localhost")
        if (needsKey && llmKey.isEmpty()) return
        thread(name = "sync-llm-boot") {
            AnalysisClient.syncLlmSettings(analysisUrl, token, llmBase, llmKey, llmModel)
        }
    }

    override fun onResume() {
        super.onResume()
        updateMicButton()
        // 文稿在列表页可能被重命名/删除，回到主界面时同步一下标题
        val id = scriptId
        if (id != null && !dirty) {
            val latest = ScriptStore.get(this, id)
            if (latest != null) {
                scriptTitle = latest.title
                scriptUpdatedAt = latest.updatedAt
            } else {
                scriptId = null
                scriptTitle = ""
                scriptUpdatedAt = 0L
                prefs.edit().remove("currentScriptId").apply()
            }
            updateScriptHeader()
        }
    }

    private fun openScriptList() {
        // 未保存的修改在真正切换文稿时再询问，避免连续两次弹窗
        pickScriptLauncher.launch(Intent(this, ScriptsActivity::class.java))
    }

    // ---------------- 文稿管理 ----------------

    private fun updateScriptHeader() {
        tvScriptTitle.text = scriptTitle.ifBlank { getString(R.string.script_untitled) }
        tvScriptMeta.text = when {
            dirty -> getString(R.string.script_meta_dirty)
            scriptId != null -> getString(R.string.script_meta_saved, ScriptStore.formatTime(scriptUpdatedAt))
            else -> getString(R.string.script_meta_new)
        }
    }

    private fun loadScript(script: Script) {
        suppressDirty = true
        etOutput.setText(script.content)
        suppressDirty = false
        scriptId = script.id
        scriptTitle = script.title
        scriptUpdatedAt = script.updatedAt
        dirty = false
        prefs.edit()
            .putString("currentScriptId", script.id)
            .putString("lastText", script.content)
            .apply()
        updateScriptHeader()
    }

    private fun startNewScript() {
        suppressDirty = true
        etOutput.setText("")
        etPrompt.setText("")
        suppressDirty = false
        scriptId = null
        scriptTitle = ""
        scriptUpdatedAt = 0L
        dirty = false
        prefs.edit()
            .remove("currentScriptId")
            .putString("lastText", "")
            .apply()
        updateScriptHeader()
        etOutput.requestFocus()
        Toast.makeText(this, R.string.script_meta_new, Toast.LENGTH_SHORT).show()
    }

    /** 保存当前内容；title 为空时用正文首行推断 */
    private fun persistScript(title: String): Boolean {
        val content = etOutput.text.toString()
        if (content.isBlank()) {
            Toast.makeText(this, R.string.msg_content_empty, Toast.LENGTH_SHORT).show()
            return false
        }
        val finalTitle = title.trim().ifBlank { ScriptStore.guessTitle(content) }
        val id = scriptId ?: ScriptStore.newId()
        val now = System.currentTimeMillis()
        if (!ScriptStore.save(this, Script(id, finalTitle, content, now))) {
            Toast.makeText(this, R.string.msg_save_failed, Toast.LENGTH_LONG).show()
            return false
        }
        scriptId = id
        scriptTitle = finalTitle
        scriptUpdatedAt = now
        dirty = false
        prefs.edit()
            .putString("currentScriptId", id)
            .putString("lastText", content)
            .apply()
        updateScriptHeader()
        Toast.makeText(this, getString(R.string.msg_saved, finalTitle), Toast.LENGTH_SHORT).show()
        return true
    }

    private fun saveWithDialog() {
        val content = etOutput.text.toString()
        if (content.isBlank()) {
            Toast.makeText(this, R.string.msg_content_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = getString(R.string.dlg_title_hint)
            setText(scriptTitle.ifBlank { ScriptStore.guessTitle(content) })
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_save_script_title)
            .setView(input)
            .setPositiveButton(R.string.action_save) { _, _ -> persistScript(input.text.toString()) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** 有未保存修改时先询问，再执行 action */
    private fun confirmDiscardThen(action: () -> Unit) {
        if (!dirty || etOutput.text.isNullOrBlank()) {
            action()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.msg_unsaved_title)
            .setMessage(R.string.msg_unsaved_message)
            .setPositiveButton(R.string.action_save) { _, _ ->
                if (persistScript(scriptTitle)) action()
            }
            .setNeutralButton(R.string.action_discard) { _, _ -> action() }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    // ---------------- 生成文案 ----------------

    private fun generate() {
        if (generating) return
        val baseUrl = prefs.getString("baseUrl", "").orEmpty().trim()
        val apiKey = prefs.getString("apiKey", "").orEmpty().trim()
        val model = prefs.getString("model", "").orEmpty().trim()
        val prompt = etPrompt.text.toString().trim()

        // 云端服务（DeepSeek 等）必须有 Key，否则请求会 401
        val needsKey = !baseUrl.contains("127.0.0.1") && !baseUrl.contains("localhost")
        if (baseUrl.isEmpty() || model.isEmpty() || (needsKey && apiKey.isEmpty())) {
            AlertDialog.Builder(this)
                .setTitle(R.string.section_llm)
                .setMessage(
                    if (baseUrl.isNotEmpty() && model.isNotEmpty() && apiKey.isEmpty())
                        "当前填的是云端服务（$baseUrl），需要填写 API Key 才能生成文案。"
                    else getString(R.string.msg_llm_not_configured)
                )
                .setPositiveButton(R.string.header_settings) { _, _ ->
                    startActivity(Intent(this, SettingsActivity::class.java))
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
            return
        }
        if (prompt.isEmpty()) {
            Toast.makeText(this, R.string.msg_prompt_empty, Toast.LENGTH_SHORT).show()
            return
        }

        generating = true
        btnGenerate.isEnabled = false
        progressBar.visibility = ProgressBar.VISIBLE

        thread(name = "llm-request") {
            val result = LlmClient.chatCompletion(baseUrl, apiKey, model, prompt)
            runOnUiThread {
                generating = false
                btnGenerate.isEnabled = true
                progressBar.visibility = ProgressBar.GONE
                if (result.ok) {
                    etOutput.setText(result.content)
                    prefs.edit().putString("lastText", result.content).apply()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.msg_generate_failed_title)
                        .setMessage(result.error ?: "")
                        .setPositiveButton(R.string.action_ok, null)
                        .show()
                }
            }
        }
    }

    // ---------------- 监听 / 录音 ----------------

    private fun toggleMic() {
        if (engine.running) {
            engine.stop()
        } else {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                startMonitoring()
            } else {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun startMonitoring() {
        val record = cbRecord.isChecked
        prefs.edit().putBoolean("record", record).apply()
        val outFile = if (record) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            File(RecordingStore.dir(this), "rec_$stamp.wav")
        } else null
        val ok = engine.start(recordToFile = record, outFile = outFile)
        if (!ok) {
            Toast.makeText(this, R.string.msg_need_headphone, Toast.LENGTH_SHORT).show()
        }
        updateMicButton()
    }

    private fun updateMicButton() {
        btnMicToggle.text = getString(
            if (engine.running) R.string.btn_mic_stop else R.string.btn_mic_start
        )
    }

    override fun onPause() {
        super.onPause()
        // 把正在编辑的内容存为草稿，避免意外丢失
        prefs.edit().putString("lastText", etOutput.text.toString()).apply()
    }

    override fun onDestroy() {
        super.onDestroy()
        engine.stop()
    }
}
