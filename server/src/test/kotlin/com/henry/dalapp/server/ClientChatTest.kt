package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class ClientChatTest {
    @get:Rule val folder = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()
    private val token = id()
    private val owner = id()
    private val hidden = id()
    private val model = ProviderModel(id = id(), modelId = "fixture")
    private val other = ProviderModel(id = id(), modelId = "different")
    private val provider = ProviderProfile(id = id(), name = "private provider", apiKey = id(), models = listOf(model, other))
    private lateinit var engine: ServerEngine
    private val calls = CopyOnWriteArrayList<LlmChatRequest>()
    private val adapter = object : LlmAdapter {
        override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
            calls += request
            val next = when (request.messages.last().toolName) {
                ToolNames.WRITE -> ToolCall(id(), ToolNames.PRESENT, """{"path":"final.md"}""")
                ToolNames.PRESENT -> null
                else -> ToolCall(id(), ToolNames.WRITE, """{"path":"final.md","content":"work-product"}""")
            }
            return LlmChatResult(if (next == null) "answer" else "", toolCalls = listOfNotNull(next),
                requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"))
        }
    }
    private fun admin(action: String) = HostRequest(action, engine.serverId, token)
    private suspend fun setup(store: ServerStore, scope: CoroutineScope, logins: VpsLogins? = null) {
        engine = ServerEngine(store, scope, adapter, logins = logins)
        assertTrue(engine.request(admin("pair")).ok)
        assertTrue(engine.request(admin("sync").copy(itemId = provider.id, provider = provider, revision = 1)).ok)
        assertTrue(engine.request(admin(HOST_COMPACTION_POLICY).copy(compaction = HostCompaction(), revision = 1)).ok)
        for ((idx, key) in listOf(owner, hidden).withIndex()) {
            assertTrue(engine.request(admin("create").copy(assistantId = key, name = "Friend $idx", modelId = provider.models[idx].id,
                soul = "private rules", identity = "private profile")).ok)
        }
    }

    private data class Device(val id: String, val rpc: ClientConnection) {
        suspend fun request(req: HostRequest) = rpc.request(req)
    }
    private suspend fun device(rights: ClientRights): Device {
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val offer = engine.request(admin(ClientActions.INVITE)).clientDirectory!!.invitation!!
        val request = ClientIdentity.join(engine.serverId, offer, "Companion", key.public, key.private)
        assertTrue(engine.request(request).ok)
        val who = engine.request(admin(ClientActions.DIRECTORY)).clientDirectory!!.applicant!!
        val grant = ClientGrant(offer.id, who.name, who.fingerprint, mapOf(owner to rights))
        val confirm = admin(ClientActions.CONFIRM).copy(clientGrant = grant)
        assertTrue(engine.request(confirm).ok)
        assertTrue(engine.request(confirm).ok) // lost acknowledgement
        return Device(offer.id, ClientConnection(engine.serverId, offer.id, key.private) { req ->
            dispatch(engine, HostWire.json.encodeToString(req).encodeToByteArray())
        })
    }
    private val chat = HostRequest("chat", assistantId = owner)
    private suspend fun Device.sendRequest(): HostRequest {
        val services = request(HostRequest("list")).desktopServices!!
        val head = request(chat)
        val profile = head.assistants.single()
        val selected = services.models.single()
        assertEquals(model.id, selected.id)
        return HostRequest("send", assistantId = owner, runId = id(), text = "ask", modelId = selected.id,
            modelGrant = selected.grant, mode = profile.mode, revision = profile.revision,
            history = HostHistoryRequest(epoch = head.history!!.epoch), compaction = services.compaction)
    }
    private suspend fun await(run: String, status: String): HostRun = withContext(Dispatchers.Default) {
        withTimeout(7_000) {
            val query = admin("run").copy(assistantId = owner, runId = run)
            var receipt = checkNotNull(engine.request(query).run)
            while (receipt.status != status && !receipt.isTerminalHostedRun) {
                delay(10)
                receipt = checkNotNull(engine.request(query).run)
            }
            assertEquals(status, receipt.status)
            receipt
        }
    }

    @Test fun `forced connection cannot claim an empty home or change the bound client even with another signature`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            engine = ServerEngine(store, backgroundScope, adapter)
            val home = engine.serverId
            suspend fun restricted(client: String, req: HostRequest, target: String = home): HostReply =
                dispatchUnix(engine, ("!d1:$target:$client:" + HostWire.json.encodeToString(req)).encodeToByteArray())
            assertEquals("AUTH", restricted(id(), admin("pair")).error)
            assertFalse(engine.paired)
            setup(store, backgroundScope, object : VpsLogins {
                override val access = VpsAccess.READY
                override fun publish(home: String, logins: Map<String, VpsLogin>) = Unit
            })
            val endpoint = FamilyEndpoint("vps.example", 22, home, "SHA256:" + "A".repeat(43), "dalapp")
            val offer = engine.request(admin(ClientActions.VPS_INVITE).copy(itemId = endpoint.vpsBinding!!)).clientDirectory!!.invitation!!
            val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
            val join = ClientIdentity.join(home, offer, "Desk", key.public, key.private)
            assertEquals("AUTH", restricted(offer.id, join).error)
            assertFalse(engine.request(join).ok)
            val ssh = com.henry.dalapp.env.ClientLoginKey.generate()
            val application = VpsApplication.create(FamilyInvite(endpoint, offer), "Desk", key, ssh)
            val forward = admin(ClientActions.VPS_APPLY).copy(text = application.encode())
            assertEquals("AUTH", restricted(offer.id, forward).error)
            assertTrue(engine.request(forward).ok)
            val who = engine.request(admin(ClientActions.DIRECTORY)).clientDirectory!!.applicant!!
            assertEquals(application.checkCode, clientCheckCode(who.fingerprint))
            val grant = ClientGrant(offer.id, who.name, who.fingerprint, mapOf(owner to ClientRights()))
            assertTrue(engine.request(admin(ClientActions.CONFIRM).copy(clientGrant = grant, itemId = endpoint.vpsBinding!!)).ok)
            val second = device(ClientRights(send = true))
            val challenge = HostRequest(ClientActions.CHALLENGE, home, itemId = offer.id)
            assertEquals("AUTH", restricted(second.id, challenge).error)
            assertEquals("AUTH", restricted(offer.id, challenge, id()).error)
            val first = ClientConnection(home, offer.id, key.private) { req ->
                if (req.proof != null) assertEquals("AUTH", restricted(second.id, req).error)
                restricted(offer.id, req)
            }
            assertEquals(offer.id, first.request(HostRequest("list")).clientGrant?.id)
            assertEquals("FORBIDDEN", first.request(second.sendRequest()).error)
            assertEquals("FORBIDDEN", first.request(HostRequest(ClientActions.DIRECTORY)).error)
            assertEquals("AUTH", restricted(offer.id, admin(ClientActions.DIRECTORY)).error)
            assertTrue(engine.request(admin(ClientActions.REVOKE).copy(itemId = offer.id)).ok)
            assertEquals("AUTH", first.request(chat).error)
            assertTrue(second.request(chat).ok)
            val fresh = engine.request(admin(ClientActions.VPS_INVITE).copy(itemId = endpoint.vpsBinding!!)).clientDirectory!!.invitation!!
            val nextKey = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
            val reuse = VpsApplication.create(FamilyInvite(endpoint, fresh), "Again", nextKey, ssh)
            val next = engine.request(forward.copy(text = reuse.encode())).clientDirectory!!.applicant!!
            val retry = grant.copy(id = next.id, name = next.name, fingerprint = next.fingerprint)
            assertEquals("STALE", engine.request(admin(ClientActions.CONFIRM).copy(clientGrant = retry, itemId = endpoint.vpsBinding!!)).error)
            assertTrue(second.request(chat).ok)
        }
    }

    @Test fun `SSH text permission continues the private chat but never registers tools or accepts attachments`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val scope = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
            setup(store, scope, object : VpsLogins {
                override val access = VpsAccess.READY
                override fun publish(home: String, logins: Map<String, VpsLogin>) = Unit
            })
            val home = engine.serverId
            val endpoint = FamilyEndpoint("vps.example", 22, home, "SHA256:" + "A".repeat(43), "dalapp")
            val binding = checkNotNull(endpoint.vpsBinding)
            val offer = engine.request(admin(ClientActions.VPS_INVITE).copy(itemId = binding)).clientDirectory!!.invitation!!
            val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
            val application = VpsApplication.create(FamilyInvite(endpoint, offer), "Phone", key, com.henry.dalapp.env.ClientLoginKey.generate())
            val who = engine.request(admin(ClientActions.VPS_APPLY).copy(text = application.encode())).clientDirectory!!.applicant!!
            val rights = ClientRights(textOnly = true, files = true)
            val grant = ClientGrant(who.id, who.name, who.fingerprint, mapOf(owner to rights))
            assertTrue(engine.request(admin(ClientActions.CONFIRM).copy(itemId = binding, clientGrant = grant)).ok)
            val phone = Device(offer.id, ClientConnection(home, offer.id, key.private) { req ->
                dispatchUnix(engine, ("!d1:$home:${offer.id}:" + HostWire.json.encodeToString(req)).encodeToByteArray())
            })
            val question = phone.sendRequest()
            val ref = HostAttachmentRef(id(), "test.txt", "text/plain", 1L, byteArrayOf(0).inputStream().use(::uploadDigest))
            assertEquals("FORBIDDEN", phone.request(question.copy(attachments = listOf(ref))).error)
            assertEquals("FORBIDDEN", phone.request(HostRequest("upload", assistantId = owner, runId = question.runId, upload = HostUpload(ref))).error)
            assertEquals("FORBIDDEN", phone.request(HostRequest("approve", assistantId = owner, runId = question.runId, approved = true)).error)
            assertTrue(phone.request(question).ok)
            assertTrue(phone.request(question).ok)
            await(question.runId, "SUCCEEDED")
            // The fixture emits a write and a delivery even without definitions. Neither may run.
            assertTrue(calls.isNotEmpty() && calls.all { it.tools.isEmpty() && !it.preset.supportsTools })
            val original = engine.request(admin("chat").copy(assistantId = owner)).messages
            assertEquals(listOf("ask"), original.filter { it.role == MessageRole.USER }.map { it.content })
            assertEquals("answer", original.last().content)
            assertTrue(original.none { it.role == MessageRole.TOOL && it.toolStatus == ToolOutcomeStatus.SUCCEEDED })
            assertFalse(java.nio.file.Files.exists(store.files.directory(owner, "workspace").resolve("final.md")))
            assertEquals(original.map { it.id }, phone.request(chat).messages.map { it.id })
            val normal = device(ClientRights(send = true, stop = true))
            val next = normal.sendRequest()
            assertTrue(normal.request(next).ok)
            await(next.runId, "APPROVAL")
            assertTrue(calls.last().tools.any { it.name == ToolNames.WRITE })
            assertTrue(normal.request(HostRequest("stop", assistantId = owner, runId = next.runId)).ok)
            await(next.runId, "STOPPED")
        }
    }

    @Test fun `private clients share the original chat but cannot reuse authority or inspect raw receipts`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            setup(store, CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job])))
            val reader = device(ClientRights())
            val writer = device(ClientRights(send = true, files = true))
            val reviewer = device(ClientRights(approve = true, stop = true))
            val roster = writer.request(HostRequest("list"))
            assertEquals(owner, roster.assistants.single().id)
            assertTrue(roster.desktopServices!!.models.single().provider.isEmpty())
            assertNull(roster.clientDirectory)
            assertEquals(writer.id, roster.clientGrant!!.id)
            val wire = HostWire.json.encodeToString(roster)
            listOf(hidden, other.id, token, provider.apiKey, provider.name, reviewer.id, reader.id).forEach { assertFalse(wire.contains(it)) }
            assertEquals(2, engine.request(admin("list")).assistants.size)
            assertEquals(3, engine.request(admin(ClientActions.DIRECTORY)).clientDirectory!!.clients.size)
            for (action in listOf("pair", "sync", "service", "user", "memoryPull", "approveFake", "groupSend", "delete", "create",
                "tasks", "delegationLog", "workspaceRead", "privateMemoryRead", HostHistoryActions.CLEAR) + ClientActions.management) {
                assertEquals(action, "FORBIDDEN", writer.request(chat.copy(action = action)).error)
            }
            assertEquals("AUTH", engine.request(HostRequest(ClientActions.INVITE, engine.serverId), HostPeer.LOCAL_WINDOWS_USER).error)
            assertEquals("FORBIDDEN", reader.request(chat.copy(assistantId = hidden)).error)
            assertEquals("FORBIDDEN", writer.request(chat.copy(groupId = id())).error)
            val send = writer.sendRequest()
            assertEquals("FORBIDDEN", reader.request(send).error)
            assertEquals("FORBIDDEN", writer.request(send.copy(userGrant = 1)).error)
            assertEquals("STALE", writer.request(send.copy(modelGrant = HostModelGrant(provider.id, 2))).error)
            assertEquals("COMPACTION_STALE", writer.request(send.copy(compaction = null)).error)
            val bytes = "uploaded".encodeToByteArray()
            val ref = HostAttachmentRef(id(), "record.txt", "text/plain", bytes.size.toLong(), bytes.inputStream().use(::uploadDigest))
            val part = HostRequest("upload", assistantId = owner, runId = send.runId,
                upload = HostUpload(ref, data = Base64.getEncoder().encodeToString(bytes)))
            assertTrue(writer.request(part).upload!!.complete)
            val otherClient = device(ClientRights(send = true, files = true))
            val question = send.copy(attachments = listOf(ref))
            assertEquals("FILE_UNAVAILABLE", otherClient.request(question).error)
            assertTrue(writer.request(question).ok)
            assertTrue(writer.request(question).ok)
            assertEquals("INVALID", otherClient.request(question).error)
            val pending = await(send.runId, "APPROVAL")
            assertEquals(1, calls.size)
            assertArrayEquals(bytes, calls.single().messages.last { it.role == MessageRole.USER }.attachments.single().contentSource!!.invoke())
            val waiting = reader.request(chat)
            val active = waiting.assistants.single().active!!
            assertEquals("APPROVAL", active.status)
            assertTrue(active.approvalId.isEmpty() && active.preview.isEmpty())
            assertNull(active.approvalCall)
            assertTrue(waiting.messages.all { it.attachments.isEmpty() })
            assertEquals(pending.approvalId, reviewer.request(chat).assistants.single().active!!.approvalId)
            val decision = HostRequest("approve", assistantId = owner, runId = send.runId, approvalId = pending.approvalId, approved = true)
            assertEquals("FORBIDDEN", writer.request(decision).error)
            assertEquals("FORBIDDEN", reader.request(HostRequest("stop", assistantId = owner, runId = send.runId)).error)
            assertTrue(reviewer.request(decision).ok)
            assertEquals("STALE", engine.request(decision.copy(serverId = engine.serverId, token = token, approved = false)).error)
            await(send.runId, "SUCCEEDED")
            val original = engine.request(admin("chat").copy(assistantId = owner))
            val visible = reader.request(chat)
            assertEquals(original.messages.map { it.id }, visible.messages.map { it.id })
            assertEquals(listOf("ask", "answer"), visible.messages.map { it.content }.filter { it.isNotBlank() })
            assertFalse(HostWire.json.encodeToString(visible).contains("private rules"))
            assertTrue(visible.messages.all { it.toolCalls.isEmpty() && it.thoughts.isEmpty() && it.providerPayloadJson == null })
            val delivery = writer.request(chat).messages.single { it.toolName == ToolNames.PRESENT }
            val fetch = HostRequest("download", assistantId = owner, download = HostFileRequest(delivery.id, 0))
            assertEquals("FORBIDDEN", reader.request(fetch).error)
            assertEquals("work-product", Base64.getDecoder().decode(writer.request(fetch).file!!.data).decodeToString())
            val write = original.messages.single { it.toolName == ToolNames.WRITE }
            assertEquals("FILE_UNAVAILABLE", writer.request(fetch.copy(download = HostFileRequest(write.id, 0))).error)
            assertEquals("FILE_UNAVAILABLE", writer.request(fetch.copy(download = HostFileRequest(attachmentId = ref.id))).error)
            assertEquals("FORBIDDEN", writer.request(fetch.copy(download = HostFileRequest(delivery.id, 0, taskRunId = id()))).error)
            assertEquals(3, calls.size)
            assertEquals(writer.id, store.runClient(owner, send.runId))
        }
    }

    @Test fun `only a committed matching delivery is readable even when its opener is on another page`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            setup(store, backgroundScope)
            val reader = device(ClientRights())
            val run = HostRun(id(), "RUNNING")
            val call = ToolCall(id(), DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"only-visible-answer"}""", id())
            val opener = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call), providerPayloadJson = "hidden")
            val row = AgentMessage(role = MessageRole.TOOL, toolCallId = call.wireId(), toolName = call.name,
                toolStatus = ToolOutcomeStatus.SUCCEEDED, content = "private receipt")
            val second = row.copy(id = id(), toolCallId = call.id)
            val failed = row.copy(id = id(), toolStatus = ToolOutcomeStatus.FAILED)
            store.begin(owner, AgentMessage(role = MessageRole.USER, content = "user"), run)
            store.publish(owner, run.copy(status = "SUCCEEDED"), listOf(opener, row, second,
                opener.copy(id = id()), failed, row.copy(id = id())), finished = true)
            val page = reader.request(chat.copy(after = 2))
            assertEquals(3L, page.firstSequence)
            assertEquals(7L, page.lastSequence)
            assertEquals(row.id, page.messages.first().id)
            assertEquals(listOf("only-visible-answer"), page.messages.map { it.content }.filter { it.isNotEmpty() })
            assertTrue(page.messages.all { it.toolCalls.isEmpty() && it.toolCallId == null && it.providerPayloadJson == null })
        }
    }

    @Test fun `revocation fences a waiting poll and does not cancel admitted work or other keys across restart`() = runTest {
        val root = folder.newFolder().toPath()
        lateinit var reader: Device
        lateinit var writer: Device
        lateinit var send: HostRequest
        ServerStore(root).use { store ->
            setup(store, CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job])))
            reader = device(ClientRights(stop = true))
            writer = device(ClientRights(send = true))
            send = writer.sendRequest()
            assertTrue(writer.request(send).ok)
            val active = await(send.runId, "APPROVAL")
            val page = writer.request(chat)
            val poll = async(start = CoroutineStart.UNDISPATCHED) {
                writer.request(chat.copy(after = page.lastSequence, changeToken = page.changeToken, waitMillis = 10_000))
            }
            assertFalse(poll.isCompleted)
            assertTrue(engine.request(admin(ClientActions.REVOKE).copy(itemId = writer.id)).ok)
            assertEquals("AUTH", writer.request(send).error)
            assertEquals(active.id, reader.request(chat).assistants.single().active!!.id)
            assertTrue(reader.request(HostRequest("stop", assistantId = owner, runId = active.id)).ok)
            await(active.id, "STOPPED")
            assertEquals(HostReply(false, "AUTH"), poll.await())
        }
        ServerStore(root).use { store ->
            engine = ServerEngine(store, backgroundScope, adapter)
            assertEquals(token, store.config().token)
            assertEquals("AUTH", writer.request(chat).error)
            assertEquals(reader.id, engine.request(admin(ClientActions.DIRECTORY)).clientDirectory!!.clients.single().id)
            assertEquals(send.text, reader.request(chat).messages.first().content)
            assertEquals(writer.id, store.runClient(owner, send.runId))
            assertEquals(1, calls.size)
        }
    }
}
