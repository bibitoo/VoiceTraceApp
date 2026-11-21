package cn.jetool.teleprompter

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * 练声计划的「任务打卡」：从计划/今日任务进入功能页时带 task_id，
 * 页面里完成一次有效练习后回调 VoiceTrace 把该任务标记完成。
 *
 * 只读 SharedPreferences("settings").analysisBaseUrl，不依赖具体页面实现。
 */
object TaskReporter {

    const val EXTRA_TASK_ID = "extra_task_id"

    fun from(intent: android.content.Intent?): Int? {
        val id = intent?.getIntExtra(EXTRA_TASK_ID, 0) ?: 0
        return if (id > 0) id else null
    }

    /**
     * 标记任务完成。失败只提示，不打断练习流程。
     * 调用方负责保证「同一次练习只回调一次」。
     */
    fun finish(
        context: Context,
        taskId: Int?,
        score: Double? = null,
        duration: Double? = null,
        note: String = "",
    ) {
        if (taskId == null || taskId <= 0) return
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val base = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
        if (base.isEmpty()) return
        thread(name = "task-report") {
            val r = VoiceTraceClient.completeTask(
                base, taskId, score = score, duration = duration, note = note
            )
            Handler(Looper.getMainLooper()).post {
                val msg = if (r.ok) {
                    context.getString(R.string.task_reported)
                } else {
                    context.getString(R.string.task_report_failed, r.error ?: "")
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
