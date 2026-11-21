package cn.jetool.jetdesk.discovery

import android.util.Log

/**
 * 极简日志。
 *
 * 三条纪律（照着 `docs/应用发现与配置传递.md` 的「密钥永远不进社区」来）：
 *  1. **绝不打印 token / apiKey**。本库所有日志都只打印长度或布尔值；
 *  2. 默认只打 info 及以上，调试细节靠 [verbose] 打开，避免给宿主 App 刷 logcat；
 *  3. 出错时打的是「人能看懂的原因」，不是堆栈转储（堆栈只给 verbose 模式）。
 */
object JetDeskLog {

    private const val TAG = "JetDeskDiscovery"

    /** 打开后会输出探测地址、HTTP 状态码等调试信息（不会输出任何凭据）。 */
    @Volatile
    var verbose: Boolean = false

    internal fun d(message: String) {
        if (!verbose) return
        safely { Log.d(TAG, message) }
    }

    internal fun i(message: String) {
        safely { Log.i(TAG, message) }
    }

    internal fun w(message: String, error: Throwable? = null) {
        safely {
            if (verbose && error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
        }
    }

    internal fun e(message: String, error: Throwable? = null) {
        safely {
            if (verbose && error != null) Log.e(TAG, message, error) else Log.e(TAG, message)
        }
    }

    /**
     * 单元测试跑在 JVM 上，`android.util.Log` 是桩实现。这里再兜一层，
     * 保证「日志打不出来」永远不会变成业务失败。
     */
    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            // 忽略：日志不是关键路径
        }
    }
}
