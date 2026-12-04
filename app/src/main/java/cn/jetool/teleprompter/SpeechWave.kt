package cn.jetool.teleprompter

import java.io.File
import java.io.RandomAccessFile

/**
 * 合成音频的「响度包络」。
 *
 * 数字人播报时口型要跟着声音动，但 Android 的 `Visualizer` 需要录音权限、部分机型还拿不到数据，
 * 而这套流程里的音频本来就是我们自己合成出来的 WAV 文件。直接把 WAV 解成每 40ms 一个的
 * 响度值（0~1），播放时用 `MediaPlayer.currentPosition` 取对应帧，口型与声音天然同步，
 * 不额外申请权限，也不受机型影响。
 *
 * 只处理 16-bit PCM（系统 TTS 与 CosyVoice 导出的都是），其它位深返回 null，调用方退化为静态形象。
 */
class SpeechWave(
    val fps: Int,
    val values: FloatArray,
    val durationMs: Long
) {
    /** 取 [positionMs] 时刻的响度（0~1），越界自动夹取 */
    fun at(positionMs: Int): Float {
        if (values.isEmpty()) return 0f
        val idx = (positionMs.toLong() * fps / 1000L).toInt()
        return values[idx.coerceIn(0, values.size - 1)]
    }

    companion object {

        /** 默认每秒 25 帧，和口型动画的刷新节奏一致 */
        const val DEFAULT_FPS = 25

        /**
         * 解析 WAV 并算出包络。文件不存在/格式不认识时返回 null（不抛异常）。
         *
         * 包络做过归一化：最响的一处是 1.0，静音段接近 0，再用 sqrt 提一下小音量段，
         * 免得正常说话时嘴几乎不动、只有重音才张一下。
         */
        fun fromWav(file: File, fps: Int = DEFAULT_FPS): SpeechWave? {
            if (!file.exists() || file.length() < 44) return null
            var raf: RandomAccessFile? = null
            return try {
                raf = RandomAccessFile(file, "r")
                val head = ByteArray(12)
                raf.readFully(head)
                if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF") return null
                if (String(head, 8, 4, Charsets.US_ASCII) != "WAVE") return null

                var channels = 0
                var sampleRate = 0
                var bits = 0
                var dataOffset = -1L
                var dataSize = 0L

                var pos = 12L
                val len = raf.length()
                while (pos + 8 <= len) {
                    raf.seek(pos)
                    val idBytes = ByteArray(4)
                    raf.readFully(idBytes)
                    val id = String(idBytes, Charsets.US_ASCII)
                    val size = readLeInt(raf)
                    val bodyStart = pos + 8
                    when (id) {
                        "fmt " -> {
                            val fmt = ByteArray(minOf(size.toLong(), 16L).toInt())
                            raf.readFully(fmt)
                            channels = leShort(fmt, 2)
                            sampleRate = leInt(fmt, 4)
                            bits = leShort(fmt, 14)
                        }

                        "data" -> {
                            dataOffset = bodyStart
                            dataSize = size.toLong()
                            break
                        }
                    }
                    // 块按偶数字节对齐
                    pos = bodyStart + size + (size and 1)
                }

                if (channels <= 0 || sampleRate <= 0 || bits != 16 || dataOffset < 0) return null
                val available = minOf(dataSize, len - dataOffset)
                if (available < 2) return null

                val bytesPerFrame = channels * 2
                val framesPerWindow = (sampleRate / fps).coerceAtLeast(1)
                val windowBytes = framesPerWindow * bytesPerFrame
                val windows = (available / windowBytes).toInt().coerceAtLeast(1)
                val raw = FloatArray(windows)
                val buf = ByteArray(windowBytes)
                raf.seek(dataOffset)
                var maxRms = 0f
                for (i in 0 until windows) {
                    val want = minOf(windowBytes.toLong(), available - i.toLong() * windowBytes)
                    if (want <= 0) break
                    val got = raf.read(buf, 0, want.toInt().coerceAtMost(windowBytes))
                    if (got <= 0) break
                    var sum = 0.0
                    var samples = 0
                    var b = 0
                    while (b + 1 < got) {
                        // 只取第一声道
                        val s = (buf[b].toInt() and 0xFF) or (buf[b + 1].toInt() shl 8)
                        val v = s.toShort() / 32768f
                        sum += v.toDouble() * v
                        samples++
                        b += bytesPerFrame
                    }
                    val rms = if (samples > 0) Math.sqrt(sum / samples).toFloat() else 0f
                    raw[i] = rms
                    if (rms > maxRms) maxRms = rms
                }
                if (maxRms <= 0.0001f) return null

                for (i in raw.indices) {
                    val v = (raw[i] / maxRms).coerceIn(0f, 1f)
                    raw[i] = Math.sqrt(v.toDouble()).toFloat()
                }
                val durationMs = windows.toLong() * 1000L / fps
                SpeechWave(fps, raw, durationMs)
            } catch (e: Exception) {
                null
            } finally {
                try {
                    raf?.close()
                } catch (_: Exception) {
                }
            }
        }

        private fun readLeInt(raf: RandomAccessFile): Int {
            val b = ByteArray(4)
            raf.readFully(b)
            return leInt(b, 0)
        }

        private fun leInt(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)

        private fun leShort(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    }
}
