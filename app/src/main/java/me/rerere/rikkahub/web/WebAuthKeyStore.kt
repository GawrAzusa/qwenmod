package me.rerere.rikkahub.web

import android.content.Context
import android.util.Log
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val TAG = "WebAuthKeyStore"
private const val KEY_DIR_NAME = "web_auth"
private const val KEY_FILE_NAME = "jwt_signing_key.bin"
private const val GENERATION_FILE_NAME = "token_generation.txt"
private const val SIGNING_KEY_BYTES = 32

/**
 * Web 认证的持久化签名密钥与 token 版本号。
 *
 * - 签名密钥是应用私有目录里的 32 字节随机密钥，不再直接使用访问密码当 HS256 密钥；
 *   实际签名 secret = HMAC-SHA256(signingKey, 当前访问密码)，修改密码后旧 token 自动失效。
 * - token 版本号持久化到私有目录，退出登录时递增即可一次性撤销所有已签发 token。
 * 目录 filesDir/web_auth 不在 Web 文件接口白名单内，不会被 /api/files/path 曝光。
 */
internal class WebAuthKeyStore(context: Context) {
    private val directory = File(context.filesDir, KEY_DIR_NAME)
    private val keyFile = File(directory, KEY_FILE_NAME)
    private val generationFile = File(directory, GENERATION_FILE_NAME)

    @Volatile
    private var cachedSigningKey: ByteArray? = null

    @Volatile
    private var cachedGeneration: Int? = null

    @Synchronized
    fun signingSecretFor(password: String): String {
        val key = cachedSigningKey ?: readOrCreateSigningKey().also { cachedSigningKey = it }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val derived = mac.doFinal(password.toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(derived)
    }

    @Synchronized
    fun currentGeneration(): Int {
        cachedGeneration?.let { return it }
        val loaded = runCatching {
            generationFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
        }.getOrNull()?.coerceAtLeast(0) ?: 0
        cachedGeneration = loaded
        return loaded
    }

    @Synchronized
    fun revokeAllTokens(): Int {
        val next = currentGeneration() + 1
        directory.mkdirs()
        writeAtomically(generationFile, next.toString().toByteArray(Charsets.UTF_8))
        cachedGeneration = next
        Log.i(TAG, "All web access tokens revoked, generation=$next")
        return next
    }

    private fun readOrCreateSigningKey(): ByteArray {
        val existing = runCatching {
            keyFile.takeIf { it.isFile && it.length() == SIGNING_KEY_BYTES.toLong() }?.readBytes()
        }.getOrNull()
        if (existing != null && existing.size == SIGNING_KEY_BYTES) {
            return existing
        }
        val generated = ByteArray(SIGNING_KEY_BYTES).also { SecureRandom().nextBytes(it) }
        directory.mkdirs()
        writeAtomically(keyFile, generated)
        Log.i(TAG, "Generated new web JWT signing key")
        return generated
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            target.writeBytes(bytes)
            temp.delete()
        }
    }
}