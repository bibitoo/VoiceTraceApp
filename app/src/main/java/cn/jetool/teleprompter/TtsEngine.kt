package cn.jetool.teleprompter

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 统一的语音合成入口（App 内所有 TTS 都走这里）。
 *
 * 两个引擎，设置里可以切换：
 * - `system`    ：系统内置 TTS（离线可用，跟读评分页的示范音也能导出成 wav）
 * - `cosyvoice` ：音色管理包（app/libs/cosyvoice-voice-*.aar，见 [VoiceCenter]），
 *                 音色可选、可克隆，需要后台服务在线
 *
 * 之所以要统一：提词播报页原来直接用 android.speech.tts，跟读评分页自己调 CosyVoice，
 * 两套配置、两个地址，容易对不上。现在只有 [KEY_ENGINE] + [KEY_COSY_BASE] + [KEY_VOICE]
 * 三个配置项，CosyVoice 那一侧全部由 [VoiceCenter] 统一管。
 */
object TtsEngine {

    const val ENGINE_SYSTEM = "system"
    const val ENGINE_COSY = "cosyvoice"

    const val KEY_ENGINE = "ttsEngine"
    const val KEY_COSY_BASE = "ttsBaseUrl"
    const val KEY_VOICE = "ttsVoice"

    const val DEFAULT_COSY_BASE = "http://192.168.0.14:50000"

    data class Config(val engine: String, val cosyBase: String, val voice: String) {
        val useCosyVoice: Boolean get() = engine == ENGINE_COSY
    }

    fun load(ctx: Context): Config {
        val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        return Config(
            engine = p.getString(KEY_ENGINE, ENGINE_SYSTEM) ?: ENGINE_SYSTEM,
            cosyBase = (p.getString(KEY_COSY_BASE, "") ?: "").trim().ifBlank { DEFAULT_COSY_BASE },
            voice = p.getString(KEY_VOICE, "") ?: "",
        )
    }

    class Result(val ok: Boolean, val sampleRate: Int = 0, val error: String? = null)

    /**
     * 把一句话合成成 WAV 文件（阻塞调用，放在工作线程）。
     *
     * 两个引擎都产出标准 RIFF/WAV，播放与时长解析可以完全复用。
     *
     * [forceSystem] 用于 CosyVoice 掉线时兜底：跳过设置里的引擎选择，
     * 直接走系统 TTS，保证「AI 一定要有声音」的场景不会整段哑掉。
     */
    fun synthesize(
        ctx: Context,
        text: String,
        speed: Double,
        out: File,
        forceSystem: Boolean = false
    ): Result {
        val cfg = load(ctx)
        if (!forceSystem && cfg.useCosyVoice) {
            // 地址/口令/当前音色/分句/采样率全交给音色管理包（见 VoiceCenter）
            return VoiceCenter.synthesizeToFile(ctx, text, speed, out)
        }
        return synthesizeWithSystem(ctx, text, speed, out)
    }

    /** 系统 TTS 导出音频：synthesizeToFile 输出 WAV，采样率由引擎决定，从文件头读 */
    private fun synthesizeWithSystem(
        ctx: Context,
        text: String,
        speed: Double,
        out: File
    ): Result {
        if (text.isBlank()) return Result(false, 0, "文本为空")
        val latch = CountDownLatch(1)
        var ok = false
        var error: String? = null
        var tts: TextToSpeech? = null

        tts = TextToSpeech(ctx) { status ->
            if (status != TextToSpeech.SUCCESS) {
                error = "系统 TTS 初始化失败"
                latch.countDown()
                return@TextToSpeech
            }
            try {
                val engine = tts
                engine?.language = Locale.getDefault()
                engine?.setSpeechRate(speed.toFloat().coerceIn(0.5f, 2.0f))
                out.parentFile?.mkdirs()
                if (out.exists()) out.delete()
                engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        ok = out.exists() && out.length() > 44
                        if (!ok) error = "系统 TTS 没有产出音频"
                        latch.countDown()
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        error = "系统 TTS 合成失败"
                        latch.countDown()
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        error = "系统 TTS 合成失败（$errorCode）"
                        latch.countDown()
                    }
                })
                val r = engine?.synthesizeToFile(text, Bundle(), out, "tts_${System.currentTimeMillis()}")
                if (r != TextToSpeech.SUCCESS) {
                    error = "当前系统 TTS 不支持导出音频"
                    latch.countDown()
                }
            } catch (e: Exception) {
                error = e.message ?: "系统 TTS 合成异常"
                latch.countDown()
            }
        }

        val done = latch.await(30, TimeUnit.SECONDS)
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        return when {
            !done -> Result(false, 0, "系统 TTS 超时（30 秒）")
            !ok -> Result(false, 0, error ?: "系统 TTS 合成失败")
            else -> Result(true, wavSampleRate(out))
        }
    }

    private fun wavSampleRate(file: File): Int = try {
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(44)
            raf.readFully(head)
            (head[24].toInt() and 0xFF) or
                ((head[25].toInt() and 0xFF) shl 8) or
                ((head[26].toInt() and 0xFF) shl 16) or
                ((head[27].toInt() and 0xFF) shl 24)
        }
    } catch (_: Exception) {
        22050
    }

    fun engineLabel(engine: String): String =
        if (engine == ENGINE_COSY) "声音克隆服务" else "系统内置"
}
