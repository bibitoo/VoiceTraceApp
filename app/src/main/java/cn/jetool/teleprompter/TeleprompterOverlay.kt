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
    private val scriptText: String,
    private val follow: Follow? = null
) {

    /**
     * 「跟随播报」数据源：文字由 [text] 提供（换篇时自动换稿），
     * 进度由 [progress] 提供（0~1，调用方用播放位置/总时长算）。
     * 给了它就按进度滚，不再用「滚动速度」那条匀速曲线。
     */
    class Follow(val text: () -> String, val progress: () -> Float)

    companion object {
        private var active: TeleprompterOverlay? = null

        /** 在当前页面弹出提词层 */
        @JvmStatic
        fun show(activity: Activity, text: String) {
            TeleprompterOverlay(activity, text).attach()
        }

        /** 数字人播报用：文字跟着播报走、滚动按播放进度走 */
        @JvmStatic
        fun showFollowing(activity: Activity, text: () -> String, progress: () -> Float) {
            TeleprompterOverlay(activity, text(), Follow(text, progress)).attach()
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
            val source = follow
            if (source != null) {
                followTick(source)
                handler.postDelayed(this, FOLLOW_TICK_MS)
                return
            }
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

    /** 跟随播报：换稿就换文字，滚动位置按进度比例算（当前进度停在视口偏上 35% 处） */
    private fun followTick(source: Follow) {
        val latest = source.text()
        if (latest.isNotBlank() && latest != tvScript.text.toString()) {
            tvScript.text = latest
            scrollView.scrollTo(0, 0)
        }
        val child = scrollView.getChildAt(0) ?: return
        val max = (child.height - scrollView.height).coerceAtLeast(0)
        if (max <= 0) return
        val frac = source.progress().coerceIn(0f, 1f)
        val y = (child.height * frac - scrollView.height * 0.35f).toInt().coerceIn(0, max)
        if (kotlin.math.abs(scrollView.scrollY - y) > 2) scrollView.scrollTo(0, y)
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
        applySpeed(prefs.getInt("speed", TeleprompterActivity.DEFAULT_SPEED_PROGRESS))
        if (follow != null) {
            // 数字人播报进来就是「跟着播报滚」，不用手动点开始
            scrolling = true
            btnToggle.text = "暂停跟随"
            handler.post(tick)
        }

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

        controls = buildControls(follow != null)
        column.addView(controls)
    }

    private fun buildControls(followMode: Boolean): LinearLayout {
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
            if (followMode) {
                // 跟随播报时滚动由音频进度决定，速度条没意义
                tagLabel("滚动速度", "跟随播报自动滚动（换篇自动换稿）")
            } else {
                tagLabel(
                    "滚动速度",
                    "滚动速度：" + prefs.getInt("speed", TeleprompterActivity.DEFAULT_SPEED_PROGRESS) + "%"
                )
            },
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
            progress = prefs.getInt("speed", TeleprompterActivity.DEFAULT_SPEED_PROGRESS)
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
        if (!followMode) {
            bars.addView(speedBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        bars.addView(fontBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .also { if (!followMode) it.marginStart = dp(12) })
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
        // 与提词全屏页同一把标尺：50% = 24dp/s（旧版 10% 的速度），别在这里另写一个系数
        pxPerSec = progress / 100f * TeleprompterActivity.MAX_SCROLL_DP_PER_SEC *
            activity.resources.displayMetrics.density
        // 跟随播报时这行写的是「跟随播报自动滚动」，别被百分比覆盖掉
        if (follow == null) {
            controls?.findViewWithTag<TextView>("滚动速度")?.text = "滚动速度：${progress}%"
        }
        if (progress == 0 && scrolling) {
            scrolling = false
            btnToggle.text = "开始滚动"
            handler.removeCallbacks(tick)
        }
    }

    private fun toggleScroll() {
        if (follow == null && atBottom()) scrollView.scrollTo(0, 0)
        scrolling = !scrolling
        btnToggle.text = when {
            scrolling && follow != null -> "暂停跟随"
            scrolling -> "暂停滚动"
            follow != null -> "继续跟随"
            else -> "开始滚动"
        }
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

    /** 跟随播报时的刷新间隔（比匀速滚动略慢一点也够顺，省点电） */
    private val FOLLOW_TICK_MS = 80L
    private val MIN_FONT = 20
    private val MAX_FONT = 80
    private val PRIMARY_COLOR = 0xFF6A1B9A.toInt()
}
