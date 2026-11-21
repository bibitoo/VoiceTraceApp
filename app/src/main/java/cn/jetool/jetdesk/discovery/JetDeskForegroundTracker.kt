package cn.jetool.jetdesk.discovery

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.concurrent.atomic.AtomicInteger

/**
 * 前后台检测：`Application.ActivityLifecycleCallbacks` + 计数器。
 *
 * 故意不用 `ProcessLifecycleOwner`：那要依赖 `androidx.lifecycle:lifecycle-process`，
 * 而这个组件要能被「没有 AndroidX」或「AndroidX 版本很旧」的 App 直接依赖。
 * Activity 计数器足以判断「整个 App 是否在前台」：
 * 只要有一个 Activity `started` 就算前台（多个 Activity 叠加也不会误判成后台）。
 */
internal class JetDeskForegroundTracker(
    private val onForeground: () -> Unit,
    private val onBackground: () -> Unit,
) : Application.ActivityLifecycleCallbacks {

    private val startedCount = AtomicInteger(0)

    @Volatile
    private var inForeground = false

    override fun onActivityStarted(activity: Activity) {
        val count = startedCount.incrementAndGet()
        if (count == 1 && !inForeground) {
            inForeground = true
            JetDeskLog.d("App 回到前台")
            onForeground()
        }
    }

    override fun onActivityStopped(activity: Activity) {
        val count = startedCount.decrementAndGet().coerceAtLeast(0)
        if (count == 0 && inForeground) {
            inForeground = false
            JetDeskLog.d("App 切到后台")
            onBackground()
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit
}
