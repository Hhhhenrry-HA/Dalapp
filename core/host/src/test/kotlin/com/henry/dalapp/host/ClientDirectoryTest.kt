package com.henry.dalapp.host

import com.henry.dalapp.host.ClientIdentity.signed
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID

class ClientDirectoryTest {
    private val home = UUID.randomUUID().toString()
    private val owner = UUID.randomUUID().toString()
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val records = mutableListOf<RegisteredClient>()
    private var failWrites = false
    private val registry = object : ClientRegistry {
        override fun active() = records.toList()
        override fun insert(client: RegisteredClient): Boolean {
            check(!failWrites)
            return records.add(client)
        }
        override fun revoke(id: String) {
            check(!failWrites)
            check(records.removeAll { it.grant.id == id })
        }
    }
    private var now = 0L
    private var directory = ClientDirectory(home, registry) { now }
    private fun manage(action: String, grant: ClientGrant? = null, id: String = "") =
        directory.manage(HostRequest(action, home, itemId = id, clientGrant = grant)) { setOf(owner) }
    private fun issue() = manage(ClientActions.INVITE).clientDirectory!!.invitation!!
    private fun claim(ticket: ClientInvitation) = ClientIdentity.join(home, ticket, "Tablet", pair.public, pair.private)
    private fun begin(): ClientGrant {
        val invite = issue()
        val join = claim(invite)
        assertTrue(directory.join(join).ok)
        val who = manage(ClientActions.DIRECTORY).clientDirectory!!.applicant!!
        return ClientGrant(who.id, who.name, who.fingerprint, mapOf(owner to ClientRights(send = true)))
    }
    private fun challenge(id: String) = directory.challenge(HostRequest(ClientActions.CHALLENGE, home, itemId = id))
    private fun request(id: String) = HostRequest("send", home, assistantId = owner, text = "original")
        .signed(id, challenge(id).clientChallenge!!, pair.private)

    @Test fun `only a canonical private usage invitation is accepted and no management QR can substitute`() {
        val ticket = issue()
        val endpoint = FamilyEndpoint("192.168.25.9", 35432, home, "0".repeat(64))
        val offer = FamilyInvite(endpoint, ticket)
        val raw = offer.encode()
        assertEquals(ticket, FamilyInvite.parse(raw).invitation)
        assertEquals(endpoint, FamilyInvite.parse(raw).endpoint)
        assertFalse(ticket.secret in offer.toString())
        val manager = LanInvite(endpoint.address, endpoint.port, home, endpoint.fingerprint, ticket.id)
        assertThrows(IllegalArgumentException::class.java) { LanInvite.parse(raw) }
        for (invalid in listOf(manager.encode(), raw.dropLast(1), "$raw/", raw.replace(":35432", ":035432"),
            raw.replace(home, "another-device"), raw.replace(endpoint.address, "example.com"), raw.replace(endpoint.address, "127.0.0.1"),
            raw.replace(endpoint.address, "8.8.8.8"))) {
            assertThrows(IllegalArgumentException::class.java) { FamilyInvite.parse(invalid) }
        }
    }

    @Test fun `offline request binds both keys to the reviewed endpoint and cannot be substituted for a LAN enrollment`() {
        val endpoint = FamilyEndpoint("host.example", 22, home, "SHA256:" + "A".repeat(43), "user")
        val logins = object : VpsLogins {
            override var access = VpsAccess.READY
            var keys = emptyMap<String, VpsLogin>()
            override fun publish(home: String, logins: Map<String, VpsLogin>) { keys = logins }
        }
        assertFalse(manage(ClientActions.VPS_INVITE, id = endpoint.vpsBinding!!).ok)
        directory = ClientDirectory(home, registry, logins) { now }
        val offer = manage(ClientActions.VPS_INVITE, id = endpoint.vpsBinding!!).clientDirectory!!.invitation!!
        val invite = FamilyInvite.parse(FamilyInvite(endpoint, offer).encode())
        assertEquals(endpoint, invite.endpoint)
        assertThrows(IllegalArgumentException::class.java) { FamilyInvite(endpoint.copy(port = 2222), offer) }
        val login = com.henry.dalapp.env.ClientLoginKey.generate()
        val application = VpsApplication.create(invite, "Desk", pair, login)
        val text = application.encode()
        val read = VpsApplication.parse(text)
        assertTrue(read.matches(endpoint, offer))
        assertFalse(read.matches(endpoint.copy(sshUser = "another"), offer))
        assertFalse(directory.join(read.request).ok)
        assertFalse(directory.join(claim(offer)).ok)
        fun forward(value: String) = directory.manage(HostRequest(ClientActions.VPS_APPLY, home, text = value)) { setOf(owner) }
        val prefix = text.substringBeforeLast('/') + "/"
        val replaced = unpack(text.removePrefix(prefix)).replace("Desk", "Laptop")
        assertFalse(forward(prefix + pack(replaced)).ok)
        val applicant = forward(text).clientDirectory!!.applicant!!
        assertEquals(application.checkCode, clientCheckCode(applicant.fingerprint))
        assertEquals(applicant, forward(text).clientDirectory!!.applicant)
        val grant = ClientGrant(applicant.id, applicant.name, applicant.fingerprint, mapOf(owner to ClientRights()))
        assertTrue(logins.keys.isEmpty())
        assertFalse(manage(ClientActions.CONFIRM, grant).ok)
        val binding = checkNotNull(endpoint.vpsBinding)
        assertEquals(binding, manage(ClientActions.DIRECTORY).clientDirectory!!.vpsBinding)
        for (scope in listOf(ClientRights(send = true), ClientRights(approve = true))) {
            assertFalse(manage(ClientActions.CONFIRM, grant.copy(assistants = mapOf(owner to scope)), binding).ok)
        }
        assertTrue(manage(ClientActions.CONFIRM, grant, binding).ok)
        assertEquals(login.publicKey, logins.keys.getValue(offer.id).publicKey)
        assertFalse(forward(text).ok)
        val restored = ClientDirectory(home, registry, logins) { now }
        val challenge = HostRequest(ClientActions.CHALLENGE, home, itemId = offer.id)
        assertFalse(restored.challenge(challenge).ok)
        val nonce = restored.challenge(challenge, viaSsh = true).clientChallenge!!
        val list = HostRequest("list", home).signed(offer.id, nonce, pair.private)
        assertNull(restored.authenticate(list))
        val lease = checkNotNull(restored.authenticate(list, viaSsh = true))
        assertEquals(grant, lease)
        logins.access = VpsAccess.CHECK
        assertNull(restored.whileCurrent(lease) { true })
        assertFalse(restored.challenge(challenge, viaSsh = true).ok)
        assertTrue(restored.manage(HostRequest(ClientActions.REVOKE, home, itemId = offer.id)) { setOf(owner) }.ok)
        assertTrue(logins.keys.isEmpty())
    }

    @Test fun `invitation has one claimant and never authorizes a reader before exact confirmation`() {
        val old = issue()
        val next = issue()
        assertFalse(directory.join(claim(old)).ok)
        val join = claim(next)
        assertFalse(directory.join(join.copy(name = "other")).ok)
        assertTrue(directory.join(join).ok)
        assertTrue(directory.join(join).ok)
        assertFalse(challenge(next.id).ok)
        val stranger = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        assertFalse(directory.join(ClientIdentity.join(home, next, join.name, stranger.public, stranger.private)).ok)
        val page = manage(ClientActions.DIRECTORY).clientDirectory!!
        assertNull(page.invitation)
        val who = page.applicant!!
        val grant = ClientGrant(who.id, who.name, who.fingerprint, mapOf(owner to ClientRights()))
        assertFalse(manage(ClientActions.CONFIRM, grant.copy(fingerprint = "changed")).ok)
        assertFalse(manage(ClientActions.CONFIRM, grant.copy(assistants = mapOf("missing" to ClientRights()))).ok)
        now += 120_000_000_000
        assertFalse(manage(ClientActions.CONFIRM, grant).ok)
        assertTrue(records.isEmpty())
        assertNull(manage(ClientActions.DIRECTORY).clientDirectory!!.applicant)
        val pending = begin()
        directory = ClientDirectory(home, registry) { now }
        assertFalse(manage(ClientActions.CONFIRM, pending).ok)
    }

    @Test fun `proof binds destination and whole operation and cannot be replayed after revocation or restart`() {
        val grant = begin()
        assertTrue(manage(ClientActions.CONFIRM, grant).ok)
        assertTrue(manage(ClientActions.CONFIRM, grant).ok)
        assertFalse(manage(ClientActions.CONFIRM, grant.copy(assistants = mapOf(owner to ClientRights(approve = true)))).ok)
        assertEquals(1, records.size)
        val signed = request(grant.id)
        val wire = HostWire.json.decodeFromString<HostRequest>(HostWire.json.encodeToString(signed))
        val current = directory.authenticate(wire)!!
        assertNull(directory.authenticate(wire))
        assertNull(directory.authenticate(request(grant.id).copy(text = "changed")))
        assertNull(directory.authenticate(request(grant.id).copy(assistantId = "other")))
        assertNull(directory.authenticate(request(grant.id).copy(action = "stop")))
        assertNull(directory.authenticate(request(grant.id).copy(serverId = "other")))
        val stale = request(grant.id)
        now += 60_000_000_000
        assertNull(directory.authenticate(stale))
        val outstanding = request(grant.id)
        directory = ClientDirectory(home, registry) { now }
        assertNull(directory.authenticate(outstanding))
        assertNull(directory.whileCurrent(current) { true })
        val restored = directory.authenticate(request(grant.id))!!
        val last = request(grant.id)
        assertTrue(manage(ClientActions.REVOKE, id = grant.id).ok)
        assertNull(directory.whileCurrent(restored) { true })
        assertNull(directory.authenticate(last))
        assertFalse(challenge(grant.id).ok)
        assertFalse(manage(ClientActions.CONFIRM, grant).ok)
        assertTrue(records.isEmpty())
    }

    @Test fun `no enrollment or revocation receipt is reported ahead of the durable write`() {
        val grant = begin()
        failWrites = true
        assertThrows(IllegalStateException::class.java) { manage(ClientActions.CONFIRM, grant) }
        assertFalse(challenge(grant.id).ok)
        failWrites = false
        assertTrue(manage(ClientActions.CONFIRM, grant).ok)
        failWrites = true
        assertThrows(IllegalStateException::class.java) { manage(ClientActions.REVOKE, id = grant.id) }
        assertEquals(grant, directory.authenticate(request(grant.id)))
    }
}
