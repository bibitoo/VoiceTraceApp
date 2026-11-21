package cn.jetool.teleprompter

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * 纯代码 UI 构建工具。
 *
 * 新增的 5 个训练页面结构都很简单（标题栏 + 可滚动内容），
 * 用代码搭建可以避免为每个页面维护一份 XML，也便于动态插入结果区块。
 */
class Screen(
    val root: LinearLayout,
    val content: LinearLayout,
    val status: TextView
)

object UiKit {
    /**
     * 把 AI 返回的字段统一成可读文本。
     *
     * 不同模型对同一个 prompt 的服从度不一样：Ollama 常回 JSON 数组，
     * DeepSeek 常回分点纯文本。这里两种都接住，避免一端显示 [{...}]、另一端全空白。
     */
    fun textOf(node: Any?): String = when (node) {
        null, JSONObject.NULL -> ""
        is JSONArray -> (0 until node.length()).joinToString("\n") { i ->
            when (val e = node.opt(i)) {
                is JSONObject -> suggestItemText(e)
                null, JSONObject.NULL -> ""
                else -> e.toString().trim()
            }
        }.trim()
        is JSONObject -> suggestItemText(node)
        else -> node.toString().trim()
    }

    fun textOf(o: JSONObject, key: String): String = textOf(o.opt(key))

    /** 结构化建议对象 → "问题：…；原因：…；练习方法：…" */
    private fun suggestItemText(o: JSONObject): String {
        val parts = listOf("问题", "原因", "练习方法").mapNotNull { k ->
            o.optString(k).takeIf { it.isNotBlank() }?.let { "$k：$it" }
        }
        if (parts.isNotEmpty()) return parts.joinToString("；")
        return o.keys().asSequence()
            .mapNotNull { k -> o.optString(k).takeIf { it.isNotBlank() }?.let { "$k：$it" } }
            .joinToString("；")
    }


    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun primary(ctx: Context): Int = themeColor(ctx, android.R.attr.textColorPrimary, 0xFF1B1B1F.toInt())
    fun secondary(ctx: Context): Int = themeColor(ctx, android.R.attr.textColorSecondary, 0xFF6B7280.toInt())
    fun accent(): Int = 0xFFD97757.toInt()
    fun ok(): Int = 0xFF2E7D32.toInt()
    fun warn(): Int = 0xFFD97706.toInt()
    fun danger(): Int = 0xFFC62828.toInt()

    /** 当前是否深色主题（App 用 DayNight，手机夜里就是深色）。 */
    fun isNight(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    /**
     * 卡片 / 文本块底色。**必须用它，不要写死浅色**：
     * 深色主题下 `primary()` 返回的是白字，写死 `0xFFF7F8FA` 就成了白底白字（一片白）。
     */
    fun card(ctx: Context): Int = if (isNight(ctx)) 0xFF23232A.toInt() else 0xFFF7F8FA.toInt()

    /** 比 [card] 更深/更浅一档的块底色（原文材料、工具条用）。 */
    fun cardSoft(ctx: Context): Int = if (isNight(ctx)) 0xFF1B1B21.toInt() else 0xFFF3F4F6.toInt()

    private fun themeColor(ctx: Context, attr: Int, fallback: Int): Int {
        val value = TypedValue()
        return if (ctx.theme.resolveAttribute(attr, value, true) && value.resourceId != 0) {
            androidx.core.content.ContextCompat.getColor(ctx, value.resourceId)
        } else {
            fallback
        }
    }

    /** 标准页面骨架：紫色标题栏 + 可滚动内容区 + 底部状态文字 */
    fun build(activity: AppCompatActivity, title: String, onBack: () -> Unit): Screen {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF6200EE.toInt())
            setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 12), dp(activity, 10))
        }
        header.addView(TextView(activity).apply {
            text = title
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(activity).apply {
            text = activity.getString(R.string.btn_back)
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 15f
            setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 6), dp(activity, 6))
            setOnClickListener { onBack() }
        })
        root.addView(header)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isFillViewport = true
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 16), dp(activity, 24))
        }
        scroll.addView(content)
        root.addView(scroll)

        val status = TextView(activity).apply {
            textSize = 12f
            setTextColor(secondary(activity))
            setPadding(dp(activity, 16), dp(activity, 6), dp(activity, 16), dp(activity, 10))
        }
        root.addView(status)

        activity.setContentView(root)
        return Screen(root, content, status)
    }


    /** 稿件正文面板（照稿朗读类页面共用），内容可随切换稿件刷新 */
    fun scriptPanel(ctx: Context, content: String, collapsedHeightDp: Int = 200): ScriptPanel =
        ScriptPanel(ctx, content, collapsedHeightDp)

    /**
     * 稿件选择器：不离开页面即可换稿。
     * 第一项固定为「当前草稿（未保存）」，其余来自本地文稿列表。
     */
    fun scriptPicker(ctx: Context, currentId: String?, onPick: (String?) -> Unit): Spinner {
        val scripts = ScriptStore.list(ctx)
        val ids = mutableListOf<String?>(null)
        val titles = mutableListOf("📝 当前草稿（未保存）")
        scripts.forEach {
            ids.add(it.id)
            titles.add(it.title)
        }

        val spinner = Spinner(ctx)
        spinner.adapter = ArrayAdapter(
            ctx, android.R.layout.simple_spinner_item, titles
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

        val initial = ids.indexOf(currentId).let { if (it >= 0) it else 0 }
        spinner.setSelection(initial, false)
        // 不用 suppress 标志：Spinner 的首次回调可能正是用户真实点击。
        // 记录"上次通知过的位置"，位置没变就忽略，变了才回调。
        var lastNotified = initial
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                if (position == lastNotified) return
                lastNotified = position
                onPick(ids[position])
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        return spinner
    }

    fun sectionTitle(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(accent())
        setPadding(0, dp(ctx, 16), 0, dp(ctx, 4))
    }

    fun body(ctx: Context, text: String, sizeSp: Float = 14f, color: Int? = null): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color ?: primary(ctx))
            setLineSpacing(dp(ctx, 4).toFloat(), 1f)
            setPadding(0, dp(ctx, 3), 0, dp(ctx, 3))
        }

    fun hint(ctx: Context, text: String): TextView = body(ctx, text, 12f, secondary(ctx))

    fun button(ctx: Context, text: String, onClick: () -> Unit): Button = Button(ctx).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = dp(ctx, 8) }
    }

    fun smallButton(ctx: Context, text: String, onClick: () -> Unit): Button = Button(ctx).apply {
        this.text = text
        isAllCaps = false
        textSize = 13f
        setOnClickListener { onClick() }
    }

    fun edit(ctx: Context, hintText: String): EditText = EditText(ctx).apply {
        hint = hintText
        textSize = 15f
        setPadding(dp(ctx, 8), dp(ctx, 8), dp(ctx, 8), dp(ctx, 8))
    }

    fun hbox(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = dp(ctx, 6) }
    }

    fun spacer(ctx: Context, heightDp: Int): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, heightDp)
        )
    }

    fun divider(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(0xFFE0E0E0.toInt())
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 1
        ).also {
            it.topMargin = dp(ctx, 12)
            it.bottomMargin = dp(ctx, 4)
        }
    }

    /** 两列指标行：左标签右值 */
    fun metricRow(ctx: Context, label: String, value: String, valueColor: Int? = null): LinearLayout {
        val row = hbox(ctx)
        row.addView(TextView(ctx).apply {
            text = label
            textSize = 13f
            setTextColor(secondary(ctx))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(ctx).apply {
            text = value
            textSize = 14f
            setTextColor(valueColor ?: primary(ctx))
            gravity = Gravity.END
        })
        return row
    }
}

/**
 * 稿件正文面板：默认展开全文，限高可滚动，右上角可收起；支持切换稿件后刷新。
 */
class ScriptPanel(
    ctx: Context,
    content: String,
    private val collapsedHeightDp: Int = 200
) : LinearLayout(ctx) {

    private val label: TextView
    private val body: TextView
    private val scroll: ScrollView
    private lateinit var toggle: Button
    private var expanded = true
    private var contentText: String = content

    init {
        orientation = VERTICAL
        setBackgroundColor(UiKit.card(ctx))
        setPadding(UiKit.dp(ctx, 10), UiKit.dp(ctx, 8), UiKit.dp(ctx, 10), UiKit.dp(ctx, 8))
        layoutParams = LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = UiKit.dp(ctx, 8) }

        val header = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        label = TextView(ctx).apply {
            textSize = 13f
            setTextColor(UiKit.secondary(ctx))
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        toggle = UiKit.smallButton(ctx, "收起") {
            expanded = !expanded
            applyHeight()
            toggle.text = if (expanded) "收起" else "展开全文"
        }
        toggle.textSize = 12f
        val prompter = UiKit.smallButton(ctx, "提词") {
            if (contentText.isBlank()) {
                android.widget.Toast.makeText(ctx, "当前没有可提词的内容", android.widget.Toast.LENGTH_SHORT).show()
            } else {
                // 用弹层而不是新页面：训练/口音/陪练页在 onPause 会停止录音，跳页面会把录音打断
                (ctx as? android.app.Activity)?.let { TeleprompterOverlay.show(it, contentText) }
            }
        }
        prompter.textSize = 12f
        header.addView(label)
        header.addView(prompter)
        header.addView(toggle)

        body = TextView(ctx).apply {
            textSize = 15f
            setLineSpacing(UiKit.dp(ctx, 5).toFloat(), 1f)
        }
        scroll = ScrollView(ctx).apply {
            addView(body)
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, UiKit.dp(ctx, collapsedHeightDp)
            ).also { it.topMargin = UiKit.dp(ctx, 6) }
        }

        addView(header)
        addView(scroll)
        setContent(content)
    }

    fun setContent(content: String) {
        contentText = content
        val chars = content.count { !it.isWhitespace() }
        label.text = if (content.isBlank()) "稿件正文（当前无内容）" else "稿件正文 · $chars 字"
        body.text = content.ifBlank { "（当前没有稿件内容，请在上面换一篇稿件，或回主页生成）" }
        body.setTextColor(if (content.isBlank()) UiKit.secondary(context) else UiKit.primary(context))
    }

    private fun applyHeight() {
        scroll.layoutParams = LayoutParams(
            LayoutParams.MATCH_PARENT,
            if (expanded) UiKit.dp(context, collapsedHeightDp) else LayoutParams.WRAP_CONTENT
        ).also { it.topMargin = UiKit.dp(context, 6) }
    }
}
