package cn.jetool.teleprompter

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * 提词覆盖层：直接盖在当前 Activity 的 decorView 上。
 *
 * 为什么不用新 Activity：训练 / 口音 / 陪练页在 onPause 会停止录音，跳页面会把录音打断。
 * 为什么不用 Dialog：普通 Dialog 的 window 盖不到状态栏，顶部会露出宿主页面的标题栏。
 * 往 decorView 上叠一层 View，宿主保持 resumed（录音不断），又能真正铺满全屏。
 */
class TeleprompterOverlay private constructor(
    private val activity: Activity,
    private val scriptText: String
) {

    companion object {
        private var active: TeleprompterOverlay? = null

        /** 在当前页面弹出提词层 */
        @JvmStatic
        fun show(activity: Activity, text: String) {
            TeleprompterOverlay(activity, text).attach()
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val prefs = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val root = FrameLayout(activity)
    private lateinit var scrollView: ScrollView
    private lateinit var tvScript: TextView
    private lateinit var controls: LinearLayout
    private lateinit var btnToggle: Button

    private var scrolling = false
    private var pxPerSec = 0f
    private var residualPx = 0f
    private var currentFont = 44

    private val tick = object : Runnable {
        override fun run() {
            if (!scrolling) return
            residualPx += pxPerSec * TICK_MS / 1000f
            val whole = residualPx.toInt()
            if (whole > 0) {
                scrollView.scrollBy(0, whole)
                residualPx -= whole
            }
            if (atBottom()) {
                scrolling = false
                btnToggle.text = "重播"
                return
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    private fun attach() {
        active?.detach()
        active = this

        root.setBackgroundColor(Color.BLACK)
        buildUi()

        val decor = activity.window.decorView as ViewGroup
        decor.addView(
            root,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 铺满全屏（含状态栏），宿主页面继续 resumed，录音不受影响
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        WindowInsetsControllerCompat(activity.window, decor).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        currentFont = prefs.getInt("font", 44)
        applyFont(currentFont)
        applySpeed(prefs.getInt("speed", 30))

        root.isFocusableInTouchMode = true
        root.requestFocus()
        root.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                detach()
                true
            } else {
                false
            }
        }
    }

    private fun detach() {
        scrolling = false
        handler.removeCallbacks(tick)
        (root.parent as? ViewGroup)?.removeView(root)
        if (active === this) active = null
        WindowCompat.setDecorFitsSystemWindows(activity.window, true)
        WindowInsetsControllerCompat(activity.window, activity.window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun buildUi() {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        root.addView(
            column,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        scrollView = ScrollView(activity).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        tvScript = TextView(activity).apply {
            text = scriptText
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
            setLineSpacing(dp(6).toFloat(), 1.35f)
            setPadding(dp(24), dp(24), dp(24), dp(48))
            isClickable = true
            setOnClickListener { toggleControls() }
        }
        scrollView.addView(tvScript)
        column.addView(scrollView)

        controls = buildControls()
        column.addView(controls)
    }

    private fun buildControls(): LinearLayout {
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(16), dp(8), dp(16), dp(20))
        }

        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnClose = outlineButton("关闭")
        btnClose.setOnClickListener { detach() }
        val btnFontUp = outlineButton("字+")
        btnFontUp.setOnClickListener {
            currentFont = (currentFont + 4).coerceAtMost(MAX_FONT)
            applyFont(currentFont)
            prefs.edit().putInt("font", currentFont).apply()
        }
        btnFontUp.setOnLongClickListener {
            currentFont = (currentFont - 4).coerceAtLeast(MIN_FONT)
            applyFont(currentFont)
            prefs.edit().putInt("font", currentFont).apply()
            true
        }
        btnToggle = Button(activity).apply {
            text = "开始滚动"
            setTextColor(Color.WHITE)
            isAllCaps = false
            backgroundTintList = android.content.res.ColorStateList.valueOf(PRIMARY_COLOR)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 18f)
                .also { it.marginStart = dp(8) }
            setOnClickListener { toggleScroll() }
        }
        row.addView(btnClose, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 10f))
        row.addView(btnFontUp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 10f)
            .also { it.marginStart = dp(8) })
        row.addView(btnToggle)
        panel.addView(row)

        val labels = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = dp(8) }
        }
        labels.addView(
            tagLabel("滚动速度", "滚动速度：" + prefs.getInt("speed", 30) + "%"),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        labels.addView(
            tagLabel("字体大小", "字体大小：" + prefs.getInt("font", 44) + "sp"),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .also { it.marginStart = dp(12) }
        )
        panel.addView(labels)

        val bars = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val speedBar = SeekBar(activity).apply {
            max = 100
            progress = prefs.getInt("speed", 30)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    applySpeed(p)
                    if (fromUser) prefs.edit().putInt("speed", p).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val fontBar = SeekBar(activity).apply {
            max = MAX_FONT
            this.min = MIN_FONT
            progress = prefs.getInt("font", 44)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    applyFont(p)
                    if (fromUser) prefs.edit().putInt("font", p).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        bars.addView(speedBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bars.addView(fontBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .also { it.marginStart = dp(12) })
        panel.addView(bars)
        return panel
    }

    private fun tagLabel(tag: String, title: String): TextView = TextView(activity).apply {
        text = title
        setTextColor(Color.WHITE)
        textSize = 13f
        this.tag = tag
    }

    private fun outlineButton(title: String): Button = Button(activity).apply {
        text = title
        setTextColor(Color.WHITE)
        isAllCaps = false
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), 0xB3FFFFFF.toInt())
            cornerRadius = dp(8).toFloat()
        }
    }

    private fun applyFont(sp: Int) {
        currentFont = sp
        tvScript.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp.toFloat())
        controls?.findViewWithTag<TextView>("字体大小")?.text = "字体大小：${sp}sp"
    }

    private fun applySpeed(progress: Int) {
        pxPerSec = progress / 100f * 240 * activity.resources.displayMetrics.density
        controls?.findViewWithTag<TextView>("滚动速度")?.text = "滚动速度：${progress}%"
        if (progress == 0 && scrolling) {
            scrolling = false
            btnToggle.text = "开始滚动"
            handler.removeCallbacks(tick)
        }
    }

    private fun toggleScroll() {
        if (atBottom()) scrollView.scrollTo(0, 0)
        scrolling = !scrolling
        btnToggle.text = if (scrolling) "暂停滚动" else "开始滚动"
        if (scrolling) handler.post(tick) else handler.removeCallbacks(tick)
    }

    private fun toggleControls() {
        controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun atBottom(): Boolean {
        val child = scrollView.getChildAt(0) ?: return true
        return scrollView.scrollY >= child.height - scrollView.height - 2
    }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private val TICK_MS = 40L
    private val MIN_FONT = 20
    private val MAX_FONT = 80
    private val PRIMARY_COLOR = 0xFF6A1B9A.toInt()
}
