package com.henry.dalapp.host

import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class ServiceGrantTest {
    private val model = ProviderModel(modelId = "first")
    private val original = ProviderProfile(name = "test", apiKey = "not-a-real-key", models = listOf(model))

    @Test fun newServicesJoinAndFutureProtocolsFollowWithoutReopeningOptOuts() {
        val other = ProviderProfile(name = "other")
        val initial = emptyMap<String, ServiceGrant>().syncProviders(listOf(original, other).associateBy { it.id })
        assertTrue(initial.values.all { it.pending && it.shared })
        val off = initial.getValue(other.id).change(null).confirmed(2)
        var grants = initial + (other.id to off)
        for (protocol in com.henry.dalapp.agent.ProviderType.entries) {
            val changed = original.copy(provider = protocol, models = listOf(model, ProviderModel(modelId = "new")))
            val profiles = listOf(changed, other.copy(models = listOf(model))).associateBy { it.id }
            grants = grants.syncProviders(profiles)
            assertEquals(providerDigest(changed), grants.getValue(original.id).digest)
            assertEquals(off, grants.getValue(other.id))
            assertEquals(grants, grants.syncProviders(profiles))
        }
        assertFalse(grants.syncProviders(emptyMap()).getValue(original.id).shared)
    }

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
