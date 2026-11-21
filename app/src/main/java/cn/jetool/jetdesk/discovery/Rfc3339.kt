package cn.jetool.jetdesk.discovery

import java.util.Calendar
import java.util.TimeZone

/**
 * RFC3339 时间解析（不引第三方库、也不要求 API 26 的 `java.time`）。
 *
 * 为什么必须自己写：`updatedAt` 是**候选排序的唯一依据**（§6.2），
 * 解析不出来就只能按字符串比大小，一遇到不同时区偏移（`+08:00` 与 `Z`）就会排错。
 *
 * 支持：`2026-11-07T23:01:10+08:00`、`2026-11-07T15:01:10Z`、
 * `2026-11-07T23:01:10.123+0800`、`2026-11-07 23:01:10`（无时区按本地时区理解）。
 */
object Rfc3339 {

    private val PATTERN = Regex(
        "^\\s*(\\d{4})-(\\d{2})-(\\d{2})[Tt ](\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{1,9}))?\\s*(Z|z|[+-]\\d{2}:?\\d{2})?\\s*$"
    )

    /** 解析成 epoch 毫秒；无法解析返回 null（调用方按「最旧」处理，不要让整批失败）。 */
    fun parseEpochMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val m = PATTERN.matchEntire(raw) ?: return null
        val year = m.groupValues[1].toIntOrNull() ?: return null
        val month = m.groupValues[2].toIntOrNull() ?: return null
        val day = m.groupValues[3].toIntOrNull() ?: return null
        val hour = m.groupValues[4].toIntOrNull() ?: return null
        val minute = m.groupValues[5].toIntOrNull() ?: return null
        val second = m.groupValues[6].toIntOrNull() ?: return null
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..60) {
            return null
        }

        val fraction = m.groupValues[7]
        val millis = when {
            fraction.isEmpty() -> 0
            else -> fraction.padEnd(3, '0').substring(0, 3).toIntOrNull() ?: 0
        }

        val zone = m.groupValues[8]
        val offsetMs = parseOffsetMs(zone)

        val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
            set(Calendar.MILLISECOND, millis)
        }
        return calendar.timeInMillis - offsetMs
    }

    /** 时区偏移（毫秒）；`Z`/缺省为 0，`+08:00` 为 +8 小时。 */
    private fun parseOffsetMs(zone: String): Long {
        if (zone.isEmpty() || zone == "Z" || zone == "z") return 0L
        val sign = if (zone[0] == '-') -1 else 1
        val digits = zone.substring(1).replace(":", "")
        if (digits.length != 4) return 0L
        val hours = digits.substring(0, 2).toIntOrNull() ?: return 0L
        val minutes = digits.substring(2, 4).toIntOrNull() ?: return 0L
        return sign * (hours * 3_600_000L + minutes * 60_000L)
    }

    /** 格式化成 RFC3339 带本机时区偏移，只用于诊断信息展示。 */
    fun formatNow(nowMs: Long = System.currentTimeMillis()): String {
        val tz = TimeZone.getDefault()
        val offsetMs = tz.getOffset(nowMs)
        val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = nowMs + offsetMs
        }
        val sign = if (offsetMs >= 0) "+" else "-"
        val absMinutes = Math.abs(offsetMs) / 60_000
        return buildString {
            append(String.format(java.util.Locale.US, "%04d", calendar.get(Calendar.YEAR))).append('-')
            append(String.format(java.util.Locale.US, "%02d", calendar.get(Calendar.MONTH) + 1)).append('-')
            append(String.format(java.util.Locale.US, "%02d", calendar.get(Calendar.DAY_OF_MONTH))).append('T')
            append(String.format(java.util.Locale.US, "%02d", calendar.get(Calendar.HOUR_OF_DAY))).append(':')
            append(String.format(java.util.Locale.US, "%02d", calendar.get(Calendar.MINUTE))).append(':')
            append(String.format(java.util.Locale.US, "%02d", calendar.get(Calendar.SECOND)))
            append(sign)
            append(String.format(java.util.Locale.US, "%02d", absMinutes / 60)).append(':')
            append(String.format(java.util.Locale.US, "%02d", absMinutes % 60))
        }
    }
}
