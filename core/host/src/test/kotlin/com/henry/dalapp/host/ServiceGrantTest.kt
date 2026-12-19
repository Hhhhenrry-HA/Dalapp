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
        val changed = active.reconcile(original.copy(apiKey = "replacement"))
        val removed = changed.reconcile(null)
        val saved = HostWire.json.encodeToString(removed)
        assertFalse(saved.contains(original.apiKey))
        val restored = HostWire.json.decodeFromString<ServiceGrant>(saved)
        assertTrue(restored.pending)
        assertFalse(restored.shared)
        assertEquals(restored, restored.confirmed(changed.revision))
        assertEquals(restored, restored.reconcile(original))
        val acknowledged = restored.confirmed(3)
        assertFalse(acknowledged.pending)
        assertEquals(4L, acknowledged.change(providerDigest(original)).revision)
    }

    @Test fun sameTimestampChildEditOnlyAffectsDevicesStillSharingTheService() {
        val shared = ServiceGrant(1, providerDigest(original), 1)
        val revoked = shared.change(null).confirmed(2)
        val edit = original.copy(models = emptyList())
        assertTrue(shared.reconcile(edit).pending)
        assertEquals(revoked, revoked.reconcile(edit))
        assertSame(shared, shared.reconcile(original))
    }
}
