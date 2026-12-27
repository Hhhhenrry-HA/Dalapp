package com.henry.dalapp.storage

import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.ImageGenProvider
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.agent.WebSearchProvider
import com.henry.dalapp.host.HostServiceKind
import com.henry.dalapp.host.HostServiceKind.*
import com.henry.dalapp.host.ServiceGrant
import com.henry.dalapp.host.contentDigest
import com.henry.dalapp.speech.TtsConfig
import com.henry.dalapp.speech.TtsProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class HostServiceSyncTest {
    private val tts = TtsConfig(TtsProvider.OPENAI, apiKey = "speech-fixture")
    private val app = AppSettings(
        imageGen = ImageGenConfig(provider = ImageGenProvider.OPENAI, apiKey = "image-fixture"),
        webSearch = WebSearchConfig(provider = WebSearchProvider.TAVILY, apiKey = "search-fixture"),
    )
    private val configured = HostServiceInputs(app, tts)
    private val grants = listOf(SPEECH, IMAGE, SEARCH).associateWith { kind ->
        ServiceGrant(2L, contentDigest(requireNotNull(configured.payload(kind))), applied = 2L)
    }

    @Test fun unreadableSettingsPreserveConfirmedAndPendingGrantsAndResumeWithRecoveredPayload() = runTest {
        val pending = grants + (IMAGE to grants.getValue(IMAGE).change("pending-fixture"))
        val unreadable = HostServiceInputs(AppSettings(imageGenUnavailable = true, webSearchUnavailable = true), null)
        val suspended = unreadable.reconcile(pending, unified = false)
        assertEquals(pending, suspended.grants)
        assertTrue(suspended.payloads.isEmpty())
        assertEquals(pending.keys, unreadable.unreadable)

        syncPendingHostServices(suspended.grants, suspended.payloads, true, mutableSetOf(),
            { _, _, _ -> error("Must not send unreadable settings") }, { _, _ -> error("Unexpected acknowledgment") },
            { _, _ -> error("Unexpected rejection") })

        val recovered = HostServiceInputs(app, tts.copy(voiceId = "new-voice")).reconcile(suspended.grants, unified = false)
        assertEquals(setOf(SPEECH, IMAGE, SEARCH), recovered.payloads.keys)
        assertEquals(grants.getValue(SEARCH), recovered.grants[SEARCH])
        assertEquals(3L, recovered.grants.getValue(SPEECH).revision)
        assertTrue(recovered.grants.getValue(SPEECH).shared)
        assertTrue(recovered.grants.getValue(IMAGE).shared)
    }

    @Test fun readableDeletionAndExplicitRevocationBothSyncWithoutConfig() = runTest {
        val explicit = grants.getValue(SPEECH).change(null)
        val inputs = HostServiceInputs(AppSettings(webSearch = app.webSearch), null)
        val plan = inputs.reconcile(grants + (SPEECH to explicit), unified = false)
        assertFalse(IMAGE in inputs.unreadable)
        assertNull(inputs.payload(IMAGE))
        assertEquals(explicit, plan.grants[SPEECH])
        assertEquals(grants.getValue(IMAGE).change(null), plan.grants[IMAGE])
        assertEquals(setOf(SEARCH), plan.payloads.keys)
        val removed = mutableMapOf<HostServiceKind, ServiceGrant>()
        syncPendingHostServices(plan.grants, plan.payloads, false, mutableSetOf(),
            { _, text, revision -> assertEquals("", text); revision },
            { kind, grant -> removed[kind] = grant }, { _, _ -> error("Unexpected rejection") })
        assertEquals(setOf(SPEECH, IMAGE), removed.keys)
        for (grant in removed.values) { assertFalse(grant.pending); assertFalse(grant.shared) }
        assertEquals(removed, configured.reconcile(removed, unified = false).grants) // Legacy devices still require consent.
    }

    @Test fun unifiedServicesJoinAutomaticallyAndRecoverAfterDisableButNeverAssumeUnreadableMeansRemoved() {
        val first = configured.reconcile(emptyMap(), unified = true)
        assertEquals(setOf(SPEECH, IMAGE, SEARCH, WEB), first.payloads.keys)
        val applied = first.grants.mapValues { it.value.confirmed(it.value.revision) }
        val unreadable = HostServiceInputs(app.copy(imageGenUnavailable = true), null).reconcile(applied, unified = true)
        assertEquals(applied, unreadable.grants)
        assertEquals(setOf(SEARCH, WEB), unreadable.payloads.keys)
        val off = HostServiceInputs(AppSettings(), TtsConfig()).reconcile(applied, unified = true)
        assertEquals(setOf(WEB), off.payloads.keys)
        assertEquals(applied.getValue(WEB), off.grants[WEB])
        for (kind in grants.keys) assertEquals(ServiceGrant(2, null, 1), off.grants[kind])
        val restored = configured.reconcile(off.grants, unified = true)
        for (kind in grants.keys) assertEquals(applied.getValue(kind).copy(revision = 3), restored.grants[kind])
    }

    @Test fun rejectingOversizedImageUpdateDoesNotPreventLaterSharingWrites() = runTest {
        val oversizedApp = app.copy(imageGen = ImageGenConfig(provider = ImageGenProvider.COMFLY,
            baseUrl = "https://example.invalid", comflyWorkflowJson = " ".repeat(1024 * 1024) + "{}"))
        val pending = linkedMapOf(IMAGE to grants.getValue(IMAGE), SEARCH to grants.getValue(SEARCH).copy(applied = 1L))
        val plan = HostServiceInputs(oversizedApp, tts).reconcile(pending, unified = false)
        val errors = mutableMapOf<HostServiceKind, HostServiceSyncFailure>()
        val acks = mutableMapOf<HostServiceKind, ServiceGrant>()
        val written = mutableListOf<HostServiceKind>()
        syncPendingHostServices(plan.grants, plan.payloads, true, mutableSetOf(),
            { kind, text, revision ->
                written += kind
                if (text.length > 1024 * 1024) throw HostFailure("INVALID")
                revision
            }, { kind, grant -> acks[kind] = grant }, { kind, failure -> errors[kind] = failure })
        assertEquals(listOf(IMAGE, SEARCH), written)
        assertEquals(mapOf(IMAGE to HostServiceSyncFailure.INVALID_CONFIGURATION), errors)
        assertEquals(mapOf(SEARCH to grants.getValue(SEARCH)), acks)
        assertTrue(plan.grants.getValue(IMAGE).pending)
    }

    @Test fun rejectingOneRevocationDoesNotBlockAnotherOrRetryItInTheSameRefresh() = runTest {
        val pending = grants.mapValues { (_, grant) -> grant.change(null) }
        val rejected = mutableSetOf<HostServiceKind>()
        val written = mutableListOf<HostServiceKind>()
        val remaining = pending.toMutableMap()
        val failures = mutableMapOf<HostServiceKind, HostServiceSyncFailure>()
        repeat(2) {
            syncPendingHostServices(remaining.toMap(), emptyMap(), false, rejected,
                { kind, _, revision ->
                    written += kind
                    if (kind == SPEECH) throw HostFailure("STALE")
                    revision
                }, { kind, grant -> remaining[kind] = grant }, { kind, failure -> failures[kind] = failure })
        }
        assertEquals(listOf(SPEECH, IMAGE, SEARCH), written)
        assertEquals(mapOf(SPEECH to HostServiceSyncFailure.STALE), failures)
        assertTrue(remaining.getValue(SPEECH).pending)
        assertFalse(remaining.getValue(IMAGE).pending)
        assertFalse(remaining.getValue(SEARCH).pending)
    }

    @Test fun authenticationFailureDoesNotContinueSendingSecretsOrPretendTheServicesWereRejected() = runTest {
        val plan = configured.reconcile(grants.mapValues { (_, grant) -> grant.copy(applied = 1L) }, unified = false)
        val attempted = mutableListOf<HostServiceKind>()
        val error = runCatching {
            syncPendingHostServices(plan.grants, plan.payloads, true, mutableSetOf(),
                { kind, _, _ -> attempted += kind; throw HostFailure("AUTH") },
                { _, _ -> error("Unexpected acknowledgment") }, { _, _ -> error("Unexpected rejection") })
        }.exceptionOrNull()
        assertEquals(listOf(SPEECH), attempted)
        assertEquals("AUTH", (error as? HostFailure)?.code)
    }
}
