package cn.jetool.jetdesk.discovery

import android.content.Context
import android.net.Uri

/**
 * **同签名共享登录（读取侧）**。
 *
 * 场景：用户装了捷兔社区 App（同一个签名），并在那里登录过。本 App 启动时先向社区 App
 * 要一次登录态，要到了就直接进入已登录界面，**不弹登录页**；要不到（没装 / 签名不同 /
 * 已过期）就正常走登录页。
 *
 * 服务端是 [JetDeskSessionProvider]（本组件自带），社区 App 只要在自己的清单里声明
 * 一个 `<provider>` 并加上签名级读权限即可，无需写代码。
 *
 * 安全：Provider 侧用 `android:readPermission` + `protectionLevel="signature"` 挡住其它 App，
 * 并额外做了运行时签名比对（双保险）。所以「同签名」是硬条件，不是约定。
 */
object JetDeskSharedSession {

    /** Provider 暴露的路径：`content://<authority>/session`。 */
    const val PATH: String = "session"

    /** 社区 App 声明的签名级读权限。 */
    const val PERMISSION_READ: String = "cn.jetool.jetdesk.permission.READ_SESSION"

    /** 宿主在 `<activity>` / `<application>` 上声明 applicationId 的 meta-data 名。 */
    const val META_APPLICATION_ID: String = "cn.jetool.jetdesk.APPLICATION_ID"

    /** 社区 App 包名默认值（`jetool-commune` → `cn.jetool.commune`）。 */
    const val DEFAULT_COMMUNITY_PACKAGE: String = "cn.jetool.commune"

    /** 约定：社区 App 的 authority 就是「包名 + `.jetdesk.session`」。 */
    @JvmStatic
    fun authorityFor(communityPackage: String): String = "$communityPackage.jetdesk.session"

    /**
     * 读社区 App 的登录态。任何异常（没装、无权限、provider 崩了）都当成「没有」，
     * 绝不抛给调用方——共享登录只是省一步，不是必要条件。
     *
     * @param authority 传 [JetDeskConfig.sharedSessionAuthority]
     */
    @JvmStatic
    fun read(context: Context, authority: String?): JetDeskSession? {
        val auth = authority?.trim().orEmpty()
        if (auth.isEmpty()) return null
        return runCatching {
            val uri = Uri.parse("content://$auth/$PATH")
            val resolver = context.applicationContext.contentResolver
            // 先按契约取 json 列；社区 App 的 Provider 是自研实现，拿不到游标再退化成不带 projection
            var cursor = resolver.query(uri, arrayOf(COLUMN_JSON), null, null, null)
            if (cursor == null) cursor = resolver.query(uri, null, null, null, null)
            cursor?.use { c ->
                if (!c.moveToFirst()) return@use null
                val index = c.getColumnIndex(COLUMN_JSON).takeIf { it >= 0 } ?: 0
                JetDeskSession.fromJson(c.getString(index))
            }
        }.onFailure { JetDeskLog.w("共享登录读取失败：${it.javaClass.simpleName}") }
            .getOrNull()?.takeIf { it.token.isNotBlank() }
    }

    /** 共享登录拿到的会话是否还能用（过期就当作没有）。 */
    @JvmStatic
    fun readUsable(context: Context, authority: String?): JetDeskSession? =
        read(context, authority)?.takeIf { !it.isExpired }

    internal const val COLUMN_JSON: String = "json"

    /** 只在 `/session` 上响应；其它路径一律当作「没有」。 */
    internal fun isSessionPath(path: String?): Boolean =
        path?.trimEnd('/') == "/$PATH" || path?.trimEnd('/') == PATH
}
