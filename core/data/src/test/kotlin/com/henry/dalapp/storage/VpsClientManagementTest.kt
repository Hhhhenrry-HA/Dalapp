package com.henry.dalapp.storage

import com.henry.dalapp.env.ClientLoginKey
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.host.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

class VpsClientManagementTest {
    private val serverId = "123e4567-e89b-12d3-a456-426614174000"
    private val config = SshEnvironmentConfig(id = "ssh-row", name = "Test VPS", host = "vps.example.com",
        port = 2222, username = "dalapp", assistantHostKey = "SHA256:" + "A".repeat(43),
        password = "test-password-not-for-sharing", privateKeyPem = "test-private-key-not-for-sharing",
        passphrase = "test-key-passphrase-not-for-sharing")
    private val pairing = Pairing(config.id, config.dalappBinding(), requireNotNull(config.assistantHostKey),
        serverId, "test-manager-token-not-for-sharing", config.name, paired = true)
    private val endpoint = requireNotNull(pairing.vpsClientEndpoint(config))
    private val binding = requireNotNull(endpoint.vpsBinding)
    private val offer = ClientInvitation("123e4567-e89b-12d3-a456-426614174001",
        "123e4567-e89b-12d3-a456-426614174002", binding)
    private val invited = ClientDirectoryView(emptyList(), invitation = offer, secondsRemaining = 60,
        vpsAccess = VpsAccess.READY, vpsBinding = binding)

    @Test fun `invite exposes only public routing fields from the original verified SSH pairing`() {
        val invite = FamilyInvite(endpoint, offer).encode()
        val expected = FamilyEndpoint("vps.example.com", 2222, serverId, pairing.key, "dalapp")
        assertEquals(expected, FamilyInvite.parse(invite).endpoint)
        assertEquals(FamilyInvite(expected, offer).encode(), invite)
        assertFalse(endpoint.vpsBinding == pairing.endpoint)
        assertNull(pairing.vpsClientEndpoint(config.copy(port = 22)))
        assertNull(pairing.vpsClientEndpoint(config.copy(password = "changed")))
        assertNull(pairing.vpsClientEndpoint(config.copy(assistantHostKey = "SHA256:" + "B".repeat(43))))
        assertNull(pairing.copy(paired = false).vpsClientEndpoint(config))
        assertNull(pairing.copy(lanPort = 2222).vpsClientEndpoint(config))
        assertEquals(endpoint, pairing.vpsClientEndpoint(config.copy(name = "Renamed")))
    }

    @Test fun `invitation transmits a VPS binding only when login access is ready`() {
        val request = vpsClientMutation(endpoint, invited, ClientActions.VPS_INVITE, null, "")
        assertEquals(HostRequest(ClientActions.VPS_INVITE, serverId, itemId = binding), request)
        for (access in listOf(null, VpsAccess.DISABLED, VpsAccess.CHECK)) {
            for (action in listOf(ClientActions.VPS_INVITE, ClientActions.VPS_APPLY, ClientActions.CONFIRM)) {
                val denied = assertThrows(HostFailure::class.java) {
                    vpsClientMutation(endpoint, invited.copy(vpsAccess = access), action, null, "")
                }
                assertEquals("VPS_NOT_READY", denied.code)
            }
        }
    }

    @Test fun `only the signed original for the current invitation and endpoint is forwarded`() {
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val application = VpsApplication.create(FamilyInvite(endpoint, offer), "My desktop", key, ClientLoginKey.generate()).encode()
        fun prepared(directory: ClientDirectoryView = invited, target: FamilyEndpoint = endpoint, text: String = application) =
            vpsClientMutation(target, directory, ClientActions.VPS_APPLY, null, text)
        assertEquals(HostRequest(ClientActions.VPS_APPLY, serverId, text = application), prepared())
        val replacement = offer.copy(secret = "123e4567-e89b-12d3-a456-426614174003")
        assertThrows(HostFailure::class.java) { prepared(invited.copy(invitation = replacement)) }
        assertThrows(HostFailure::class.java) { prepared(invited.copy(secondsRemaining = 0)) }
        assertThrows(HostFailure::class.java) { prepared(text = " $application") }
        val moved = endpoint.copy(address = "another.example.com")
        assertThrows(HostFailure::class.java) {
            prepared(invited.copy(invitation = offer.copy(vpsBinding = moved.vpsBinding), vpsBinding = moved.vpsBinding), moved)
        }
    }

    @Test fun `confirmation binds the pending applicant and cannot add send or approval rights`() {
        val applicant = ClientApplicant(offer.id, "My desktop", "full-reviewed-fingerprint")
        val pending = invited.copy(invitation = null, applicant = applicant)
        val grant = ClientGrant(applicant.id, applicant.name, applicant.fingerprint,
            mapOf("first" to ClientRights(), "second" to ClientRights(stop = true, files = true)))
        fun confirmed(directory: ClientDirectoryView = pending, chosen: ClientGrant = grant) =
            vpsClientMutation(endpoint, directory, ClientActions.CONFIRM, chosen, "")
        assertEquals(HostRequest(ClientActions.CONFIRM, serverId, itemId = binding, clientGrant = grant), confirmed())
        assertThrows(HostFailure::class.java) { confirmed(pending.copy(vpsBinding = endpoint.copy(port = 22).vpsBinding)) }
        assertThrows(HostFailure::class.java) { confirmed(pending.copy(secondsRemaining = 0)) }
        assertThrows(HostFailure::class.java) { confirmed(chosen = grant.copy(fingerprint = "other")) }
        assertThrows(IllegalArgumentException::class.java) { confirmed(chosen = grant.copy(assistants = emptyMap())) }
        for (rights in listOf(ClientRights(send = true), ClientRights(approve = true))) {
            assertThrows(IllegalArgumentException::class.java) {
                confirmed(chosen = grant.copy(assistants = grant.assistants + ("second" to rights)))
            }
        }
    }
}
