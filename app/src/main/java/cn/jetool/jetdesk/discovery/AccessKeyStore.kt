package cn.jetool.jetdesk.discovery

/**
 * 访问密钥明文的**内存缓存**（`apk.md §3.1` 硬性要求）。
 *
 * 三条约束，写在这里防止以后被「顺手持久化」：
 *  1. **不落盘**：只在内存里，进程结束即失；要持久化必须进安全存储（Keystore 封装）；
 *  2. **绑定 token 指纹**：密钥是用 token 派生的，换 token 后旧密钥不再可用，
 *     所以查询必须带当前 token 的指纹，不匹配就当没有；
 *  3. **可按实例作废**：口令改动后 401 要立刻忘掉旧值，不做无限重试。
 *
 * 明文**永不**进日志、`diagnostics()` 或任何响应体。
 */
internal class AccessKeyStore {

    private data class Entry(val tokenFingerprint: String, val key: String)

    private val byInstance = HashMap<String, Entry>(4)

    @Synchronized
    fun put(tokenFingerprint: String, instanceId: String, key: String) {
        if (instanceId.isEmpty() || key.isEmpty()) return
        byInstance[instanceId] = Entry(tokenFingerprint, key)
    }

    /** 取当前 token 对应的密钥；指纹不匹配返回 null（换过 token 时必须重新解密）。 */
    @Synchronized
    fun get(tokenFingerprint: String, instanceId: String): String? {
        val entry = byInstance[instanceId] ?: return null
        return entry.key.takeIf { entry.tokenFingerprint == tokenFingerprint }
    }

    @Synchronized
    fun forget(instanceId: String) {
        byInstance.remove(instanceId)
    }

    @Synchronized
    fun clear() {
        byInstance.clear()
    }

    @Synchronized
    fun size(): Int = byInstance.size
}
