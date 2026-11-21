package cn.jetool.teleprompter

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/** 文稿列表：选择、新建、重命名、删除 */
class ScriptsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SCRIPT_ID = "scriptId"
        const val EXTRA_NEW = "newScript"
    }

    private lateinit var listView: ListView
    private lateinit var tvEmpty: TextView
    private lateinit var tvCount: TextView
    private lateinit var adapter: ScriptAdapter
    private val items = mutableListOf<Script>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scripts)

        listView = findViewById(R.id.listView)
        tvEmpty = findViewById(R.id.tvEmpty)
        tvCount = findViewById(R.id.tvCount)

        adapter = ScriptAdapter()
        listView.adapter = adapter

        listView.setOnItemClickListener { _, _, position, _ ->
            val script = items.getOrNull(position) ?: return@setOnItemClickListener
            showDetail(script)
        }

        listView.setOnItemLongClickListener { _, _, position, _ ->
            val script = items.getOrNull(position) ?: return@setOnItemLongClickListener true
            showItemMenu(script)
            true
        }

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnNew).setOnClickListener { startNewScript() }
    }

    /**
     * 本页有两类入口：提词播报页用 startActivityForResult 打开（要拿结果），
     * 首页等入口直接 startActivity（没人接结果）。
     * 后者如果还是 setResult + finish，表现就是「点新建文稿 → 直接返回首页」，
     * 所以没有接收方时自己打开写稿页新建。
     */
    private fun hasCaller(): Boolean = callingActivity != null

    private fun startNewScript() {
        if (hasCaller()) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_NEW, true))
        } else {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_NEW_SCRIPT, true)
            )
        }
        finish()
    }

    /** 「设为当前文稿」同理：有接收方走结果回调，没有就把正文写到设置里再进写稿页 */
    private fun useScript(script: Script) {
        if (hasCaller()) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_SCRIPT_ID, script.id))
        } else {
            prefs().edit()
                .putString("currentScriptId", script.id)
                .putString("lastText", script.content)
                .apply()
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        items.clear()
        items.addAll(ScriptStore.list(this))
        adapter.notifyDataSetChanged()
        tvCount.text = if (items.isEmpty()) "" else getString(R.string.scripts_count, items.size)
        tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        listView.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showItemMenu(script: Script) {
        val options = arrayOf(
            getString(R.string.action_view_full),
            getString(R.string.action_prompt_mode),
            getString(R.string.action_use_script),
            getString(R.string.action_split),
            getString(R.string.action_rename),
            getString(R.string.action_delete)
        )
        AlertDialog.Builder(this)
            .setTitle(script.title)
            .setItems(options) { dialog, which ->
                dialog.dismiss()
                // 菜单关闭动画期间，触摸抬起事件可能落到新弹出的对话框按钮上，
                // 导致"按段落拆分"被当成"设为当前文稿"直接退出，这里延后一下
                listView.postDelayed({
                    when (which) {
                        0 -> showDetail(script)
                        1 -> startActivity(
                            Intent(this, TeleprompterActivity::class.java)
                                .putExtra(TeleprompterActivity.EXTRA_TEXT, script.content)
                        )
                        2 -> useScript(script)
                        3 -> confirmSplit(script)
                        4 -> showRenameDialog(script)
                        5 -> showDeleteDialog(script)
                    }
                }, 250)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** 查看完整文稿：可滚动、可选中复制，底部直接给三个常用操作 */
    private fun showDetail(script: Script) {
        val chars = script.content.count { !it.isWhitespace() }
        val scroll = ScrollView(this)
        val body = TextView(this).apply {
            text = script.content.ifBlank { getString(R.string.scripts_empty) }
            textSize = 15f
            setLineSpacing(dp(6).toFloat(), 1f)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setTextIsSelectable(true)
        }
        scroll.addView(body)

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.dlg_detail_title, script.title, chars))
            .setView(scroll)
            .setPositiveButton(R.string.action_prompt_mode) { dialog, _ ->
                dialog.dismiss()
                startActivity(
                    Intent(this, TeleprompterActivity::class.java)
                        .putExtra(TeleprompterActivity.EXTRA_TEXT, script.content)
                )
            }
            .setNeutralButton(R.string.action_split) { dialog, _ ->
                dialog.dismiss()
                listView.postDelayed({ confirmSplit(script) }, 250)
            }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    /** 按段落拆分：先算段数让用户确认，再决定原稿留不留 */
    private fun confirmSplit(script: Script) {
        val paras = ScriptStore.splitParagraphs(script.content)
        if (paras.size < 2) {
            Toast.makeText(this, R.string.msg_split_not_enough, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_split_title)
            .setMessage(getString(R.string.dlg_split_message, script.title, paras.size))
            .setPositiveButton(R.string.action_split_keep) { dialog, _ ->
                dialog.dismiss()
                listView.postDelayed({ doSplit(script, paras, true) }, 250)
            }
            .setNeutralButton(R.string.action_split_delete) { dialog, _ ->
                dialog.dismiss()
                listView.postDelayed({ doSplit(script, paras, false) }, 250)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun doSplit(script: Script, paras: List<String>, keepOriginal: Boolean) {
        val now = System.currentTimeMillis()
        val created = paras.mapIndexed { index, text ->
            Script(
                id = ScriptStore.newId(),
                // 名称里自动带序号：原标题（1）（2）…
                title = getString(R.string.split_title_format, script.title, index + 1),
                content = text,
                updatedAt = now + index
            )
        }
        if (!ScriptStore.addAll(this, created)) {
            Toast.makeText(this, R.string.msg_save_failed, Toast.LENGTH_SHORT).show()
            return
        }
        if (!keepOriginal) {
            ScriptStore.delete(this, script.id)
            if (currentId() == script.id) {
                prefs().edit().remove("currentScriptId").apply()
            }
        }
        Toast.makeText(
            this,
            getString(R.string.msg_split_done, created.size),
            Toast.LENGTH_LONG
        ).show()
        reload()
    }

    private fun prefs() = getSharedPreferences("settings", MODE_PRIVATE)

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun showRenameDialog(script: Script) {
        val input = EditText(this).apply {
            hint = getString(R.string.dlg_title_hint)
            setText(script.title)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_rename_script)
            .setView(input)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val newTitle = input.text.toString().trim()
                if (newTitle.isEmpty()) {
                    Toast.makeText(this, R.string.msg_content_empty, Toast.LENGTH_SHORT).show()
                } else if (ScriptStore.rename(this, script.id, newTitle)) {
                    reload()
                } else {
                    Toast.makeText(this, R.string.msg_save_failed, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showDeleteDialog(script: Script) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_delete_script_title)
            .setMessage(getString(R.string.dlg_delete_script_message, script.title))
            .setPositiveButton(R.string.action_delete) { _, _ ->
                if (ScriptStore.delete(this, script.id)) {
                    if (getSharedPreferences("settings", MODE_PRIVATE)
                            .getString("currentScriptId", null) == script.id
                    ) {
                        getSharedPreferences("settings", MODE_PRIVATE).edit()
                            .remove("currentScriptId")
                            .apply()
                    }
                    Toast.makeText(this, R.string.msg_script_deleted, Toast.LENGTH_SHORT).show()
                    reload()
                } else {
                    Toast.makeText(this, R.string.msg_delete_failed, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun currentId(): String? = prefs().getString("currentScriptId", null)

    private inner class ScriptAdapter : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Script = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView
                ?: LayoutInflater.from(this@ScriptsActivity)
                    .inflate(R.layout.item_script, parent, false)
            val script = items[position]
            view.findViewById<TextView>(R.id.tvTitle).text = script.title
            view.findViewById<TextView>(R.id.tvSummary).text = ScriptStore.summary(script.content)
            val time = ScriptStore.formatTime(script.updatedAt)
            view.findViewById<TextView>(R.id.tvMeta).text =
                if (script.id == currentId()) {
                    getString(R.string.scripts_current) + " · " + time
                } else {
                    time
                }
            return view
        }
    }
}
