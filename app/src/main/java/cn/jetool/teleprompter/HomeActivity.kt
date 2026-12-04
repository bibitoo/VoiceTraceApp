package cn.jetool.teleprompter

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 首页：所有功能的导航中心。
 *
 * 原来的 MainActivity 变成了「提词播报」功能页（写稿、生成文案、跟读提词、麦克风监听），
 * 训练相关的入口统一收到这里，避免主界面越堆越长。
 */
class HomeActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)

        findViewById<Button>(R.id.btnOpenTeleprompter).setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomeReadAlong).setOnClickListener { openReadAlong() }
        findViewById<Button>(R.id.btnHomeDigital).setOnClickListener {
            startActivity(Intent(this, BroadcastActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomePlans).setOnClickListener {
            startActivity(Intent(this, PlanActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomeTracking).setOnClickListener {
            startActivity(Intent(this, TrackingActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomeWarmup).setOnClickListener {
            startActivity(Intent(this, WarmupActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomeMemory).setOnClickListener {
            startActivity(Intent(this, MemoryActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomeAccent).setOnClickListener {
            startActivity(Intent(this, AccentActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomeRoleplay).setOnClickListener {
            startActivity(Intent(this, RoleplayActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomeCoach).setOnClickListener {
            startActivity(Intent(this, CoachActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomePosture).setOnClickListener {
            startActivity(Intent(this, PostureActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomeScripts).setOnClickListener {
            startActivity(Intent(this, ScriptsActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomeRecordings).setOnClickListener {
            startActivity(Intent(this, RecordingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnHomeVoices).setOnClickListener {
            startActivity(Intent(this, VoiceActivity::class.java))
        }
        findViewById<TextView>(R.id.btnHomeSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshScriptInfo()
    }

    /** 当前稿件：优先取已保存的稿件，否则用提词页留下的草稿 */
    private fun currentScript(): Pair<String, String> {
        val id = prefs.getString("currentScriptId", null)
        val saved = id?.let { ScriptStore.get(this, it) }
        if (saved != null) return saved.title to saved.content
        val text = prefs.getString("lastText", "").orEmpty()
        return ScriptStore.guessTitle(text) to text
    }

    private fun refreshScriptInfo() {
        val (title, content) = currentScript()
        val tv = findViewById<TextView>(R.id.tvHomeScript)
        tv.text = if (content.isBlank()) {
            getString(R.string.home_no_script)
        } else {
            getString(R.string.home_current_script, title, content.count { !it.isWhitespace() })
        }
    }

    /** 跟读评分：把当前稿件带进去，页面里还能再换稿 */
    private fun openReadAlong() {
        val (_title, content) = currentScript()
        startActivity(
            Intent(this, ReadAlongActivity::class.java)
                .putExtra(ReadAlongActivity.EXTRA_TEXT, content)
        )
    }

}
