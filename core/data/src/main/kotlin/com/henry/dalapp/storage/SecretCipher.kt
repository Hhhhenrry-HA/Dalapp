package com.henry.dalapp.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 基于 Android Keystore (AES-256-GCM) 的敏感凭证透明加密器。
 * 用于保护模型 API Key、SSH 密码/私钥/口令以及 MCP 自定义请求头，杜绝敏感密钥明文落库。
 */
object SecretCipher {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "dalapp_secret_aes_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val PREFIX = "enc:v1:"
    private const val IV_LENGTH = 12
    private const val TAG_BITS = 128

    @Synchronized
    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        check(create) { "Stored credential key is unavailable" }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun encrypt(plainText: String): String {
        if (plainText.isEmpty()) return plainText
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    fun decrypt(stored: String): String {
        if (stored.isEmpty()) return stored
        require(stored.startsWith(PREFIX)) { "Invalid stored credential format" }
        val combined = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
        require(combined.size > IV_LENGTH + TAG_BITS / 8) { "Truncated stored credential" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(TAG_BITS, combined, 0, IV_LENGTH))
        return String(cipher.doFinal(combined, IV_LENGTH, combined.size - IV_LENGTH), Charsets.UTF_8)
    }
}
// An endpoint can itself carry credentials (signed queries, URL user info or fragments).
internal fun String.hasPrivateUrlParts() = any { it == '?' || it == '@' || it == '#' }

internal fun String.storeEndpoint(): String = if (hasPrivateUrlParts() || startsWith("private-url:")) {
    "private-url:" + SecretCipher.encrypt("url:$this")
} else this

internal fun String.readEndpoint(): String {
    if (!startsWith("private-url:")) return this
    val decoded = SecretCipher.decrypt(removePrefix("private-url:"))
    require(decoded.startsWith("url:"))
    return decoded.removePrefix("url:")
}
