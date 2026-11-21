package cn.jetool.jetdesk.discovery

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * **组件内置的唯一页面**：没登录时是登录页，登录后显示头像、昵称和连接状态。
 *
 * 宿主 App 只要两件事：
 *
 * ```kotlin
 * // 1. Application.onCreate
 * JetDeskDiscovery.app(this, "songgen-apk", "云端音乐生成").attach(this)
 *
 * // 2. 启动这个页面（也可以直接把它写进清单当 launcher，见 README）
 * JetDeskLoginActivity.start(context)
 * ```
 *
 * 页面里**只有**：账号、密码、「登录」、一行状态；已登录态是头像 + 昵称 + 连接状态 +
 * 「退出登录」。没有社区地址、没有 token、没有轮询间隔、没有诊断按钮。
 *
 * 打开时的顺序：本地已有会话 → 直接显示已登录态；否则先问社区 App（同签名共享登录）→
 * 拿到也直接显示已登录态；都没有才显示登录表单。
 */
class JetDeskLoginActivity : Activity() {

    private lateinit var discovery: JetDeskDiscovery

    private lateinit var loginPanel: LinearLayout
    private lateinit var profilePanel: LinearLayout

    private lateinit var accountInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var loginButton: Button
    private lateinit var browserButton: Button
    private lateinit var loginStatus: TextView
    private lateinit var titleView: TextView

    private lateinit var avatarView: ImageView
    private lateinit var nameView: TextView
    private lateinit var accountView: TextView
    private lateinit var connectionView: TextView

    private var titleClicks = 0

    private val listener = object : JetDeskDiscovery.Listener {
        override fun onStateChanged(state: DiscoveryState) = renderConnection(state)

        override fun onAuthRequired() {
            JetDeskLog.i("登录已失效，回到登录页")
            showLoginPanel()
            setLoginStatus("登录已失效，请重新登录")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val found = resolveDiscovery()
        if (found == null) {
            setContentView(configErrorView())
            return
        }
        discovery = found
        setContentView(buildUi())

        discovery.addListener(listener)
        renderConnection(discovery.state())

        val session = discovery.session()
        when {
            session != null && !session.isExpired -> showProfilePanel(session)
            else -> {
                // 没登录：先看社区 App 有没有现成登录态，没有再显示表单
                showLoginPanel()
                setLoginStatus("正在登录…")
                discovery.loginWithSharedSession { shared ->
                    if (shared != null) {
                        showProfilePanel(shared)
                        notifyAuthenticated(shared)
                    } else {
                        setLoginStatus("")
                    }
                }
            }
        }
        // 登录态由页面保证：无论是复用来的还是本地已有的，进来就开始监听
        discovery.start()
    }

    override fun onDestroy() {
        if (::discovery.isInitialized) {
            discovery.removeListener(listener)
        }
        super.onDestroy()
    }

    // ───────────────────────────── 入口

    companion object {
        /** 显式指定 applicationId 的 extra（通常不需要，[JetDeskDiscovery.app] 已经登记过实例）。 */
        const val EXTRA_APPLICATION_ID: String = JetDeskSharedSession.META_APPLICATION_ID

        /**
         * 仅调试用：设置后，「长按标题 7 次」会调用它（宿主可以在这里打开自己的调试面板）。
         * 生产环境保持 null，用户就永远进不去调试界面。
         */
        @JvmField
        @Volatile
        var debugEntry: ((Context) -> Unit)? = null

        private const val PRIMARY_COLOR: Int = 0xFF2F6BFF.toInt()

        /** 打开登录页（这也是唯一一个用户可见的页面）。 */
        @JvmStatic
        @JvmOverloads
        fun start(context: Context, applicationId: String? = null) {
            val intent = Intent(context, JetDeskLoginActivity::class.java)
            if (!applicationId.isNullOrBlank()) {
                intent.putExtra(EXTRA_APPLICATION_ID, applicationId)
            }
            context.startActivity(intent)
        }

        /**
         * 登录成功后的回调（可选）。默认什么都不做——页面自己会切到「已登录态」。
         * 宿主想跳到业务页就在这里跳。
         */
        @JvmField
        @Volatile
        var onAuthenticated: ((JetDeskSession) -> Unit)? = null
    }

    private fun notifyAuthenticated(session: JetDeskSession) {
        onAuthenticated?.let { callback ->
            runCatching { callback(session) }
        }
    }

    /**
     * 找到宿主的组件实例：
     * 1. Intent extra → 2. Activity meta-data → 3. 进程内最近创建的实例。
     */
    private fun resolveDiscovery(): JetDeskDiscovery? {
        val fromIntent = intent?.getStringExtra(EXTRA_APPLICATION_ID)
        val fromMeta = readMetaApplicationId()
        val applicationId = fromIntent ?: fromMeta
        if (!applicationId.isNullOrBlank()) {
            return runCatching { JetDeskDiscovery.get(this, applicationId) }.getOrNull()
        }
        return JetDeskDiscovery.latest()
    }

    private fun readMetaApplicationId(): String? = runCatching {
        val info = packageManager.getActivityInfo(componentName, PackageManager.GET_META_DATA)
        info.metaData?.getString(JetDeskSharedSession.META_APPLICATION_ID)
    }.getOrNull()

    // ───────────────────────────── 界面

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(56), dp(28), dp(28))
            setBackgroundColor(Color.WHITE)
        }

        titleView = TextView(this).apply {
            text = "捷兔"
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER
            setOnLongClickListener {
                val entry = debugEntry
                if (entry != null && ++titleClicks >= 7) {
                    titleClicks = 0
                    entry(this@JetDeskLoginActivity)
                    true
                } else {
                    false
                }
            }
        }
        root.addView(titleView)

        root.addView(
            TextView(this).apply {
                text = "一个账号，连上你电脑上的捷兔后端"
                textSize = 14f
                setTextColor(Color.parseColor("#8A8A8A"))
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(36))
            }
        )

        loginPanel = buildLoginPanel()
        profilePanel = buildProfilePanel()
        root.addView(loginPanel)
        root.addView(profilePanel)

        return ScrollView(this).apply { addView(root) }
    }

    private fun buildLoginPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        accountInput = EditText(this).apply {
            hint = "捷兔统一账号"
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(Color.parseColor("#F4F5F7"), dp(12).toFloat())
        }
        passwordInput = EditText(this).apply {
            hint = "密码"
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(Color.parseColor("#F4F5F7"), dp(12).toFloat())
        }

        panel.addView(accountInput, matchWidth())
        panel.addView(passwordInput, matchWidthWithTop(dp(12)))

        loginButton = Button(this).apply {
            text = "登录"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = rounded(PRIMARY_COLOR, dp(12).toFloat())
            setOnClickListener { doLogin() }
        }
        panel.addView(loginButton, matchWidthWithTop(dp(20)))

        // 只有 captcha-required 时才出现：图形验证码没法在原生界面里过
        browserButton = Button(this).apply {
            text = "用浏览器登录"
            textSize = 14f
            setTextColor(PRIMARY_COLOR)
            background = null
            visibility = View.GONE
            setOnClickListener { doBrowserLogin() }
        }
        panel.addView(browserButton, matchWidthWithTop(dp(4)))

        loginStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#666666"))
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        panel.addView(loginStatus, matchWidth())

        return panel
    }

    private fun buildProfilePanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }

        avatarView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(76))
        }
        panel.addView(avatarView)

        nameView = TextView(this).apply {
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }
        panel.addView(nameView)

        accountView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#8A8A8A"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(20))
        }
        panel.addView(accountView)

        connectionView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#333333"))
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = rounded(Color.parseColor("#F4F5F7"), dp(12).toFloat())
        }
        panel.addView(connectionView, matchWidth())

        panel.addView(
            Button(this).apply {
                text = "退出登录"
                textSize = 14f
                setTextColor(Color.parseColor("#B00020"))
                background = rounded(Color.parseColor("#FDF0F0"), dp(12).toFloat())
                setOnClickListener {
                    discovery.logout()
                    showLoginPanel()
                    setLoginStatus("已退出登录")
                }
            },
            matchWidthWithTop(dp(24)),
        )

        return panel
    }

    private fun configErrorView(): View = TextView(this).apply {
        text = "缺少组件配置：\n请在 Application.onCreate 里调用\nJetDeskDiscovery.app(this, \"你的 applicationId\")"
        textSize = 15f
        setTextColor(Color.parseColor("#B00020"))
        gravity = Gravity.CENTER
        setPadding(dp(28), dp(80), dp(28), dp(28))
    }

    // ───────────────────────────── 动作

    private fun doLogin() {
        val account = accountInput.text.toString().trim()
        val password = passwordInput.text.toString()
        if (account.isEmpty() || password.isEmpty()) {
            setLoginStatus("请填写捷兔统一账号和密码")
            return
        }
        setBusy(true)
        setLoginStatus("正在登录…")
        showBrowserFallback(false)

        discovery.loginWithPassword(account, password) { result ->
            setBusy(false)
            result.onSuccess { session ->
                passwordInput.setText("")
                setLoginStatus("")
                showProfilePanel(session)
                notifyAuthenticated(session)
            }.onFailure { error ->
                val message = error.message ?: "登录失败，请重试"
                setLoginStatus(message)
                // 只有验证码这一种情况需要浏览器兜底
                showBrowserFallback(message.contains("验证码"))
            }
        }
    }

    private fun doBrowserLogin() {
        setLoginStatus("请在浏览器里完成登录…")
        Thread {
            runCatching {
                discovery.loginWithBrowser { url ->
                    runOnUiThread {
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                    }
                }
            }.onSuccess { session ->
                runOnUiThread {
                    setLoginStatus("")
                    showProfilePanel(session)
                    notifyAuthenticated(session)
                }
            }.onFailure { error ->
                runOnUiThread { setLoginStatus(error.message ?: "浏览器登录失败，请重试") }
            }
        }.start()
    }

    // ───────────────────────────── 状态渲染

    private fun showLoginPanel() {
        loginPanel.visibility = View.VISIBLE
        profilePanel.visibility = View.GONE
    }

    private fun showProfilePanel(session: JetDeskSession) {
        loginPanel.visibility = View.GONE
        profilePanel.visibility = View.VISIBLE

        val user = session.user
        nameView.text = user.displayName
        accountView.text = buildString {
            append(user.loginName ?: user.id ?: "捷兔用户")
            if (user.superAdmin) append("　·　管理员")
        }
        AvatarLoader.load(user.avatar, user.displayName, dp(76), avatarView)
        renderConnection(discovery.state())
    }

    private fun renderConnection(state: DiscoveryState) {
        if (!::connectionView.isInitialized) return
        connectionView.text = when (state) {
            is DiscoveryState.Connected -> {
                val backend = state.backend
                "已连接：${backend.name}${backend.deviceName?.let { "（$it）" } ?: ""}"
            }

            is DiscoveryState.Discovering -> "正在查找后端…"

            is DiscoveryState.NotLoggedIn -> "未登录"

            is DiscoveryState.NoBackend -> state.message ?: ""

            // 只差访问密钥：后端是活的，文案照常给「重新登录」的引导，别写成「连不上」
            is DiscoveryState.NeedKey -> state.message ?: JetDeskMessages.ACCESS_KEY_REQUIRED

            is DiscoveryState.Unreachable -> state.message ?: ""

            is DiscoveryState.Failed -> "暂时连不上社区，稍后会自动重试"

            DiscoveryState.Idle -> ""
        }
    }

    private fun setLoginStatus(text: String?) {
        if (::loginStatus.isInitialized) loginStatus.text = text ?: ""
    }

    private fun showBrowserFallback(show: Boolean) {
        browserButton.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun setBusy(value: Boolean) {
        loginButton.isEnabled = !value
        loginButton.text = if (value) "登录中…" else "登录"
    }

    // ───────────────────────────── 小工具

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    private fun matchWidthWithTop(top: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = top }

    private fun rounded(color: Int, radiusPx: Float) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radiusPx
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
