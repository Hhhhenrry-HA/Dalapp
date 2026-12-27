package com.henry.dalapp.host

import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class ServiceGrantTest {
    private val model = ProviderModel(modelId = "first")
    private val original = ProviderProfile(name = "test", apiKey = "not-a-real-key", models = listOf(model))

    @Test fun deletionWinsAcrossOfflineEditsRestartsAndLateReceipts() {
        val active = ServiceGrant(1, providerDigest(original)).confirmed(1)
        val changed = active.change(providerDigest(original.copy(apiKey = "replacement")))
        val removed = changed.change(null)
        val saved = HostWire.json.encodeToString(removed)
        assertFalse(saved.contains(original.apiKey))
        val restored = HostWire.json.decodeFromString<ServiceGrant>(saved)
        assertTrue(restored.pending)
        assertFalse(restored.shared)
        assertEquals(restored, restored.confirmed(changed.revision))
        assertSame(restored, restored.change(null))
        val acknowledged = restored.confirmed(3)
        assertFalse(acknowledged.pending)
        assertEquals(4L, acknowledged.change(providerDigest(original)).revision)
    }

    @Test fun unchangedSnapshotKeepsReceiptButChildModelEditsChangeTheGrant() {
        val shared = ServiceGrant(1, providerDigest(original), 1)
        assertSame(shared, shared.change(providerDigest(original)))
        for (protocol in com.henry.dalapp.agent.ProviderType.entries) {
            val edit = original.copy(provider = protocol, models = emptyList())
            assertTrue(shared.change(providerDigest(edit)).pending)
        }
    }
}
