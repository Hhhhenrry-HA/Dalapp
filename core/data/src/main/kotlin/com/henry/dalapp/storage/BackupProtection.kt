package com.henry.dalapp.storage

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** A different password-derived key per archive. Entry names are visible but authenticated.
 * Decrypt one bounded ZIP entry at a time and verify its tag before parsing any bytes. */
internal class BackupProtection(password: String, val salt: ByteArray = ByteArray(SALT_BYTES).also(random::nextBytes)) {
    private val key: SecretKeySpec

    init {
        if (salt.size != SALT_BYTES) throw BackupFormatException("加密备份的文件头已损坏。")
        val spec = PBEKeySpec(password.toCharArray(), salt, 600_000, 256)
        try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try { key = SecretKeySpec(raw, "AES") } finally { raw.fill(0) }
        } finally { spec.clearPassword() }
    }

    private fun cipher(mode: Int, nonce: ByteArray, name: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, nonce))
        updateAAD("$HEADER:$name".encodeToByteArray())
    }

    fun encrypt(name: String, value: ByteArray): ByteArray {
        val nonce = ByteArray(12).also(random::nextBytes)
        val result = ByteArray(value.size + OVERHEAD)
        nonce.copyInto(result)
        cipher(Cipher.ENCRYPT_MODE, nonce, name).doFinal(value, 0, value.size, result, nonce.size)
        return result
    }

    fun decrypt(name: String, value: ByteArray): ByteArray {
        if (value.size < OVERHEAD) throw BackupFormatException("加密备份不完整。")
        return try {
            cipher(Cipher.DECRYPT_MODE, value.copyOf(12), name).doFinal(value, 12, value.size - 12)
        } catch (_: GeneralSecurityException) {
            throw BackupFormatException("备份密码不对，或文件已损坏。")
        }
    }

    companion object {
        const val SALT_BYTES = 16
        const val HEADER = "dalapp-aes-gcm-v1"
        const val OVERHEAD = 12 + 16
        private val random = SecureRandom()
    }
}
