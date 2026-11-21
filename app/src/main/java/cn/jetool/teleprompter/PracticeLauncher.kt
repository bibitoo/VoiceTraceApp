package cn.jetool.teleprompter

import android.app.Activity
import android.content.Intent

/**
 * 练声计划里的「练习项目」→ 具体功能页 的唯一映射。
 *
 * 后端 plan_service.PRACTICE_MODES 与本表必须保持一致（mode 字符串相同）。
 * 只有「跟读评分」会消费 task_id 并自动打卡；其余页面回到计划/跟踪页可手动标记完成。
 */
object PracticeLauncher {

    const val MODE_READALONG = "readalong"
    const val MODE_ACCENT = "accent"
    const val MODE_TELEPROMPTER = "teleprompter"
    const val MODE_COACH = "coach"
    const val MODE_ROLEPLAY = "roleplay"
    const val MODE_MEMORY = "memory"
    const val MODE_POSTURE = "posture"

    /** 新建计划时可选的练习项目（顺序即展示顺序） */
    val ALL = listOf(
        Triple(MODE_READALONG, "🎯 跟读评分", "示范音 + 逐字对照 + 声学报告"),
        Triple(MODE_ACCENT, "🔬 音素诊断", "音素级发音问题（需 20 秒以上录音）"),
        Triple(MODE_TELEPROMPTER, "📖 提词播报", "边看提词边读，可录音"),
        Triple(MODE_COACH, "🎧 实时陪练", "边说边反馈语速与填充词"),
        Triple(MODE_ROLEPLAY, "🎭 角色扮演", "回合制对练"),
        Triple(MODE_MEMORY, "🧠 背诵训练", "FSRS 卡片复习"),
        Triple(MODE_POSTURE, "🎥 台风训练", "镜头感预览（评分需后台）"),
    )

    fun labelOf(mode: String): String =
        ALL.firstOrNull { it.first == mode }?.second ?: "🎯 跟读评分"

    fun start(activity: Activity, mode: String, taskId: Int? = null) {
        val intent = when (mode) {
            MODE_ACCENT -> Intent(activity, AccentActivity::class.java)
            MODE_TELEPROMPTER -> Intent(activity, MainActivity::class.java)
            MODE_COACH -> Intent(activity, CoachActivity::class.java)
            MODE_ROLEPLAY -> Intent(activity, RoleplayActivity::class.java)
            MODE_MEMORY -> Intent(activity, MemoryActivity::class.java)
            MODE_POSTURE -> Intent(activity, PostureActivity::class.java)
            else -> Intent(activity, ReadAlongActivity::class.java)
        }
        // 所有功能页都带上 task_id：页面完成一次有效练习后会回调打卡
        if (taskId != null && taskId > 0) {
            intent.putExtra(TaskReporter.EXTRA_TASK_ID, taskId)
        }
        activity.startActivity(intent)
    }
}
