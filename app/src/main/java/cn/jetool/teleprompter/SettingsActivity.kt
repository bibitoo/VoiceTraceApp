package cn.jetool.teleprompter

import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListPopupWindow
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import cn.jetool.jetdesk.discovery.BackendEndpoint
import cn.jetool.jetdesk.discovery.DiscoveryState
import cn.jetool.jetdesk.discovery.JetDeskDiscovery
import cn.jetool.jetdesk.discovery.JetDeskLoginActivity
import cn.jetool.jetdesk.discovery.ModelConfig
import kotlin.concurrent.thread

/** 设置页：捷兔桌面联动 + 大模型 / 分析后台 / 语音合成配置 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var etBaseUrl: EditText
    private lateinit var etApiKey: EditText
    private lateinit var etModel: EditText
    private lateinit var etAnalysisUrl: EditText
    private lateinit var etAnalysisToken: EditText
    private lateinit var progressBar: ProgressBar
    private lateinit var btnTest: Button
    private lateinit var btnTestAnalysis: Button
    private lateinit var etTtsUrl: EditText
    private lateinit var spTtsEngine: Spinner
    private lateinit var tvTtsVoice: TextView
    private lateinit var tvJetDeskStatus: TextView
    private lateinit var btnJetDeskLogin: Button
    private lateinit var btnJetDeskLogout: Button

    /** 捷兔应用发现组件（进程级单例，见 TeleprompterApp） */
    private val jetdesk by lazy { (application as TeleprompterApp).discovery }

    private var jetdeskSyncing = false
    private var lastJetDeskSignature = ""
    /** 去登录页时不要顺手保存并弹「未填 Key」提示，避免盖在登录页上 */
    private var openingJetDeskLogin = false

    /**
     * 桌面参数变化（登录、换电脑、服务重启、模型配置更新）都会回调到这里，
     * 由 [syncJetDesk] 重新拉一次并自动填进输入框。
     */
    private val jetdeskListener = object : JetDeskDiscovery.Listener {
        override fun onStateChanged(state: DiscoveryState) = syncJetDesk()
        override fun onBackendChanged(backend: BackendEndpoint?) = syncJetDesk()
        override fun onModelsChanged(models: Map<String, ModelConfig>) = syncJetDesk()
        override fun onAuthRequired() = syncJetDesk()
    }

    companion object {
        /** 默认服务商（用户可改）：DeepSeek 官方 OpenAI 兼容端点 */
        private const val DEFAULT_LLM_BASE_URL = "https://api.deepseek.com/v1"
        private const val DEFAULT_LLM_MODEL = "deepseek-chat"
    }

    private var urlPopup: ListPopupWindow? = null
    private var testing = false
    private var testingAnalysis = false
    private var testingReadAlong = false

    private data class UrlPreset(val label: String, val url: String, val model: String)

    private val urlPresets = listOf(
        UrlPreset("DeepSeek", DEFAULT_LLM_BASE_URL, DEFAULT_LLM_MODEL),
        UrlPreset("Z.ai Coding Plan", "https://api.z.ai/api/coding/paas/v4", "glm-4.7"),
        UrlPreset("阿里百炼", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        etBaseUrl = findViewById(R.id.etBaseUrl)
        etApiKey = findViewById(R.id.etApiKey)
        etModel = findViewById(R.id.etModel)
        etAnalysisUrl = findViewById(R.id.etAnalysisUrl)
        etAnalysisToken = findViewById(R.id.etAnalysisToken)
        progressBar = findViewById(R.id.progressBar)
        btnTest = findViewById(R.id.btnTest)
        btnTestAnalysis = findViewById(R.id.btnTestAnalysis)
        etTtsUrl = findViewById(R.id.etTtsUrl)
        spTtsEngine = findViewById(R.id.spTtsEngine)
        tvTtsVoice = findViewById(R.id.tvTtsVoice)
        tvJetDeskStatus = findViewById(R.id.tvJetDeskStatus)
        btnJetDeskLogin = findViewById(R.id.btnJetDeskLogin)
        btnJetDeskLogout = findViewById(R.id.btnJetDeskLogout)

        btnJetDeskLogin.setOnClickListener {
            // 手动登录 = 重新允许复用社区 App 登录态，再打开组件自带登录页
            getSharedPreferences("settings", MODE_PRIVATE).edit()
                .putBoolean(TeleprompterApp.KEY_SHARED_OPT_OUT, false).apply()
            openingJetDeskLogin = true
            JetDeskLoginActivity.start(this, TeleprompterApp.APPLICATION_ID)
        }
        btnJetDeskLogout.setOnClickListener { confirmJetDeskLogout() }
        btnJetDeskLogout.isEnabled = jetdesk.isLoggedIn()

        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        // 默认预填 DeepSeek，用户可直接改；已保存过则用用户的值
        etBaseUrl.setText(
            prefs.getString("baseUrl", "").orEmpty().ifBlank { DEFAULT_LLM_BASE_URL }
        )
        etApiKey.setText(prefs.getString("apiKey", ""))
        etModel.setText(
            prefs.getString("model", "").orEmpty().ifBlank { DEFAULT_LLM_MODEL }
        )
        // 显示规范化后的基址：桌面同步来的入口带 /?key=…，展示时把路径与口令剥掉
        etAnalysisUrl.setText(AnalysisClient.normalizeBase(prefs.getString("analysisBaseUrl", "").orEmpty()))
        etAnalysisToken.setText(prefs.getString("analysisToken", ""))
        // 语音合成：系统内置 / CosyVoice 二选一（TtsEngine 统一读取这两个键）
        val ttsCfg = TtsEngine.load(this)
        spTtsEngine.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf(getString(R.string.tts_engine_system), getString(R.string.tts_engine_cosy))
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spTtsEngine.setSelection(if (ttsCfg.useCosyVoice) 1 else 0, false)
        etTtsUrl.setText(ttsCfg.cosyBase)
        etTtsUrl.isEnabled = ttsCfg.useCosyVoice
        spTtsEngine.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: android.view.View?,
                position: Int, id: Long
            ) {
                etTtsUrl.isEnabled = position == 1
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        // 音色（试听 / 克隆 / 删除）都在独立页面，由音色管理包提供
        findViewById<Button>(R.id.btnManageVoices).setOnClickListener {
            startActivity(android.content.Intent(this, VoiceActivity::class.java))
        }
        refreshVoiceSummary()

        findViewById<android.view.View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnSave).setOnClickListener {
            saveSettings()
            Toast.makeText(this, R.string.msg_settings_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
        btnTest.setOnClickListener { testConnection() }
        btnTestAnalysis.setOnClickListener { testAnalysis() }
        etAnalysisUrl.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) showAnalysisPresets()
        }
        etAnalysisUrl.setOnClickListener {
            if (urlPopup?.isShowing != true) showAnalysisPresets()
        }

        etBaseUrl.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) showUrlPresets() else urlPopup?.dismiss()
        }
        etBaseUrl.setOnClickListener {
            if (urlPopup?.isShowing != true) showUrlPresets()
        }
    }

    private fun showUrlPresets() {
        val popup = ListPopupWindow(this)
        popup.anchorView = etBaseUrl
        popup.width = etBaseUrl.width
        popup.setAdapter(
            ArrayAdapter(
                this,
                android.R.layout.simple_list_item_1,
                urlPresets.map { "${it.label}：${it.url}" }
            )
        )
        popup.isModal = false
        popup.setOnItemClickListener { _, _, position, _ ->
            val preset = urlPresets[position]
            etBaseUrl.setText(preset.url)
            etBaseUrl.setSelection(preset.url.length)
            etModel.setText(preset.model)
            popup.dismiss()
        }
        popup.show()
        urlPopup = popup
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        prefs.edit()
            .putString("baseUrl", etBaseUrl.text.toString().trim())
            .putString("apiKey", etApiKey.text.toString().trim())
            .putString("model", etModel.text.toString().trim())
            .putString("analysisBaseUrl", AnalysisClient.normalizeBase(etAnalysisUrl.text.toString()))
            // 桌面给的入口地址带 ?key=… 时，顺手把它当访问令牌（口播训练 App 不带这个头就 401）
            .putString(
                "analysisToken",
                etAnalysisToken.text.toString().trim()
                    .ifBlank { AnalysisClient.keyFromUrl(etAnalysisUrl.text.toString()) }
            )
            .putString(
                TtsEngine.KEY_ENGINE,
                if (spTtsEngine.selectedItemPosition == 1) TtsEngine.ENGINE_COSY
                else TtsEngine.ENGINE_SYSTEM
            )
            // 整条保存（可能带 /?key=口令）：口令由音色管理包拆进 X-Access-Key，不能在这里丢掉
            .putString(TtsEngine.KEY_COSY_BASE, etTtsUrl.text.toString().trim())
            .apply()

        // 地址同时同步给音色管理包（库内会拆基址与口令），之后列表/合成/克隆都走它
        VoiceCenter.saveAddress(this, etTtsUrl.text.toString())
        refreshVoiceSummary()

        syncLlmToBackend()
        syncTtsToBackend()
    }

    /** 当前音色从音色管理包读：Settings 只展示，改（试听/克隆/删除）都去 [VoiceActivity] */
    private fun refreshVoiceSummary() {
        val voice = VoiceCenter.currentVoice(this)
        tvTtsVoice.text = if (voice.isBlank()) {
            getString(R.string.settings_voice_none)
        } else {
            getString(R.string.settings_voice_current, voice)
        }
        // 从音色页返回时地址/引擎可能已经改过，这里回读一次，免得 onPause 又把旧值写回去
        val cfg = TtsEngine.load(this)
        if (!etTtsUrl.hasFocus()) {
            val shown = VoiceCenter.storedUrl(this)
            if (shown != etTtsUrl.text.toString().trim()) etTtsUrl.setText(shown)
        }
        spTtsEngine.setSelection(if (cfg.useCosyVoice) 1 else 0, false)
        etTtsUrl.isEnabled = cfg.useCosyVoice
    }

    // ---------------- 捷兔桌面联动 ----------------

    /** 组件状态可能连续回调多次，同一时刻只跑一趟（内部有网络请求） */
    private fun syncJetDesk() {
        if (isFinishing || jetdeskSyncing) return
        jetdeskSyncing = true
        JetDeskBridge.sync(jetdesk) { result ->
            jetdeskSyncing = false
            if (!isFinishing) applyJetDesk(result)
        }
    }

    /**
     * 把发现结果填进输入框：VoiceTrace 地址、CosyVoice 地址、桌面下发的大模型。
     * 正在编辑的输入框不覆盖，避免打字打到一半被改写。
     */
    private fun applyJetDesk(result: JetDeskBridge.SyncResult) {
        val status = buildString {
            if (result.loggedIn) {
                // 登录后先把「这是谁」说清楚：昵称 → 登录名 → 兜底文案（组件已经排好优先级）
                append(
                    getString(
                        R.string.jetdesk_status_user,
                        result.userName ?: getString(R.string.jetdesk_user_fallback)
                    )
                )
                append(" · ")
            }
            append(result.statusText)
            result.note?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }
        tvJetDeskStatus.text = status
        btnJetDeskLogout.isEnabled = result.loggedIn

        var changed = false
        // 桌面下发的入口地址可能带 /?key=xxx，输入框只显示规范基址（key 落为访问口令）
        result.voiceTraceUrl?.let { url ->
            val shown = AnalysisClient.normalizeBase(url)
            if (shown.isNotBlank() && !etAnalysisUrl.hasFocus() &&
                shown != etAnalysisUrl.text.toString().trim()
            ) {
                etAnalysisUrl.setText(shown)
                etAnalysisUrl.setSelection(shown.length)
                changed = true
            }
        }
        result.cosyVoiceUrl?.let { url ->
            // 保留完整的入口地址（可能带 /?key=），口令要交给音色管理包
            val shown = url.trim()
            if (shown.isNotBlank() && !etTtsUrl.hasFocus() &&
                shown != etTtsUrl.text.toString().trim()
            ) {
                etTtsUrl.setText(shown)
                etTtsUrl.setSelection(shown.length)
                changed = true
            }
        }
        result.llm?.let { llm ->
            if (llm.baseUrl.isNotBlank() && !etBaseUrl.hasFocus() &&
                llm.baseUrl != etBaseUrl.text.toString().trim()
            ) {
                etBaseUrl.setText(llm.baseUrl)
                changed = true
            }
            if (llm.apiKey.isNotBlank() && !etApiKey.hasFocus() &&
                llm.apiKey != etApiKey.text.toString().trim()
            ) {
                etApiKey.setText(llm.apiKey)
                changed = true
            }
            if (llm.model.isNotBlank() && !etModel.hasFocus() &&
                llm.model != etModel.text.toString().trim()
            ) {
                etModel.setText(llm.model)
                changed = true
            }
        }

        if (!changed) return
        persistJetDeskValues(result)
        val signature = listOf(
            result.voiceTraceUrl, result.cosyVoiceUrl, result.llm?.baseUrl, result.llm?.model
        ).joinToString("|")
        if (signature != lastJetDeskSignature) {
            lastJetDeskSignature = signature
            Toast.makeText(this, "已从捷兔桌面同步配置", Toast.LENGTH_SHORT).show()
        }
    }

    /** 只落库这次同步到的那几项，不清空用户其它设置 */
    private fun persistJetDeskValues(result: JetDeskBridge.SyncResult) {
        val e = getSharedPreferences("settings", MODE_PRIVATE).edit()
        result.voiceTraceUrl?.let {
            e.putString("analysisBaseUrl", AnalysisClient.normalizeBase(it))
            val fromUrl = AnalysisClient.keyFromUrl(it)
            val existing = getSharedPreferences("settings", MODE_PRIVATE)
                .getString("analysisToken", "").orEmpty().trim()
            if (fromUrl.isNotBlank() && existing.isBlank()) e.putString("analysisToken", fromUrl)
        }
        result.cosyVoiceUrl?.let {
            e.putString(TtsEngine.KEY_COSY_BASE, it.trim())
        }
        result.llm?.let { llm ->
            if (llm.baseUrl.isNotBlank()) e.putString("baseUrl", llm.baseUrl.trim())
            if (llm.apiKey.isNotBlank()) e.putString("apiKey", llm.apiKey.trim())
            if (llm.model.isNotBlank()) e.putString("model", llm.model.trim())
        }
        e.apply()
        // 桌面换了机器/端口：音色管理包那边立刻跟着换
        VoiceCenter.applyAddress(this)
    }

    private fun confirmJetDeskLogout() {
        AlertDialog.Builder(this)
            .setTitle(R.string.btn_jetdesk_logout)
            .setMessage(getString(R.string.msg_jetdesk_logout))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.btn_jetdesk_logout) { _, _ ->
                jetdesk.logout()
                // 记住"用户主动退出"，下次启动不再自动借用社区 App 的登录态
                getSharedPreferences("settings", MODE_PRIVATE).edit()
                    .putBoolean(TeleprompterApp.KEY_SHARED_OPT_OUT, true).apply()
                tvJetDeskStatus.text = getString(R.string.jetdesk_status_idle)
                btnJetDeskLogout.isEnabled = false
                Toast.makeText(this, R.string.msg_jetdesk_logged_out, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    /** 把合成引擎/地址同步给 VoiceTrace，网页端「听标准」也用同一套 */
    private fun syncTtsToBackend() {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val vt = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
        if (vt.isEmpty()) return
        val cfg = TtsEngine.load(this)
        thread(name = "tts-sync") {
            // 后台只吃基址：`?key=` 是 App 侧口令，拼进后台的 URL 会变成 404
            val base = CosyVoiceClient.normalizeBase(cfg.cosyBase)
            val r = VoiceTraceClient.updateTtsSettings(vt, cfg.engine, base, VoiceCenter.currentVoice(this))
            if (!r.ok) {
                android.util.Log.w("tts-sync", "同步 TTS 设置失败: ${r.error}")
            }
        }
    }

    /**
     * 把本页的大模型配置下发给分析后台，让 AI 点评/角色扮演也用同一套。
     * 后台没填就不必同步；失败只提示，不影响本地保存。
     */
    private fun syncLlmToBackend() {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val analysisUrl = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
        if (analysisUrl.isEmpty()) return
        val token = prefs.getString("analysisToken", "").orEmpty().trim()
        val llmBase = prefs.getString("baseUrl", "").orEmpty().trim()
        val llmKey = prefs.getString("apiKey", "").orEmpty().trim()
        val llmModel = prefs.getString("model", "").orEmpty().trim()

        // 云端服务没 Key 时，后台会拒绝这次下发；这里直接提示，省一次无效请求
        val needsKey = llmBase.isNotEmpty() &&
            !llmBase.contains("127.0.0.1") && !llmBase.contains("localhost")
        if (needsKey && llmKey.isEmpty()) {
            Toast.makeText(
                this,
                "已保存本地配置。未填写 API Key，暂未启用云端模型（后台继续使用自身配置）",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        thread(name = "sync-llm") {
            val r = AnalysisClient.syncLlmSettings(analysisUrl, token, llmBase, llmKey, llmModel)
            runOnUiThread {
                val msg = if (r.ok) {
                    val body = r.value!!
                    val ignored = body.optBoolean("ignored", false)
                    when {
                        // 后台拒绝了这次下发（例如云端地址没填 Key），要如实告诉用户
                        ignored -> "本地已保存，但未同步给后台：${body.optString("reason")}"
                        body.optString("source") == "app" ->
                            "已同步给分析后台：${body.optString("model")}（AI 点评/角色扮演将使用它）"
                        else -> "已清除后台的模型覆盖，后台改用自身配置"
                    }
                } else {
                    "本地已保存，但同步给后台失败：${r.error}"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 分析后台地址预设（本机 / 常见局域网地址） */
    private fun showAnalysisPresets() {
        val presets = listOf(
            // 捷兔「VoiceTrace 训练分析服务」.jet 包：HTTP，宿主 39300（推荐，装包即用）
            "局域网 http://192.168.0.14:39300" to "http://192.168.0.14:39300",
            "本机 http://127.0.0.1:39300" to "http://127.0.0.1:39300",
            // 自建部署：VoiceTrace 按 HTTPS 起在 39200（.env 里配了自签名证书）
            "局域网 https://192.168.0.14:39200" to "https://192.168.0.14:39200",
            "本机 https://127.0.0.1:39200" to "https://127.0.0.1:39200",
            "局域网 http://192.168.0.14:39200" to "http://192.168.0.14:39200",
            "本机 http://127.0.0.1:39200" to "http://127.0.0.1:39200"
        )
        val popup = ListPopupWindow(this)
        popup.anchorView = etAnalysisUrl
        popup.width = etAnalysisUrl.width
        popup.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, presets.map { it.first })
        )
        popup.isModal = false
        popup.setOnItemClickListener { _, _, position, _ ->
            val url = presets[position].second
            etAnalysisUrl.setText(url)
            etAnalysisUrl.setSelection(url.length)
            popup.dismiss()
        }
        popup.show()
        urlPopup = popup
    }

    private fun testAnalysis() {
        if (testingAnalysis) return
        val url = etAnalysisUrl.text.toString().trim()
        if (url.isEmpty()) {
            Toast.makeText(this, R.string.msg_analysis_url_required, Toast.LENGTH_SHORT).show()
            return
        }
        testingAnalysis = true
        btnTestAnalysis.isEnabled = false
        progressBar.visibility = ProgressBar.VISIBLE
        val token = etAnalysisToken.text.toString().trim()

        thread(name = "analysis-test") {
            val r = AnalysisClient.health(url, token)
            runOnUiThread {
                testingAnalysis = false
                btnTestAnalysis.isEnabled = true
                progressBar.visibility = ProgressBar.GONE
                val msg = if (r.ok) {
                    val h = r.value!!
                    buildString {
                        append(getString(R.string.msg_analysis_test_ok)).append("\n")
                        append("版本 ").append(h.version).append("\n")
                        append("语音识别：").append(h.asrBackend)
                        if (h.asrDetail.isNotBlank()) {
                            append("（").append(h.asrDetail).append("）")
                        }
                        append("\n")
                        append("AI 建议：").append(if (h.llmConfigured) "已配置" else "未配置（仍可用本地规则）").append("\n")
                        append("单段录音上限：").append(h.maxRecordSeconds).append(" 秒")
                    }

                } else {
                    getString(R.string.msg_analysis_test_fail, r.error ?: "")
                }
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.btn_test_analysis)
                    .setMessage(msg)
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
            }
        }
    }

    private fun testConnection() {
        if (testing) return
        val baseUrl = etBaseUrl.text.toString().trim()
        val apiKey = etApiKey.text.toString().trim()
        val model = etModel.text.toString().trim()
        if (baseUrl.isEmpty() || model.isEmpty()) {
            Toast.makeText(this, R.string.msg_base_url_required, Toast.LENGTH_SHORT).show()
            return
        }
        testing = true
        btnTest.isEnabled = false
        progressBar.visibility = ProgressBar.VISIBLE
        Toast.makeText(this, R.string.msg_testing, Toast.LENGTH_SHORT).show()

        thread(name = "llm-test") {
            val result = LlmClient.chatCompletion(
                baseUrl, apiKey, model, "请回复“连接正常”四个字。"
            )
            runOnUiThread {
                testing = false
                btnTest.isEnabled = true
                progressBar.visibility = ProgressBar.GONE
                val msg = if (result.ok) {
                    getString(R.string.msg_test_ok) + "\n" + result.content.take(80)
                } else {
                    getString(R.string.msg_test_fail, result.error ?: "")
                }
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.btn_test_connection)
                    .setMessage(msg)
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        openingJetDeskLogin = false
        // 登录页返回、桌面参数变化都会走到这里：挂上监听并立即同步一次
        jetdesk.addListener(jetdeskListener)
        // 装了捷兔社区 App（同签名）且已登录时，直接复用它的登录态
        (application as TeleprompterApp).adoptSharedLoginIfAllowed()
        // 音色页可能改过地址/引擎/当前音色，回到设置页时回读一次
        refreshVoiceSummary()
        syncJetDesk()
    }

    override fun onPause() {
        super.onPause()
        jetdesk.removeListener(jetdeskListener)
        // 去登录页时不保存，免得「未填 Key」的提示弹在登录页上；正常返回仍会保存
        if (!openingJetDeskLogin) saveSettings()
    }

    override fun onDestroy() {
        super.onDestroy()
        urlPopup?.dismiss()
    }
}
