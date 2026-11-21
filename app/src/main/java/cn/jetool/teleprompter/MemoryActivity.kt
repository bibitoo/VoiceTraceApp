package cn.jetool.teleprompter

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * 背诵训练：把当前文稿切成记忆卡片，用 FSRS 间隔重复复习。
 *
 * 卡片来源：后台 /api/memory/cards/generate（按内容组块化），
 * 复习评分：/api/memory/cards/{id}/review（1=忘记 2=困难 3=一般 4=容易）。
 */
class MemoryActivity : AppCompatActivity() {

    private lateinit var screen: Screen
    private lateinit var statsText: TextView
    private lateinit var panelHost: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var metaText: TextView
    private lateinit var cardBox: LinearLayout

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var scriptId: Int? = null
    private var scriptTitle = ""
    private var scriptContent = ""

    private var cards = mutableListOf<JSONObject>()
    private var current: JSONObject? = null
    private var revealed = false
    private var shownAt = 0L
    private var busy = false

    /** 当前正在浏览第几张（可能是在回看已评过的卡） */
    private var cardIndex = 0
    /** 本轮已经评过的卡（用集合而非位置，支持从总览乱序补评） */
    private val reviewedIndexes = mutableSetOf<Int>()
    /** 本轮已评的张数，用于结束时给个交代 */
    private var reviewedCount = 0

    // 从练声计划进入时带上的任务 id；完成一次练习后回调打卡（只报一次）
    private val planTaskId by lazy { TaskReporter.from(intent) }
    private var taskReported = false

    private fun reportTask(score: Double? = null, duration: Double? = null, note: String = "") {
        if (taskReported) return
        taskReported = true
        TaskReporter.finish(this, planTaskId, score = score, duration = duration, note = note)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        screen = UiKit.build(this, getString(R.string.memory_title)) { finish() }
        resolveScript()
        buildUi()
        prepareRemoteScript()
    }

    private fun resolveScript() {
        val id = prefs.getString("currentScriptId", null)
        val script = id?.let { ScriptStore.get(this, it) }
        if (script != null) {
            scriptTitle = script.title
            scriptContent = script.content
        } else {
            scriptContent = prefs.getString("lastText", "").orEmpty()
            scriptTitle = ScriptStore.guessTitle(scriptContent)
        }
    }

    private fun buildUi() {
        val pickerRow = UiKit.hbox(this)
        pickerRow.addView(android.widget.TextView(this).apply {
            text = getString(R.string.label_script_pick)
            textSize = 14f
        })
        pickerRow.addView(UiKit.scriptPicker(this, prefs.getString("currentScriptId", null)) { id ->
            switchScript(id)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        screen.content.addView(pickerRow)

        titleView = UiKit.body(this, scriptTitle.ifBlank { "未命名文稿" }, 17f)
        titleView.setTypeface(
            android.graphics.Typeface.create(titleView.typeface, android.graphics.Typeface.BOLD)
        )
        screen.content.addView(titleView)
        metaText = UiKit.hint(this, "当前文稿 ${scriptContent.count { !it.isWhitespace() }} 字")
        screen.content.addView(metaText)

        statsText = UiKit.hint(this, "统计加载中…")
        screen.content.addView(statsText)

        panelHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        screen.content.addView(UiKit.button(this, "从当前文稿生成卡片") { generate() })
        screen.content.addView(UiKit.button(this, "刷新") { refresh() })
        screen.content.addView(UiKit.button(this, "卡片总览") { showCardList() })

        // 原文随时可查：背诵是脱稿训练，但稿子本身不能被藏起来
        if (scriptContent.isNotBlank()) {
            screen.content.addView(UiKit.smallButton(this, "📄 查看原稿全文") {
                if (panelHost.childCount == 0) {
                    panelHost.addView(UiKit.scriptPanel(this, scriptContent, collapsedHeightDp = 200))
                } else {
                    panelHost.removeAllViews()
                }
            })
            screen.content.addView(panelHost)
        }

        screen.content.addView(UiKit.divider(this))
        cardBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        screen.content.addView(cardBox)
    }

    /** 页面内切换稿件：换稿后重新同步到后台并加载该稿的卡片 */
    private fun switchScript(id: String?) {
        if (id == null) {
            scriptContent = prefs.getString("lastText", "").orEmpty()
            scriptTitle = ScriptStore.guessTitle(scriptContent)
            prefs.edit().remove("currentScriptId").apply()
        } else {
            val script = ScriptStore.get(this, id) ?: return
            scriptContent = script.content
            scriptTitle = script.title
            prefs.edit().putString("currentScriptId", id).apply()
        }
        titleView.text = scriptTitle.ifBlank { "未命名文稿" }
        metaText.text = "当前文稿 ${scriptContent.count { !it.isWhitespace() }} 字"
        scriptId = null
        panelHost.removeAllViews()
        cardBox.removeAllViews()
        cards.clear()
        current = null
        statsText.text = "统计加载中…"
        screen.status.text = "已切换稿件：${scriptTitle.ifBlank { "未命名文稿" }}"
        prepareRemoteScript()
    }

    private fun backendUrl(): String = prefs.getString("analysisBaseUrl", "").orEmpty().trim()
    private fun backendToken(): String = prefs.getString("analysisToken", "").orEmpty().trim()

    private fun requireBackend(): Boolean {
        if (backendUrl().isNotEmpty()) return true
        Toast.makeText(this, R.string.training_need_backend, Toast.LENGTH_LONG).show()
        return false
    }

    /** 把本地文稿同步到后台，拿到 script_id 后再拉卡片 */
    private fun prepareRemoteScript() {
        if (!requireBackend()) return
        if (scriptContent.isBlank()) {
            screen.status.text = "当前没有文稿内容，请先在主页生成或粘贴稿件"
            return
        }
        val base = backendUrl()
        val token = backendToken()
        screen.status.text = "正在同步文稿…"
        thread(name = "memory-prepare") {
            val r = AnalysisClient.ensureScript(
                base, token, scriptTitle, "news_broadcast", "chinese", scriptContent
            )
            runOnUiThread {
                if (r.ok) {
                    scriptId = r.value
                    refresh()
                } else {
                    screen.status.text = "同步文稿失败：${r.error}"
                }
            }
        }
    }

    private fun refresh() {
        val sid = scriptId
        if (sid == null) {
            prepareRemoteScript()
            return
        }
        if (!requireBackend()) return
        val base = backendUrl()
        val token = backendToken()
        screen.status.text = "加载卡片…"
        thread(name = "memory-load") {
            val stats = AnalysisClient.memoryStats(base, token, sid)
            val list = AnalysisClient.memoryCards(base, token, sid)
            runOnUiThread {
                stats.value?.let {
                    statsText.text = "共 ${it.optInt("total")} 张 · 到期 ${it.optInt("due")} · " +
                        "新卡 ${it.optInt("new")} · 引擎 ${it.optString("engine")}"
                }
                if (list.ok) {
                    cards.clear()
                    val arr = list.value!!
                    for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { cards.add(it) }
                    screen.status.text = if (cards.isEmpty()) "还没有卡片，点上方按钮生成" else "共 ${cards.size} 张卡片"
                    cardIndex = 0
                    reviewedIndexes.clear()
                    reviewedCount = 0
                    val next = cards.firstOrNull { it.optBoolean("due") } ?: cards.firstOrNull()
                    next?.let {
                        cardIndex = cards.indexOf(it)
                        showCard(it)
                    } ?: run {
                        cardBox.removeAllViews()
                        cardBox.addView(UiKit.hint(this, "点击「从当前文稿生成卡片」开始背诵训练"))
                    }
                } else {
                    screen.status.text = "加载失败：${list.error}"
                }
            }
        }
    }

    private fun generate() {
        val sid = scriptId
        if (sid == null) {
            prepareRemoteScript()
            return
        }
        if (busy || !requireBackend()) return
        busy = true
        val base = backendUrl()
        val token = backendToken()
        screen.status.text = "正在组块生成卡片…"
        thread(name = "memory-generate") {
            val r = AnalysisClient.generateCards(base, token, sid, "speech")
            runOnUiThread {
                busy = false
                if (r.ok) {
                    val created = r.value!!.optInt("created")
                    Toast.makeText(this, "已生成 $created 张卡片", Toast.LENGTH_SHORT).show()
                    refresh()
                } else {
                    screen.status.text = "生成失败：${r.error}"
                }
            }
        }
    }

    private fun showCard(card: JSONObject) {
        // 评过的卡才是只读回看；没评过的（哪怕是从总览跳过来的）仍可评分
        val readonly = cardIndex in reviewedIndexes
        current = card
        revealed = false
        shownAt = System.currentTimeMillis()
        cardBox.removeAllViews()

        val stateLabel = card.optString("state_label", "")
        // 顶部：进度 + 回看入口
        val navRow = UiKit.hbox(this)
        val progress = UiKit.hint(this, "第 ${cardIndex + 1} / ${cards.size} 张")
        navRow.addView(progress, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (cardIndex > 0) {
            navRow.addView(UiKit.smallButton(this, "← 上一张") {
                cardIndex -= 1
                showCard(cards[cardIndex])
            })
        }
        cardBox.addView(navRow)
        val due = card.optBoolean("due", false)
        val retrievability = card.optDouble("retrievability", 0.0)
        cardBox.addView(UiKit.hint(this,
            "第 ${card.optInt("segment_index") + 1} 段 · $stateLabel" +
                (if (due) " · 到期" else "") +
                if (retrievability > 0) " · 可提取度 ${(retrievability * 100).toInt()}%" else ""
        ))
        cardBox.addView(UiKit.body(this, card.optString("front").ifBlank { "（无提示）" }, 18f))
        card.optString("hint").takeIf { it.isNotBlank() }?.let {
            cardBox.addView(UiKit.hint(this, "提示：$it"))
        }

        if (readonly) {
            // 回看：直接展开答案，不再提交评分（避免同一条记录被记两次）
            cardBox.addView(UiKit.divider(this))
            cardBox.addView(UiKit.body(this, card.optString("back"), 16f))
            cardBox.addView(UiKit.hint(this, "回看中，不改变学习进度"))
            cardBox.addView(UiKit.button(this, "回到待评分的卡") {
                val nextIdx = firstUnreviewed()
                if (nextIdx == null) {
                    showRoundDone(-1)
                } else {
                    cardIndex = nextIdx
                    showCard(cards[nextIdx])
                }
            })
            return
        }

        cardBox.addView(UiKit.button(this, "显示答案") { reveal(card) })

    }

    private fun reveal(card: JSONObject) {
        if (revealed) return
        revealed = true
        val seconds = (System.currentTimeMillis() - shownAt) / 1000.0

        cardBox.addView(UiKit.divider(this))
        cardBox.addView(UiKit.body(this, card.optString("back"), 16f))
        cardBox.addView(UiKit.hint(this, String.format("回忆用时 %.1f 秒 · 按真实感受评分", seconds)))

        val row = UiKit.hbox(this)
        listOf("忘记" to 1, "困难" to 2, "一般" to 3, "容易" to 4).forEach { (label, value) ->
            val btn = UiKit.smallButton(this, label) { submit(card, value, seconds) }
            btn.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(btn)
        }
        cardBox.addView(row)
    }

    private fun submit(card: JSONObject, rating: Int, seconds: Double) {
        if (busy || !requireBackend()) return
        busy = true
        val base = backendUrl()
        val token = backendToken()
        val cardId = card.optString("card_id")
        screen.status.text = "提交评分…"
        thread(name = "memory-review") {
            val r = AnalysisClient.reviewCard(base, token, cardId, rating, seconds)
            runOnUiThread {
                busy = false
                if (r.ok) {
                    val days = r.value!!.optInt("next_interval_days", -1)
                    screen.status.text = if (days > 0) "已记录，$days 天后再复习" else "已记录"
                    reviewedIndexes.add(cardIndex)
                    reviewedCount += 1
                    reportTask(note = "背诵训练完成")
                    val nextIdx = firstUnreviewed()
                    if (nextIdx == null) {
                        showRoundDone(days)
                    } else {
                        cardIndex = nextIdx
                        showCard(cards[nextIdx])
                    }
                } else {
                    screen.status.text = "提交失败：${r.error}"
                }
            }
        }
    }

    /** 第一张还没评的卡 */
    private fun firstUnreviewed(): Int? = (0 until cards.size).firstOrNull { it !in reviewedIndexes }

    /** 卡片总览：一眼看到全部卡片的状态，点哪张看哪张 */
    private fun showCardList() {
        if (cards.isEmpty()) {
            Toast.makeText(this, "还没有卡片，先点「从当前文稿生成卡片」", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = cards.mapIndexed { i, c ->
            val seg = c.optInt("segment_index") + 1
            val state = c.optString("state_label", "")
            val due = if (c.optBoolean("due")) " · 到期" else ""
            val mark = when {
                i in reviewedIndexes -> "✓ "
                i == firstUnreviewed() -> "▶ "
                else -> "· "
            }
            val front = c.optString("front").replace("\n", " ").take(16)
            "${mark}第 ${i + 1} 张（第 $seg 段）${state}${due}\n    $front"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("卡片总览 · 共 ${cards.size} 张")
            .setItems(labels) { _, which ->
                cardIndex = which
                showCard(cards[which])
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 一轮评完：给个交代，并刷新顶部统计 */
    private fun showRoundDone(lastDays: Int) {
        cardBox.removeAllViews()
        cardBox.addView(UiKit.sectionTitle(this, "本轮完成"))
        cardBox.addView(UiKit.body(this, "共评了 $reviewedCount 张卡片。", 16f))
        cardBox.addView(UiKit.hint(this,
            if (lastDays > 0) "最后一张 $lastDays 天后会再出现" else "最后一张稍后会再出现"))
        cardBox.addView(UiKit.button(this, "再刷一遍") { refresh() })
        screen.status.text = "本轮完成，共 $reviewedCount 张"

        // 只更新统计数字，不动卡片区
        val base = backendUrl()
        val token = backendToken()
        val sid = scriptId ?: return
        thread(name = "memory-stats") {
            val stats = AnalysisClient.memoryStats(base, token, sid)
            runOnUiThread {
                stats.value?.let {
                    statsText.text = "共 ${it.optInt("total")} 张 · 到期 ${it.optInt("due")} · " +
                        "新卡 ${it.optInt("new")} · 引擎 ${it.optString("engine")}"
                }
            }
        }
    }
}
