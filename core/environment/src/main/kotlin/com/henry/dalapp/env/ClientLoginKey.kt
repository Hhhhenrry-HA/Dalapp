package com.henry.dalapp.env

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil
import java.security.SecureRandom
import java.util.Base64

/** One SSH login for one usage grant. The client alone seals the private encoding. Use the
 * lightweight Ed25519 API: Android providers need not implement the JDK's EdECPublicKey. */
class ClientLoginKey private constructor(private val key: Ed25519PrivateKeyParameters) {
    val publicKey: String = Base64.getEncoder().encodeToString(OpenSSHPublicKeyUtil.encodePublicKey(key.generatePublicKey()))

    fun encodeForStorage(): ByteArray {
        val blob = OpenSSHPrivateKeyUtil.encodePrivateKey(key)
        try {
            val text = Base64.getMimeEncoder(70, byteArrayOf(10)).encode(blob)
            return try {
                ByteArray(begin.size + text.size + end.size).also {
                    begin.copyInto(it)
                    text.copyInto(it, begin.size)
                    end.copyInto(it, begin.size + text.size)
                }
            } finally { text.fill(0) }
        } finally { blob.fill(0) }
    }

    // This proof is over the enrollment message, not a signature over an SSH session.
    fun signApplication(data: ByteArray): String = Ed25519Signer().run {
        init(true, key)
        update(data, 0, data.size)
        Base64.getEncoder().encodeToString(generateSignature())
    }

    companion object {
        private val begin = "-----BEGIN OPENSSH PRIVATE KEY-----\n".encodeToByteArray()
        private val end = "\n-----END OPENSSH PRIVATE KEY-----\n".encodeToByteArray()
        private val format = "\u0000\u0000\u0000\u000bssh-ed25519\u0000\u0000\u0000 ".encodeToByteArray()

        /** Canonical RFC 8709 public blob only, never a line of authorized_keys options or comments. */
        fun validPublicKey(text: String): Boolean {
            if (text.length != 68) return false
            val blob = try { Base64.getDecoder().decode(text) } catch (_: IllegalArgumentException) { return false }
            return blob.size == format.size + 32 && blob.copyOf(format.size).contentEquals(format) &&
                Base64.getEncoder().encodeToString(blob) == text
        }

        fun verifyApplication(publicKey: String, data: ByteArray, proof: String): Boolean {
            if (!validPublicKey(publicKey) || proof.length != 88) return false
            return try {
                val signed = Base64.getDecoder().decode(proof)
                if (signed.size != 64 || Base64.getEncoder().encodeToString(signed) != proof) return false
                val key = Ed25519PublicKeyParameters(Base64.getDecoder().decode(publicKey), format.size)
                Ed25519Signer().run {
                    init(false, key)
                    update(data, 0, data.size)
                    verifySignature(signed)
                }
            } catch (_: IllegalArgumentException) { false }
        }

        fun generate() = ClientLoginKey(Ed25519PrivateKeyParameters(SecureRandom()))

        fun restore(bytes: ByteArray): ClientLoginKey {
            require(bytes.size in (begin.size + end.size + 1)..2048)
            require(begin.indices.all { bytes[it] == begin[it] } && end.indices.all { bytes[bytes.size - end.size + it] == end[it] })
            val text = bytes.copyOfRange(begin.size, bytes.size - end.size)
            val blob = try { Base64.getMimeDecoder().decode(text) } finally { text.fill(0) }
            return try {
                val privateKey = OpenSSHPrivateKeyUtil.parsePrivateKeyBlob(blob)
                require(privateKey is Ed25519PrivateKeyParameters)
                ClientLoginKey(privateKey)
            } finally { blob.fill(0) }
        }
    }
}
