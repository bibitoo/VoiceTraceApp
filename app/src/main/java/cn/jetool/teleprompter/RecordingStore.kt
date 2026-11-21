package cn.jetool.teleprompter

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 一条录音 */
data class Recording(
    val file: File,
    val name: String,
    val recordedAt: Long,
    val sizeBytes: Long
)

/** 录音文件管理：目录、列表、删除。 */
object RecordingStore {

    const val DIR_NAME = "Recordings"
    private const val WAV_HEADER_BYTES = 44L

    fun dir(context: Context): File = File(context.getExternalFilesDir(null), DIR_NAME)

    fun list(context: Context): List<Recording> {
        val d = dir(context)
        val files = d.listFiles { f -> f.isFile && f.name.endsWith(".wav", ignoreCase = true) }
            ?: return emptyList()
        return files
            .map {
                repairHeaderIfNeeded(it)
                Recording(it, it.name, it.lastModified(), it.length())
            }
            .sortedByDescending { it.recordedAt }
    }

    fun delete(file: File): Boolean = try {
        if (file.exists()) file.delete() else false
    } catch (e: Exception) {
        false
    }

    /**
     * 旧版本把 WAV 头里的 16 位字段写成了大端（DataOutputStream.writeShort），
     * 导致 MediaPlayer 无法解码。数据本身完好，这里就地修正 fmt 里的字段。
     */
    fun repairHeaderIfNeeded(file: File): Boolean {
        if (file.length() < WAV_HEADER_BYTES) return false
        val head = ByteArray(WAV_HEADER_BYTES.toInt())
        try {
            FileInputStream(file).use { input ->
                var read = 0
                while (read < head.size) {
                    val n = input.read(head, read, head.size - read)
                    if (n <= 0) return false
                    read += n
                }
            }
        } catch (e: Exception) {
            return false
        }
        if (ascii(head, 0) != "RIFF" || ascii(head, 8) != "WAVE") return false
        if (ascii(head, 36) != "data") return false

        val audioFormat = leShort(head, 20)
        val channels = leShort(head, 22)
        val blockAlign = leShort(head, 32)
        val bits = leShort(head, 34)
        // 已经是标准 PCM 单声道 16bit，无需处理
        if (audioFormat == 1 && channels == 1 && blockAlign == 2 && bits == 16) return false
        // 只修「大端写入」这一种已知损坏（1 → 0x0100，2 → 0x0200，16 → 0x1000）
        if (audioFormat != 0x0100 || channels != 0x0100) return false

        return try {
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(20)
                raf.write(byteArrayOf(0x01, 0x00))   // PCM
                raf.write(byteArrayOf(0x01, 0x00))   // 单声道
                raf.seek(32)
                raf.write(byteArrayOf(0x02, 0x00))   // block align = 2
                raf.write(byteArrayOf(0x10, 0x00))   // bits per sample = 16
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun ascii(buf: ByteArray, offset: Int): String =
        String(buf, offset, 4, Charsets.US_ASCII)

    private fun leShort(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    /** 16bit 单声道 WAV 的时长估算 */
    fun durationMillis(sizeBytes: Long): Long {
        val dataBytes = (sizeBytes - WAV_HEADER_BYTES).coerceAtLeast(0)
        return dataBytes * 1000L / (AudioMonitorEngine.SAMPLE_RATE * 2L)
    }

    fun formatDuration(millis: Long): String {
        val totalSec = (millis / 1000).coerceAtLeast(0)
        val m = totalSec / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%02d:%02d", m, s)
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024f / 1024f)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024f)
        else -> "$bytes B"
    }

    fun formatTime(millis: Long): String {
        if (millis <= 0L) return ""
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
    }

    /** rec_20260820_213000.wav → rec_20260820_213000 */
    fun displayName(name: String): String {
        val idx = name.lastIndexOf('.')
        return if (idx > 0) name.substring(0, idx) else name
    }
}
