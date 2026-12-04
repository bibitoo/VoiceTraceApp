package cn.jetool.teleprompter

import android.content.Context
import com.jetool.cosyvoice.CosyVoice
import com.jetool.cosyvoice.CosyVoiceConfig
import com.jetool.cosyvoice.CosyVoiceException
import com.jetool.cosyvoice.VoiceList
import java.io.File

/**
 * 「音色管理包」（app/libs/cosyvoice-voice-1.0.3.aar）在本 App 里的唯一接入点。
 *
 * 为什么要这一层：库自己有地址/当前音色的偏好（`cosyvoice_sdk`），App 也有
 * `settings` 里的 `ttsBaseUrl` / `ttsVoice`。两套各写各的就会出现「设置页改了地址、
 * 播报还在打老服务器」「音色页选了音色、播报还是原来的」。所以约定：
 *
 * - **地址以 App 的 `ttsBaseUrl` 为准**：每次读取/保存设置后调 [applyAddress]，
 *   库的地址永远跟着 App 走（`?key=` 口令由库拆出来放进 `X-Access-Key`，不会拼进路径）；
 * - **当前音色两边一起写**：统一走 [setCurrentVoice]，内部同时写库与 `ttsVoice`；
 * - 所有网络/合成都在库的工作线程或调用方的子线程里做，本对象的方法除 [synthesizeToFile]
 *   外都是主线程安全的（合成方法会阻塞，必须在子线程调用）。
 */
object VoiceCenter {

    /** 服务端 jdconfig 的访问口令默认值（与 CosyVoice 包一致，可用 `?key=` 覆盖） */
    const val DEFAULT_ACCESS_KEY = "jetool"

    private const val PREFS = "settings"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 初始化（幂等）。放在 Application.onCreate：音色页、播报、跟读示范音都依赖它。
     *
     * `applicationIds` 必须与服务端 jdconfig 逐字一致（`cn.jetool.teleprompter`
     * 已在 CosyVoice 包的 applicationIds 里），写错的表现是「社区返回空数组」。
     */
    fun init(ctx: Context) {
        if (CosyVoice.isInitialized()) return
        CosyVoice.init(
            ctx.applicationContext,
            CosyVoiceConfig()
                .applicationIds(TeleprompterApp.APPLICATION_ID)
                .defaultBaseUrl(storedUrl(ctx))
                .defaultAccessKey(DEFAULT_ACCESS_KEY)
                // stream=0（默认）才是真实采样率；stream=1 会 1.84 倍速、音调发尖，别改
                .streamMode(0)
                .logEnabled(true)
        )
        applyAddress(ctx)
        // 把 App 里保存的当前音色灌回库；App 里是空的而库有值（重装前用过）就反向补回来
        val saved = prefs(ctx).getString(TtsEngine.KEY_VOICE, "").orEmpty().trim()
        val sdkVoice = CosyVoice.get().getCurrentVoice().orEmpty().trim()
        when {
            saved.isNotEmpty() -> CosyVoice.get().setCurrentVoice(saved)
            sdkVoice.isNotEmpty() -> prefs(ctx).edit().putString(TtsEngine.KEY_VOICE, sdkVoice).apply()
        }
    }

    /** 库的门面（预览/停止/删除等直接用它的异步接口，回调都在主线程） */
    fun sdk(): CosyVoice = CosyVoice.get()

    // ---------------------------------------------------------------- 地址

    /** 设置页保存的原始地址（可能带 `/?key=xxx`）；空值回落到 App 的默认地址 */
    fun storedUrl(ctx: Context, fallback: String = TtsEngine.DEFAULT_COSY_BASE): String =
        prefs(ctx).getString(TtsEngine.KEY_COSY_BASE, "").orEmpty().trim().ifBlank { fallback }

    /**
     * 把 App 里**已保存**的地址同步给库。库会拆成「基址 + 口令」并打上「用户手填」标记——
     * 这是我们想要的：库的自动发现不该盖掉设置页/桌面下发的地址。
     *
     * App 里没存过地址时什么都不做：交给库的「内置默认地址 + 局域网发现」兜底，
     * 免得把默认地址钉成手填，反而把自动发现堵死。
     */
    fun applyAddress(ctx: Context) {
        if (!CosyVoice.isInitialized()) return
        val raw = prefs(ctx).getString(TtsEngine.KEY_COSY_BASE, "").orEmpty().trim()
        if (raw.isBlank()) return
        try {
            CosyVoice.get().setBaseUrl(raw)
        } catch (e: Exception) {
            android.util.Log.w("voice-center", "设置音色服务地址失败: ${e.message}")
        }
    }

    /** 用户在音色页改了地址：落库 + 同步给库（传空串表示清掉手填、回到自动发现） */
    fun saveAddress(ctx: Context, rawUrl: String) {
        val raw = rawUrl.trim()
        if (raw.isBlank()) {
            prefs(ctx).edit().remove(TtsEngine.KEY_COSY_BASE).apply()
            if (CosyVoice.isInitialized()) CosyVoice.get().useAutoDiscovery()
            return
        }
        prefs(ctx).edit().putString(TtsEngine.KEY_COSY_BASE, raw).apply()
        applyAddress(ctx)
    }

    /** 当前生效的基址（不带口令），给界面显示用 */
    fun baseUrl(): String = if (CosyVoice.isInitialized()) CosyVoice.get().getBaseUrl().orEmpty() else ""

    /** 当前生效的口令（可能为空） */
    fun accessKey(): String = if (CosyVoice.isInitialized()) CosyVoice.get().getAccessKey().orEmpty() else ""

    // ---------------------------------------------------------------- 音色

    /** 当前音色 id（库里没有就看 App 的 `ttsVoice`），没有选中时为 "" */
    fun currentVoice(ctx: Context): String {
        val fromSdk = if (CosyVoice.isInitialized()) CosyVoice.get().getCurrentVoice().orEmpty() else ""
        if (fromSdk.isNotBlank()) return fromSdk
        return prefs(ctx).getString(TtsEngine.KEY_VOICE, "").orEmpty().trim()
    }

    /** 设为当前音色：库与 `ttsVoice` 同时写（TtsEngine、跟读页、角色扮演都读这个） */
    fun setCurrentVoice(ctx: Context, voiceId: String) {
        val id = voiceId.trim()
        if (CosyVoice.isInitialized()) CosyVoice.get().setCurrentVoice(id)
        prefs(ctx).edit().putString(TtsEngine.KEY_VOICE, id).apply()
    }

    /** 同步拉列表（**子线程调用**，含 3 分钟缓存；[force] 走网络） */
    @Throws(CosyVoiceException::class)
    fun listBlocking(force: Boolean): VoiceList = CosyVoice.get().listSync(force)

    /**
     * 同 [listBlocking]，但网络类错误自动重试一次。
     *
     * 实测（华为 Android 14 真机）冷启动后 App 的**第一次**联网偶尔被系统拦一下，抛 `ConnectException`，
     * 隔一两秒再试就正常。这种一次性抖动不该让「音色列表」直接空白报错。
     */
    @Throws(CosyVoiceException::class)
    fun listBlockingWithRetry(force: Boolean): VoiceList {
        var attempt = 0
        while (true) {
            try {
                return listBlocking(force)
            } catch (e: CosyVoiceException) {
                if (attempt++ >= 1 || !e.isNetworkError) throw e
                Thread.sleep(800)
            }
        }
    }

    // ---------------------------------------------------------------- 合成

    /**
     * 用当前音色把一段文本合成为 WAV 文件（**阻塞，子线程调用**）。
     *
     * 长文本由库按 300 字自动分句再拼接；采样率取响应头，不写死。
     */
    fun synthesizeToFile(ctx: Context, text: String, speed: Double, out: File): TtsEngine.Result {
        if (text.isBlank()) return TtsEngine.Result(false, 0, "文本为空")
        if (!CosyVoice.isInitialized()) return TtsEngine.Result(false, 0, "音色管理包未初始化")
        return try {
            val voice = currentVoice(ctx)
            val speech = CosyVoice.get().speakSync(text, voice, speed.toFloat())
            val bytes = speech.toWavBytes()
            if (bytes.size <= 44) return TtsEngine.Result(false, 0, "合成结果为空")
            out.parentFile?.mkdirs()
            out.outputStream().use { it.write(bytes) }
            TtsEngine.Result(true, if (speech.sampleRate > 0) speech.sampleRate else 24_000)
        } catch (e: CosyVoiceException) {
            TtsEngine.Result(false, 0, e.toUserMessage())
        } catch (e: Exception) {
            TtsEngine.Result(false, 0, e.message ?: "合成失败")
        }
    }
}
