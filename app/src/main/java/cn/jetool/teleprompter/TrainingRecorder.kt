package cn.jetool.teleprompter

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.concurrent.thread

/**
 * 训练录音器：44.1kHz / 单声道 / 16bit WAV。
 *
 * 与 [AudioMonitorEngine] 的区别：
 * - 不做实时回放监听，因此**不要求戴耳机**（监听模式怕外放啸叫，录音分析不需要）
 * - 提供实时电平回调，供界面画录音波形
 * - 复用同包的 [WavWriter] 写标准 RIFF 头（后台用 ffmpeg/soundfile 解码无障碍）
 */
class TrainingRecorder(private val context: Context) {

    companion object {
        const val SAMPLE_RATE = AudioMonitorEngine.SAMPLE_RATE
    }

    /** 录音电平回调（0f..1f），在主线程回调前由调用方自行 post 到 UI */
    var onLevel: ((Float) -> Unit)? = null
    var onStatus: ((String) -> Unit)? = null

    @Volatile
    var running: Boolean = false
        private set

    private var worker: Thread? = null
    private var outFile: File? = null
    private var wav: WavWriter? = null
    private var recorder: AudioRecord? = null

    fun start(file: File): Boolean {
        if (running) return true
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onStatus?.invoke("获取音频缓冲区失败")
            return false
        }
        val bufBytes = maxOf(minBuf, 8192)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onStatus?.invoke("麦克风初始化失败（检查权限或是否被其他应用占用）")
            return false
        }

        val wavWriter = try {
            file.parentFile?.mkdirs()
            WavWriter(file, SAMPLE_RATE, 1)
        } catch (e: Exception) {
            rec.release()
            onStatus?.invoke("无法创建录音文件：${e.message}")
            return false
        }

        recorder = rec
        outFile = file
        wav = wavWriter
        running = true
        onStatus?.invoke("录音中…")

        worker = thread(name = "training-record", start = true) {
            try {
                rec.startRecording()
                val buf = ShortArray(bufBytes / 2)
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        wavWriter.write(buf, n)
                        var peak = 0
                        for (i in 0 until n) {
                            val v = kotlin.math.abs(buf[i].toInt())
                            if (v > peak) peak = v
                        }
                        onLevel?.invoke((peak / 32768f).coerceIn(0f, 1f))
                    } else if (n < 0) {
                        break
                    }
                }
            } catch (e: Exception) {
                onStatus?.invoke("录音异常：${e.message}")
            } finally {
                running = false
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
                recorder = null
                try { wavWriter.close(file) } catch (_: Exception) {}
                wav = null
            }
        }
        return true
    }

    /** 停止录音，返回写好的 WAV 文件（没有录音时返回 null） */
    fun stop(): File? {
        if (!running && worker == null) return outFile?.takeIf { it.exists() }
        running = false
        worker?.join(3000)
        worker = null
        val f = outFile
        outFile = null
        return f?.takeIf { it.exists() && it.length() > 44 }
    }

    fun release() {
        running = false
        worker?.join(1000)
        worker = null
    }
}

/**
 * 16kHz 连续 PCM 采集器，供「实时陪练」按固定时长切片上传。
 *
 * 为什么单独写：陪练要让服务端按 PCM 直接解码，采样率必须是 16k；
 * 而训练录音用 44.1k 存 WAV（音质与兼容性更好）。
 */
class ChunkRecorder(
    private val sampleRate: Int = 16000,
    private val chunkMillis: Int = 2500
) {

    interface Listener {
        /** 在采集线程回调，收到一段完整 PCM（16bit 小端单声道） */
        fun onChunk(pcm: ByteArray, elapsedSeconds: Double)
        fun onLevel(level: Float) {}
        fun onError(message: String) {}
    }

    @Volatile
    var running: Boolean = false
        private set

    private var worker: Thread? = null
    private var record: AudioRecord? = null
    private var listener: Listener? = null
    private var startedAt = 0L

    fun start(listener: Listener): Boolean {
        if (running) return true
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            listener.onError("获取音频缓冲区失败")
            return false
        }
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, sampleRate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, sampleRate / 2)
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            listener.onError("麦克风初始化失败（检查权限或是否被占用）")
            return false
        }
        this.listener = listener
        record = rec
        running = true
        startedAt = System.currentTimeMillis()

        worker = thread(name = "coach-chunk", start = true) {
            val chunkBytes = sampleRate * 2 * chunkMillis / 1000
            val buffer = java.io.ByteArrayOutputStream(chunkBytes + 8192)
            val buf = ShortArray(maxOf(minBuf / 2, 1024))
            try {
                rec.startRecording()
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        var peak = 0
                        for (i in 0 until n) {
                            val v = buf[i].toInt()
                            buffer.write(v and 0xFF)
                            buffer.write((v shr 8) and 0xFF)
                            val abs = kotlin.math.abs(v)
                            if (abs > peak) peak = abs
                        }
                        listener.onLevel((peak / 32768f).coerceIn(0f, 1f))
                        if (buffer.size() >= chunkBytes) {
                            val elapsed = (System.currentTimeMillis() - startedAt) / 1000.0
                            listener.onChunk(buffer.toByteArray(), elapsed)
                            buffer.reset()
                        }
                    } else if (n < 0) {
                        break
                    }
                }
            } catch (e: Exception) {
                listener.onError("录音异常：${e.message}")
            } finally {
                running = false
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
            }
        }
        return true
    }

    fun stop() {
        running = false
        worker?.join(2000)
        worker = null
        try { record?.release() } catch (_: Exception) {}
        record = null
    }
}
