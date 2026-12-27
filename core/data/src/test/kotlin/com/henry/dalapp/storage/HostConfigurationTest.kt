package com.henry.dalapp.storage

import com.henry.dalapp.agent.McpServerConfig
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.host.*
import com.henry.dalapp.speech.TtsConfig
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class HostConfigurationTest {
    private val device = Pairing("ssh", "endpoint", "key", "server", "token", "name", paired = true, unified = true)
    private val model = ProviderModel(id = "choice", modelId = "model")
    private val provider = ProviderProfile(id = "api", name = "profile", apiKey = "fixture-key", models = listOf(model))
    private val skill = SkillDocument("review", "Review", "", "Check the result.")
    private val server = McpServerConfig("review", "Tools", "https://example.invalid", mapOf("x-fixture" to "fixture-header"))
    private val extensions = activeExtensions(listOf(skill), listOf(server))
    private val protocols = listOf(provider.provider.name)
    private fun config(
        providers: List<ProviderProfile> = listOf(provider), user: String = "user", values: Map<String, String> = extensions,
        selected: String? = model.id,
    ) = HostConfiguration(providers.associateBy { it.id }, user, values,
        HostServiceInputs(AppSettings(defaultPresetId = selected), TtsConfig()))

    @Test fun preUnifiedRecordCannotReceiveAdditionalCapabilitiesOrReviveOldDenialsBeforeConsent() {
        // Encrypted storage's JSON plaintext before the unified field; these key names are the old on-disk contract.
        val old = decodePairings("""[{"sshId":"ssh","endpoint":"e","key":"k","serverId":"s","token":"t","name":"VPS",
            "paired":true,"grants":{"api":{"revision":4,"digest":null,"applied":4}},"user":null,"roster":[],
            "extensions":{"skill:review":{"revision":2,"digest":"original","applied":2}},"memory":null,
            "services":{},"compaction":null}]""").single()
        val phone = config(listOf(provider, provider.copy(id = "new", models = emptyList())))
        val waiting = phone.plan(old).row
        assertFalse(waiting.unified)
        assertEquals(old.grants, waiting.grants)
        assertEquals(setOf(hostSkillKey(skill.id)), waiting.extensions.keys)
        assertTrue(waiting.extensions.getValue(hostSkillKey(skill.id)).pending)
        assertTrue(waiting.blocksSkillReplacement(skill.id))
        assertNull(waiting.user)
        assertNull(waiting.defaultModel)
        assertNull(waiting.memory)
        assertTrue(waiting.services.isEmpty())
        val unified = phone.plan(waiting.copy(unified = true)).row
        assertEquals(5L, unified.grants.getValue(provider.id).revision)
        assertTrue(unified.grants.getValue("new").shared)
        assertEquals(extensions.keys, unified.extensions.keys)
        assertFalse(unified.blocksSkillReplacement(skill.id))
        assertTrue(checkNotNull(unified.memory).shared)
        assertTrue(checkNotNull(unified.user).shared)
        val persisted = HostWire.json.encodeToString(listOf(unified))
        assertFalse(persisted.contains(provider.apiKey))
        assertFalse(persisted.contains("fixture-header"))
        assertEquals(unified, phone.plan(decodePairings(persisted).single()).row)
    }

    @Test fun emptyCatalogStillEnablesSharedMemoryAndDoesNotChooseTheFirstModel() {
        val first = config(emptyList(), user = "", values = emptyMap()).plan(device)
        assertTrue(first.row.grants.isEmpty())
        assertTrue(checkNotNull(first.row.memory).shared)
        assertTrue(checkNotNull(first.row.user).shared)
        assertEquals(HostDefaultModel(), first.default)
        val next = config(selected = null).plan(first.row)
        assertEquals(HostDefaultModel(), next.default)
        val explicit = config().plan(next.row)
        assertEquals(HostDefaultModel(model.id, HostModelGrant(provider.id, 1)), explicit.default)
        assertTrue(checkNotNull(explicit.row.defaultModel).revision > checkNotNull(next.row.defaultModel).revision)
        val changed = config(listOf(provider.copy(apiKey = "different"))).plan(explicit.row)
        assertEquals(HostDefaultModel(model.id, HostModelGrant(provider.id, 2)), changed.default)
        val invalid = listOf(config(selected = "missing"), config(emptyList()),
            config(listOf(provider, provider.copy(id = "duplicate"))),
            config(listOf(provider.copy(models = listOf(model.copy(modelId = " "))))))
        for (source in invalid) assertEquals(HostDefaultModel(), source.plan(changed.row).default)
    }

    @Test fun disableDeleteAndReenableWhileOfflineAdvanceRevisionsEvenWhenThePayloadIsIdentical() {
        val first = config().plan(device).row
        val off = activeExtensions(listOf(skill.copy(enabled = false)), listOf(server.copy(enabled = false)))
        assertTrue(off.isEmpty())
        val deleted = config(emptyList(), "", off).plan(first).row
        for (grant in deleted.grants.values + deleted.extensions.values) assertEquals(ServiceGrant(2, null), grant)
        assertTrue(checkNotNull(deleted.user).shared)
        assertEquals(contentDigest(""), deleted.user?.digest)
        assertEquals(deleted, config(emptyList(), "", emptyMap()).plan(deleted).row)
        val restored = config().plan(deleted).row
        for (grant in restored.grants.values + restored.extensions.values) {
            assertEquals(3L, grant.revision)
            assertTrue(grant.shared && grant.pending)
        }
        val edited = config(values = activeExtensions(listOf(skill.copy(body = "Changed")),
            listOf(server.copy(headers = emptyMap())))).plan(restored).row
        assertEquals(setOf(4L), edited.extensions.values.map { it.revision }.toSet())
    }

    @Test fun lostProviderReceiptResumesTheSameRevisionBeforePublishingTheDefault() = runTest {
        val plan = config().plan(device)
        var journal = plan.row
        var attempted = 0L
        val error = runCatching {
            plan.deliver(journal, protocols, { request ->
                if (request.action == "sync") {
                    attempted = request.revision
                    throw IOException()
                }
                HostReply(true, revision = request.revision)
            }, { journal = it })
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(checkNotNull(journal.defaultModel).pending)
        val recovered = config().plan(journal)
        val actions = mutableListOf<String>()
        recovered.deliver(recovered.row, protocols, { request ->
            actions += request.action
            if (request.action == "sync") assertEquals(attempted, request.revision)
            if (request.action == HOST_DEFAULT_MODEL) {
                assertEquals(attempted, journal.grants.getValue(provider.id).applied)
                assertEquals(recovered.default, request.defaultModel)
            }
            HostReply(true, revision = request.revision)
        }, { journal = it })
        assertTrue(HOST_DEFAULT_MODEL in actions)
        assertFalse(checkNotNull(journal.defaultModel).pending)
        assertFalse(journal.extensions.values.any { it.pending })
        assertFalse(checkNotNull(journal.user).pending)
    }

    @Test fun providerRejectionDoesNotPublishTheDefaultOrBlockOtherConfiguration() = runTest {
        val plan = config().plan(device)
        var journal = plan.row
        plan.deliver(journal, protocols, { request ->
            if (request.action == "sync") throw HostFailure("INVALID")
            assertNotEquals(HOST_DEFAULT_MODEL, request.action)
            HostReply(true, revision = request.revision)
        }, { journal = it })
        assertTrue(checkNotNull(journal.defaultModel).pending)
        assertFalse(journal.extensions.values.any { it.pending })
        assertTrue(journal.pendingConfig)
    }

    @Test fun cleanupDeniesNewOperationsEvenFromAChatOpenedBeforeRemoval() {
        val writes = listOf("send", "groupSend", "upload", "approve", "create", "schedule", "resumeTask",
            HOST_WORKSPACE_WRITE, HOST_TRANSLATE_ACTION, HOST_PRIVATE_MEMORY_WRITE, HostPortraitActions.SAVE,
            HostProjectActions.CALL, HostHistoryActions.REGENERATE, HOST_SELECT_MODEL, RUN_TASK_NOW)
        val reads = listOf("chat", "tasks", "taskLog", "run", "groupRun", "stop", "cancelContinuations")
        for (action in writes + reads) device.requireAssistantRequest(HostRequest(action))
        for (state in HostRemoval.entries) {
            val pending = device.withdraw().row.copy(removal = state)
            for (action in writes) assertThrows(HostFailure::class.java) {
                pending.requireAssistantRequest(HostRequest(action))
            }
            for (action in reads) pending.requireAssistantRequest(HostRequest(action))
            assertThrows(HostFailure::class.java) { pending.requireAssistantRequest(HostRequest("chat", waitMillis = 5000)) }
        }
    }

    @Test fun cleanupSurvivesRestartAndWaitsForEveryReceiptIncludingMemory() = runTest {
        val original = config().plan(device).row
        val revoke = original.withdraw()
        var journal = decodePairings(HostWire.json.encodeToString(listOf(revoke.row))).single()
        assertFalse(journal.unified)
        assertEquals(HostRemoval.CLEARING, journal.removal)
        assertFalse(journal.cleared)
        assertThrows(IllegalStateException::class.java) { config().plan(journal) }
        assertEquals(journal, journal.withdraw().row)
        revoke.deliver(journal, null, { request ->
            assertNull(request.provider)
            assertTrue(request.text.isEmpty())
            request.defaultModel?.let { assertEquals(HostDefaultModel(), it) }
            request.compaction?.let { assertEquals(HostCompaction(), it) }
            HostReply(true, revision = request.revision)
        }, { journal = it })
        assertFalse(journal.cleared)
        syncPendingHostServices(journal.services, emptyMap(), false, mutableSetOf(),
            { _, payload, revision -> assertTrue(payload.isEmpty()); revision },
            { kind, ack -> journal = journal.copy(services = journal.services + (kind to ack)) },
            { _, _ -> error("Unexpected rejection") })
        assertFalse(journal.cleared)
        val memory = checkNotNull(journal.memory)
        assertFalse(memory.shared)
        journal = journal.copy(memory = memory.confirmed(memory.revision))
        assertTrue(journal.cleared)
        assertEquals(journal, journal.withdraw().row)
        assertTrue(journal.copy(removal = HostRemoval.UNPAIR_REQUESTED).withdraw().row.cleared)
    }
}
