package com.henry.dalapp.server

import com.henry.dalapp.env.ClientLoginKey
import com.henry.dalapp.host.ClientIdentity
import com.henry.dalapp.host.FamilyEndpoint
import com.henry.dalapp.host.HostWire
import com.sun.jna.Pointer
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.HexFormat
import kotlinx.serialization.encodeToString

/** The current Windows user's outbound authorization; never a host credential or a wire object. */
class WindowsClientKey internal constructor(
    val endpoint: FamilyEndpoint,
    val clientId: String,
    val label: String,
    val key: KeyPair,
    val confirmed: Boolean,
    val login: ClientLoginKey?,
) {
    override fun toString() = "WindowsClientKey"
}

/** Save the key before joining: a restart or lost reply must not mint a new applicant. */
class WindowsClientKeys internal constructor(private val root: Path) {
    constructor() : this(WindowsEndpoint.dataPath().resolveSibling("client-keys"))

    fun load(): List<WindowsClientKey> = locked {
        val keys = Files.newDirectoryStream(root).use { files ->
            files.filter { RECORD_NAME.matches(it.fileName.toString()) }.map { read(it).value }
        }
        if (keys.map { it.endpoint.serverId }.toSet().size != keys.size) throw invalidRecord()
        keys.sortedBy { it.endpoint.serverId }
    }

    fun create(endpoint: FamilyEndpoint, clientId: String, label: String): WindowsClientKey = locked {
        require(validText(clientId) && validText(label)) { "Invalid client authorization details" }
        val file = recordPath(endpoint.serverId, confirmed = false)
        if (!missing(file) || !missing(recordPath(endpoint.serverId, confirmed = true)))
            throw FileAlreadyExistsException(file.fileName.toString())

        val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val value = WindowsClientKey(endpoint, clientId, label, key, confirmed = false,
            login = endpoint.sshUser?.let { ClientLoginKey.generate() })
        val stage = root.resolve(STAGE)
        val sealed = seal(value)
        val identity = FileChannel.open(stage, CREATE_NEW, WRITE, NOFOLLOW_LINKS, NOSHARE_DELETE).use { channel ->
            val opened = WindowsPaths.attributes(stage).also { it.requireSingleFile() }.fileKey()
            WindowsStorage.restrictFile(stage)
            val data = ByteBuffer.wrap(sealed)
            while (data.hasRemaining()) channel.write(data)
            channel.force(true)
            opened
        }
        change(stage, identity) { WindowsPaths.rename(it, file) }
        value
    }

    /** Call only after a successful authenticated request for this exact authorization. */
    fun confirm(serverId: String, clientId: String): Unit = locked {
        val record = find(serverId)?.takeIf { it.value.clientId == clientId } ?: throw invalidRecord()
        if (!record.value.confirmed) change(record.path, record.identity) {
            WindowsPaths.rename(it, recordPath(serverId, confirmed = true))
        }
    }

    /** Forget only the matching authorization; a stale window cannot delete its replacement. */
    fun remove(serverId: String, clientId: String): Unit = locked {
        val record = find(serverId)?.takeIf { it.value.clientId == clientId } ?: return@locked
        change(record.path, record.identity) { WindowsPaths.unlink(it, record.path) }
    }

    private fun find(serverId: String): OpenedRecord? {
        val pending = recordPath(serverId, confirmed = false)
        val confirmed = recordPath(serverId, confirmed = true)
        if (missing(pending)) return if (missing(confirmed)) null else read(confirmed)
        if (!missing(confirmed)) throw invalidRecord()
        return read(pending)
    }

    // One empty coordination file, not an authorization record. The process monitor avoids JVM
    // overlapping-lock exceptions; the OS lock serializes independent windows and crash cleanup.
    private fun <T> locked(action: () -> T): T = synchronized(monitor) {
        if (missing(root)) WindowsStorage.directory(root)
        WindowsPaths.withDirectory(root) {
            WindowsStorage.directory(root)
            val lock = root.resolve("client.lock")
            FileChannel.open(lock, CREATE, WRITE, NOFOLLOW_LINKS, NOSHARE_DELETE).use { channel ->
                WindowsPaths.attributes(lock).requireSingleFile()
                WindowsStorage.restrictFile(lock)
                if (channel.size() != 0L) throw invalidRecord()
                channel.lock().use {
                    discardStage(root.resolve(STAGE))
                    action()
                }
            }
        }
    }

    private fun discardStage(path: Path) {
        if (!missing(path)) WindowsPaths.change(path) { handle, info ->
            info.requireSingleFile()
            WindowsPaths.unlink(handle, path)
        }
    }

    private class OpenedRecord(val path: Path, val identity: Any, val value: WindowsClientKey)

    private fun read(path: Path): OpenedRecord = WindowsPaths.pin(path) { _, attrs ->
        attrs.requireSingleFile()
        val plain = try { WindowsUserProtection.unprotect(WindowsStorage.readKey(path)) }
            catch (_: ProviderStorageKeyUnavailable) { throw invalidRecord() }
        try {
            val data = ByteBuffer.wrap(plain)
            if (data.int != RECORD_VERSION) throw invalidRecord()
            val endpoint = HostWire.json.decodeFromString<FamilyEndpoint>(data.field().decodeToString(throwOnInvalidSequence = true))
            val clientId = data.field().decodeToString(throwOnInvalidSequence = true)
            val label = data.field().decodeToString(throwOnInvalidSequence = true)
            val publicKey = ClientIdentity.decode(data.field().decodeToString(throwOnInvalidSequence = true)) ?: throw invalidRecord()
            val privateBytes = data.field()
            val privateKey = try { KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privateBytes)) }
                finally { privateBytes.fill(0) }
            val login = endpoint.sshUser?.let {
                val bytes = data.field()
                try { ClientLoginKey.restore(bytes) } finally { bytes.fill(0) }
            }
            val confirmed = path.fileName.toString().endsWith(CONFIRMED)
            if (data.hasRemaining() || !validText(clientId) || !validText(label) ||
                path.fileName.toString() != recordPath(endpoint.serverId, confirmed).fileName.toString()) throw invalidRecord()
            // Reject a mismatched public/private key even if the record can be unsealed.
            val signature = Signature.getInstance("SHA256withECDSA")
            signature.initSign(privateKey)
            signature.update(KEY_CHECK)
            val signed = signature.sign()
            signature.initVerify(publicKey)
            signature.update(KEY_CHECK)
            if (!signature.verify(signed)) throw invalidRecord()
            OpenedRecord(path, attrs.fileKey(), WindowsClientKey(endpoint, clientId, label, KeyPair(publicKey, privateKey), confirmed, login))
        } catch (_: Exception) {
            // Serialization/provider diagnostics are not part of the client API; do not echo the record.
            throw invalidRecord()
        } finally { plain.fill(0) }
    }

    private fun seal(value: WindowsClientKey): ByteArray {
        val plain = ByteBuffer.allocate(MAX_PLAIN)
        val privateBytes = value.key.private.encoded
        try {
            plain.putInt(RECORD_VERSION)
            plain.field(HostWire.json.encodeToString(value.endpoint).encodeToByteArray())
            plain.field(value.clientId.encodeToByteArray(throwOnInvalidSequence = true))
            plain.field(value.label.encodeToByteArray(throwOnInvalidSequence = true))
            plain.field(ClientIdentity.encode(value.key.public).encodeToByteArray())
            plain.field(privateBytes)
            value.login?.encodeForStorage()?.let { bytes ->
                try { plain.field(bytes) } finally { bytes.fill(0) }
            }
            val used = plain.array().copyOf(plain.position())
            return try { WindowsUserProtection.protect(used) } finally { used.fill(0) }
        } finally {
            privateBytes.fill(0)
            plain.array().fill(0)
        }
    }

    private fun change(path: Path, identity: Any, action: (Pointer) -> Unit) =
        WindowsPaths.change(path) { handle, attrs ->
            attrs.requireSingleFile()
            if (attrs.fileKey() != identity) throw invalidRecord()
            action(handle)
        }

    private fun recordPath(serverId: String, confirmed: Boolean): Path {
        val digest = MessageDigest.getInstance("SHA-256").digest(serverId.encodeToByteArray(throwOnInvalidSequence = true))
        return root.resolve(HexFormat.of().formatHex(digest) + if (confirmed) CONFIRMED else PENDING)
    }

    private companion object {
        val monitor = Any()
        const val PENDING = ".pending"
        const val CONFIRMED = ".confirmed"
        const val STAGE = ".client.part"
        val RECORD_NAME = Regex("[a-f0-9]{64}(?:${Regex.escape(PENDING)}|${Regex.escape(CONFIRMED)})", RegexOption.IGNORE_CASE)
        const val RECORD_VERSION = 1
        const val MAX_PLAIN = 8 * 1024
        val KEY_CHECK = "Dalapp Windows client key check".encodeToByteArray()

        fun missing(path: Path) = Files.notExists(path, NOFOLLOW_LINKS)
        fun validText(value: String) = value.length in 1..128 && value.isNotBlank() && value.none { it.isISOControl() }
        fun invalidRecord() = IOException("Invalid Windows client authorization record")

        fun ByteBuffer.field(): ByteArray {
            val size = int
            if (size !in 1..remaining()) throw invalidRecord()
            return ByteArray(size).also { get(it) }
        }

        fun ByteBuffer.field(bytes: ByteArray) {
            if (bytes.isEmpty() || bytes.size > remaining() - Int.SIZE_BYTES) throw invalidRecord()
            putInt(bytes.size)
            put(bytes)
        }
    }
}
