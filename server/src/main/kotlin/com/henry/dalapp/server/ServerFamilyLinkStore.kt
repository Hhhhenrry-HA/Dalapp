package com.henry.dalapp.server

import com.henry.dalapp.agent.MAX_DELEGATION_DETAIL
import com.henry.dalapp.host.FamilyLink
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostWire
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Issuer side. The private halves were generated here and never leave this host. */
@Serializable
internal data class StoredFamilyLink(
    val link: FamilyLink,
    /** PKCS#8, Base64. Signs every request to the target. */
    val privateKey: String,
    val publicKey: String,
    /** OpenSSH private encoding, Base64. Only for an SSH route. */
    val loginKey: String? = null,
) {
    override fun toString() = "StoredFamilyLink(${link.id})"
}

/** A handoff to a linked host whose result has not been recorded on the issuer's receipt yet. */
internal data class RemoteHandoff(val owner: String, val id: String, val link: String, val target: String, val state: HostRun)

/**
 * Sealed link records and outstanding remote handoffs. A result is recorded on the receipt in the
 * same transaction that deletes its outstanding row, so it is returned at most once. Removing a
 * link records every outstanding handoff as interrupted; nothing is sent again.
 */
internal class ServerFamilyLinkStore(
    private val store: ServerStore,
    private val vault: ProviderVault,
    private val home: String,
) {
    private fun aad(id: String) = providerVaultAad("familyLink", home, id)

    fun links(): List<StoredFamilyLink> = store.readHistory {
        query("SELECT id,record FROM family_links ORDER BY id") { row ->
            val id = row.getString(1)
            HostWire.json.decodeFromString<StoredFamilyLink>(vault.open(aad(id), row.getString(2))).also {
                check(it.link.id == id)
            }
        }
    }

    /** False if a different record already uses this id. */
    fun insert(record: StoredFamilyLink): Boolean {
        vault.checkKeyFile()
        val id = record.link.id
        val sealed = vault.seal(aad(id), HostWire.json.encodeToString(record))
        return store.writeHistory {
            update("INSERT INTO family_links(id,record) VALUES (?,?) ON CONFLICT DO NOTHING", id, sealed) == 1
        }
    }

    fun remove(id: String, detail: String): Boolean = store.writeHistory {
        val outstanding = query("SELECT owner,id FROM remote_handoffs WHERE link=?", id) { it.getString(1) to it.getString(2) }
        for ((owner, run) in outstanding) settle(owner, run, HostRun(run, ServerEngine.INTERRUPTED, detail))
        update("DELETE FROM family_links WHERE id=?", id) == 1
    }

    /** The receipt was committed first; without this row the handoff reads as interrupted. */
    fun queue(owner: String, id: String, link: String, target: String) = store.writeHistory {
        change("""INSERT INTO remote_handoffs(owner,id,link,target,state)
            SELECT ?,?,id,?,? FROM family_links WHERE id=?""", owner, id, target,
            HostWire.json.encodeToString(HostRun(id, QUEUED)), link)
    }

    /** False once the link was removed, the handoff settled, or the issuing assistant deleted. */
    fun queued(owner: String, id: String): Boolean = store.readHistory {
        query("SELECT 1 FROM remote_handoffs WHERE owner=? AND id=?", owner, id) { true }.isNotEmpty()
    }

    fun outstanding(): List<RemoteHandoff> = store.readHistory {
        query("SELECT owner,id,link,target,state FROM remote_handoffs ORDER BY link,owner,id") { row ->
            RemoteHandoff(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                HostWire.json.decodeFromString(row.getString(5)))
        }
    }

    /** Record the target's report. A terminal report moves to the receipt; a missing row is ignored. */
    fun report(owner: String, id: String, run: HostRun) = store.writeHistory {
        if (query("SELECT 1 FROM remote_handoffs WHERE owner=? AND id=?", owner, id) { true }.isEmpty()) return@writeHistory
        val state = HostRun(id, run.status, run.detail.take(MAX_DELEGATION_DETAIL))
        if (state.status in TERMINAL) settle(owner, id, state)
        else update("UPDATE remote_handoffs SET state=? WHERE owner=? AND id=?", HostWire.json.encodeToString(state), owner, id)
    }

    private fun java.sql.Connection.settle(owner: String, id: String, run: HostRun) {
        val open = query("SELECT 1 FROM messages WHERE owner=? AND handoff=? AND journal='' AND returned IS NULL", owner, id) { true }
        if (open.isNotEmpty()) with(store) { returnHandoff(owner, run) }
        update("DELETE FROM remote_handoffs WHERE owner=? AND id=?", owner, id)
    }

    companion object {
        const val QUEUED = "QUEUED"
        val TERMINAL = setOf(ServerEngine.SUCCEEDED, ServerEngine.FAILED, ServerEngine.STOPPED, ServerEngine.INTERRUPTED)
    }
}
