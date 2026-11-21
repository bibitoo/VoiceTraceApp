package cn.jetool.teleprompter

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 今日任务 + 执行跟踪。
 *
 * 数据全部来自 VoiceTrace：
 *   GET /api/tasks/today          今天该练什么、有没有逾期
 *   GET /api/tracking/summary     完成率 / 连续天数 / 每日曲线 / 计划进度
 *   GET /api/tracking/logs        最近的练习记录
 */
class TrackingActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var screen: Screen
    private lateinit var scoreBox: LinearLayout
    private lateinit var todayBox: LinearLayout
    private lateinit var trendBox: LinearLayout
    private lateinit var logBox: LinearLayout

    private var firstResume = true

    private fun base(): String = prefs.getString("analysisBaseUrl", "").orEmpty().trim()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screen = UiKit.build(this, getString(R.string.tracking_title)) { finish() }
        buildUi()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        if (firstResume) {
            firstResume = false
            return
        }
        refresh()
    }

    private fun buildUi() {
        val c = screen.content
        c.addView(UiKit.hint(this, getString(R.string.tracking_intro)))
        c.addView(UiKit.button(this, getString(R.string.tracking_btn_refresh)) { refresh() })

        c.addView(UiKit.sectionTitle(this, getString(R.string.tracking_section_overview)))
        scoreBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(scoreBox)

        c.addView(UiKit.sectionTitle(this, getString(R.string.tracking_section_today)))
        todayBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(todayBox)

        c.addView(UiKit.sectionTitle(this, getString(R.string.tracking_section_trend)))
        trendBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(trendBox)

        c.addView(UiKit.sectionTitle(this, getString(R.string.tracking_section_logs)))
        logBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(logBox)
    }

    private fun refresh() {
        val b = base()
        scoreBox.removeAllViews()
        todayBox.removeAllViews()
        trendBox.removeAllViews()
        logBox.removeAllViews()

        if (b.isEmpty()) {
            screen.status.text = getString(R.string.readalong_need_vt_backend)
            scoreBox.addView(UiKit.hint(this, getString(R.string.readalong_need_vt_backend)))
            return
        }
        screen.status.text = getString(R.string.tracking_loading)

        thread(name = "tracking-load") {
            val summary = VoiceTraceClient.trackingSummary(b, 14)
            val today = VoiceTraceClient.todayTasks(b)
            val logs = VoiceTraceClient.logs(b, 8)
            ui.post {
                renderSummary(summary)
                renderToday(today, b)
                renderLogs(logs)
                screen.status.text = when {
                    !summary.ok -> summary.error ?: ""
                    !today.ok -> today.error ?: ""
                    else -> getString(R.string.tracking_loaded)
                }
            }
        }
    }

    // ---------------- 总览 ----------------

    private fun renderSummary(r: VoiceTraceClient.ApiResult<JSONObject>) {
        scoreBox.removeAllViews()
        val s = r.value
        if (!r.ok || s == null) {
            scoreBox.addView(UiKit.hint(this, r.error ?: ""))
            return
        }
        val tasks = s.optJSONObject("tasks") ?: JSONObject()
        val practice = s.optJSONObject("practice") ?: JSONObject()
        val overall = s.optJSONObject("plans_overall") ?: JSONObject()

        scoreBox.addView(UiKit.metricRow(
            this, getString(R.string.tracking_completion),
            "${tasks.optInt("completion_rate")}%"
        ))
        scoreBox.addView(UiKit.metricRow(
            this, getString(R.string.tracking_streak),
            getString(R.string.tracking_streak_fmt, practice.optInt("streak"))
        ))
        scoreBox.addView(UiKit.metricRow(
            this, getString(R.string.tracking_practice),
            getString(
                R.string.tracking_practice_fmt,
                practice.optInt("sessions"),
                practice.optDouble("minutes")
            )
        ))
        scoreBox.addView(UiKit.metricRow(
            this, getString(R.string.tracking_avg_score),
            if (practice.isNull("avg_score")) "—"
            else String.format(Locale.US, "%.1f", practice.optDouble("avg_score"))
        ))
        scoreBox.addView(UiKit.metricRow(
            this, getString(R.string.tracking_plan_progress),
            "${overall.optInt("progress")}% (${overall.optInt("done_tasks")}/${overall.optInt("total_tasks")})"
        ))
        if (tasks.optInt("overdue") > 0) {
            scoreBox.addView(UiKit.body(
                this,
                getString(R.string.tracking_overdue, tasks.optInt("overdue")),
                13f, UiKit.danger()
            ))
        }
        renderTrend(s.optJSONArray("series"))
    }

    /** 近 N 天完成情况：用一排竖条表示，最右边是今天 */
    private fun renderTrend(series: JSONArray?) {
        trendBox.removeAllViews()
        if (series == null || series.length() == 0) {
            trendBox.addView(UiKit.hint(this, getString(R.string.tracking_no_data)))
            return
        }
        val maxDone = (0 until series.length())
            .map { series.optJSONObject(it)?.optInt("done") ?: 0 }
            .maxOrNull() ?: 0
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(90)
            )
        }
        for (i in 0 until series.length()) {
            val item = series.optJSONObject(i) ?: continue
            val done = item.optInt("done")
            val h = if (maxDone == 0) 4 else max(4, (done.toFloat() / maxDone * 70).toInt())
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            }
            col.addView(View(this).apply {
                setBackgroundColor(if (done > 0) UiKit.accent() else 0xFFE0E0E0.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(h)
                ).also { it.marginStart = dp(2); it.marginEnd = dp(2) }
            })
            row.addView(col)
        }
        trendBox.addView(row)
        trendBox.addView(UiKit.hint(this, getString(R.string.tracking_trend_hint)))
    }

    // ---------------- 今日任务 ----------------

    private fun renderToday(r: VoiceTraceClient.ApiResult<JSONObject>, b: String) {
        todayBox.removeAllViews()
        val d = r.value
        if (!r.ok || d == null) {
            todayBox.addView(UiKit.hint(this, r.error ?: ""))
            return
        }
        val tasks = d.optJSONArray("tasks") ?: JSONArray()
        todayBox.addView(UiKit.hint(this, getString(R.string.tracking_today_count, tasks.length())))
        if (tasks.length() == 0) {
            todayBox.addView(UiKit.body(this, getString(R.string.tracking_today_empty), 13f))
        }
        for (i in 0 until tasks.length()) {
            val t = tasks.optJSONObject(i) ?: continue
            todayBox.addView(taskRow(t, b))
        }
        val overdue = d.optJSONArray("overdue") ?: JSONArray()
        if (overdue.length() > 0) {
            todayBox.addView(UiKit.body(
                this, getString(R.string.tracking_overdue_list, overdue.length()),
                13f, UiKit.warn()
            ))
            for (i in 0 until minOf(overdue.length(), 5)) {
                val t = overdue.optJSONObject(i) ?: continue
                todayBox.addView(taskRow(t, b))
            }
        }
    }

    private fun taskRow(t: JSONObject, b: String): View {
        val status = t.optString("status")
        val mode = t.optString("mode", PracticeLauncher.MODE_READALONG)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        box.addView(TextView(this).apply {
            val mins = t.optInt("minutes")
            val modeText = "${t.optString("mode_icon")} ${t.optString("mode_label")}".trim()
            text = "$modeText" + (if (mins > 0) " · ${mins}分钟" else "") +
                " · ${t.optString("due_date")} · ${t.optString("status_label")}" +
                (if (t.optBoolean("overdue")) getString(R.string.plan_overdue_suffix) else "")
            textSize = 13.5f
            setTextColor(
                when (status) {
                    "done" -> UiKit.ok()
                    "skipped" -> UiKit.secondary(this@TrackingActivity)
                    else -> if (t.optBoolean("overdue")) UiKit.danger()
                    else UiKit.primary(this@TrackingActivity)
                }
            )
        })
        if (status == "pending") {
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp(4) }
            }
            actions.addView(UiKit.smallButton(this, getString(R.string.plan_btn_practice)) {
                PracticeLauncher.start(this, mode, t.optInt("id"))
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            actions.addView(UiKit.smallButton(this, getString(R.string.tracking_btn_done)) {
                completeTask(t.optInt("id"))
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .also { it.marginStart = dp(8) }
            })
            actions.addView(UiKit.smallButton(this, getString(R.string.plan_btn_skip)) {
                skipTask(t.optInt("id"))
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .also { it.marginStart = dp(8) }
            })
            box.addView(actions)
        }
        box.addView(UiKit.divider(this))
        return box
    }

    private fun completeTask(taskId: Int) {
        val b = base()
        thread(name = "task-done") {
            val r = VoiceTraceClient.completeTask(b, taskId, note = getString(R.string.tracking_manual_note))
            ui.post {
                if (!r.ok) toast(r.error ?: "") else refresh()
            }
        }
    }

    private fun skipTask(taskId: Int) {
        val b = base()
        thread(name = "task-skip") {
            val r = VoiceTraceClient.skipTask(b, taskId)
            ui.post {
                if (!r.ok) toast(r.error ?: "") else refresh()
            }
        }
    }

    // ---------------- 最近记录 ----------------

    private fun renderLogs(r: VoiceTraceClient.ApiResult<JSONArray>) {
        logBox.removeAllViews()
        if (!r.ok) {
            logBox.addView(UiKit.hint(this, r.error ?: ""))
            return
        }
        val arr = r.value ?: JSONArray()
        if (arr.length() == 0) {
            logBox.addView(UiKit.hint(this, getString(R.string.readalong_history_empty)))
            return
        }
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val score = item.optDouble("score", 0.0)
            logBox.addView(TextView(this).apply {
                text = String.format(
                    Locale.US, "%.0f 分 · %s · %s",
                    score,
                    item.optString("completed_at", "").take(16),
                    item.optString("source", "")
                )
                textSize = 13f
                setTextColor(if (score >= 70) UiKit.ok() else UiKit.warn())
                setPadding(0, dp(6), 0, dp(6))
            })
        }
    }

    // ---------------- 工具 ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun max(a: Int, b: Int): Int = if (a > b) a else b

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
