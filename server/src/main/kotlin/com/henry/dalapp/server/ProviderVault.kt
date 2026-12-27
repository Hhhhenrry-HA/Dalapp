package com.henry.dalapp.server

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class ProviderStorageKeyUnavailable : IllegalStateException("Provider storage key unavailable")

/** Called under the daemon lock. Reads must not generate, replace or repair a key. */
internal interface ProviderKeyFile {
    fun createIfMissing()
    fun read(): ByteArray
}

/** Protects database copies, not a process or administrator that can also read the key file. */
internal class ProviderVault private constructor(private val file: ProviderKeyFile, private val key: ByteArray) {
    private val random = SecureRandom()

    fun checkKeyFile() = withKeyFailure {
        val disk = file.read()
        try {
            if (!MessageDigest.isEqual(key, disk)) throw ProviderStorageKeyUnavailable()
        } finally {
            disk.fill(0)
        }
    }

    fun seal(aad: ByteArray, plaintext: String): String {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val bytes = plaintext.encodeToByteArray()
        return try {
            ENCODING + Base64.getEncoder().encodeToString(nonce + cipher(Cipher.ENCRYPT_MODE, nonce, aad).doFinal(bytes))
        } finally {
            bytes.fill(0)
        }
    }

    fun open(aad: ByteArray, envelope: String): String = withKeyFailure {
        if (!envelope.startsWith(ENCODING)) throw ProviderStorageKeyUnavailable()
        val record = Base64.getDecoder().decode(envelope.substring(ENCODING.length))
        if (record.size < NONCE_BYTES + TAG_BITS / 8) throw ProviderStorageKeyUnavailable()
        val bytes = cipher(Cipher.DECRYPT_MODE, record.copyOf(NONCE_BYTES), aad)
            .doFinal(record, NONCE_BYTES, record.size - NONCE_BYTES)
        try { bytes.decodeToString(throwOnInvalidSequence = true) } finally { bytes.fill(0) }
    }

    private fun cipher(operation: Int, nonce: ByteArray, aad: ByteArray): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(operation, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        updateAAD(aad)
    }

    companion object {
        internal const val KEY_FILE = "provider.key"
        private const val ENCODING = "gcm1:"
        internal const val KEY_BYTES = 32
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        /** Only before a vault schema exists may a missing key be created; an existing key is never replaced. */
        fun load(root: Path, allowCreate: Boolean): ProviderVault = withKeyFailure {
            val file = serverPlatform.providerKey(root.resolve(KEY_FILE))
            if (allowCreate) file.createIfMissing()
            ProviderVault(file, file.read())
        }

        private inline fun <T> withKeyFailure(block: () -> T): T = try {
            block()
        } catch (_: java.io.IOException) {
            throw ProviderStorageKeyUnavailable()
        } catch (_: GeneralSecurityException) {
            throw ProviderStorageKeyUnavailable()
        } catch (_: IllegalArgumentException) {
            throw ProviderStorageKeyUnavailable()
        }
    }
}

/** Length-prefixed fields prevent collisions; the verifier and data rows have separate domains. */
internal fun providerVaultAad(domain: String, server: String, id: String = "", revision: Long = 0): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { output ->
        for (field in listOf("dalapp-provider-v1", domain, server, id)) {
            val encoded = field.encodeToByteArray()
            output.writeInt(encoded.size)
            output.write(encoded)
        }
        output.writeLong(revision)
    }
    return bytes.toByteArray()
}
