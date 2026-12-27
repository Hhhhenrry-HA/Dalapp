package com.henry.dalapp.storage

import com.henry.dalapp.env.ClientLoginKey
import com.henry.dalapp.host.ClientIdentity
import com.henry.dalapp.host.FamilyEndpoint
import com.henry.dalapp.host.HostWire
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** One independent-use authorization, kept only on this Android installation. */
internal class FamilyKey(
    val endpoint: FamilyEndpoint,
    val clientId: String,
    val label: String,
    val key: KeyPair,
    val login: ClientLoginKey?,
    val confirmed: Boolean,
) {
    override fun toString() = "FamilyKey"
}

/** Local credentials for the Android independent-use client. */
internal class FamilyKeys(
    private val directory: File,
    private val seal: (String) -> String = SecretCipher::encrypt,
    private val unseal: (String) -> String = SecretCipher::decrypt,
) {
    fun load(): List<FamilyKey> = locked { readState().keys.sortedBy { it.endpoint.serverId } }

    fun create(endpoint: FamilyEndpoint, clientId: String, label: String): FamilyKey = locked {
        require(validText(clientId) && validText(label)) { "Invalid family authorization details" }
        val state = readState()
        if (state.keys.any { it.endpoint.serverId == endpoint.serverId || it.clientId == clientId }) {
            throw java.nio.file.FileAlreadyExistsException(endpoint.serverId)
        }
        val key = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val value = FamilyKey(endpoint, clientId, label, key,
            endpoint.sshUser?.let { ClientLoginKey.generate() }, confirmed = false)
        writeState(State(state.keys + value))
        value
    }

    /** Confirm only the exact pending authorization; confirmation never changes its key. */
    fun confirm(serverId: String, clientId: String): Unit = locked {
        val state = readState()
        val current = state.keys.singleOrNull { it.endpoint.serverId == serverId }
            ?: throw invalidRecord()
        if (current.clientId != clientId) throw invalidRecord()
        if (!current.confirmed) {
            writeState(State(state.keys.map {
                if (it.endpoint.serverId == serverId) it.copy(confirmed = true) else it
            }))
        }
    }

    /** Remove only the matching authorization; a stale client cannot remove its replacement. */
    fun remove(serverId: String, clientId: String): Unit = locked {
        val state = readState()
        val current = state.keys.singleOrNull { it.endpoint.serverId == serverId }
            ?: return@locked
        if (current.clientId == clientId) writeState(State(state.keys - current))
    }

    private fun <T> locked(action: () -> T): T = synchronized(monitor) {
        if (!directory.exists() && !directory.mkdirs()) throw IOException("Cannot create family key directory")
        if (!directory.isDirectory) throw invalidRecord()
        action()
    }

    private fun readState(): State {
        if (Files.notExists(record.toPath(), NOFOLLOW_LINKS)) return State(emptyList())
        if (!Files.isRegularFile(record.toPath(), NOFOLLOW_LINKS)) throw invalidRecord()
        val text = try { unseal(record.readText(Charsets.UTF_8)) } catch (_: Exception) { throw invalidRecord() }
        return try {
            val saved = HostWire.json.decodeFromString<StoredState>(text)
            require(saved.version == VERSION)
            require(saved.keys.map { it.endpoint.serverId }.toSet().size == saved.keys.size)
            require(saved.keys.map { it.clientId }.toSet().size == saved.keys.size)
            State(saved.keys.map(::restore))
        } catch (_: Exception) {
            throw invalidRecord()
        }
    }

    private fun restore(value: StoredKey): FamilyKey {
        require(validText(value.clientId) && validText(value.label))
        val publicKey = ClientIdentity.decode(value.publicKey) ?: error("bad public key")
        val privateBytes = Base64.getDecoder().decode(value.privateKey)
        val privateKey = try {
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privateBytes))
        } finally { privateBytes.fill(0) }
        val proof = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(KEY_CHECK)
            sign()
        }
        require(Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(KEY_CHECK)
            verify(proof)
        })
        val loginBytes = value.login?.let { Base64.getDecoder().decode(it) }
        val login = loginBytes?.let { try { ClientLoginKey.restore(it) } finally { it.fill(0) } }
        require((value.endpoint.sshUser == null) == (login == null))
        return FamilyKey(value.endpoint, value.clientId, value.label,
            KeyPair(publicKey, privateKey), login, value.confirmed)
    }

    private fun writeState(state: State) {
        val json = HostWire.json.encodeToString(StoredState(VERSION, state.keys.map(::store)))
        val encrypted = seal(json)
        val staging = File(directory, STAGING)
        try {
            staging.outputStream().use { it.write(encrypted.toByteArray(Charsets.UTF_8)); it.fd.sync() }
            Files.move(staging.toPath(), record.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { if (staging.exists()) staging.delete() }
    }

    private fun store(value: FamilyKey): StoredKey {
        val privateBytes = value.key.private.encoded
        val loginBytes = value.login?.encodeForStorage()
        return try {
            StoredKey(value.endpoint, value.clientId, value.label,
                ClientIdentity.encode(value.key.public), Base64.getEncoder().encodeToString(privateBytes),
                loginBytes?.let(Base64.getEncoder()::encodeToString), value.confirmed)
        } finally {
            privateBytes.fill(0)
            loginBytes?.fill(0)
        }
    }

    private data class State(val keys: List<FamilyKey>)

    @Serializable
    private data class StoredState(val version: Int, val keys: List<StoredKey>)

    @Serializable
    private data class StoredKey(
        val endpoint: FamilyEndpoint,
        val clientId: String,
        val label: String,
        val publicKey: String,
        val privateKey: String,
        val login: String? = null,
        val confirmed: Boolean,
    )

    private val record get() = File(directory, RECORD)

    private companion object {
        const val VERSION = 1
        const val RECORD = "family-keys"
        const val STAGING = "family-keys.new"
        val monitor = Any()
        val KEY_CHECK = "Dalapp Android family key check".encodeToByteArray()

        fun validText(value: String) = value.length in 1..128 && value.isNotBlank() &&
            value.none { it.isISOControl() }
        fun invalidRecord() = IOException("Invalid family authorization record")
    }

    private fun FamilyKey.copy(confirmed: Boolean) = FamilyKey(endpoint, clientId, label, key, login, confirmed)
}
