package cn.jetool.teleprompter

import android.app.Application
import cn.jetool.jetdesk.discovery.JetDeskDiscovery

/**
 * 进程级单例入口：捷兔社区「应用发现」组件。
 *
 * 桌面上运行的「播音训练服务（VoiceTrace）」与「CosyVoice3 语音克隆服务」的
 * jdconfig 都把 applicationId 声明成 [APPLICATION_ID]，所以同一个实例就能同时
 * 发现这两个后端（候选列表里按名字 / 端口区分，见 JetDeskBridge）。
 *
 * 登录优先复用**捷兔社区 App 的共享登录态**（同签名 JetDeskSessionProvider）：
 * 装了社区 App 且已登录时，启动即静默登入，不弹登录框。
 */
class TeleprompterApp : Application() {

    val discovery: JetDeskDiscovery by lazy {
        JetDeskDiscovery.app(this, APPLICATION_ID, "播音训练服务")
    }

    override fun onCreate() {
        super.onCreate()
        // 音色管理包（cosyvoice + 音色管理）：播报、跟读示范音、音色页都依赖这个单例
        VoiceCenter.init(this)
        discovery.attach(this)
        // 用户主动退出过就不再自动开始发现：组件在刷新时会"补一次共享登录"，
        // 只要 start() 不调用，就不会把刚退掉的社区登录态又借回来。
        val optOut = getSharedPreferences("settings", MODE_PRIVATE)
            .getBoolean(KEY_SHARED_OPT_OUT, false)
        if (optOut) return
        discovery.start()
        adoptSharedLoginIfAllowed()
    }

    /**
     * 没本地会话时，尝试向捷兔社区 App 借登录态（同签名才拿得到；拿不到就静默返回）。
     * 用户在本 App 里主动退出过（[KEY_SHARED_OPT_OUT]）就不再自动借用，避免"退不掉"。
     */
    fun adoptSharedLoginIfAllowed() {
        if (discovery.isLoggedIn()) return
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SHARED_OPT_OUT, false)) return
        discovery.loginWithSharedSession()
    }

    companion object {
        /** 必须与 .jet 包里 jdconfig 的 applicationIds 逐字一致 */
        const val APPLICATION_ID = "cn.jetool.teleprompter"

        /** 用户主动退出后置 true：不再自动复用社区 App 的登录态 */
        const val KEY_SHARED_OPT_OUT = "jetdeskSharedLoginOptOut"
    }
}
