package cn.jetool.jetdesk.discovery

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Process

/**
 * **同签名共享登录（提供侧）**——给捷兔社区 App 用。
 *
 * 社区 App 已经在自己的进程里登录过，把登录态暴露给「同一个签名」的其它捷兔 App，
 * 让它们不用再登一次。声明方式（加在社区 App 的 `AndroidManifest.xml` 里：
 * 不用写任何代码）：
 *
 * ```xml
 * <permission
 *     android:name="cn.jetool.jetdesk.permission.READ_SESSION"
 *     android:protectionLevel="signature" />
 *
 * <provider
 *     android:name="cn.jetool.jetdesk.discovery.JetDeskSessionProvider"
 *     android:authorities="${applicationId}.jetdesk.session"
 *     android:exported="true"
 *     android:readPermission="cn.jetool.jetdesk.permission.READ_SESSION" />
 * ```
 *
 * 普通 App（消费方）**不需要**声明这个 Provider，只在代码里用默认
 * [JetDeskConfig.sharedSessionAuthority] 读取即可。
 *
 * 两层保护：
 *  1. `android:readPermission` + `protectionLevel="signature"` —— 系统层挡住非同签名 App；
 *  2. [query] 里再比一次签名 —— 万一清单写漏了权限，也不会把 token 泄露出去。
 */
class JetDeskSessionProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val ctx = context ?: return null
        if (!isSessionUri(uri)) return null
        if (!isSameSignatureCaller(ctx)) {
            JetDeskLog.w("拒绝非同签名的共享登录读取：${callerDescription(ctx)}")
            return null
        }
        val session = SharedPreferencesSessionStore(ctx).load()?.takeIf { it.token.isNotBlank() }
            ?: return null
        return MatrixCursor(arrayOf(JetDeskSharedSession.COLUMN_JSON)).apply {
            addRow(arrayOf<Any>(session.toJson()))
        }
    }

    override fun getType(uri: Uri): String =
        "vnd.android.cursor.item/jetdesk-session"

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("共享登录是只读的")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("共享登录是只读的")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("共享登录是只读的")

    private fun isSessionUri(uri: Uri): Boolean = JetDeskSharedSession.isSessionPath(uri.path)

    /**
     * 调用方是不是自己人：同进程直接放行，否则要求签名一致。
     * 签名不同 → 返回 null（对外表现为「查不到」，不泄露任何信息）。
     */
    private fun isSameSignatureCaller(ctx: Context): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val caller = ctx.packageManager.getPackagesForUid(uid)?.firstOrNull() ?: return false
        return try {
            ctx.packageManager.checkSignatures(caller, ctx.packageName) ==
                PackageManager.SIGNATURE_MATCH
        } catch (_: Throwable) {
            false
        }
    }

    private fun callerDescription(ctx: Context): String {
        val uid = Binder.getCallingUid()
        return ctx.packageManager.getPackagesForUid(uid)?.firstOrNull() ?: "uid=$uid"
    }
}
