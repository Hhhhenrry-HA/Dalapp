package com.henry.dalapp.host

import com.henry.dalapp.agent.DelegationDevice
import com.henry.dalapp.agent.DelegationSource
import com.henry.dalapp.host.ClientIdentity.signed
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID

/** A delegation link is a separate grant: provisioned only by the manager, never a chat reader. */
class FamilyLinkGrantTest {
    private fun id() = UUID.randomUUID().toString()
    private val home = id()
    private val owner = id()
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val key = ClientIdentity.encode(pair.public)
    private val records = mutableListOf<RegisteredClient>()
    private val registry = object : ClientRegistry {
        override fun active() = records.toList()
        override fun insert(client: RegisteredClient) = records.add(client)
        override fun revoke(id: String) { check(records.removeAll { it.grant.id == id }) }
    }
    private val directory = ClientDirectory(home, registry)
    private val link = id()
    private val grant = ClientGrant(link, "Study PC", ClientIdentity.fingerprint(home, link, key, null),
        mapOf(owner to ClientRights()), delegation = true)

    private fun grantLink(chosen: ClientGrant = grant, text: String = key) =
        directory.manage(HostRequest(FamilyLinkActions.GRANT, home, text = text, clientGrant = chosen)) { setOf(owner) }

    private fun signed(request: HostRequest): HostRequest {
        val nonce = directory.challenge(HostRequest(ClientActions.CHALLENGE, home, itemId = link)).clientChallenge!!
        return request.copy(serverId = home).signed(link, nonce, pair.private)
    }

    @Test fun `the manager grants exactly the issuer key, once, and an ordinary confirmation cannot create a link`() {
        assertEquals("FORBIDDEN", directory.manage(HostRequest(ClientActions.CONFIRM, home, clientGrant = grant)) { setOf(owner) }.error)
        assertFalse(grantLink(grant.copy(fingerprint = ClientIdentity.fingerprint(home, id(), key, null))).ok)
        assertFalse(grantLink(grant.copy(delegation = false)).ok)
        assertFalse(grantLink(grant.copy(assistants = mapOf(owner to ClientRights(send = true)))).ok)
        assertFalse(grantLink(grant.copy(assistants = mapOf(id() to ClientRights()))).ok)
        assertTrue(records.isEmpty())

        assertTrue(grantLink().ok)
        assertTrue(grantLink().ok)
        assertEquals(1, records.size)
        assertEquals("STALE", grantLink(grant.copy(name = "Other")).error)
    }

    @Test fun `a link signature reaches only target listing, admission and status, and revocation ends it`() {
        assertTrue(grantLink().ok)
        val run = id()
        val source = DelegationSource(run, id(), "Planner", DelegationDevice.HOST)
        val delegate = HostRequest(FamilyLinkActions.DELEGATE, assistantId = owner, runId = run, text = "Title\n\nTask",
            delegationSource = source, delegationTitle = "Title")
        val allowed = listOf(HostRequest(FamilyLinkActions.TARGETS), delegate,
            HostRequest(FamilyLinkActions.STATUS, assistantId = owner, runId = run))
        for (request in allowed) {
            val authenticated = directory.authenticate(signed(request))
            assertEquals(grant, authenticated)
            assertTrue(authenticated!!.permits(signed(request)))
        }
        val refused = listOf(HostRequest("list"), HostRequest("chat", assistantId = owner),
            HostRequest("send", assistantId = owner, runId = run, text = "hi"),
            HostRequest(FamilyLinkActions.STATUS, assistantId = id(), runId = run),
            delegate.copy(attachments = listOf(HostAttachmentRef(id(), "a.png", "image/png", 1, "0".repeat(64)))),
            delegate.copy(delegationSource = null))
        for (request in refused) assertFalse(grant.permits(signed(request)))

        assertTrue(directory.manage(HostRequest(ClientActions.REVOKE, home, itemId = link)) { setOf(owner) }.ok)
        assertFalse(directory.challenge(HostRequest(ClientActions.CHALLENGE, home, itemId = link)).ok)
        assertNull(directory.whileCurrent(grant) { true })
    }
}
