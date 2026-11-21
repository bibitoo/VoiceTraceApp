package cn.jetool.jetdesk.discovery

import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 访问密钥解密（`apk.md §3.1` / `desktop-community.md §5.1`）。
 *
 * ```
 * KEY   = SHA-256(UTF-8(社区 access token)) 的前 16 字节      ← AES-128
 * 算法  = AES/GCM/NoPadding，iv 12 字节，tag 16 字节
 * AAD   = instanceId 的 UTF-8 字节（防止把 A 实例的密文贴到 B 实例上）
 * 编码  = iv / ct / tag 一律标准 Base64（带 = 填充）
 * 明文  = access_key 的 UTF-8 字节（不含换行）
 * ```
 *
 * 两个实现细节值得说明：
 *  - 不用 `java.util.Base64`（API 26 起才有）也不用 `android.util.Base64`
 *    （单元测试里拿不到实现），自己解一次，minSdk 21 与 JVM 测试都能跑；
 *  - 解密失败一律返回 null，**绝不**把半截明文或异常信息带出去，
 *    调用方按「没有密钥」处理（[DiscoveryState.NeedKey]）。
 */
internal object AccessKeyCrypto {

    const val ALG_AES_128_GCM: String = "AES-128-GCM"
    const val KDF_SHA256_BEARER_V1: String = "sha256-bearer-v1"

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16
    private const val TAG_BITS = 128
    private const val KEY_BYTES = 16

    /**
     * token 指纹：只用来给内存里的明文密钥打标签（换 token 后必须重新解密）。
     * 取 SHA-256 前 8 字节的十六进制，**不可逆**，也不是凭据。
     */
    fun tokenFingerprint(token: String): String {
        val digest = sha256(token.toByteArray(Charsets.UTF_8))
        return buildString(16) {
            for (i in 0 until 8) {
                val byte = digest[i].toInt() and 0xFF
                append(HEX[byte ushr 4]).append(HEX[byte and 0x0F])
            }
        }
    }

    /**
     * 解出访问密钥明文；任何一步不合约都返回 null（含算法不认识、Base64 坏了、
     * iv/tag 长度不对、AAD 或 token 不匹配、GCM 校验失败）。
     */
    fun decrypt(envelope: AccessKeyEnvelope, bearerToken: String, instanceId: String): String? {
        if (bearerToken.isEmpty()) return null
        if (!envelope.alg.equals(ALG_AES_128_GCM, ignoreCase = true)) {
            JetDeskLog.w("访问密钥加密算法不认识（${envelope.alg}），按没有密钥处理")
            return null
        }
        val kdf = envelope.kdf?.trim().orEmpty()
        if (kdf.isNotEmpty() && !kdf.equals(KDF_SHA256_BEARER_V1, ignoreCase = true)) {
            JetDeskLog.w("访问密钥 KDF 不认识（$kdf），按没有密钥处理")
            return null
        }

        val iv = base64Decode(envelope.iv)
        val cipherText = base64Decode(envelope.ct)
        val tag = base64Decode(envelope.tag)
        if (iv == null || cipherText == null || tag == null) {
            JetDeskLog.w("访问密钥密文不是合法 Base64，按没有密钥处理")
            return null
        }
        if (iv.size != IV_BYTES || tag.size != TAG_BYTES) {
            JetDeskLog.w("访问密钥 iv/tag 长度不对（iv=${iv.size} tag=${tag.size}）")
            return null
        }

        val keyBytes = sha256(bearerToken.toByteArray(Charsets.UTF_8)).copyOf(KEY_BYTES)
        val payload = ByteArray(cipherText.size + tag.size)
        cipherText.copyInto(payload)
        tag.copyInto(payload, cipherText.size)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(TAG_BITS, iv),
            )
            // AAD 用 instanceId：把密文和实例绑定，贴到别的实例上解不开
            cipher.updateAAD(instanceId.toByteArray(Charsets.UTF_8))
            val plain = cipher.doFinal(payload)
            // 明文只有密钥本身：不做 trim、不做 URL 解码（规范要求逐字节一致）
            String(plain, Charsets.UTF_8).takeIf { it.isNotEmpty() }
        } catch (e: GeneralSecurityException) {
            // 只记结果，不记任何密文/明文
            JetDeskLog.w("访问密钥解密失败（token 或 instanceId 不匹配）")
            null
        } finally {
            keyBytes.fill(0)
        }
    }

    private fun sha256(input: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(input)

    /**
     * 标准 Base64 解码：允许缺省 `=`，允许出现空白（换行）；
     * 顺手接受 URL-safe 的 `-`/`_`（服务端不会这么发，但没必要因此整条失败）。
     */
    internal fun base64Decode(input: String): ByteArray? {
        val cleaned = StringBuilder(input.length)
        for (ch in input) {
            if (ch.isWhitespace()) continue
            cleaned.append(ch)
        }
        if (cleaned.isEmpty()) return null
        val out = ByteArrayOutputStream(cleaned.length * 3 / 4 + 3)
        var buffer = 0
        var bits = 0
        var padding = 0
        for (ch in cleaned) {
            if (ch == '=') {
                padding++
                continue
            }
            // 填充符只能出现在末尾
            if (padding > 0) return null
            val value = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+' -> 62
                '-' -> 62
                '/' -> 63
                '_' -> 63
                else -> return null
            }
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
