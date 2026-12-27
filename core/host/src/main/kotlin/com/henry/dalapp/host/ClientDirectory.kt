package com.henry.dalapp.host

import kotlinx.serialization.Serializable
import java.security.PublicKey
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS

/** Only confirmed identities need to survive a restart. A fresh invitation means a fresh key;
 * a revoked key's digest remains reserved even after the user-facing entry has gone. */
@Serializable
data class RegisteredClient(val grant: ClientGrant, val publicKey: String, val login: VpsLogin? = null)

interface ClientRegistry {
    fun active(): List<RegisteredClient>
    /** Must commit the key and the exact reviewed scope together. False for a retired key. */
    fun insert(client: RegisteredClient): Boolean
    fun revoke(id: String)
}

/** Optional host-owned projection of *committed* application grants. Missing policy never
 * authorizes a login. A projection failure must not roll back durable revocation. */
interface VpsLogins {
    val access: VpsAccess
    fun publish(home: String, logins: Map<String, VpsLogin>)
}

/** One directory per home. The management entry point is never dispatched by a client signature.
 * This monitor orders approval/revocation with admission, not with an entire chat or long poll. */
class ClientDirectory(
    private val home: String,
    private val registry: ClientRegistry,
    private val logins: VpsLogins? = null,
    private val clock: () -> Long = System::nanoTime,
) {
    private data class Pending(val invitation: ClientInvitation, val started: Long, val claim: ClientApplicant? = null,
        val key: String? = null, val login: VpsLogin? = null)
    private data class Entry(val grant: ClientGrant, val key: PublicKey, val login: VpsLogin?,
        val challenges: MutableMap<String, Long> = linkedMapOf())
    private var pending: Pending? = null
    private val entries = mutableMapOf<String, Entry>()

    init {
        for ((grant, key, login) in registry.active()) {
            check(grant.fingerprint == ClientIdentity.fingerprint(home, grant.id, key, login))
            // The registry may retain objects in memory. A grant is a lease of this directory
            // instance only, never reusable across a host restart.
            val restored = grant.copy(assistants = grant.assistants.toMap())
            check(grant.assistants.values.all { it.validFor(login != null) })
            check(entries.put(grant.id, Entry(restored, checkNotNull(ClientIdentity.decode(key)), login)) == null)
        }
        publish()
    }

    private fun publish() {
        logins?.publish(home, entries.mapNotNull { (id, entry) -> entry.login?.let { id to it } }.toMap())
    }

    private fun Entry.available() = login == null || logins?.access == VpsAccess.READY

    /** Owner unpair invalidates even unclaimed invitations and all outstanding challenges. */
    @Synchronized fun retire() {
        pending = null
        for (id in entries.keys.toList()) {
            registry.revoke(id)
            entries.remove(id)
        }
        publish()
    }

    private fun failed(error: String) = HostReply(false, error)
    private fun current(): Pending? {
        if (pending?.let { clock() - it.started >= SECONDS.toNanos(ClientInvitation.LIFETIME_SECONDS.toLong()) } == true) pending = null
        return pending
    }

    private fun view(): HostReply {
        val offer = current()
        return HostReply(true, serverId = home, clientDirectory = ClientDirectoryView(
            entries.values.map { it.grant }.sortedBy { it.id }, offer?.invitation?.takeIf { offer.claim == null }, offer?.claim,
            if (offer == null) 0 else (ClientInvitation.LIFETIME_SECONDS - SECONDS.convert(clock() - offer.started,
                java.util.concurrent.TimeUnit.NANOSECONDS)).toInt().coerceIn(0, ClientInvitation.LIFETIME_SECONDS),
            vpsAccess = logins?.access, vpsBinding = offer?.invitation?.vpsBinding))
    }

    /** Caller verified the unique management pairing. Confirm echoes the exact applicant reviewed. */
    @Synchronized fun manage(request: HostRequest, assistants: () -> Set<String>): HostReply {
        if (request.serverId != home || request.proof != null) return failed("AUTH")
        if (request.action in ClientActions.vpsManagement && logins?.access != VpsAccess.READY) return failed("UNSUPPORTED")
        when (request.action) {
            ClientActions.DIRECTORY -> if (logins?.access != VpsAccess.READY) publish()
            ClientActions.INVITE, ClientActions.VPS_INVITE -> {
                if (entries.size >= MAX_CLIENTS) return failed("CLIENT_LIMIT")
                val binding = if (request.action == ClientActions.VPS_INVITE) {
                    if (!validBinding(request.itemId)) return failed("INVALID")
                    request.itemId
                } else null
                pending = Pending(ClientInvitation(random(), random(), binding), clock())
            }
            ClientActions.VPS_APPLY -> {
                val claim = try { VpsApplication.parse(request.text) } catch (_: IllegalArgumentException) { return failed("INVALID") }
                val result = accept(claim.request)
                if (!result.ok) return result
            }
            ClientActions.CANCEL -> {
                if (current()?.invitation?.id != request.itemId) return failed("STALE")
                pending = null
            }
            ClientActions.CONFIRM -> {
                val grant = request.clientGrant ?: return failed("INVALID")
                if (grant.delegation) return failed("FORBIDDEN")
                val existing = entries[grant.id]
                if (existing != null) return if (existing.grant == grant && request.itemId == existing.login?.endpoint.orEmpty()) view() else failed("STALE")
                val offer = current() ?: return failed("STALE")
                if (request.itemId != offer.login?.endpoint.orEmpty()) return failed("STALE")
                if (offer.login != null && logins?.access != VpsAccess.READY ||
                    grant.assistants.values.any { !it.validFor(offer.login != null) }) return failed("FORBIDDEN")
                if (offer.claim != ClientApplicant(grant.id, grant.name, grant.fingerprint)) return failed("STALE")
                if (grant.assistants.isEmpty() || !assistants().containsAll(grant.assistants.keys)) return failed("STALE")
                val key = checkNotNull(offer.key)
                val entry = Entry(grant.copy(assistants = grant.assistants.toMap()), checkNotNull(ClientIdentity.decode(key)), offer.login)
                if (entry.login != null && entries.values.any { it.login?.publicKey == entry.login.publicKey }) return failed("STALE")
                if (!registry.insert(RegisteredClient(entry.grant, key, entry.login))) return failed("STALE")
                entries[grant.id] = entry
                pending = null
                if (entry.login != null) publish()
            }
            ClientActions.REVOKE -> {
                val id = request.itemId
                val entry = entries[id] ?: return failed("NOT_FOUND")
                registry.revoke(id)
                entries.remove(id)
                if (entry.login != null) publish()
            }
            FamilyLinkActions.GRANT -> {
                val result = grantLink(request, assistants)
                if (!result.ok) return result
            }
            else -> return failed("AUTH")
        }
        return view()
    }

    /**
     * The managing phone relays the issuer host's public keys over its own pairing, so no invitation
     * is needed. The grant names only target assistants, carries no conversation rights, and binds
     * the fingerprint to this home, the key and (for SSH) the login. A retry with the same grant is
     * accepted; any other change needs a new link.
     */
    private fun grantLink(request: HostRequest, assistants: () -> Set<String>): HostReply {
        val grant = request.clientGrant ?: return failed("INVALID")
        val login = request.clientLogin
        if (!grant.delegation || !canonicalUuid.matches(grant.id) || !validClientName(grant.name)) return failed("INVALID")
        val key = ClientIdentity.decode(request.text) ?: return failed("INVALID")
        if (login != null && (!validBinding(login.endpoint) || !com.henry.dalapp.env.ClientLoginKey.validPublicKey(login.publicKey))) {
            return failed("INVALID")
        }
        if (grant.fingerprint != ClientIdentity.fingerprint(home, grant.id, request.text, login)) return failed("INVALID")
        entries[grant.id]?.let { existing ->
            return if (existing.grant == grant && existing.login == login) HostReply(true) else failed("STALE")
        }
        if (login != null && logins?.access != VpsAccess.READY) return failed("FORBIDDEN")
        if (entries.size >= MAX_CLIENTS) return failed("CLIENT_LIMIT")
        if (grant.assistants.isEmpty() || grant.assistants.values.any { it != ClientRights() }) return failed("INVALID")
        if (!assistants().containsAll(grant.assistants.keys)) return failed("STALE")
        if (login != null && entries.values.any { it.login?.publicKey == login.publicKey }) return failed("STALE")
        val entry = Entry(grant.copy(assistants = grant.assistants.toMap()), key, login)
        if (!registry.insert(RegisteredClient(entry.grant, request.text, login))) return failed("STALE")
        entries[grant.id] = entry
        if (login != null) publish()
        return HostReply(true)
    }

    /** A successful claim reveals no grant, assistant or configuration. Recovery after manager
     * confirmation uses a new signed list request, not a second enrollment. */
    @Synchronized fun join(request: HostRequest): HostReply =
        if (request.clientLogin == null) accept(request) else failed("AUTH")

    private fun accept(request: HostRequest): HostReply {
        val proof = request.proof ?: return failed("AUTH")
        val offer = current() ?: return failed("AUTH")
        val login = request.clientLogin
        if (request != HostRequest(ClientActions.JOIN, home, name = request.name, text = request.text, proof = proof, clientLogin = login) ||
            proof.id != offer.invitation.id || proof.challenge != offer.invitation.secret ||
            login?.endpoint != offer.invitation.vpsBinding || !validClientName(request.name)) return failed("AUTH")
        val key = ClientIdentity.decode(request.text) ?: return failed("AUTH")
        val claim = ClientApplicant(proof.id, request.name, ClientIdentity.fingerprint(home, proof.id, request.text, login))
        if (offer.claim != null && offer.claim != claim || !ClientIdentity.verify(request, key)) return failed("AUTH")
        pending = offer.copy(claim = claim, key = request.text, login = login)
        return HostReply(true, serverId = home)
    }

    @Synchronized fun challenge(request: HostRequest, viaSsh: Boolean = false): HostReply {
        if (request != HostRequest(ClientActions.CHALLENGE, home, itemId = request.itemId)) return failed("AUTH")
        val entry = entries[request.itemId] ?: return failed("AUTH")
        if (viaSsh != (entry.login != null)) return failed("AUTH")
        if (!entry.available()) return failed("LOGIN_UNCONFIRMED")
        val now = clock()
        entry.challenges.entries.removeAll { now - it.value >= CHALLENGE_LIFETIME }
        if (entry.challenges.size >= 32) return failed("BUSY")
        val nonce = random()
        entry.challenges[nonce] = now
        return HostReply(true, serverId = home, clientChallenge = nonce)
    }

    fun authenticate(request: HostRequest, viaSsh: Boolean = false): ClientGrant? {
        val proof = request.proof ?: return null
        if (request.serverId != home || request.token.isNotEmpty()) return null
        val entry = synchronized(this) {
            val found = entries[proof.id] ?: return null
            if (viaSsh != (found.login != null)) return null
            val issued = found.challenges.remove(proof.challenge) ?: return null
            if (clock() - issued >= CHALLENGE_LIFETIME) return null
            found
        }
        if (!ClientIdentity.verify(request, entry.key)) return null
        return whileCurrent(entry.grant) { entry.grant }
    }

    /** Check the exact in-process grant, including after a wait for an assistant and before reply. */
    @Synchronized fun <T : Any> whileCurrent(grant: ClientGrant, operation: () -> T): T? {
        val entry = entries[grant.id] ?: return null
        return if (entry.grant === grant && entry.available()) operation() else null
    }

    private companion object {
        const val MAX_CLIENTS = 32
        val CHALLENGE_LIFETIME = SECONDS.toNanos(60)
        fun random() = UUID.randomUUID().toString()
    }
}
