package com.henry.dalapp.storage

import com.henry.dalapp.host.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HostDiscoveryTest {
    private val assistant = HostAssistant("a", "A", "model")
    private val device = HostDevice("ssh", "Device", "server", true, emptyMap(), null, listOf(assistant), online = true)

    @Test fun onlyTheBusyDeviceChecksMoreFrequently() {
        val busy = device.copy(assistants = listOf(assistant.copy(active = HostRun("run", "RUNNING"))))
        assertTrue(busy.discoveryDelay() < device.discoveryDelay())
        assertEquals(device.discoveryDelay(), busy.copy(online = false).discoveryDelay())
        assertEquals(DISCOVERY_IDLE_MS, device.discoveryDelay())
    }

    @Test fun waitingDeviceReactsToItsOwnWorkAndReconnectOnly() = runTest {
        val busy = device.copy(assistants = listOf(assistant.copy(active = HostRun("run", "RUNNING"))))
        val hosts = MutableStateFlow(mapOf("ssh" to device))
        val waiting = async { hosts.awaitDiscovery("ssh") }
        advanceTimeBy(3_000)
        hosts.value += "ssh" to busy
        advanceTimeBy(4_000)
        hosts.value += "other" to busy.copy(sshId = "other")
        advanceTimeBy(4_000)
        runCurrent()
        assertTrue(waiting.isCompleted)
        assertFalse(waiting.await())

        val idle = async { hosts.awaitDiscovery("ssh") }
        advanceTimeBy(1_000)
        hosts.value += "ssh" to device
        advanceTimeBy(10_000)
        assertFalse(idle.isCompleted)
        hosts.value += "ssh" to device.copy(online = false)
        runCurrent()
        hosts.value += "ssh" to device
        runCurrent()
        assertTrue(idle.isCompleted)
        assertTrue(idle.await())
    }

    @Test fun aManualCutKeepsItsAdmittedWriterButRequiresBothOriginalServices() {
        val chat = com.henry.dalapp.agent.ProviderModel(id = "main", modelId = "chat")
        val writer = chat.copy(id = "writer", modelId = "small")
        val a = com.henry.dalapp.agent.ProviderProfile(id = "a", name = "A", models = listOf(chat))
        val b = a.copy(id = "b", models = listOf(writer))
        val profiles = listOf(a, b)
        val main = a.toPreset(chat)
        val settings = AppSettings(autoCompactPercent = 80, compactionPresetId = writer.id)
        val cut = ManualCompaction(main, checkNotNull(settings.summaryPreset(main, profiles)), false)
        val next = settings.copy(autoCompactPercent = 0, compactionPresetId = null)
        assertEquals(main, next.summaryPreset(main, profiles))
        assertTrue(cut.authorized(profiles))
        assertFalse(cut.authorized(listOf(a)))
        assertFalse(cut.authorized(listOf(b)))
        assertFalse(cut.authorized(listOf(a, b.copy(apiKey = "replaced"))))
        assertFalse(cut.authorized(listOf(a, b.copy(updatedAt = b.updatedAt + 1))))
        assertTrue(ManualCompaction(main, main, true).authorized(listOf(a)))
    }

    @Test fun onePhonePreferenceProjectsOnlyTheAuthorizedRevisionForEachPairing() {
        val writer = com.henry.dalapp.agent.ProviderModel(id = "summary", modelId = "small")
        val profile = com.henry.dalapp.agent.ProviderProfile(id = "provider", name = "Service", models = listOf(writer))
        val profiles = mapOf(profile.id to profile)
        val settings = AppSettings(autoCompactPercent = 80, compactionPresetId = writer.id)
        val main = profile.toPreset(writer).copy(id = "chat")
        assertEquals(profile.toPreset(writer), settings.summaryPreset(main, listOf(profile)))
        assertNull(settings.summaryPreset(main, emptyList()))
        assertNull(settings.summaryPreset(main, listOf(profile, profile.copy(id = "other"))))
        assertEquals(main, settings.copy(compactionPresetId = null).summaryPreset(main, emptyList()))
        val paired = Pairing("ssh", "endpoint", "key", "server", "token", "device", paired = true)
        val first = paired.desired(profiles, "", emptyMap(), settings.compactionPolicy)
        val grant = checkNotNull(first.compaction)
        assertTrue(grant.pending)
        val selected = device.copy(grants = first.grants).compactionPolicy(settings, listOf(profile))
        assertEquals(HostCompaction(80, writer.id, HostModelGrant(profile.id, 1)), selected)
        assertEquals(contentDigest(HostWire.json.encodeToString(selected)), grant.digest)
        val saved = first.copy(compaction = grant.confirmed(grant.revision))
        val waiting = device.copy(grants = saved.grants, compaction = saved.compaction)
        assertEquals(CompactionSync.PENDING, waiting.compactionSync(settings, listOf(profile)))
        val ready = waiting.copy(online = false, grants = saved.grants.mapValues { it.value.confirmed(it.value.revision) })
        assertEquals(CompactionSync.READY, ready.compactionSync(settings, listOf(profile)))
        assertEquals(CompactionSync.PENDING, ready.compactionSync(settings.copy(autoCompactPercent = 90), listOf(profile)))
        assertEquals(CompactionSync.PENDING, ready.compactionSync(settings, listOf(profile.copy(apiKey = "new"))))
        assertEquals(CompactionSync.UNAVAILABLE, ready.compactionSync(settings, emptyList()))
        val available = ready.models(listOf(profile))
        assertEquals(available.single(), selected.summaryModel(null, available))
        assertNull(selected.copy(grant = null).summaryModel(available.single(), available))
        assertNull(selected.copy(grant = HostModelGrant(profile.id, 2)).summaryModel(available.single(), available))
        assertEquals(saved, saved.desired(profiles, "", emptyMap(), settings.compactionPolicy))
        val changed = saved.desired(profiles, "", emptyMap(), settings.copy(autoCompactPercent = 0).compactionPolicy)
        assertEquals(saved.grants, changed.grants)
        assertTrue(checkNotNull(changed.compaction).pending)
        val denied = saved.copy(grants = mapOf(profile.id to ServiceGrant(2, null, 2)))
            .desired(profiles, "", emptyMap(), settings.compactionPolicy)
        assertFalse(denied.grants.getValue(profile.id).shared)
        assertEquals(HostCompaction(80, writer.id), device.copy(grants = denied.grants).compactionPolicy(settings, listOf(profile)))
        assertTrue(denied.pendingConfig)
    }

    @Test fun followChatConfirmationCannotOutliveItsModelGrantEvenBeforeTheServerReceivesTheChange() {
        val model = com.henry.dalapp.agent.ProviderModel(id = "chat", modelId = "answer")
        val profile = com.henry.dalapp.agent.ProviderProfile(id = "provider", name = "Service", models = listOf(model))
        val policy = HostCompaction()
        val grant = ServiceGrant(1, providerDigest(profile), 1)
        val shared = device.copy(grants = mapOf(profile.id to grant))
        val command = HostRequest(HOST_COMPACT_ACTION, modelId = model.id, modelGrant = HostModelGrant(profile.id, 1),
            compaction = policy)
        assertTrue(shared.confirmsCompaction(command, policy, listOf(profile)))
        assertFalse(shared.confirmsCompaction(command, policy.copy(percent = 70), listOf(profile)))
        assertFalse(shared.confirmsCompaction(command, policy, listOf(profile.copy(apiKey = "changed"))))
        val denied = shared.copy(grants = mapOf(profile.id to grant.change(null)))
        assertFalse(denied.confirmsCompaction(command, policy, listOf(profile)))
        val renewed = shared.copy(grants = mapOf(profile.id to grant.copy(revision = 3, applied = 3)))
        assertFalse(renewed.confirmsCompaction(command, policy, listOf(profile)))
        assertTrue(renewed.confirmsCompaction(command.copy(action = HOST_GROUP_COMPACT, modelGrant = HostModelGrant(profile.id, 3)),
            policy, listOf(profile)))
    }

    @Test fun unchangedRosterCannotLosePendingRevocationOrRetryItForever() {
        val grant = ServiceGrant(1, "shared", 1).change(null)
        val row = Pairing("ssh", "endpoint", "key", "server", "token", "device", paired = true,
            services = mapOf(HostServiceKind.entries.first() to grant))
        val list = HostReply(true, changeToken = "same")
        val snapshot = HostDiscovery(list)
        assertTrue(row.pendingConfig)
        snapshot.retry.record(row.pendingConfig, 0L)
        val retry = snapshot.withRoster(list).retry
        var now = 0L
        for (delay in listOf(8L, 55L, 300L)) {
            now += delay * 1_000_000_000L
            assertFalse(retry.due(false, now - 1))
            assertTrue(retry.due(false, now))
            retry.record(row.pendingConfig, now)
        }
        assertFalse(retry.due(false, now * 10))
        assertTrue(retry.due(true, now))
        val confirmed = row.copy(services = row.services.mapValues { grant.confirmed(grant.revision) })
        assertFalse(confirmed.pendingConfig)
        retry.record(confirmed.pendingConfig, now)
        assertFalse(retry.due(true, now))
    }

    @Test fun unchangedRosterCanStillNeedMemoryAndRealRemovalsAreNotCacheHits() {
        val first = HostReply(true, assistants = listOf(assistant), changeToken = "v1", revision = 1L)
        val previous = HostDiscovery(first)
        val empty = first.copy(assistants = emptyList())
        assertEquals(first.assistants, empty.resolveRoster(previous.token, previous.roster))
        assertTrue(empty.copy(changeToken = "v2").resolveRoster(previous.token, previous.roster).isEmpty())
        assertTrue(empty.copy(changeToken = "").resolveRoster("", previous.roster).isEmpty())
        val grant = ServiceGrant(1, "shared", 1)
        assertFalse(previous.memoryChanged(grant, empty))
        val changed = empty.copy(revision = 2L)
        assertTrue(previous.memoryChanged(grant, changed))
        assertTrue(previous.withRoster(changed).memoryChanged(grant, changed))
        assertFalse(previous.memoryChanged(null, empty.copy(revision = 2L)))
    }

    @Test fun offlineRosterKeepsOnlyBoundedRecordsAndDoesNotInventLiveState() {
        val preview = com.henry.dalapp.agent.ChatPreview("answer", 137L, "Original", com.henry.dalapp.agent.PreviewKind.TEXT,
            incoming = 1, lastIncomingId = "answer")
        val task = HostTaskReceipt("run", "task", "Title", "SUCCEEDED", 123L)
        val server = assistant.copy(preview = preview, latestTask = task, soul = "Not a roster field",
            active = HostRun("another", "APPROVAL", approvalId = "private"), pendingContinuations = 1)
        val pairing = Pairing("ssh", "endpoint", "key", "server", "token", "device", paired = true,
            roster = listOf(server.forOfflineRoster()))
        val restored = decodePairings(HostWire.json.encodeToString(listOf(pairing))).single().roster.single()
        assertEquals(preview, restored.preview)
        assertEquals(task, restored.latestTask)
        assertNull(restored.active)
        assertEquals(0, restored.pendingContinuations)
        assertTrue(restored.soul.isEmpty())
        assertTrue(HostReply(true, changeToken = "after-deletion").resolveRoster("before-deletion", listOf(restored)).isEmpty())
    }

    @Test fun rejectedRosterDoesNotPreventAcknowledgedRevocations() = runTest {
        val pending = ServiceGrant(1, "shared", 1).change(null)
        var service = pending
        var memory = pending
        val result = runCatching {
            listAfterRevocations(
                revokeServices = { service = service.confirmed(service.revision) },
                revokeMemory = { memory = memory.confirmed(memory.revision) },
                readList = { throw HostFailure("RESPONSE_TOO_LARGE") },
            )
        }
        assertEquals("RESPONSE_TOO_LARGE", (result.exceptionOrNull() as? HostFailure)?.code)
        assertFalse(service.pending)
        assertFalse(memory.pending)
    }

    @Test fun lostAcknowledgmentsNeverReplayModelActions() {
        for (action in listOf("list", "chat", "run", "groupRun", "handoff", HOST_GROUP_REPLICA_BEGIN)) {
            assertTrue(canReopenHostChannel(action))
        }
        for (action in listOf("send", "groupSend", "approve", "stop", "upload", "sync", "memoryPush")) {
            assertFalse(canReopenHostChannel(action))
        }
    }
}
