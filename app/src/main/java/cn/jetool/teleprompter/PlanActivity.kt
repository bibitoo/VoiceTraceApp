package cn.jetool.teleprompter

import android.app.DatePickerDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 训练计划：列表 + 新建 + 详情（任务清单）。
 *
 * 后端是 VoiceTrace 的 /api/plans 与 /api/tasks：
 * - 建计划时后台自动按频次把任务排到日历上
 * - 详情里每个任务可以「去练习」，跳到跟读评分页并带上 task_id，
 *   评完后台自动把该任务标记完成并写执行跟踪
 */
class PlanActivity : AppCompatActivity() {

    companion object {
        private val CADENCE_KEYS = arrayOf("daily", "weekday", "weekly")
        private val CADENCE_LABELS = arrayOf("每天", "工作日", "每周")
    }

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var screen: Screen
    private lateinit var listBox: LinearLayout
    private lateinit var actionBox: LinearLayout
    private lateinit var planBox: LinearLayout

    private var currentPlanId: Int? = null
    private var busy = false
    private var firstResume = true

    private fun base(): String = prefs.getString("analysisBaseUrl", "").orEmpty().trim()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screen = UiKit.build(this, getString(R.string.plan_title)) {
            if (currentPlanId != null) showList() else finish()
        }
        buildUi()
        showList()
    }

    override fun onResume() {
        super.onResume()
        // 从「去练习」回来要能看到任务状态变化，所以回前台时刷新一次
        if (firstResume) {
            firstResume = false
            return
        }
        currentPlanId?.let { showDetail(it) } ?: showList()
    }

    private fun buildUi() {
        val c = screen.content
        c.addView(UiKit.hint(this, getString(R.string.plan_intro)))
        actionBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(actionBox)
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(listBox)
        planBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c.addView(planBox)
    }

    // ---------------- 列表 ----------------

    private fun showList() {
        currentPlanId = null
        planBox.removeAllViews()
        listBox.removeAllViews()
        actionBox.removeAllViews()
        actionBox.addView(
            UiKit.button(this, getString(R.string.plan_btn_new)) { showCreateDialog() }
        )
        screen.status.text = getString(R.string.plan_loading)

        if (base().isEmpty()) {
            listBox.addView(UiKit.hint(this, getString(R.string.readalong_need_vt_backend)))
            screen.status.text = getString(R.string.readalong_need_vt_backend)
            return
        }
        val b = base()
        thread(name = "plan-list") {
            val r = VoiceTraceClient.plans(b)
            ui.post {
                listBox.removeAllViews()
                if (!r.ok) {
                    listBox.addView(UiKit.hint(this, r.error ?: ""))
                    screen.status.text = r.error ?: ""
                    return@post
                }
                val arr = r.value ?: JSONArray()
                screen.status.text = getString(R.string.plan_count, arr.length())
                if (arr.length() == 0) {
                    listBox.addView(UiKit.hint(this, getString(R.string.plan_empty)))
                    return@post
                }
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    listBox.addView(planRow(p))
                }
            }
        }
    }

    private fun planRow(p: JSONObject): View {
        val planId = p.optInt("id")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = p.optString("title", "")
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        head.addView(TextView(this).apply {
            text = p.optString("status_label", "")
            textSize = 12f
            setTextColor(if (p.optString("status") == "active") UiKit.ok() else UiKit.secondary(this@PlanActivity))
        })
        box.addView(head)

        box.addView(UiKit.hint(this, planMeta(p)))

        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = p.optInt("progress", 0)
            progressTintList = android.content.res.ColorStateList.valueOf(UiKit.accent())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6)
            ).also { it.topMargin = dp(4) }
        }
        box.addView(bar)
        box.addView(UiKit.hint(
            this,
            getString(
                R.string.plan_progress_fmt,
                p.optInt("progress", 0),
                p.optInt("done_tasks", 0),
                p.optInt("total_tasks", 0)
            )
        ))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = dp(6) }
        }
        actions.addView(UiKit.smallButton(this, getString(R.string.plan_btn_detail)) {
            showDetail(planId)
        }.apply { layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) })

        val active = p.optString("status") == "active"
        actions.addView(UiKit.smallButton(
            this,
            getString(if (active) R.string.plan_btn_pause else R.string.plan_btn_resume)
        ) {
            setStatus(planId, if (active) "paused" else "active")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .also { it.marginStart = dp(8) }
        })

        actions.addView(UiKit.smallButton(this, getString(R.string.action_delete)) {
            confirmDelete(planId, p.optString("title", ""))
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .also { it.marginStart = dp(8) }
        })
        box.addView(actions)
        box.addView(UiKit.divider(this))
        return box
    }

    private fun planMeta(p: JSONObject): String {
        val parts = mutableListOf<String>()
        parts.add(p.optString("cadence_label", ""))
        val items = p.optJSONArray("items")
        if (items != null && items.length() > 0) {
            val names = (0 until items.length()).mapNotNull { i ->
                items.optJSONObject(i)?.optString("label")?.takeIf { it.isNotBlank() }
            }
            if (names.isNotEmpty()) parts.add(names.joinToString(" + "))
        } else {
            parts.add(getString(R.string.plan_minutes_fmt, p.optInt("target_minutes")))
        }
        parts.add(getString(R.string.plan_days_fmt, p.optInt("duration_days")))
        val start = p.optString("start_date", "")
        val end = p.optString("end_date", "")
        if (start.isNotBlank() && end.isNotBlank()) parts.add("$start ~ $end")
        return parts.joinToString(" · ")
    }

    // ---------------- 详情 ----------------

    private fun showDetail(planId: Int) {
        currentPlanId = planId
        actionBox.removeAllViews()
        listBox.removeAllViews()
        planBox.removeAllViews()

        actionBox.addView(
            UiKit.smallButton(this, getString(R.string.plan_btn_back_list)) { showList() }
        )
        planBox.addView(UiKit.hint(this, getString(R.string.plan_loading)))
        screen.status.text = getString(R.string.plan_loading)

        val b = base()
        thread(name = "plan-detail") {
            val r = VoiceTraceClient.planDetail(b, planId)
            ui.post {
                planBox.removeAllViews()
                val p = r.value
                if (!r.ok || p == null) {
                    planBox.addView(UiKit.hint(this, r.error ?: ""))
                    screen.status.text = r.error ?: ""
                    return@post
                }
                planBox.addView(TextView(this).apply {
                    text = p.optString("title", "")
                    textSize = 17f
                    typeface = Typeface.DEFAULT_BOLD
                })
                if (p.optString("goal").isNotBlank()) {
                    planBox.addView(UiKit.body(this, p.optString("goal"), 13f))
                }
                planBox.addView(UiKit.hint(this, planMeta(p)))
                screen.status.text = getString(
                    R.string.plan_progress_fmt,
                    p.optInt("progress", 0),
                    p.optInt("done_tasks", 0),
                    p.optInt("total_tasks", 0)
                )

                val tasks = p.optJSONArray("tasks") ?: JSONArray()
                planBox.addView(UiKit.sectionTitle(this, getString(R.string.plan_section_tasks, tasks.length())))
                if (tasks.length() == 0) {
                    planBox.addView(UiKit.hint(this, getString(R.string.plan_no_tasks)))
                }
                for (i in 0 until tasks.length()) {
                    val t = tasks.optJSONObject(i) ?: continue
                    planBox.addView(taskRow(t, planId))
                }
            }
        }
    }

    private fun taskRow(t: JSONObject, planId: Int): View {
        val status = t.optString("status")
        val mode = t.optString("mode", PracticeLauncher.MODE_READALONG)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = "${t.optString("mode_icon")} ${t.optString("mode_label")}".trim()
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        head.addView(TextView(this).apply {
            val mins = t.optInt("minutes")
            text = if (mins > 0) getString(R.string.plan_task_minutes, mins) else ""
            textSize = 12f
            setTextColor(UiKit.secondary(this@PlanActivity))
        })
        box.addView(head)

        box.addView(TextView(this).apply {
            text = "${t.optString("due_date")}  ·  ${t.optString("status_label")}" +
                (if (t.optBoolean("overdue")) getString(R.string.plan_overdue_suffix) else "")
            textSize = 12.5f
            setTextColor(
                when (status) {
                    "done" -> UiKit.ok()
                    "skipped" -> UiKit.secondary(this@PlanActivity)
                    else -> if (t.optBoolean("overdue")) UiKit.danger()
                    else UiKit.secondary(this@PlanActivity)
                }
            )
            setPadding(0, dp(2), 0, 0)
        })

        if (status == "pending") {
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp(4) }
            }
            actions.addView(UiKit.smallButton(this, getString(R.string.plan_btn_practice)) {
                PracticeLauncher.start(this, mode, t.optInt("id"))
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            actions.addView(UiKit.smallButton(this, getString(R.string.tracking_btn_done)) {
                completeTask(t.optInt("id"), planId)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .also { it.marginStart = dp(8) }
            })
            actions.addView(UiKit.smallButton(this, getString(R.string.plan_btn_skip)) {
                skipTask(t.optInt("id"), planId)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .also { it.marginStart = dp(8) }
            })
            box.addView(actions)
        }
        box.addView(UiKit.divider(this))
        return box
    }

    private fun completeTask(taskId: Int, planId: Int) {
        val b = base()
        thread(name = "plan-task-done") {
            val r = VoiceTraceClient.completeTask(b, taskId, note = getString(R.string.tracking_manual_note))
            ui.post {
                if (!r.ok) toast(r.error ?: "") else showDetail(planId)
            }
        }
    }

    // ---------------- 新建 ----------------

    private fun showCreateDialog() {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val etTitle = UiKit.edit(this, getString(R.string.plan_hint_title))
        val etGoal = UiKit.edit(this, getString(R.string.plan_hint_goal))
        val spCadence = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@PlanActivity, android.R.layout.simple_spinner_item, CADENCE_LABELS.toList()
            ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        val etMinutes = UiKit.edit(this, getString(R.string.plan_hint_minutes)).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("10")
        }
        val etDays = UiKit.edit(this, getString(R.string.plan_hint_days)).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("21")
        }
        var startDate = today()
        val tvDate = TextView(this).apply {
            text = getString(R.string.plan_hint_start, startDate)
            textSize = 15f
            setPadding(dp(8), dp(10), dp(8), dp(10))
            setOnClickListener {
                pickDate { picked ->
                    startDate = picked
                    text = getString(R.string.plan_hint_start, picked)
                }
            }
        }

        c.addView(etTitle)
        c.addView(etGoal)
        c.addView(spCadence)
        c.addView(etMinutes)
        c.addView(etDays)
        c.addView(tvDate)

        // 练习项目：多选，选中哪些每天就排哪些任务
        c.addView(TextView(this).apply {
            text = getString(R.string.plan_section_modes)
            textSize = 13f
            setTextColor(UiKit.secondary(this@PlanActivity))
            setPadding(0, dp(10), 0, dp(2))
        })
        val modeChecks = mutableListOf<Pair<String, android.widget.CheckBox>>()
        PracticeLauncher.ALL.forEachIndexed { index, (mode, label, desc) ->
            val cb = android.widget.CheckBox(this).apply {
                text = label
                textSize = 14f
                isChecked = index == 0          // 默认勾选「跟读评分」
                setPadding(0, dp(2), 0, dp(2))
            }
            modeChecks.add(mode to cb)
            c.addView(cb)
            c.addView(TextView(this).apply {
                text = desc
                textSize = 11.5f
                setTextColor(UiKit.secondary(this@PlanActivity))
                setPadding(dp(28), 0, 0, dp(2))
            })
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.plan_new_title)
            .setView(c)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_ok) { _, _ ->
                val title = etTitle.text.toString().trim()
                if (title.isEmpty()) {
                    toast(getString(R.string.plan_need_title))
                    return@setPositiveButton
                }
                val picked = modeChecks.filter { it.second.isChecked }.map { it.first }
                if (picked.isEmpty()) {
                    toast(getString(R.string.plan_need_mode))
                    return@setPositiveButton
                }
                val minutes = etMinutes.text.toString().toIntOrNull() ?: 10
                val items = org.json.JSONArray()
                picked.forEach { mode ->
                    items.put(JSONObject().put("mode", mode).put("minutes", minutes))
                }
                createPlan(
                    title = title,
                    goal = etGoal.text.toString().trim(),
                    cadence = CADENCE_KEYS[spCadence.selectedItemPosition.coerceIn(0, CADENCE_KEYS.size - 1)],
                    minutes = minutes,
                    days = etDays.text.toString().toIntOrNull() ?: 21,
                    startDate = startDate,
                    itemsJson = items.toString(),
                )
            }
            .show()
    }

    private fun createPlan(
        title: String, goal: String, cadence: String, minutes: Int, days: Int,
        startDate: String, itemsJson: String = ""
    ) {
        if (busy) return
        busy = true
        screen.status.text = getString(R.string.plan_creating)
        val b = base()
        thread(name = "plan-create") {
            val r = VoiceTraceClient.createPlan(
                b, title, goal, cadence, minutes, days, startDate, items = itemsJson
            )
            ui.post {
                busy = false
                if (!r.ok) {
                    toast(getString(R.string.plan_create_failed, r.error ?: ""))
                    screen.status.text = r.error ?: ""
                    return@post
                }
                toast(getString(R.string.plan_created))
                showList()
            }
        }
    }

    // ---------------- 状态 / 删除 ----------------

    private fun setStatus(planId: Int, status: String) {
        val b = base()
        thread(name = "plan-status") {
            val r = VoiceTraceClient.setPlanStatus(b, planId, status)
            ui.post {
                if (!r.ok) toast(r.error ?: "") else showList()
            }
        }
    }

    private fun skipTask(taskId: Int, planId: Int) {
        val b = base()
        thread(name = "task-skip") {
            val r = VoiceTraceClient.skipTask(b, taskId)
            ui.post {
                if (!r.ok) toast(r.error ?: "") else showDetail(planId)
            }
        }
    }

    private fun confirmDelete(planId: Int, title: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.plan_delete_title)
            .setMessage(getString(R.string.plan_delete_message, title))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                val b = base()
                thread(name = "plan-delete") {
                    val r = VoiceTraceClient.deletePlan(b, planId)
                    ui.post {
                        if (!r.ok) toast(r.error ?: "") else showList()
                    }
                }
            }
            .show()
    }

    // ---------------- 工具 ----------------

    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun pickDate(onPick: (String) -> Unit) {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d ->
            onPick(String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d))
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
