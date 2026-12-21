package com.henry.dalapp.server

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class ProviderStorageKeyUnavailable : IllegalStateException("Provider storage key unavailable")

/** Protects database copies, not a process or administrator that can also read the key file. */
internal class ProviderVault private constructor(private val path: Path, private val key: ByteArray) {
    private val random = SecureRandom()

    fun checkKeyFile() = withKeyFailure {
        val disk = readKey(path)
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
        private const val KEY_BYTES = 32
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private val ownerOnly = PosixFilePermissions.fromString("rw-------")

        /** Only before a vault schema exists may a missing key be created; an existing key is never replaced. */
        fun load(root: Path, allowCreate: Boolean): ProviderVault = withKeyFailure {
            val path = root.resolve(KEY_FILE)
            val posix = Files.getFileStore(root).supportsFileAttributeView("posix")
            if (!posix && System.getProperty("os.name") == "Linux") throw ProviderStorageKeyUnavailable()
            if (allowCreate) {
                // The daemon holds the process lock. Only an unpublished staging file may be discarded.
                val stage = root.resolve(".provider-key.pending")
                if (!Files.notExists(stage, NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(stage, NOFOLLOW_LINKS)) throw ProviderStorageKeyUnavailable()
                    Files.delete(stage)
                }
                if (Files.notExists(path, NOFOLLOW_LINKS)) {
                    if (posix) Files.createFile(stage, mode("rw-------")) else Files.createFile(stage)
                    val bytes = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
                    try {
                        FileChannel.open(stage, WRITE, NOFOLLOW_LINKS).use { channel ->
                            val buffer = ByteBuffer.wrap(bytes)
                            while (buffer.hasRemaining()) channel.write(buffer)
                            channel.force(true)
                        }
                        // A hard-link publishes the complete key atomically and fails if the target exists.
                        Files.createLink(path, stage)
                    } finally {
                        bytes.fill(0)
                        Files.deleteIfExists(stage)
                    }
                }
                if (posix) FileChannel.open(root, READ).use { it.force(true) }
            }
            ProviderVault(path, readKey(path))
        }

        private fun readKey(path: Path): ByteArray {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw ProviderStorageKeyUnavailable()
            if (Files.getFileStore(path.parent).supportsFileAttributeView("posix") &&
                Files.getPosixFilePermissions(path, NOFOLLOW_LINKS) != ownerOnly
            ) throw ProviderStorageKeyUnavailable()
            return FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
                if (channel.size() != KEY_BYTES.toLong()) throw ProviderStorageKeyUnavailable()
                ByteArray(KEY_BYTES).also { bytes ->
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw ProviderStorageKeyUnavailable()
                }
            }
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
