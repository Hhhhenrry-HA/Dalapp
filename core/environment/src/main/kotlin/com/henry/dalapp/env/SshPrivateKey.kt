package com.henry.dalapp.env

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import java.io.InputStream

/** Parse with the same library as the SSH session, without contacting the server. */
object SshPrivateKey {
    enum class Status { READY, PUBLIC_KEY, INVALID, TOO_LARGE, NEEDS_PASSPHRASE, CANNOT_UNLOCK }
    private const val MAX_BYTES = 256 * 1024

    /** Caller owns the stream. Never trust a document provider's reported size. */
    fun read(input: InputStream): String? {
        val buffer = ByteArray(MAX_BYTES + 1)
        try {
            var count = 0
            while (count < buffer.size) {
                val n = input.read(buffer, count, buffer.size - count)
                if (n < 0) break
                if (n == 0) throw java.io.IOException()
                count += n
            }
            return if (count > MAX_BYTES) null else normalize(String(buffer, 0, count, Charsets.UTF_8))
        } finally { buffer.fill(0) }
    }

    fun normalize(text: String): String = text.removePrefix("\uFEFF").trim().replace("\r\n", "\n")
        .replace('\r', '\n').let { if (it.isEmpty()) it else "$it\n" }

    fun check(text: String, passphrase: String = ""): Status {
        if (text.length > MAX_BYTES) return Status.TOO_LARGE
        val header = text.lineSequence().first()
        if (header.startsWith("ssh-") || header.startsWith("ecdsa-") || header.startsWith("sk-") ||
            header.endsWith("PUBLIC KEY-----") || header.startsWith("---- BEGIN SSH2 PUBLIC KEY")) return Status.PUBLIC_KEY
        if (text.isBlank() || '\u0000' in text || '\uFFFD' in text) return Status.INVALID
        if (header.startsWith("-----BEGIN ") && !text.trimEnd().endsWith(header.replaceFirst("BEGIN ", "END "))) {
            return Status.INVALID
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        try {
            if (bytes.size > MAX_BYTES) return Status.TOO_LARGE
            val pair = KeyPair.load(JSch(), bytes, null) ?: return Status.INVALID
            try {
                if (!pair.isEncrypted) return Status.READY
                if (passphrase.isEmpty()) return Status.NEEDS_PASSPHRASE
                val secret = passphrase.toByteArray(Charsets.UTF_8)
                return try {
                    if (pair.decrypt(secret)) Status.READY else Status.CANNOT_UNLOCK
                } catch (_: Exception) {
                    Status.CANNOT_UNLOCK
                } finally { secret.fill(0) }
            } finally { pair.dispose() }
        } catch (_: Exception) {
            // Parser exceptions may include input fragments; never expose them to UI or logs.
            return Status.INVALID
        } finally { bytes.fill(0) }
    }
}
