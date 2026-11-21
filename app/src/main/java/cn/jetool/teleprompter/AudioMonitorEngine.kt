package cn.jetool.teleprompter

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.concurrent.thread

class WavWriter(file: File, private val sampleRate: Int, private val channels: Int) {

    private val out = DataOutputStream(BufferedOutputStream(FileOutputStream(file), 64 * 1024))
    private var dataBytes = 0L

    init {
        writeAscii("RIFF")
        writeIntLe(0)
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeIntLe(16)
        // WAV 头里的 16 位字段必须小端；DataOutputStream.writeShort 是大端，不能用
        writeShortLe(1)
        writeShortLe(channels)
        writeIntLe(sampleRate.toLong())
        writeIntLe((sampleRate * channels * 2).toLong())
        writeShortLe(channels * 2)
        writeShortLe(16)
        writeAscii("data")
        writeIntLe(0)
    }

    fun write(buf: ShortArray, count: Int) {
        for (i in 0 until count) {
            val v = buf[i].toInt()
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }
        dataBytes += count * 2L
    }

    fun close(file: File) {
        out.flush()
        out.close()
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(4)
            raf.write(intToLe(36 + dataBytes))
            raf.seek(40)
            raf.write(intToLe(dataBytes))
        }
    }

    private fun writeAscii(s: String) = s.toByteArray(Charsets.US_ASCII).forEach { out.write(it.toInt()) }
    private fun writeShortLe(v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
    }
    private fun writeIntLe(v: Long) = out.write(intToLe(v))
    private fun intToLe(v: Long) = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte()
    )
}

class AudioMonitorEngine(private val context: Context) {

    companion object {
        const val SAMPLE_RATE = 44_100

        private val HEADPHONE_TYPES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET
        )
    }

    private val audioManager: AudioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>?) {}

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>?) {
            if (running && !hasHeadphoneOutput()) {
                stoppedByUnplug = true
                stop()
            }
        }
    }

    private var callbackRegistered = false

    @Volatile
    private var stoppedByUnplug = false

    var onStatus: ((String) -> Unit)? = null
    var lastRecordingPath: String? = null
        private set

    @Volatile
    var running: Boolean = false
        private set

    private var worker: Thread? = null

    fun hasHeadphoneOutput(): Boolean =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { it.type in HEADPHONE_TYPES }

    fun start(recordToFile: Boolean, outFile: File?): Boolean {
        if (running) return true

        if (!hasHeadphoneOutput()) {
            onStatus?.invoke("未检测到耳机，已阻止监听（避免外放）")
            return false
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onStatus?.invoke("获取音频缓冲区失败")
            return false
        }
        val bufBytes = maxOf(minBuf, 4096)

        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            onStatus?.invoke("麦克风初始化失败（检查权限或麦克风被占用）")
            return false
        }

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        var wav: WavWriter? = null
        if (recordToFile && outFile != null) {
            try {
                outFile.parentFile?.mkdirs()
                wav = WavWriter(outFile, SAMPLE_RATE, 1)
            } catch (e: Exception) {
                onStatus?.invoke("无法创建录音文件: ${e.message}")
                record.release()
                track.release()
                return false
            }
        }

        stoppedByUnplug = false
        running = true
        if (!callbackRegistered) {
            audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
            callbackRegistered = true
        }

        val wavRef = wav
        val fileRef = outFile
        worker = thread(name = "audio-monitor", start = true) {
            try {
                record.startRecording()
                track.play()
                onStatus?.invoke(if (wavRef != null) "监听+录音中…（已检测到耳机）" else "监听中…（已检测到耳机，未录音）")

                val buf = ShortArray(bufBytes / 2)
                while (running) {
                    val n = record.read(buf, 0, buf.size)
                    if (n > 0) {
                        var off = 0
                        while (off < n) {
                            off += track.write(buf, off, n - off)
                        }
                        wavRef?.write(buf, n)
                    } else if (n < 0) {
                        break
                    }
                }
            } catch (e: Exception) {
                onStatus?.invoke("音频异常: ${e.message}")
            } finally {
                running = false
                try { wavRef?.close(fileRef!!) } catch (_: Exception) {}
                try { record.stop() } catch (_: Exception) {}
                record.release()
                try { track.stop() } catch (_: Exception) {}
                track.release()
                val message = when {
                    stoppedByUnplug -> "耳机已断开，监听已停止（避免外放）"
                    fileRef != null && wavRef != null -> "已停止，录音已保存"
                    else -> "已停止"
                }
                if (fileRef != null && wavRef != null) {
                    lastRecordingPath = fileRef.absolutePath
                }
                stoppedByUnplug = false
                onStatus?.invoke(message)
            }
        }
        return true
    }

    fun stop() {
        running = false
        if (callbackRegistered) {
            try {
                audioManager.unregisterAudioDeviceCallback(deviceCallback)
            } catch (_: Exception) {}
            callbackRegistered = false
        }
        worker?.join(2000)
        worker = null
    }
}
