package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.KeyPairGenerator
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class FamilyLinkTest {
    @get:Rule val folder = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()
    private val token = id()
    private val owner = id()
    private val model = ProviderModel(id = id(), modelId = "fixture")
    private val provider = ProviderProfile(id = id(), name = "private provider", apiKey = id(), models = listOf(model))
    private val calls = CopyOnWriteArrayList<LlmChatRequest>()
    private val adapter = object : LlmAdapter {
        override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
            calls += request
            return LlmChatResult("linked answer",
                requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"))
        }
    }

    @Test fun `a link admits one task per run id, reports only its status and text, and stops at revocation`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val engine = ServerEngine(store, backgroundScope, adapter)
            fun admin(action: String) = HostRequest(action, engine.serverId, token)
            assertTrue(engine.request(admin("pair")).ok)
            assertTrue(engine.request(admin("sync").copy(itemId = provider.id, provider = provider, revision = 1)).ok)
            assertTrue(engine.request(admin(HOST_COMPACTION_POLICY).copy(compaction = HostCompaction(), revision = 1)).ok)
            assertTrue(engine.request(admin("create").copy(assistantId = owner, name = "Painter", modelId = model.id)).ok)

            val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
            val link = id()
            val public = ClientIdentity.encode(key.public)
            val grant = ClientGrant(link, "Study PC", ClientIdentity.fingerprint(engine.serverId, link, public),
                mapOf(owner to ClientRights()), delegation = true)
            assertTrue(engine.request(admin(FamilyLinkActions.GRANT).copy(text = public, clientGrant = grant)).ok)
            val rpc = ClientConnection(engine.serverId, link, key.private) {
                dispatch(engine, HostWire.json.encodeToString(it).encodeToByteArray())
            }

            assertEquals(listOf(owner), rpc.request(HostRequest(FamilyLinkActions.TARGETS)).familyTargets!!.map { it.id })
            assertFalse(rpc.request(HostRequest("chat", assistantId = owner)).ok)

            val run = id()
            val source = DelegationSource(run, id(), "Planner", DelegationDevice.HOST)
            val delegate = HostRequest(FamilyLinkActions.DELEGATE, assistantId = owner, runId = run,
                text = delegationText("Icon", "Draw an icon"), delegationSource = source, delegationTitle = "Icon")
            // The management pairing cannot impersonate a link, and an unsigned admission never reaches the lane.
            assertFalse(engine.request(admin(FamilyLinkActions.DELEGATE).copy(assistantId = owner, runId = run,
                text = delegate.text, delegationSource = source, delegationTitle = "Icon")).ok)
            assertTrue(rpc.request(delegate).ok)
            assertTrue(rpc.request(delegate).ok)
            assertFalse(rpc.request(delegate.copy(text = "Icon\n\nSomething else")).ok)

            val status = HostRequest(FamilyLinkActions.STATUS, assistantId = owner, runId = run)
            val done = withContext(Dispatchers.Default) {
                withTimeout(7_000) {
                    var reply = rpc.request(status).run!!
                    while (!reply.isTerminalHostedRun) { delay(10); reply = rpc.request(status).run!! }
                    reply
                }
            }
            assertEquals(HostRun(run, "SUCCEEDED", "linked answer"), done)
            assertEquals(1, calls.size)
            // The recipient cannot hand the work on.
            assertTrue(calls.single().tools.none { it.name == DELEGATE_TASK_TOOL || it.name == LIST_ASSISTANTS_TOOL })
            assertTrue(rpc.request(delegate).ok)
            assertEquals(1, calls.size)

            // Another run id of this assistant's ordinary chat is never readable through the link.
            assertFalse(rpc.request(status.copy(runId = id())).ok)

            assertTrue(engine.request(admin(ClientActions.REVOKE).copy(itemId = link)).ok)
            assertFalse(rpc.request(status).ok)
        }
    }

    @Test fun `revoking a link stops the task it handed over`() = runTest {
        val started = CompletableDeferred<Unit>()
        val blocking = object : LlmAdapter {
            override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        ServerStore(folder.newFolder().toPath()).use { store ->
            val engine = ServerEngine(store, backgroundScope, blocking)
            fun admin(action: String) = HostRequest(action, engine.serverId, token)
            assertTrue(engine.request(admin("pair")).ok)
            assertTrue(engine.request(admin("sync").copy(itemId = provider.id, provider = provider, revision = 1)).ok)
            assertTrue(engine.request(admin(HOST_COMPACTION_POLICY).copy(compaction = HostCompaction(), revision = 1)).ok)
            assertTrue(engine.request(admin("create").copy(assistantId = owner, name = "Painter", modelId = model.id)).ok)
            val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
            val link = id()
            val public = ClientIdentity.encode(key.public)
            val grant = ClientGrant(link, "Study PC", ClientIdentity.fingerprint(engine.serverId, link, public),
                mapOf(owner to ClientRights()), delegation = true)
            assertTrue(engine.request(admin(FamilyLinkActions.GRANT).copy(text = public, clientGrant = grant)).ok)
            val rpc = ClientConnection(engine.serverId, link, key.private) {
                dispatch(engine, HostWire.json.encodeToString(it).encodeToByteArray())
            }
            val run = id()
            assertTrue(rpc.request(HostRequest(FamilyLinkActions.DELEGATE, assistantId = owner, runId = run,
                text = delegationText("Icon", "Draw an icon"), delegationTitle = "Icon",
                delegationSource = DelegationSource(run, id(), "Planner", DelegationDevice.HOST))).ok)
            withContext(Dispatchers.Default) { withTimeout(7_000) { started.await() } }

            assertTrue(engine.request(admin(ClientActions.REVOKE).copy(itemId = link)).ok)
            val stopped = withContext(Dispatchers.Default) {
                withTimeout(7_000) {
                    while (true) {
                        val active = engine.request(admin("list")).assistants.single().active
                        if (active == null) break
                        delay(10)
                    }
                    store.runState(owner, run)
                }
            }
            assertEquals("STOPPED", stopped?.status)
        }
    }

    @Test fun `a remote result is recorded on the receipt once and a removed link interrupts what is still owed`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val sender = id()
            val target = id()
            store.create(HostAssistant(sender, "Planner", "m"))
            fun receipt(handoff: String) {
                val original = HostRun(id(), "RUNNING")
                store.begin(sender, AgentMessage(role = MessageRole.USER, content = "Plan"), original)
                val call = ToolCall(id(), DELEGATE_TASK_TOOL, "{}")
                store.publish(sender, original, listOf(AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))))
                store.publish(sender, original, listOf(AgentMessage(role = MessageRole.TOOL, toolName = call.name,
                    toolCallId = call.id, toolStatus = ToolOutcomeStatus.SUCCEEDED,
                    content = """{"ok":true,"id":"$handoff","targetId":"$target","targetName":"Painter","title":"Icon"}""")),
                    handoffId = handoff)
                store.finishRun(sender, original, "SUCCEEDED", "Sent")
            }
            val links = store.familyLinkStore()
            val link = id()
            assertTrue(links.insert(StoredFamilyLink(FamilyLink(link, "Study PC",
                FamilyLinkRoute(id(), "192.168.1.5", 35432, "0".repeat(64)), "fingerprint"), "private", "public")))

            val first = id()
            receipt(first)
            links.queue(sender, first, link, target)
            links.report(sender, first, HostRun(first, "RUNNING"))
            assertEquals("RUNNING", store.handoff(sender, first)!!.status)
            links.report(sender, first, HostRun(first, "SUCCEEDED", "Icon ready"))
            links.report(sender, first, HostRun(first, "FAILED", "late"))
            assertEquals("SUCCEEDED" to "Icon ready", store.handoff(sender, first)!!.let { it.status to it.detail })
            assertTrue(links.outstanding().isEmpty())

            val second = id()
            receipt(second)
            links.queue(sender, second, link, target)
            assertTrue(links.remove(link, "removed"))
            assertEquals("INTERRUPTED", store.handoff(sender, second)!!.status)
            assertTrue(links.links().isEmpty())

            val next = HostRun(id(), "RUNNING")
            store.begin(sender, AgentMessage(role = MessageRole.USER, content = "Next"), next)
            store.finishRun(sender, next, "SUCCEEDED", "ok")
            val notices = store.history(sender).map { it.id }
            assertEquals(1, notices.count { it == delegationResultId(first) })
            assertEquals(1, notices.count { it == delegationResultId(second) })
        }
    }
}
