package com.henry.dalapp.storage

import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.host.LanInvite
import com.henry.dalapp.host.HostWire
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LanPairingSelectionTest {
    private val invite = LanInvite(
        address = "192.168.1.20",
        port = 45821,
        fingerprint = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
        serverId = "123e4567-e89b-12d3-a456-426614174000",
        code = "123e4567-e89b-12d3-a456-426614174001",
    )

    @Test fun newSelectionUsesAddressAndFingerprintAndPersistsOnlyTokenMaterial() {
        val row = selectLanPairing(emptyList(), invite, "Windows", "lan-id")
        assertEquals("lan-id", row.sshId)
        assertEquals(invite.address, row.endpoint)
        assertEquals(invite.fingerprint, row.key)
        assertEquals(invite.address, row.lanAddress)
        assertEquals(invite.port, row.lanPort)
        assertTrue(row.token.isNotBlank())
        assertTrue(row.unified)
        val encoded = HostWire.json.encodeToString(listOf(row))
        assertTrue(!encoded.contains(invite.code))
        assertTrue(decodePairings(encoded).single().unified)
    }

    @Test fun pendingRescanReusesOriginalIdAndToken() {
        val first = selectLanPairing(emptyList(), invite, "Windows", "first")
        val second = selectLanPairing(listOf(first), invite.copy(code = "123e4567-e89b-12d3-a456-426614174002"), "Renamed", "second")
        assertEquals(first.sshId, second.sshId)
        assertEquals(first.token, second.token)
        assertEquals(first.name, second.name)
    }

    @Test fun changedPinnedIdentityCannotOverwritePendingRow() {
        val first = selectLanPairing(emptyList(), invite, "Windows", "first")
        assertThrows(LanIdentityChanged::class.java) {
            selectLanPairing(listOf(first), invite.copy(fingerprint = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"), "Windows", "second")
        }
    }

    @Test fun alreadyPairedRowCannotBeRescanned() {
        val first = selectLanPairing(emptyList(), invite, "Windows", "first").copy(paired = true)
        assertThrows(HostAlreadyPaired::class.java) { selectLanPairing(listOf(first), invite, "Windows", "second") }
    }
}
