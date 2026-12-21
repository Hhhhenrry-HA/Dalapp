package com.henry.dalapp.storage

import com.henry.dalapp.agent.AssistantAvailability
import com.henry.dalapp.agent.AssistantConnection
import com.henry.dalapp.agent.AssistantWork
import com.henry.dalapp.agent.DelegationBlock
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.ServiceGrant
import com.henry.dalapp.host.providerDigest
import org.junit.Assert.*
import org.junit.Test

class HostedDelegationRosterTest {
    private val model = ProviderModel(id = "model", modelId = "provider-model")
    private val service = ProviderProfile(id = "service", name = "Service", models = listOf(model))
    private val peer = HostAssistant("d5b05c90-9624-4608-b5a5-a6b171b28e0a", "Assistant", model.id)
    private val cached = peer.copy(active = HostRun("previous-run", "RUNNING"))
    private val timeout = AssistantAvailability(AssistantWork.UNKNOWN, AssistantConnection.UNKNOWN, DelegationBlock.CONNECTION_UNCONFIRMED)
    private val host = HostDevice("ssh", "Host", "b5d57434-38ab-4443-a078-1a7a6135bfab", paired = true,
        grants = mapOf(service.id to ServiceGrant(1L, providerDigest(service), applied = 1L)), user = null, assistants = listOf(cached))

    @Test fun liveRosterOverridesCachedActivityAndDoesNotResurrectMissingAssistants() {
        val live = host.projectDelegationTargets(null, listOf(service), listOf(peer), timeout).single()
        assertEquals(AssistantWork.IDLE, live.availability.activity)
        assertEquals(AssistantConnection.ONLINE, live.availability.connection)
        assertTrue(live.availability.canDelegate)
        assertTrue(host.projectDelegationTargets(null, listOf(service), emptyList(), timeout).isEmpty())
    }

    @Test fun unreachableRosterRetainsIdentityButNotOldRunAndIdleDoesNotImplyModelAccess() {
        val unknown = host.projectDelegationTargets(null, listOf(service), null, timeout).single()
        assertEquals(timeout, unknown.availability)
        assertFalse(unknown.availability.canDelegate)
        val unavailable = host.copy(grants = emptyMap()).projectDelegationTargets(null, listOf(service), listOf(peer), timeout).single()
        assertEquals(AssistantWork.IDLE, unavailable.availability.activity)
        assertEquals(DelegationBlock.MODEL_UNAVAILABLE, unavailable.availability.reason)
        val approval = peer.copy(active = HostRun("current-run", "APPROVAL"))
        val awaiting = host.projectDelegationTargets(null, listOf(service), listOf(approval), timeout).single()
        assertEquals(AssistantWork.AWAITING_APPROVAL, awaiting.availability.activity)
        assertEquals(DelegationBlock.AWAITING_APPROVAL, awaiting.availability.reason)
    }
}
