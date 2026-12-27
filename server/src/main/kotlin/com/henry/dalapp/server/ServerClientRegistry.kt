package com.henry.dalapp.server

import com.henry.dalapp.host.ClientRegistry
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.RegisteredClient
import com.henry.dalapp.host.contentDigest
import kotlinx.serialization.encodeToString

/** The single SQLite writer commits a grant before it can be used. On revocation erase the
 * device label, public key and assistant selection, reserving only its id and key digest. */
internal class ServerClientRegistry(
    private val store: ServerStore,
    private val vault: ProviderVault,
    private val home: String,
) : ClientRegistry {
    override fun active() = store.readHistory {
        query("SELECT id,key_hash,record,login_hash FROM client_grants WHERE record IS NOT NULL") { row ->
            val id = row.getString(1)
            val body = vault.open(providerVaultAad("client", home, id), row.getString(3))
            HostWire.json.decodeFromString<RegisteredClient>(body).also {
                check(it.grant.id == id && contentDigest(it.publicKey) == row.getString(2))
                check(it.login?.let { login -> contentDigest(login.publicKey) } == row.getString(4))
            }
        }
    }

    override fun insert(client: RegisteredClient): Boolean {
        vault.checkKeyFile()
        val id = client.grant.id
        val body = vault.seal(providerVaultAad("client", home, id), HostWire.json.encodeToString(client))
        return store.writeHistory {
            if (client.grant.assistants.keys.any { owner ->
                query("SELECT 1 FROM assistants WHERE id=? AND profile IS NOT NULL", owner) { true }.isEmpty()
            }) return@writeHistory false
            update("INSERT INTO client_grants(id,key_hash,record,login_hash) VALUES (?,?,?,?) ON CONFLICT DO NOTHING",
                id, contentDigest(client.publicKey), body, client.login?.let { contentDigest(it.publicKey) }) == 1
        }
    }

    override fun revoke(id: String) = store.writeHistory {
        change("UPDATE client_grants SET record=NULL WHERE id=? AND record IS NOT NULL", id)
    }
}
