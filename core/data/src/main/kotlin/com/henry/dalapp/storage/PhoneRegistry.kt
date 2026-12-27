package com.henry.dalapp.storage

import com.henry.dalapp.host.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** A registration lives on this installation, not in a conversation or a portable backup. The
 * installation-local assistant root prevents deleting a friend then importing the same public id
 * from silently authorizing a different resident. No private key, invitation or chat is stored. */
@Serializable
internal data class PhoneRegistrations(
    val home: String,
    val clients: List<RegisteredClient> = emptyList(),
    val residents: Map<String, Map<String, String>> = emptyMap(),
    val retired: Map<String, String> = emptyMap(),
)

internal class PhoneRegistry(private var state: PhoneRegistrations, private val save: (PhoneRegistrations) -> Unit) : ClientRegistry {
    val home get() = state.home
    private var reviewing = emptyMap<String, String>()

    override fun active() = state.clients
    fun bindings(id: String): Map<String, String> = state.residents.getValue(id)

    /** The caller serializes local management and the following insert under one admission gate. */
    fun manage(directory: ClientDirectory, request: HostRequest, residents: Map<String, String>): ClientDirectoryView {
        require(request.clientGrant?.assistants?.values?.none { it.files } != false)
        reviewing = residents
        try {
            val result = directory.manage(request) { residents.keys }
            check(result.ok) { result.error }
            return checkNotNull(result.clientDirectory)
        } finally { reviewing = emptyMap() }
    }

    override fun insert(client: RegisteredClient): Boolean {
        val id = client.grant.id
        if (id in state.retired || contentDigest(client.publicKey) in state.retired.values ||
            state.clients.any { it.grant.id == id || it.publicKey == client.publicKey }) return false
        val homes = client.grant.assistants.keys.associateWith { reviewing.getValue(it) }
        state = state.copy(clients = state.clients + client, residents = state.residents + (id to homes)).also(save)
        return true
    }

    override fun revoke(id: String) {
        val client = state.clients.single { it.grant.id == id }
        state = state.copy(clients = state.clients - client, residents = state.residents - id,
            retired = state.retired + (id to contentDigest(client.publicKey))).also(save)
    }

    companion object {
        /** Atomic replacement must report failure before an in-memory grant becomes effective. */
        @Synchronized fun open(directory: File, seal: (String) -> String = SecretCipher::encrypt,
                 unseal: (String) -> String = SecretCipher::decrypt): PhoneRegistry {
            val file = File(directory, "phone-family")
            val staging = File(directory, "phone-family.new")
            fun write(value: PhoneRegistrations) {
                val encrypted = seal(HostWire.json.encodeToString(value)).encodeToByteArray()
                FileOutputStream(staging).use { output -> output.write(encrypted); output.fd.sync() }
                Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            val saved = if (Files.notExists(file.toPath())) PhoneRegistrations(UUID.randomUUID().toString()).also(::write)
                else HostWire.json.decodeFromString<PhoneRegistrations>(unseal(file.readText()))
            check(UUID.fromString(saved.home).toString() == saved.home)
            check(saved.residents.keys == saved.clients.map { it.grant.id }.toSet())
            for ((grant, key) in saved.clients) {
                check(grant.id !in saved.retired && contentDigest(key) !in saved.retired.values)
                check(saved.residents.getValue(grant.id).keys == grant.assistants.keys && grant.assistants.values.none { it.files })
            }
            return PhoneRegistry(saved, ::write)
        }
    }
}
