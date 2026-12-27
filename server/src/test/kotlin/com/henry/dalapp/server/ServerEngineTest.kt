package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.ShellExecResult
import com.henry.dalapp.env.PreparedCommand
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.copyTo
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.host.HostHistoryRequest
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostPhoneEdit
import com.henry.dalapp.host.PhoneProposal
import com.henry.dalapp.host.phoneProposal
import com.henry.dalapp.host.HostModelGrant
import com.henry.dalapp.host.HostDefaultModel
import com.henry.dalapp.host.HOST_DEFAULT_MODEL
import com.henry.dalapp.host.selectModelRequest
import com.henry.dalapp.host.HostCompaction
import com.henry.dalapp.host.HOST_COMPACTION_POLICY
import com.henry.dalapp.host.LOCAL_SHUTDOWN
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostTask
import com.henry.dalapp.tasks.TaskRepeat
import com.henry.dalapp.tasks.TaskTiming
import com.henry.dalapp.host.HostWire
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class ServerEngineTest {
    @get:Rule val folder = TemporaryFolder()

    private val model = ProviderModel(id = "model", modelId = "test")
    private val provider = ProviderProfile(id = "provider", name = "Test service", apiKey = "private-test-key", models = listOf(model))
    private val deliveryConfig = DeliverResponseConfig(enabled = true, workRequirements = "Use one sentence.")
    private val token = uuid()
    private val openedStores = mutableListOf<ServerStore>()
    private fun open(root: java.nio.file.Path = folder.newFolder().toPath()) = ServerStore(root).also(openedStores::add)

    @org.junit.After fun closeStores() = openedStores.forEach { it.close() }

    @Test fun `only the local window can stop the host for an upgrade`() = runTest {
        val stops = java.util.concurrent.atomic.AtomicInteger()
        val engine = ServerEngine(open(), backgroundScope, fake { response(it, "Done") }, onShutdown = { stops.incrementAndGet() })
        val serverId = engine.request(HostRequest("ping")).serverId
        val phone = setup(engine)
        val stop = HostRequest(LOCAL_SHUTDOWN, serverId)
        assertFalse(engine.request(phone.copy(action = LOCAL_SHUTDOWN)).ok)
        assertEquals("AUTH", engine.request(stop.copy(serverId = uuid()), HostPeer.LOCAL_WINDOWS_USER).error)
        assertEquals(0, stops.get())
        assertTrue(engine.request(stop, HostPeer.LOCAL_WINDOWS_USER).ok)
        assertEquals(1, stops.get())
    }

    @Test fun `local window joins the same chat but cannot register a phone or replace its grants`() = runTest {
        val store = open()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { calls.incrementAndGet(); response(it, "Done") })
        suspend fun local(request: HostRequest) = dispatch(engine, HostWire.json.encodeToString(request).encodeToByteArray(),
            HostPeer.LOCAL_WINDOWS_USER)
        val serverId = engine.request(HostRequest("ping")).serverId
        val roster = HostRequest("list", serverId)
        assertTrue(local(roster).ok)
        assertEquals("AUTH", local(roster.copy(action = "pair", token = uuid())).error)
        assertTrue(store.config().token.isEmpty())
        assertEquals("AUTH", local(roster.copy(serverId = uuid())).error)
        val forged = HostWire.json.encodeToString(roster).dropLast(1) + ",\"peer\":\"LOCAL_WINDOWS_USER\"}"
        assertFalse(dispatch(engine, forged.encodeToByteArray()).ok)
        val phone = setup(engine)
        assertEquals("AUTH", local(phone.copy(action = "list")).error)
        for (action in listOf("sync", "user", "skill", "mcp", "service", "memoryPull", "memoryAck", HOST_COMPACTION_POLICY)) {
            assertEquals(action, "AUTH", local(roster.copy(action = action, revision = 2, itemId = provider.id)).error)
        }
        assertEquals(1L, store.config().providers.getValue(provider.id).revision)
        val create = phone.copy(action = "create", assistantId = uuid(), name = "Local", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val run = create.copy(action = "send", runId = uuid(), text = "One request")
        assertTrue(local(run.copy(token = "")).ok)
        assertTrue(engine.request(run).ok)
        awaitRun(engine, run, "SUCCEEDED")
        val chat = create.copy(action = "chat", after = 0)
        val messages = engine.request(chat).messages
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), messages.map { it.role })
        assertEquals(messages, local(chat.copy(token = "")).messages)
        assertEquals(1, calls.get())
    }

    @Test fun `name only creation uses only a confirmed default and never rebinds on retry`() = runTest {
        val store = open()
        val adapter = fake { error("No model call during setup") }
        val engine = ServerEngine(store, backgroundScope, adapter)
        val base = setup(engine).copy(modelGrant = null)
        val create = base.copy(action = "create", assistantId = uuid(), name = "Friend")
        val unbound = engine.request(create).assistants.single()
        assertTrue(unbound.modelId.isEmpty())
        assertTrue(engine.request(create.copy(action = "chat")).messages.isEmpty())
        assertEquals("MODEL_UNAVAILABLE", engine.request(create.copy(action = "send", runId = uuid(), text = "not sent")).error)
        val other = model.copy(id = "other", modelId = "other-model")
        val models = base.copy(action = "sync", itemId = provider.id, revision = 2,
            provider = provider.copy(models = listOf(model, other)))
        assertTrue(engine.request(models).ok)
        val choice = HostDefaultModel(other.id, HostModelGrant(provider.id, 2))
        val sync = base.copy(action = HOST_DEFAULT_MODEL, revision = 1, defaultModel = choice)
        assertEquals("AUTH", engine.request(sync.copy(token = ""), HostPeer.LOCAL_WINDOWS_USER).error)
        assertEquals("INVALID", engine.request(sync.copy(defaultModel = choice.copy(grant = null))).error)
        assertTrue(engine.request(sync).ok)
        assertTrue(engine.request(sync).ok)
        assertEquals("STALE", engine.request(sync.copy(defaultModel = HostDefaultModel())).error)
        assertEquals(unbound, engine.request(create).assistants.single())
        val reopened = ServerEngine(store, backgroundScope, adapter)
        val localCreate = create.copy(token = "", assistantId = uuid())
        val chosen = reopened.request(localCreate, HostPeer.LOCAL_WINDOWS_USER).assistants.single()
        assertEquals(other.id, chosen.modelId)
        val ambiguous = provider.copy(id = "different", models = listOf(other))
        val duplicate = models.copy(itemId = ambiguous.id, provider = ambiguous, revision = 1)
        assertTrue(reopened.request(duplicate).ok)
        assertTrue(reopened.request(create.copy(assistantId = uuid())).assistants.single().modelId.isEmpty())
        assertTrue(reopened.request(duplicate.copy(provider = null, revision = 2)).ok)
        assertTrue(reopened.request(models.copy(revision = 3)).ok)
        assertTrue(reopened.request(create.copy(assistantId = uuid())).assistants.single().modelId.isEmpty())
        assertEquals(chosen, reopened.request(localCreate, HostPeer.LOCAL_WINDOWS_USER).assistants.single())
        assertTrue(reopened.request(sync.copy(revision = 2, defaultModel = HostDefaultModel())).ok)
        assertEquals(HostDefaultModel(), store.config().defaultModel.item)
        assertTrue(store.activeRuns().isEmpty())
    }

    @Test fun `phone and local window select one friend model with exact revision and current grant without sending`() = runTest {
        val store = open()
        val engine = ServerEngine(store, backgroundScope, fake { error("No model call on selection") })
        val phone = setup(engine).copy(modelGrant = null)
        val other = model.copy(id = "other", modelId = "other-model")
        assertTrue(engine.request(phone.copy(action = "sync", itemId = provider.id, revision = 2,
            provider = provider.copy(models = listOf(model, other)))).ok)
        val create = phone.copy(action = "create", assistantId = uuid(), name = "Private", mode = ApprovalMode.AUTO,
            identity = "identity", soul = "soul")
        val owner = engine.request(create).assistants.single()
        val grant = HostModelGrant(provider.id, 2)
        val select = owner.selectModelRequest(other.id, grant).copy(serverId = engine.serverId)
        suspend fun local(request: HostRequest) = engine.request(request, HostPeer.LOCAL_WINDOWS_USER)
        assertEquals("AUTH", local(select.copy(serverId = uuid())).error)
        assertEquals("STALE", local(select.copy(modelGrant = null)).error)
        assertEquals("STALE", local(select.copy(modelGrant = grant.copy(revision = 1))).error)
        assertEquals("STALE", local(select.copy(revision = select.revision + 1)).error)
        assertEquals("STALE", engine.request(create.copy(action = "update", revision = 1, modelId = other.id)).error)
        val selected = local(select).assistants.single()
        assertEquals(owner.copy(modelId = other.id, revision = 1), selected)
        val chat = phone.copy(action = "chat", assistantId = owner.id)
        assertEquals(selected, engine.request(chat).assistants.single())
        assertEquals("STALE", engine.request(select.copy(token = token, modelId = model.id)).error)
        val back = selected.selectModelRequest(model.id, grant).copy(serverId = engine.serverId, token = token)
        assertEquals(owner.copy(modelId = model.id, revision = 2), engine.request(back).assistants.single())
        val fromWindow = local(chat.copy(token = ""))
        assertEquals(model.id, fromWindow.assistants.single().modelId)
        assertTrue(fromWindow.messages.isEmpty())
        assertTrue(store.activeRuns().isEmpty())
    }

    @Test fun `desktop weekly report upload decision delivery and phone revision use one private transcript`() = runTest {
        val store = open()
        val bytes = "source record".encodeToByteArray()
        val calls = java.util.concurrent.CopyOnWriteArrayList<LlmChatRequest>()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            calls.add(request)
            val q = request.messages.last { it.role == MessageRole.USER }
            val result = if (q.content == "first") "full report" else "short"
            when (request.messages.last().toolName) {
                ToolNames.WRITE -> response(request, "", listOf(ToolCall(uuid(), ToolNames.PRESENT, """{"path":"week.md"}""")))
                ToolNames.PRESENT -> response(request, result)
                else -> response(request, "", listOf(ToolCall(uuid(), ToolNames.WRITE, """{"path":"week.md","content":"$result"}""")))
            }
        })
        val phone = setup(engine)
        val id = uuid()
        val base = HostRequest("list", engine.serverId, assistantId = id)
        suspend fun local(request: HostRequest) = dispatch(engine, HostWire.json.encodeToString(request).encodeToByteArray(), HostPeer.LOCAL_WINDOWS_USER)
        val roster = local(base)
        val services = checkNotNull(roster.desktopServices)
        val target = services.models.single()
        assertEquals(phone.modelGrant, target.grant)
        assertFalse(HostWire.json.encodeToString(roster).contains(provider.apiKey))
        assertFalse(HostWire.json.encodeToString(roster).contains(token))
        assertNull(engine.request(phone.copy(action = "list")).desktopServices)
        val create = base.copy(action = "create", modelId = target.id, name = "小林", modelGrant = target.grant)
        assertEquals("STALE", local(create.copy(modelGrant = null)).error)
        assertEquals("STALE", local(create.copy(modelGrant = target.grant.copy(revision = target.grant.revision + 1))).error)
        assertTrue(local(base).assistants.isEmpty())
        assertTrue(local(create).ok)
        val first = base.copy(action = "send", runId = uuid(), modelId = target.id, modelGrant = target.grant,
            text = "first", compaction = services.compaction)
        val ref = com.henry.dalapp.host.HostAttachmentRef(uuid(), "record.txt", "text/plain", bytes.size.toLong(),
            bytes.inputStream().use(::uploadDigest))
        val part = first.copy(action = "upload", upload = com.henry.dalapp.host.HostUpload(ref, 0, java.util.Base64.getEncoder().encodeToString(bytes)))
        assertTrue(local(part).upload?.complete == true)
        val send = first.copy(attachments = listOf(ref))
        val mobile = first.copy(token = token)
        val twin = async(Dispatchers.IO) { engine.request(send.copy(token = token)) }
        assertTrue(local(send).ok)
        assertTrue(twin.await().ok)
        val pending = awaitRun(engine, mobile, "APPROVAL")
        assertEquals("BUSY", engine.request(mobile.copy(runId = uuid())).error)
        val chat = base.copy(action = "chat")
        val decision = first.copy(action = "approve", text = "", approvalId = pending.approvalId, approved = true)
        val waiting = local(chat).assistants.single()
        assertEquals(pending.approvalId, waiting.active?.approvalId)
        assertEquals("BUSY", local(waiting.selectModelRequest(target.id, target.grant).copy(serverId = engine.serverId)).error)
        assertTrue(local(decision).ok)
        assertEquals("STALE", engine.request(decision.copy(token = token, approved = false)).error)
        awaitRun(engine, mobile, "SUCCEEDED")
        assertArrayEquals(bytes, calls.first().messages.last { it.role == MessageRole.USER }.attachments.single().contentSource?.invoke())
        suspend fun readDelivery(): String {
            val page = local(chat)
            assertEquals(page.messages, engine.request(chat.copy(token = token)).messages)
            val receipt = page.messages.last { it.toolName == ToolNames.PRESENT }
            val output = java.io.ByteArrayOutputStream()
            HostFileRequest(receipt.id, 0).copyTo(output) { spec -> checkNotNull(local(base.copy(action = "download", download = spec)).file) }
            return output.toString(Charsets.UTF_8)
        }
        assertEquals("full report", readDelivery())
        val followUp = mobile.copy(runId = uuid(), text = "revise")
        assertTrue(engine.request(followUp).ok)
        val next = awaitRun(engine, followUp, "APPROVAL")
        assertEquals("STALE", local(decision).error)
        assertTrue(engine.request(followUp.copy(action = "approve", text = "", approved = true, approvalId = next.approvalId)).ok)
        awaitRun(engine, followUp, "SUCCEEDED")
        assertEquals("short", readDelivery())
        assertEquals(listOf("first", "revise"), local(chat).messages.filter { it.role == MessageRole.USER }.map { it.content })
        assertTrue(calls.last().messages.any { it.role == MessageRole.ASSISTANT && it.content == "full report" })
        assertEquals(6, calls.size)
    }

    @Test fun `sync versions survive reopen, stale retry cannot restore a revoked service`() = runTest {
        val store = open()
        val engine = ServerEngine(store, backgroundScope, fake { response(it, "Done") })
        val ping = engine.request(HostRequest("ping"))
        val serverId = ping.serverId
        assertEquals(ProviderType.entries.map { it.name }, ping.protocols)
        assertEquals("AUTH", engine.request(HostRequest("list", serverId, token)).error)
        assertTrue(engine.request(HostRequest("pair", serverId, token)).ok)
        assertTrue(engine.request(HostRequest("pair", serverId, token)).ok)
        assertEquals("AUTH", engine.request(HostRequest("pair", serverId, uuid())).error)
        val upload = HostRequest("sync", serverId, token, itemId = provider.id, revision = 1, provider = provider)
        assertEquals(1L, engine.request(upload).revision)
        assertEquals(serverId, engine.request(upload).serverId)
        assertEquals("STALE", engine.request(upload.copy(provider = provider.copy(apiKey = "other"))).error)
        val unknown = HostWire.json.encodeToString(upload.copy(revision = 2))
            .replace(ProviderType.OPENAI_COMPATIBLE.name, "NEW_MODEL_PROTOCOL")
        assertEquals("UNSUPPORTED", dispatch(engine, unknown.encodeToByteArray()).error)
        val create = HostRequest("create", serverId, token, assistantId = uuid(), name = "老陈", modelId = model.id)
        assertTrue(engine.request(create).ok)
        assertEquals(3L, engine.request(upload.copy(revision = 3, provider = null)).revision)
        val reopened = ServerEngine(store, backgroundScope, fake { error("No generation during boot") })
        assertEquals("STALE", reopened.request(upload.copy(revision = 2)).error)
        assertEquals(3L, reopened.request(upload.copy(revision = 3, provider = null)).revision)
        assertEquals("MODEL_UNAVAILABLE", reopened.request(create.copy(action = "send", runId = uuid(), text = "Start")).error)
        assertEquals(listOf(create.assistantId), reopened.request(create.copy(action = "list")).assistants.map { it.id })
        assertNull(store.config().providers.getValue(provider.id).item)
    }

    @Test fun `assistant roster shows an idle peer whose model was revoked`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done")
            else response(request, "", listOf(ToolCall("roster", LIST_ASSISTANTS_TOOL, "{}")))
        })
        val base = setup(engine)
        val sender = base.copy(action = "create", assistantId = uuid(), name = "Sender", modelId = model.id)
        val peerModel = model.copy(id = "peer-model")
        val peerService = provider.copy(id = "peer-service", models = listOf(peerModel))
        val share = base.copy(action = "sync", itemId = peerService.id, revision = 1, provider = peerService)
        assertTrue(engine.request(share).ok)
        val peer = sender.copy(assistantId = uuid(), name = "Peer", modelId = peerModel.id)
        assertTrue(engine.request(sender).ok)
        assertTrue(engine.request(peer).ok)
        assertTrue(engine.request(share.copy(revision = 2, provider = null)).ok)
        val run = sender.copy(action = "send", runId = uuid(), text = "Check peer status")
        assertTrue(engine.request(run).ok)
        awaitRun(engine, run, "SUCCEEDED")
        val roster = store.history(sender.assistantId).single { it.role == MessageRole.TOOL && it.toolName == LIST_ASSISTANTS_TOOL }
        val peerStatus = AgentJson.parseToJsonElement(roster.content).jsonObject.getValue("assistants").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(peer.assistantId), peerStatus["id"])
        assertEquals(JsonPrimitive("idle"), peerStatus["activity"])
        assertEquals(JsonPrimitive("local"), peerStatus["connection"])
        assertEquals(JsonPrimitive(false), peerStatus["can_delegate"])
        assertEquals(JsonPrimitive("model_unavailable"), peerStatus["reason"])
    }

    @Test fun `service grants are paired, scoped, independently revoked and cannot be replayed`() = runTest {
        val store = open()
        val engine = ServerEngine(store, backgroundScope, fake { error("No generation during sync") })
        val base = setup(engine)
        val request = base.copy(action = "service", itemId = "search", revision = 1,
            text = """{"search":{"provider":"EXA","apiKey":"search-key"}}""")
        assertEquals("AUTH", engine.request(request.copy(token = uuid())).error)
        assertEquals("INVALID", engine.request(request.copy(itemId = "speech")).error)
        assertEquals("INVALID", engine.request(request.copy(text = """{"search":{"provider":"EXA","apiKey":"search-key","profiles":{"TAVILY":{"apiKey":"unused"}}}}""")).error)
        assertEquals("INVALID", engine.request(request.copy(text = """{"search":{"provider":"EXA","apiKey":"search-key"},"web":true}""")).error)
        assertEquals("INVALID", engine.request(request.copy(itemId = "unrecognized", text = "")).error)
        assertTrue(engine.request(request).ok)
        assertTrue(engine.request(request).ok)
        val web = base.copy(action = "service", itemId = "web", revision = 1, text = """{"web":true}""")
        assertTrue(engine.request(web).ok)
        val revoke = request.copy(revision = 2, text = "")
        assertTrue(engine.request(revoke).ok)
        val restored = ServerEngine(store, backgroundScope, fake { error("No generation during sync") })
        assertEquals("STALE", restored.request(request).error)
        assertTrue(restored.request(revoke).ok)
        assertNull(store.config().services.getValue("search").item)
        assertTrue(store.config().services.getValue("web").item?.web == true)
    }

    @Test fun `changing an existing tool grant invalidates old running snapshots`() {
        val store = open()
        val sharing = ServerSharing(store)
        assertTrue(sharing.sync(HostRequest("sync", itemId = provider.id, revision = 1, provider = provider)).ok)
        val web = HostRequest("service", itemId = "web", text = """{"web":true}""", revision = 1)
        assertTrue(sharing.sync(web).ok)
        val job = kotlinx.coroutines.Job()
        assertNull(sharing.admit("assistant", model.id, sharing.config.grant(model.id)) { config, _ ->
            assertTrue(config.services.getValue("web").item?.web == true)
            job
        })
        assertTrue(sharing.sync(web).ok)
        assertFalse(job.isCancelled)
        // Same payload may be a new authorization after an offline revoke and re-share.
        assertTrue(sharing.sync(web.copy(revision = 3)).ok)
        assertTrue(job.isCancelled)
    }

    @Test fun `sharing is separate from pairing and revocation stops a pending shared write`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val inputs = java.util.concurrent.ConcurrentLinkedQueue<LlmChatRequest>()
        val engine = ServerEngine(store, worker, fake { request ->
            inputs.add(request)
            if (request.messages.last { it.role == MessageRole.USER }.content == "edit") response(request, "", listOf(ToolCall("write", "write",
                """{"scope":"shared","path":"draft.md","content":"pending"}""")))
            else response(request, "Done")
        })
        val base = setup(engine)
        val read = base.copy(action = "memoryPull", revision = 1, approved = true)
        assertEquals("AUTH", engine.request(read.copy(token = uuid())).error)
        val assistant = base.copy(action = "create", assistantId = uuid(), name = "A", modelId = model.id)
        assertTrue(engine.request(assistant).ok)
        val ask = assistant.copy(action = "send", runId = uuid(), text = "before")
        assertTrue(engine.request(ask).ok)
        awaitRun(engine, ask, "SUCCEEDED")
        val token = engine.request(read).changeToken
        val text = com.henry.dalapp.host.encodeSharedMemory(mapOf("topic-032.md" to "body-452"))
        val page = com.henry.dalapp.host.MemoryPage.slice(text, 0, com.henry.dalapp.host.contentDigest(text))
        val roster = engine.request(base.copy(action = "list"))
        assertTrue(engine.request(read.copy(action = "memoryPush", changeToken = token, memory = page)).ok)
        val changed = engine.request(base.copy(action = "list", changeToken = roster.changeToken))
        assertEquals(roster.changeToken, changed.changeToken)
        assertTrue(changed.assistants.isEmpty())
        assertTrue(changed.revision > roster.revision)
        val edit = ask.copy(runId = uuid(), text = "edit")
        assertTrue(engine.request(edit).ok)
        val waiting = awaitRun(engine, edit, "APPROVAL")
        assertFalse("topic-032.md" in inputs.first().systemPrompt)
        assertTrue("topic-032.md" in inputs.last().systemPrompt)
        assertFalse("body-452" in inputs.last().systemPrompt)
        assertTrue(engine.request(read.copy(revision = 2, approved = false)).ok)
        awaitRun(engine, edit, "INTERRUPTED")
        assertFalse(engine.request(edit.copy(action = "approve", approved = true, approvalId = waiting.approvalId)).ok)
        assertTrue(store.replica().item!!.current().isEmpty())
    }

    @Test fun `independent handoffs stop and approve only the exact active run`() = runTest {
        val store = open()
        val fake = fake { request ->
            val question = request.messages.lastOrNull { it.role == MessageRole.USER }!!.content
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Finished $question")
            else response(request, "", listOf(ToolCall("write", "write",
                """{"scope":"memory","path":"private.md","content":"$question"}""")))
        }
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake)
        val base = setup(engine)
        val a = base.copy(action = "create", assistantId = uuid(), name = "同名", modelId = model.id)
        val b = a.copy(assistantId = uuid())
        engine.request(a)
        engine.request(b)
        val ra = a.copy(action = "send", runId = uuid(), text = "research")
        val rb = b.copy(action = "send", runId = uuid(), text = "artwork")
        val phone = uuid()
        fun delegated(req: HostRequest) = req.copy(delegationSource = DelegationSource(req.runId, phone, "小白", DelegationDevice.PHONE))
        assertEquals("RUNNING", engine.request(delegated(ra)).run?.status)
        assertEquals("RUNNING", engine.request(delegated(rb)).run?.status)
        assertEquals("BUSY", engine.request(ra.copy(runId = uuid())).error)
        val aApproval = awaitRun(engine, ra, "APPROVAL")
        val bApproval = awaitRun(engine, rb, "APPROVAL")
        assertEquals("", store.run(a.assistantId, ra.runId)?.state?.preview)
        assertTrue(aApproval.approvalId.isNotEmpty())
        assertEquals("STALE", engine.request(ra.copy(action = "approve", approvalId = bApproval.approvalId, approved = true)).error)
        assertTrue(engine.request(rb.copy(action = "stop")).ok)
        assertTrue(engine.request(ra.copy(action = "approve", text = "", approvalId = aApproval.approvalId, approved = true)).ok)
        val result = awaitRun(engine, ra, "SUCCEEDED")
        assertEquals("Finished research", result.detail)
        assertEquals(result, engine.request(delegated(ra)).run)
        assertEquals("INVALID", engine.request(ra).error)
        assertEquals("INVALID", engine.request(delegated(ra).copy(text = "Not the same request")).error)
        awaitRun(engine, rb, "STOPPED")
        assertEquals("research", Files.readString(store.files.directory(a.assistantId, "memory").resolve("private.md")))
        assertFalse(Files.exists(store.files.directory(b.assistantId, "memory").resolve("private.md")))
        assertTrue(engine.request(rb.copy(action = "chat")).messages.isEmpty())
        val journal = engine.request(rb.copy(action = "delegationLog"))
        assertEquals("STOPPED", journal.run?.status)
        assertEquals(listOf("artwork"), journal.messages.filter { it.role == MessageRole.USER }.map { it.content })
    }

    @Test fun `phone delegation is bound to the original question and cannot claim a peer return channel`() = runTest {
        val root = folder.newFolder().toPath()
        val store = open(root)
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val requests = java.util.concurrent.CopyOnWriteArrayList<LlmChatRequest>()
        val adapter = fake { request -> requests.add(request); response(request, "Done") }
        val engine = ServerEngine(store, worker, adapter)
        val target = setup(engine).copy(action = "create", assistantId = uuid(), name = "Reviewer", modelId = model.id)
        assertTrue(engine.request(target).ok)
        val run = target.copy(action = "send", runId = uuid(), text = "Check the report")
        val from = DelegationSource(run.runId, uuid(), "Sender", DelegationDevice.PHONE)
        val delegated = run.copy(delegationSource = from, delegationTitle = "Report review")
        suspend fun send(req: HostRequest) = dispatch(engine, HostWire.json.encodeToString(req).encodeToByteArray())
        assertEquals("UNSUPPORTED", send(delegated.copy(version = 3)).error)
        assertEquals("INVALID", send(delegated.copy(action = "schedule")).error)
        for (invalid in listOf(from.copy(device = DelegationDevice.SERVER), from.copy(delegationId = uuid()),
            from.copy(assistantId = ""), from.copy(assistantName = "\n"))) {
            assertEquals("INVALID", send(run.copy(delegationSource = invalid)).error)
        }
        assertTrue(store.history(target.assistantId).isEmpty())
        assertEquals(from.assistantName, send(delegated).run?.issuer)
        val result = awaitRun(engine, run, "SUCCEEDED")
        assertFalse(requests.single().tools.any { it.name == DELEGATE_TASK_TOOL || it.name == CANCEL_CONTINUATIONS_TOOL })
        assertEquals(from, requests.single().messages.single().delegationSource)
        assertEquals("INVALID", send(run.copy(delegationSource = from.copy(assistantId = uuid()))).error)
        assertEquals("INVALID", send(run.copy(delegationSource = from.copy(assistantName = "Changed"))).error)
        assertEquals("INVALID", send(delegated.copy(delegationTitle = "Changed title")).error)
        store.close()
        val reopened = ServerEngine(open(root), worker, adapter)
        assertEquals(result, reopened.request(delegated).run)
        assertTrue(reopened.request(target.copy(action = "chat")).messages.isEmpty())
        val indexed = reopened.request(target.copy(action = "delegationRuns")).taskRuns.single()
        assertEquals(run.runId, indexed.id)
        assertEquals(delegated.delegationTitle, indexed.delegationTitle)
        val question = reopened.request(run.copy(action = "delegationLog")).messages.first()
        assertEquals(from, question.delegationSource)
        assertEquals(run.text, question.content)
        val followUp = run.copy(runId = uuid(), text = "Continue")
        assertTrue(reopened.request(followUp).ok)
        awaitRun(reopened, followUp, "SUCCEEDED")
        assertEquals(2, requests.size)
        val ownerActions = setOf(UpdateProfileTool.TOOL_NAME, SKILL_SAVE_TOOL_NAME)
        assertTrue(requests.first().tools.none { it.name in ownerActions })
        assertTrue(requests.last().tools.map { it.name }.containsAll(ownerActions))
        assertEquals(followUp.text, requests.last().messages.single().content)
        assertNull(requests.last().messages.last().delegationSource)
        assertTrue(requests.last().tools.any { it.name == DELEGATE_TASK_TOOL })
        assertTrue(requests.last().tools.any { it.name == CANCEL_CONTINUATIONS_TOOL })
        val plain = HostWire.json.encodeToJsonElement(AgentMessage.serializer(), requests.last().messages.last()) as JsonObject
        assertFalse("delegationSource" in plain)
    }

    @Test fun `revocation cancels an already accepted detached request and blocks new ones`() = runTest {
        val engine = ServerEngine(open(), backgroundScope, fake { awaitCancellation() })
        val base = setup(engine)
        val create = base.copy(action = "create", assistantId = uuid(), name = "老陈", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val run = create.copy(action = "send", runId = uuid(), text = "Work independently")
        val source = DelegationSource(run.runId, uuid(), "小白", DelegationDevice.PHONE)
        assertEquals("RUNNING", engine.request(run.copy(delegationSource = source)).run?.status)
        runCurrent()
        assertEquals(2L, engine.request(base.copy(action = "sync", itemId = provider.id, revision = 2)).revision)
        runCurrent()
        awaitRun(engine, run, "INTERRUPTED")
        assertEquals("MODEL_UNAVAILABLE", engine.request(run.copy(runId = uuid())).error)
    }

    @Test fun `restart interrupts a recorded approval without replay`() = runTest {
        val root = folder.newFolder().toPath()
        val assistant = HostAssistant(uuid(), "老陈", model.id)
        val run = HostRun(uuid(), "APPROVAL", approvalId = uuid(), preview = "private preview")
        val question = AgentMessage(role = MessageRole.USER, content = "authorised request")
        ServerStore(root).use { original ->
            assertTrue(original.create(assistant))
            original.begin(assistant.id, question, run.copy(status = "RUNNING", approvalId = "", preview = ""))
            original.publish(assistant.id, run)
        }
        val store = open(root)
        var calls = 0
        val engine = ServerEngine(store, backgroundScope, fake { calls++; awaitCancellation() })
        val base = setup(engine)
        val request = base.copy(action = "run", assistantId = assistant.id, runId = run.id)
        val recovered = engine.request(request).run!!
        assertEquals("INTERRUPTED", recovered.status)
        assertEquals("", recovered.approvalId)
        assertEquals("", recovered.preview)
        assertEquals("STALE", engine.request(request.copy(action = "approve", approvalId = run.approvalId, approved = true)).error)
        assertEquals(recovered, engine.request(request.copy(action = "send", text = question.content)).run)
        runCurrent()
        assertEquals(0, calls)
    }

    @Test fun `shared skills and MCP reach runs, tombstones survive reopen and revoke running MCP access`() = runTest {
        val store = open()
        val seen = mutableListOf<LlmChatRequest>()
        val mcp = McpServerConfig(id = "search", name = "Search", url = "https://mcp.example/rpc", headers = mapOf("Authorization" to "secret"))
        val opened = mutableListOf<McpServerConfig>()
        val factory = ServerMcpFactory { config ->
            opened += config
            object : ServerMcpSession {
                override suspend fun tools(current: () -> Boolean) = listOf(object : AgentTool {
                    override val definition = ToolDefinition("mcp__search__find", "find", buildJsonObject { put("type", JsonPrimitive("object")) })
                    override suspend fun execute(arguments: JsonObject) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
                })
                override fun close() = Unit
            }
        }
        val gate = CompletableDeferred<Unit>()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { seen += it; gate.await(); response(it, "Done") }, factory)
        val base = setup(engine)
        val skill = SkillDocument("notes", "Notes", "Take notes", "Write it down.")
        val skillSync = base.copy(action = "skill", itemId = skill.id, revision = 1, text = HostWire.json.encodeToString(skill))
        assertEquals(1L, engine.request(skillSync).revision)
        assertEquals("STALE", engine.request(skillSync.copy(text = HostWire.json.encodeToString(skill.copy(body = "Other")))).error)
        assertEquals("INVALID", engine.request(skillSync.copy(revision = 2, itemId = "other")).error)
        val insecure = base.copy(action = "mcp", itemId = mcp.id, revision = 1, text = HostWire.json.encodeToString(mcp.copy(url = "http://mcp.example/rpc")))
        assertEquals("INVALID", engine.request(insecure).error)
        val mcpSync = insecure.copy(text = HostWire.json.encodeToString(mcp))
        assertEquals(1L, engine.request(mcpSync).revision)

        val create = base.copy(action = "create", assistantId = uuid(), name = "老陈", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val run = create.copy(action = "send", runId = uuid(), text = "Look it up")
        assertEquals("RUNNING", engine.request(run).run?.status)
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (seen.isEmpty()) delay(10) } }
        val tools = seen.single().tools.map { it.name }
        assertTrue(tools.containsAll(listOf(ToolNames.READ, ToolNames.WRITE, ToolNames.SHELL, TASK_PLAN_TOOL_NAME, SKILL_READ_TOOL_NAME, "mcp__search__find")))
        assertTrue(tools.containsAll(listOf(SKILL_SAVE_TOOL_NAME, UpdateProfileTool.TOOL_NAME)))
        assertFalse(DeliverResponseProtocol.DELIVER_RESPONSE_TOOL in tools)
        assertTrue(skill.id in seen.single().systemPrompt)
        assertEquals(listOf(mcp), opened)

        assertEquals(2L, engine.request(mcpSync.copy(revision = 2, text = "")).revision)
        awaitRun(engine, run, "INTERRUPTED")
        assertEquals(2L, engine.request(skillSync.copy(revision = 2, text = "")).revision)
        val reopened = ServerEngine(store, backgroundScope, fake { error("No generation during boot") }, factory)
        assertEquals("STALE", reopened.request(skillSync).error)
        assertEquals("STALE", reopened.request(mcpSync).error)
        assertNull(store.config().skills.getValue(skill.id).item)
        assertNull(store.config().mcps.getValue(mcp.id).item)
    }

    @Test fun `empty editable profile has a grant and only the current proposer keeps its lease`() {
        val sharing = ServerSharing(open())
        assertTrue(sharing.sync(HostRequest("sync", itemId = provider.id, revision = 1, provider = provider)).ok)
        val profile = HostRequest("user", text = "", revision = 1)
        assertTrue(sharing.sync(profile).ok)
        fun admit(owner: String) = Job().also { job ->
            assertNull(sharing.admit(owner, model.id, sharing.config.grant(model.id)) { _, _ -> job })
        }
        val stale = admit("old")
        assertTrue(sharing.sync(profile).ok)
        assertTrue(stale.isActive)
        assertTrue(sharing.sync(profile.copy(revision = 3)).ok)
        assertTrue(stale.isCancelled)
        val change = PhoneProposal.User("", "Owner")
        val edit = HostPhoneEdit(true, revision = 4)
        assertEquals("STALE", sharing.acceptPhoneEdit("old", change, edit).error)
        assertEquals(3L, sharing.config.userRevision)
        val current = admit("proposer")
        val peer = admit("peer")
        assertTrue(sharing.acceptPhoneEdit("proposer", change, edit).ok)
        assertTrue(sharing.sync(profile.copy(text = change.text, revision = edit.revision)).ok)
        assertTrue(current.isActive)
        assertTrue(peer.isCancelled)
        current.cancel()
    }

    @Test fun `same payload regrant retires pending approvals but repeated sync leaves the new turn usable`() = runTest {
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val tool = object : AgentTool {
            override val definition = ToolDefinition("mcp__gate", "gate", buildJsonObject {}, readOnly = false)
            override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                calls.incrementAndGet()
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
            }
        }
        val factory = ServerMcpFactory {
            object : ServerMcpSession {
                override suspend fun tools(current: () -> Boolean) = listOf(tool)
                override fun close() = Unit
            }
        }
        val engine = ServerEngine(open(), worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done")
            else response(request, "", listOf(ToolCall(uuid(), tool.definition.name, "{}")))
        }, factory)
        val base = setup(engine)
        val mcp = McpServerConfig(id = "gate", name = "Gate", url = "https://mcp.example/rpc")
        val skill = SkillDocument("guide", "Guide", "Checklist", "Steps")
        val grants = listOf(
            base.copy(action = "mcp", itemId = mcp.id, revision = 1, text = HostWire.json.encodeToString(mcp)),
            base.copy(action = "skill", itemId = skill.id, revision = 1, text = HostWire.json.encodeToString(skill)),
            base.copy(action = "user", revision = 1, text = "Owner"),
            base.copy(action = "service", itemId = "web", revision = 1, text = """{"web":true}"""),
        )
        for (grant in grants) assertTrue(engine.request(grant).ok)
        val owner = base.copy(action = "create", assistantId = uuid(), name = "Writer", modelId = model.id)
        assertTrue(engine.request(owner).ok)
        suspend fun pending(): HostRequest {
            val send = owner.copy(action = "send", runId = uuid(), text = "Call")
            assertTrue(engine.request(send).ok)
            val run = awaitRun(engine, send, "APPROVAL")
            return send.copy(action = "approve", text = "", approved = true, approvalId = run.approvalId)
        }
        for ((index, grant) in grants.withIndex()) {
            val old = pending()
            val renewed = grant.copy(revision = 3)
            assertTrue(engine.request(renewed).ok)
            assertEquals("STALE", engine.request(old).error)
            awaitRun(engine, old, "INTERRUPTED")
            assertEquals(index, calls.get())
            val fresh = pending()
            assertTrue(engine.request(renewed).ok)
            assertEquals("STALE", engine.request(grant).error)
            assertTrue(engine.request(fresh).ok)
            awaitRun(engine, fresh, "SUCCEEDED")
            assertEquals(index + 1, calls.get())
        }
    }

    @Test fun `text only assistant sends no tools and does not open configured MCP`() = runTest {
        val store = open()
        val seen = CompletableDeferred<LlmChatRequest>()
        val engine = ServerEngine(store, backgroundScope, fake { request ->
            seen.complete(request)
            response(request, "Done")
        }, ServerMcpFactory { throw AssertionError("MCP must not be opened for a text-only model") })
        val base = setup(engine)
        assertTrue(engine.request(base.copy(action = "sync", itemId = provider.id, revision = 2,
            provider = provider.copy(models = listOf(model.copy(supportsTools = false))))).ok)
        val mcp = McpServerConfig(id = "search", name = "Search", url = "https://mcp.example/rpc")
        assertTrue(engine.request(base.copy(action = "mcp", itemId = mcp.id, revision = 1,
            text = HostWire.json.encodeToString(mcp))).ok)
        val create = base.copy(action = "create", assistantId = uuid(), name = "老陈", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val run = create.copy(action = "send", runId = uuid(), text = "Hello",
            modelGrant = HostModelGrant(provider.id, 2))
        assertEquals("RUNNING", engine.request(run).run?.status)
        val request = seen.await()
        awaitRun(engine, run, "SUCCEEDED")
        assertTrue(request.tools.isEmpty())
    }

    @Test fun `cancelled phone subscription leaves the accepted run to finish exactly once`() = runTest {
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        val engine = ServerEngine(open(), backgroundScope, fake { request ->
            calls++
            finish.await()
            response(request, "answer")
        })
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "测试", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val send = create.copy(action = "send", runId = uuid(), text = "hello")
        assertTrue(engine.request(send).ok)
        runCurrent()
        val read = create.copy(action = "chat")
        val snapshot = engine.request(read)
        assertEquals(send.runId, snapshot.assistants.single().active?.id)
        val subscription = async(start = CoroutineStart.UNDISPATCHED) {
            engine.request(read.copy(after = snapshot.lastSequence, changeToken = snapshot.changeToken,
                waitMillis = HostWire.MAX_WAIT_MILLIS))
        }
        assertFalse(subscription.isCompleted)
        subscription.cancelAndJoin()
        finish.complete(Unit)
        runCurrent()
        val receipt = checkNotNull(engine.request(create.copy(action = "run", runId = send.runId)).run)
        assertEquals(send.runId, receipt.id)
        assertEquals("SUCCEEDED", receipt.status)
        val tail = engine.request(read.copy(after = snapshot.lastSequence))
        assertNull(tail.assistants.single().active)
        assertEquals("answer", tail.messages.single().content)
        assertEquals(1, calls)
    }

    @Test fun `subscription releases control and reconnect returns only committed rows`() = runTest {
        val started = CompletableDeferred<Unit>()
        val releaseStop = CompletableDeferred<Unit>()
        val engine = ServerEngine(open(), backgroundScope, fake {
            started.complete(Unit)
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { releaseStop.await() } }
        })
        try {
            val base = setup(engine)
            val create = base.copy(action = "create", assistantId = uuid(), name = "测试", modelId = model.id)
            assertTrue(engine.request(create).ok)
            val read = create.copy(action = "chat")
            val initial = engine.request(read)
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                engine.request(read.copy(after = 0, changeToken = initial.changeToken, waitMillis = HostWire.MAX_WAIT_MILLIS))
            }
            assertFalse(waiting.isCompleted)
            val send = create.copy(action = "send", runId = uuid(), text = "hello")
            assertTrue(engine.request(send).ok)
            runCurrent()
            val accepted = waiting.await()
            assertEquals(listOf("hello"), accepted.messages.map { it.content })
            assertEquals(1L, accepted.lastSequence)
            started.await()
            val streaming = engine.request(read.copy(after = accepted.lastSequence))
            assertTrue(streaming.messages.isEmpty())
            assertTrue(streaming.draft?.isStreaming == true)
            val update = async(start = CoroutineStart.UNDISPATCHED) {
                engine.request(read.copy(after = accepted.lastSequence, changeToken = streaming.changeToken, waitMillis = HostWire.MAX_WAIT_MILLIS))
            }
            assertFalse(update.isCompleted)
            assertTrue(engine.request(send.copy(action = "stop")).ok)
            runCurrent()
            // Stop first wakes readers to clear live tool activity; cleanup has not committed yet.
            val stopping = update.await()
            assertEquals(send.runId, stopping.assistants.single().active?.id)
            assertEquals("RUNNING", stopping.assistants.single().active?.status)
            assertTrue(stopping.messages.isEmpty())
            assertNull(stopping.toolActivity)
            assertNotEquals(streaming.changeToken, stopping.changeToken)
            val completion = async(start = CoroutineStart.UNDISPATCHED) {
                engine.request(read.copy(after = accepted.lastSequence, changeToken = stopping.changeToken, waitMillis = HostWire.MAX_WAIT_MILLIS))
            }
            assertFalse(completion.isCompleted)
            releaseStop.complete(Unit)
            runCurrent()
            val finished = completion.await()
            assertNull(finished.assistants.single().active)
            assertNull(finished.draft)
            assertNull(finished.toolActivity)
            assertEquals(0L, finished.firstSequence)
            assertEquals(0L, finished.lastSequence)
            assertTrue(finished.messages.isEmpty())
            assertEquals(accepted.history?.tail, finished.history?.tail)
            assertEquals(accepted.history?.tail, finished.history?.replaceableQuestion)
            assertEquals("STOPPED", engine.request(send.copy(action = "run")).run?.status)
            assertEquals(finished.messages, engine.request(read.copy(after = accepted.lastSequence)).messages)
            val deleting = async(start = CoroutineStart.UNDISPATCHED) {
                engine.request(read.copy(after = accepted.lastSequence, changeToken = finished.changeToken, waitMillis = 12_000))
            }
            assertFalse(deleting.isCompleted)
            assertTrue(engine.request(read.copy(action = "delete")).ok)
            assertEquals("NOT_FOUND", deleting.await().error)
            assertEquals("NOT_FOUND", engine.request(create).error)
        } finally { releaseStop.complete(Unit) }
    }

    @Test fun `stream drafts wake chat readers without invalidating an in-flight context read`() = runTest {
        val modelStarted = CompletableDeferred<Unit>()
        val contextStarted = CompletableDeferred<Unit>()
        val emitDraft = CompletableDeferred<Unit>()
        val draftEmitted = CompletableDeferred<Unit>()
        val finishContext = java.util.concurrent.CountDownLatch(1)
        val finishModel = CompletableDeferred<Unit>()
        val discoveryCalls = java.util.concurrent.atomic.AtomicInteger()
        val factory = ServerMcpFactory {
            discoveryCalls.incrementAndGet()
            object : ServerMcpSession {
                override suspend fun tools(current: () -> Boolean) = emptyList<AgentTool>()
                override fun close() = Unit
            }
        }
        val workspace = ServerCommandFactory { root, toolDirs ->
            if (modelStarted.isCompleted) {
                contextStarted.complete(Unit)
                check(finishContext.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            serverPlatform.commands.shell.open(root, toolDirs)
        }
        val adapter = object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                modelStarted.complete(Unit)
                emitDraft.await()
                onDraft(StreamDraft(text = "not committed"))
                draftEmitted.complete(Unit)
                finishModel.await()
                return response(request, "done")
            }
            override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
        }
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(open(), worker, adapter, factory, workspace)
        val base = setup(engine)
        val mcp = McpServerConfig(id = "context-gate", name = "Context gate", url = "https://mcp.example/rpc")
        assertTrue(engine.request(base.copy(action = "mcp", itemId = mcp.id, revision = 1,
            text = HostWire.json.encodeToString(mcp))).ok)
        val create = base.copy(action = "create", assistantId = uuid(), name = "测试", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val send = create.copy(action = "send", runId = uuid(), text = "Question")
        assertTrue(engine.request(send).ok)
        try {
            // Server work crosses real IO dispatchers; a virtual deadline can expire before it starts.
            withContext(Dispatchers.Default) { withTimeout(5_000) {
                modelStarted.await()
                val read = create.copy(action = "chat")
                val before = engine.request(read)
                val request = async { engine.request(create.copy(action = com.henry.dalapp.host.HOST_CONTEXT_ACTION)) }
                contextStarted.await()
                emitDraft.complete(Unit)
                draftEmitted.await()
                val after = engine.request(read)
                assertNotEquals(before.changeToken, after.changeToken)
                assertEquals(before.messages, after.messages)
                assertEquals("not committed", after.draft?.content)
                finishContext.countDown()
                assertNotNull(request.await().context?.estimate)
                assertEquals(1, discoveryCalls.get())
            } }
        } finally {
            finishContext.countDown()
            finishModel.complete(Unit)
        }
        awaitRun(engine, send, "SUCCEEDED")
    }

    @Test fun `old and malformed requests cannot revoke a grant by omission`() = runTest {
        val store = open()
        val engine = ServerEngine(store, backgroundScope, fake { error("Unexpected request") })
        val base = setup(engine)
        val revoke = base.copy(action = "sync", itemId = provider.id, revision = 2)
        val raw = HostWire.json.parseToJsonElement(HostWire.json.encodeToString(revoke)) as JsonObject
        assertEquals("UNSUPPORTED", dispatch(engine, JsonObject(raw - "version").toString().encodeToByteArray()).error)
        assertEquals("INVALID", dispatch(engine, JsonObject(raw - "provider").toString().encodeToByteArray()).error)
        assertEquals(provider, store.config().providers.getValue(provider.id).item)
    }

    @Test fun `paged reconnect traverses history in both directions without exposing private payloads`() = runTest {
        val store = open()
        val profile = HostAssistant(uuid(), "分页", model.id)
        assertTrue(store.create(profile))
        val run = HostRun(uuid(), "RUNNING")
        val prompt = AgentMessage(role = MessageRole.USER, content = "question")
        store.begin(profile.id, prompt, run)
        val rows = List(150) { AgentMessage(role = MessageRole.ASSISTANT, content = "reply $it", providerPayloadJson = "private") }
        store.publish(profile.id, run.copy(status = "SUCCEEDED"), rows, finished = true)
        val engine = ServerEngine(store, backgroundScope, fake { error("Unexpected generation") })
        val read = setup(engine).copy(action = "chat", assistantId = profile.id)
        val latest = engine.request(read)
        assertTrue(latest.hasEarlier)
        assertFalse(latest.hasLater)
        assertEquals(151L, latest.lastSequence)
        val previous = engine.request(read.copy(before = latest.firstSequence))
        assertEquals(latest.firstSequence - 1, previous.lastSequence)
        assertEquals("CURSOR_INVALID", engine.request(read.copy(after = 152)).error)
        assertEquals("INVALID", engine.request(read.copy(before = 5, after = 1)).error)
        var cursor = 0L
        val seen = mutableListOf<String>()
        do {
            val page = engine.request(read.copy(after = cursor))
            assertEquals(cursor + 1, page.firstSequence)
            assertTrue(page.messages.all { it.providerPayloadJson == null })
            seen.addAll(page.messages.map { it.id })
            cursor = page.lastSequence
        } while (page.hasLater)
        assertEquals((listOf(prompt) + rows).map { it.id }, seen)
        assertTrue(engine.request(read.copy(after = cursor)).messages.isEmpty())
    }

    @Test fun `context checkpoint is committed before inference and replayed by the next turn`() = runTest {
        val store = open()
        val shared = model.copy(contextLength = 12_000, maxOutputTokens = 1_000, supportsTools = false)
        val sharedProvider = provider.copy(models = listOf(shared))
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val prepared = java.util.concurrent.atomic.AtomicReference<AgentMessage>()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            assertEquals(sharedProvider.toPreset(shared), request.preset)
            assertTrue(ContextTokens.estimate(request) <= ContextBudget.inputLimit(request.preset))
            if (request.messages.none { it.role == MessageRole.USER && it.content in setOf("first follow-up", "second follow-up") }) {
                calls.incrementAndGet()
                response(request, "archived facts")
            } else {
                val checkpoint = checkNotNull(HistoryProjector.currentCheckpoint(request.messages))
                val owner = checkNotNull(request.conversationId)
                assertEquals(checkpoint, HistoryProjector.currentCheckpoint(store.history(owner)))
                assertTrue(HistoryProjector.projectForModel(request.messages).first().content.contains("archived facts"))
                assertTrue(prepared.compareAndSet(null, checkpoint) || prepared.get() == checkpoint)
                response(request, "Done")
            }
        })
        val base = setup(engine)
        assertTrue(engine.request(base.copy(action = "sync", itemId = provider.id, revision = 2, provider = sharedProvider)).ok)
        val owner = uuid()
        assertTrue(engine.request(base.copy(action = "create", assistantId = owner, name = "Assistant", modelId = shared.id)).ok)
        val longReply = appendLargeHistory(store, owner)

        val first = base.copy(action = "send", modelId = shared.id,
            modelGrant = HostModelGrant(provider.id, 2), assistantId = owner, runId = uuid(), text = "first follow-up")
        assertTrue(engine.request(first).ok)
        runCurrent()
        awaitRun(engine, first, "SUCCEEDED")
        val summaryCalls = calls.get()
        assertTrue(summaryCalls > 0)
        assertTrue(store.history(owner).contains(longReply))

        val second = first.copy(runId = uuid(), text = "second follow-up")
        assertTrue(engine.request(second).ok)
        runCurrent()
        awaitRun(engine, second, "SUCCEEDED")
        assertEquals(summaryCalls, calls.get())
        assertEquals(listOf(prepared.get()), store.history(owner).filter { it.role == MessageRole.CHECKPOINT })
    }

    @Test fun `one saved policy covers existing and new assistants without switching the answering model`() = runTest {
        val store = open()
        val main = model.copy(contextLength = 12_000, maxOutputTokens = 1_000, supportsTools = false)
        val writer = ProviderModel(id = "writer", modelId = "small", supportsTools = false)
        val second = ProviderProfile(id = "secondary", name = "Archive", models = listOf(writer))
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val adapter = fake { request ->
            calls.add(request.preset.id)
            response(request, if (request.preset.id == writer.id) "Archived facts" else "Done")
        }
        val initial = ServerEngine(store, worker, adapter)
        val base = setup(initial)
        assertTrue(initial.request(base.copy(action = "sync", itemId = provider.id, revision = 2,
            provider = provider.copy(models = listOf(main)))).ok)
        val create = base.copy(action = "create", name = "First", assistantId = uuid(), modelId = main.id,
            modelGrant = HostModelGrant(provider.id, 2))
        assertTrue(initial.request(create).ok)
        val choice = HostCompaction(70, writer.id, HostModelGrant(second.id, 1))
        val sync = base.copy(action = HOST_COMPACTION_POLICY, revision = 2, compaction = choice)
        assertTrue(initial.request(sync).ok)
        assertEquals("INVALID", initial.request(sync.copy(revision = 3, compaction = choice.copy(percent = 71))).error)
        assertTrue(initial.request(base.copy(action = "sync", itemId = second.id, revision = 1, provider = second)).ok)
        val engine = ServerEngine(store, worker, adapter)
        assertTrue(engine.request(sync).ok)
        assertEquals("STALE", engine.request(sync.copy(compaction = HostCompaction())).error)
        val later = create.copy(assistantId = uuid(), name = "Second")
        assertTrue(engine.request(later).ok)
        for (assistant in listOf(create, later)) {
            val context = checkNotNull(engine.request(assistant.copy(action = com.henry.dalapp.host.HOST_CONTEXT_ACTION)).context)
            assertEquals(choice, context.compaction)
            assertEquals(ContextBudget.trigger(provider.toPreset(main), 70), context.trigger)
        }
        appendLargeHistory(store, create.assistantId)
        val send = create.copy(action = "send", runId = uuid(), text = "Next", compaction = choice)
        assertEquals("COMPACTION_STALE", engine.request(send.copy(compaction = HostCompaction())).error)
        assertTrue(engine.request(send).ok)
        awaitRun(engine, send, "SUCCEEDED")
        assertTrue(calls.size > 1)
        assertTrue(calls.toList().dropLast(1).all { it == writer.id })
        assertEquals(main.id, calls.last())
        assertEquals(writer.modelId, HistoryProjector.currentCheckpoint(store.history(create.assistantId))?.modelName)
        assertTrue(store.history(later.assistantId).isEmpty())
        assertTrue(engine.request(base.copy(action = "sync", itemId = second.id, revision = 2)).ok)
        appendLargeHistory(store, later.assistantId)
        val blocked = later.copy(action = "send", runId = uuid(), text = "Do not fall back", compaction = choice)
        val count = calls.size
        assertTrue(engine.request(blocked).ok)
        awaitRun(engine, blocked, "FAILED")
        assertEquals(count, calls.size)
        assertTrue(store.history(later.assistantId).last { it.role == MessageRole.CHECKPOINT }.isError)
        val manual = later.copy(action = com.henry.dalapp.host.HOST_COMPACT_ACTION, runId = uuid(), compaction = choice)
        assertEquals("COMPACTION_UNAVAILABLE", engine.request(manual).error)
        // Even re-sharing identical content is a new authorization, not the one in the confirmation.
        assertTrue(engine.request(base.copy(action = "sync", itemId = second.id, revision = 3, provider = second)).ok)
        assertEquals("COMPACTION_UNAVAILABLE", engine.request(manual).error)
        val off = choice.copy(percent = ContextBudget.OFF, grant = HostModelGrant(second.id, 3))
        assertTrue(engine.request(sync.copy(revision = 3, compaction = off)).ok)
        assertEquals("COMPACTION_STALE", engine.request(manual).error)
        assertEquals("COMPACTION_STALE", engine.request(manual.copy(compaction = null)).error)
        assertEquals(count, calls.size)
        for (assistant in listOf(create, later)) {
            val read = assistant.copy(action = com.henry.dalapp.host.HOST_CONTEXT_ACTION)
            val context = checkNotNull(engine.request(read).context)
            assertNull(context.trigger)
            assertTrue(context.compactionAvailable)
        }
        val confirmed = manual.copy(compaction = off)
        assertTrue(engine.request(confirmed).ok)
        awaitRun(engine, confirmed, "SUCCEEDED")
        assertTrue(calls.size > count)
        assertTrue(calls.drop(count).all { it == writer.id })
    }

    @Test fun `an ambiguous summary id blocks only compression and never selects a namesake`() {
        val sharing = ServerSharing(open())
        val writer = model.copy(id = "summary")
        val other = provider.copy(id = "archive", models = listOf(writer))
        fun share(profile: ProviderProfile) = sharing.sync(HostRequest("sync", itemId = profile.id, revision = 1, provider = profile))
        assertTrue(share(provider).ok)
        assertTrue(share(other).ok)
        val policy = HostCompaction(80, writer.id, HostModelGrant(other.id, 1))
        assertTrue(sharing.sync(HostRequest(HOST_COMPACTION_POLICY, revision = 1, compaction = policy)).ok)
        assertTrue(share(other.copy(id = "duplicate")).ok)
        val grant = sharing.config.grant(model.id)
        val rejection = sharing.admit("one", model.id, grant, policy, ServerSharing.Compression.MANUAL) { _, _ ->
            error("Ambiguous summary model admitted")
        }
        assertEquals("COMPACTION_UNAVAILABLE", rejection?.error)
        val active = Job()
        assertNull(sharing.admit("one", model.id, grant, policy) { config, main ->
            assertNull(config.summaryPreset(main))
            active
        })
        active.cancel()
    }

    @Test fun `revocation of a separate summary grant cancels only runs which leased it`() {
        val sharing = ServerSharing(open())
        val extra = provider.copy(id = "other", models = listOf(model.copy(id = "small")))
        for (profile in listOf(provider, extra)) assertTrue(sharing.sync(HostRequest("sync", itemId = profile.id,
            revision = 1, provider = profile)).ok)
        val policy = HostCompaction(80, "small", HostModelGrant(extra.id, 1))
        val sync = HostRequest(HOST_COMPACTION_POLICY, revision = 1, compaction = policy)
        assertTrue(sharing.sync(sync).ok)
        val active = Job()
        val unrelated = Job()
        val grant = sharing.config.grant(model.id)
        assertNull(sharing.admit("one", model.id, grant, policy) { _, _ -> active })
        assertTrue(sharing.sync(sync.copy(revision = 2, compaction = HostCompaction())).ok)
        assertNull(sharing.admit("two", model.id, grant) { _, _ -> unrelated })
        assertFalse(active.isCancelled)
        assertTrue(sharing.sync(HostRequest("sync", itemId = extra.id, revision = 2)).ok)
        assertTrue(active.isCancelled)
        assertFalse(unrelated.isCancelled)
        unrelated.cancel()
    }

    @Test fun `manual server compaction retains the recent turn and never admits the same run twice`() = runTest {
        val store = open()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val count = java.util.concurrent.atomic.AtomicInteger()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            assertFalse(request.messages.any { it.role == MessageRole.USER && it.content == "latest question" })
            count.incrementAndGet()
            started.complete(Unit)
            assertTrue(request.tools.any { it.name == "submit_summary" })
            finish.await()
            response(request, "", listOf(ToolCall("summary-result", "submit_summary", """{"content":"short archive"}""")))
        })
        val base = setup(engine)
        val owner = uuid()
        val request = base.copy(action = "create", assistantId = owner, name = "Assistant", modelId = model.id)
        assertTrue(engine.request(request).ok)
        val read = request.copy(action = com.henry.dalapp.host.HOST_CONTEXT_ACTION, modelGrant = HostModelGrant(provider.id, 1))
        val command = read.copy(action = com.henry.dalapp.host.HOST_COMPACT_ACTION, runId = uuid(), compaction = HostCompaction())
        assertEquals("AUTH", engine.request(read.copy(token = uuid())).error)
        assertEquals("STALE", engine.request(read.copy(modelGrant = null)).error)
        assertFalse(checkNotNull(engine.request(read).context).canCompact)
        assertEquals("NO_COMPACTION", engine.request(command).error)
        val prior = appendLargeHistory(store, owner)
        val latest = AgentMessage(role = MessageRole.USER, content = "latest question")
        val oldRun = HostRun(uuid(), "RUNNING")
        store.begin(owner, latest, oldRun)
        store.publish(owner, oldRun.copy(status = "SUCCEEDED"), listOf(AgentMessage(role = MessageRole.ASSISTANT, content = "latest answer")), finished = true)
        val before = checkNotNull(engine.request(read).context)
        assertTrue(before.canCompact)
        assertEquals(0, count.get())
        assertEquals("STALE", engine.request(command.copy(revision = 1)).error)
        assertTrue(checkNotNull(engine.request(command).run).compacting)
        started.await()
        assertTrue(engine.request(command).ok)
        assertEquals("BUSY", engine.request(command.copy(runId = uuid())).error)
        assertTrue(engine.request(command.copy(action = "stop")).ok)
        assertEquals("STOPPED", awaitRun(engine, command, "STOPPED").status)
        assertNull(HistoryProjector.currentCheckpoint(store.history(owner)))
        assertEquals(1, count.get())
        val retry = command.copy(runId = uuid())
        assertTrue(engine.request(retry).ok)
        finish.complete(Unit)
        val terminal = awaitRun(engine, retry, "SUCCEEDED")
        // A large archive is split to fit the model. Replaying its ID must not start another fold.
        val completedCalls = count.get()
        assertTrue(completedCalls > 1)
        assertEquals(terminal, engine.request(retry).run)
        assertEquals(completedCalls, count.get())
        val after = store.history(owner)
        assertTrue(after.contains(prior))
        assertEquals(listOf("Prior question", latest.content), after.filter { it.role == MessageRole.USER }.map { it.content })
        assertEquals("short archive", HistoryProjector.currentCheckpoint(after)?.content)
        val projected = HistoryProjector.projectForModel(after)
        assertFalse(projected.any { it.id == prior.id })
        assertTrue(projected.any { it.id == latest.id })
        assertTrue(projected.any { it.role == MessageRole.ASSISTANT && it.content == "latest answer" })
        assertTrue(checkNotNull(engine.request(read).context?.estimate) < checkNotNull(before.estimate))
    }

    @Test fun `server reasoning selection survives reopen and is applied to admission`() = runTest {
        val store = open()
        val selected = CompletableDeferred<ReasoningLevel>()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val adapter = fake { request -> selected.complete(request.reasoningLevel); response(request, "Done") }
        val engine = ServerEngine(store, worker, adapter)
        val base = setup(engine)
        val shared = model.copy(supportsReasoning = true, reasoningLevel = ReasoningLevel.LOW)
        assertTrue(engine.request(base.copy(action = "sync", itemId = provider.id, revision = 2,
            provider = provider.copy(models = listOf(shared)))).ok)
        val create = base.copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = shared.id)
        assertTrue(engine.request(create).ok)
        val update = create.copy(action = "update", revision = 1, reasoningLevel = ReasoningLevel.HIGH)
        val wireUpdate = HostWire.json.decodeFromString<HostRequest>(HostWire.json.encodeToString(update))
        assertTrue(engine.request(wireUpdate).ok)
        assertEquals(ReasoningLevel.HIGH, store.assistants().single().reasoningLevel)
        val reopened = ServerEngine(store, worker, adapter)
        val request = create.copy(action = "send", modelGrant = HostModelGrant(provider.id, 2), runId = uuid(), text = "Question")
        assertTrue(reopened.request(request).ok)
        assertEquals(ReasoningLevel.HIGH, selected.await())
        awaitRun(reopened, request, "SUCCEEDED")
    }

    @Test fun `a server question that cannot fit never reaches a model`() = runTest {
        val store = open()
        val shared = model.copy(contextLength = 12_000, maxOutputTokens = 1_000)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val engine = ServerEngine(store, backgroundScope, fake { request ->
            requests.incrementAndGet()
            response(request, "Unexpected")
        })
        val base = setup(engine)
        assertTrue(engine.request(base.copy(action = "sync", itemId = provider.id, revision = 2,
            provider = provider.copy(models = listOf(shared)))).ok)
        val owner = uuid()
        assertTrue(engine.request(base.copy(action = "create", assistantId = owner, name = "Assistant", modelId = shared.id)).ok)
        val run = base.copy(action = "send", modelId = shared.id,
            modelGrant = HostModelGrant(provider.id, 2), assistantId = owner, runId = uuid(), text = "文".repeat(40_000))
        assertTrue(engine.request(run).ok)
        runCurrent()
        awaitRun(engine, run, "FAILED")
        assertEquals(0, requests.get())
        assertTrue(store.history(owner).none { it.role == MessageRole.CHECKPOINT || it.role == MessageRole.ASSISTANT })
    }

    @Test fun `summary failure is recorded once without replacing history or sending the main request`() = runTest {
        val store = open()
        val shared = model.copy(contextLength = 12_000, maxOutputTokens = 1_000, supportsTools = false)
        val summaryCalls = java.util.concurrent.atomic.AtomicInteger()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            check(request.messages.last().content != "next question") { "Oversized main request was sent" }
            summaryCalls.incrementAndGet()
            response(request, "")
        })
        val base = setup(engine)
        assertTrue(engine.request(base.copy(action = "sync", itemId = provider.id, revision = 2,
            provider = provider.copy(models = listOf(shared)))).ok)
        val owner = uuid()
        assertTrue(engine.request(base.copy(action = "create", assistantId = owner, name = "Assistant", modelId = shared.id)).ok)
        val originalReply = appendLargeHistory(store, owner)
        val run = base.copy(action = "send", modelId = shared.id,
            modelGrant = HostModelGrant(provider.id, 2), assistantId = owner, runId = uuid(), text = "next question")
        assertTrue(engine.request(run).ok)
        val outcome = awaitRun(engine, run, "FAILED")

        val transcript = store.history(owner)
        val marker = transcript.single { it.role == MessageRole.CHECKPOINT }
        assertTrue(marker.isError)
        assertNotNull(marker.compaction?.error)
        assertFalse(checkNotNull(marker.compaction).applied)
        assertEquals(marker.compaction?.error, outcome.detail)
        assertEquals(listOf(originalReply), HistoryProjector.activeSlice(transcript).filter { it.role == MessageRole.ASSISTANT })
        assertEquals(1, summaryCalls.get())
    }

    @Test fun `approval wakes the open chat and publishes shell output before the next model answer`() = runTest {
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val finish = CompletableDeferred<Unit>()
        val engine = ServerEngine(open(), worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) {
                finish.await()
                response(request, "Done")
            } else {
                val command = if (windowsHost) "Write-Output approval_probe" else "printf approval_probe"
                response(request, "", listOf(ToolCall("probe", ToolNames.SHELL, """{"command":"$command","wait_ms":60000}""")))
            }
        })
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val send = create.copy(action = "send", runId = uuid(), text = "Inspect")
        assertTrue(engine.request(send).ok)
        val approval = awaitRun(engine, send, "APPROVAL")
        val chat = create.copy(action = "chat")
        val before = engine.request(chat)
        val watch = chat.copy(after = before.lastSequence, changeToken = before.changeToken, waitMillis = HostWire.MAX_WAIT_MILLIS)
        withContext(Dispatchers.Default) {
            // Runs a real shell command: a cold Windows runner needs seconds to start PowerShell.
            withTimeout(60_000) {
                val openRead = async(start = CoroutineStart.UNDISPATCHED) { engine.request(watch) }
                assertFalse(openRead.isCompleted)
                val decision = send.copy(action = "approve", text = "", approvalId = approval.approvalId, approved = true)
                assertEquals("RUNNING", engine.request(decision).run?.status)
                val resumed = openRead.await()
                assertEquals("RUNNING", resumed.assistants.single().active?.status)
                // Live output may wake the chat again before the receipt lands; it must arrive before the next answer.
                var result = resumed
                while (result.messages.none { it.role == MessageRole.TOOL }) result = engine.request(watch.copy(changeToken = result.changeToken))
                val receipt = result.messages.single { it.role == MessageRole.TOOL }
                assertTrue(receipt.content.contains("approval_probe"))
                assertEquals("STALE", engine.request(decision).error)
            }
        }
        finish.complete(Unit)
        awaitRun(engine, send, "SUCCEEDED")
    }

    @Test fun `private plan is available at the live head without replaying or reviving a historical plan`() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val plan = TaskPlan("Compare available offers", listOf(PlanStep("Check prices", "in_progress")))
        val engine = ServerEngine(open(), worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) {
                waiting.complete(Unit)
                release.await()
                response(request, "Done")
            } else response(request, "", listOf(ToolCall("plan", TASK_PLAN_TOOL_NAME, AgentJson.encodeToString(plan))))
        })
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val send = create.copy(action = "send", runId = uuid(), text = "Compare offers")
        val chat = create.copy(action = "chat")
        assertTrue(engine.request(send).ok)
        try {
            withContext(Dispatchers.Default) { withTimeout(5_000) { waiting.await() } }
            val first = engine.request(chat)
            val head = engine.request(chat.copy(after = first.lastSequence))
            assertTrue(head.messages.isEmpty())
            assertEquals(send.runId, head.assistants.single().active?.id)
            assertEquals(plan, head.planReceipt?.let(TaskPlanTool::fromReceipt))
            assertNull(engine.request(chat.copy(before = first.lastSequence)).planReceipt)
        } finally { release.complete(Unit) }
        awaitRun(engine, send, "SUCCEEDED")
        val finished = engine.request(chat)
        assertNull(finished.planReceipt)
        assertEquals(listOf(plan), finished.messages.mapNotNull(TaskPlanTool::fromReceipt))
    }

    @Test fun `unfinished command is stopped before finalization and cannot race a workspace write`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val launches = java.util.concurrent.atomic.AtomicInteger()
        val shell = ServerCommandFactory { _, _ ->
            object : ShellExecutionPort {
                override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) =
                    PreparedCommand.capturing(".") { capture ->
                        launches.incrementAndGet()
                        entered.complete(Unit)
                        try {
                            release.await()
                            capture.started()
                            awaitCancellation()
                        } finally { stopped.complete(Unit) }
                    }
                override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Unexpected terminal")
            }
        }
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done")
            else response(request, "", listOf(
                ToolCall("start", ToolNames.SHELL, """{"command":"generate","wait_ms":0}""", providerId = "wire-start"),
                ToolCall("write", ToolNames.WRITE, """{"path":"report","content":"premature"}"""),
            ))
        }, shell = shell)
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = model.id,
            mode = ApprovalMode.AUTO)
        assertTrue(engine.request(create).ok)
        val send = create.copy(action = "send", runId = uuid(), text = "Generate")
        val chat = create.copy(action = "chat")
        assertTrue(engine.request(send).ok)
        try {
            withContext(Dispatchers.Default) { withTimeout(5_000) { entered.await() } }
            val active = engine.request(chat)
            assertEquals(send.runId, active.toolActivity?.runId)
            assertEquals(active.messages.last().id, active.toolActivity?.batchId)
            assertEquals(setOf("wire-start"), active.toolActivity?.runningCallIds)
            assertNull(engine.request(chat.copy(before = active.lastSequence)).toolActivity)
        } finally { release.complete(Unit) }
        awaitRun(engine, send, "FAILED")
        assertTrue(stopped.isCompleted)
        assertEquals(1, launches.get())
        val finished = engine.request(chat)
        assertNull(finished.toolActivity)
        val receipts = finished.messages.filter { it.role == MessageRole.TOOL }
        assertEquals(listOf("wire-start", "write", null), receipts.map { it.toolCallId })
        assertEquals(listOf(ToolOutcomeStatus.SUCCEEDED, ToolOutcomeStatus.FAILED, ToolOutcomeStatus.STOPPED),
            receipts.map { it.toolStatus })
        assertEquals(1, receipts.map { AgentJson.parseToJsonElement(it.content).jsonObject.getValue("command_id") }.distinct().size)
        assertFalse(Files.exists(store.files.directory(create.assistantId, "workspace").resolve("report")))
        assertEquals(1, finished.messages.count { it.role == MessageRole.ASSISTANT })
        assertEquals(listOf("wire-start", "write"), HistoryProjector.projectForModel(finished.messages).mapNotNull { it.toolCallId })
    }

    @Test fun `model 503 after three tools exposes a safe recovery with no preceding prose`() = runTest {
        val store = open()
        val calls = (1..3).map { ToolCall("weather-$it", ToolNames.LS, """{"path":"","limit":$it}""") }
        val modelInputs = java.util.concurrent.CopyOnWriteArrayList<LlmChatRequest>()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            modelInputs += request
            when (modelInputs.size) {
                1 -> response(request, "", calls)
                2 -> {
                    val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model,
                        url = "mock", statusCode = 503)
                    throw com.henry.dalapp.agent.ProviderRequestException("503", log, retryAfterMillis = 31_000)
                }
                3 -> response(request, "Weather answer")
                else -> error("Unexpected extra model request")
            }
        })
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "A", modelId = model.id,
            mode = ApprovalMode.AUTO)
        assertTrue(engine.request(create).ok)
        val send = create.copy(action = "send", text = "Weather", runId = uuid())
        assertTrue(engine.request(send).ok)
        awaitRun(engine, send, "FAILED")
        val chat = create.copy(action = "chat")
        val failed = engine.request(chat)
        val history = checkNotNull(failed.history)
        val question = failed.messages.single { it.role == MessageRole.USER }
        assertEquals(question.id, history.continuableQuestion)
        val marker = failed.messages.last()
        assertTrue(marker.isError)
        assertEquals(com.henry.dalapp.agent.ReplyRecovery(receipts = 3), marker.recovery)
        assertTrue(failed.messages.none { it.role == MessageRole.ASSISTANT && it.content.isNotBlank() })
        val receipts = failed.messages.filter { it.role == MessageRole.TOOL }
        assertEquals(calls.map { it.id }.toSet(), receipts.map { it.toolCallId }.toSet())
        assertEquals(3, receipts.size)
        assertTrue(receipts.all { it.toolStatus == ToolOutcomeStatus.SUCCEEDED })

        val resume = create.copy(action = HostHistoryActions.CONTINUE, runId = uuid(),
            history = HostHistoryRequest(messageId = question.id, epoch = history.epoch, expectedTail = history.tail))
        assertTrue(engine.request(resume).ok)
        awaitRun(engine, resume, "SUCCEEDED")
        assertEquals(3, modelInputs.size)
        val resumedInput = modelInputs.last().messages
        assertEquals(modelInputs[1].messages, resumedInput)
        assertEquals(receipts, resumedInput.filter { it.role == MessageRole.TOOL })
        val completed = engine.request(chat)
        assertEquals(listOf(question), completed.messages.filter { it.role == MessageRole.USER })
        assertEquals(receipts, completed.messages.filter { it.role == MessageRole.TOOL })
        assertNull(completed.history?.continuableQuestion)
        assertEquals("Weather answer", completed.messages.last().content)
    }

    @Test fun `exhausted model disconnects without response headers are not unknown tool effects`() = runTest {
        val store = open()
        var calls = 0
        val engine = ServerEngine(store, this, fake { request ->
            calls++
            val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock")
            throw ProviderRequestException("reset", log, retryable = true, issue = ReplyIssue.DISCONNECTED)
        })
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "A", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val send = create.copy(action = "send", text = "Hello", runId = uuid())
        assertTrue(engine.request(send).ok)
        awaitRun(engine, send, ServerEngine.FAILED)
        assertEquals(4, calls)
        val chat = engine.request(create.copy(action = "chat"))
        val marker = chat.messages.last()
        assertTrue(marker.isError)
        assertFalse(marker.requiresReview)
        assertEquals(ReplyRecovery(receipts = 0), marker.recovery)
        assertEquals(chat.messages.single { it.role == MessageRole.USER }.id, chat.history?.continuableQuestion)
    }

    @Test fun `an unknown external write cannot replace an answer or buy another request`() = runTest {
        val store = open()
        var calls = 0
        var requests = 0
        val factory = ServerMcpFactory {
            object : ServerMcpSession {
                override suspend fun tools(current: () -> Boolean) = listOf(object : AgentTool {
                    override val definition = ToolDefinition("mcp__orders__create", "create", buildJsonObject {}, readOnly = false)
                    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                        calls++
                        return ToolExecutionResult(ToolOutcomeStatus.UNCONFIRMED, "{}")
                    }
                })
                override fun close() = Unit
            }
        }
        val engine = ServerEngine(store, backgroundScope, fake { request ->
            requests++
            if (requests == 1) response(request, "", listOf(ToolCall("first", "mcp__orders__create", "{}")))
            else response(request, "Replacement")
        }, factory)
        val base = setup(engine)
        val mcp = McpServerConfig(id = "orders", name = "Orders", url = "https://orders.invalid/mcp")
        assertTrue(engine.request(base.copy(action = "mcp", itemId = mcp.id, revision = 1,
            text = HostWire.json.encodeToString(mcp))).ok)
        val create = base.copy(action = "create", assistantId = uuid(), name = "A", modelId = model.id, mode = ApprovalMode.AUTO)
        assertTrue(engine.request(create).ok)
        val question = AgentMessage(role = MessageRole.USER, content = "Place order")
        val original = HostRun(uuid(), "RUNNING")
        store.begin(create.assistantId, question, original)
        store.finishRun(create.assistantId, original, "SUCCEEDED", "", draft = AgentMessage(role = MessageRole.ASSISTANT, content = "Original"))
        val chat = create.copy(action = "chat")
        val before = engine.request(chat)
        val cursor = checkNotNull(before.history)
        val retry = create.copy(action = HostHistoryActions.REGENERATE, runId = uuid(),
            history = HostHistoryRequest(epoch = cursor.epoch, messageId = question.id, expectedTail = cursor.tail))
        assertTrue(engine.request(retry).ok)
        runCurrent()
        awaitRun(engine, retry, "INTERRUPTED")
        val interrupted = engine.request(chat)
        assertEquals(before.messages, interrupted.messages)
        assertTrue(interrupted.history?.candidateNotice?.requiresReview == true)
        assertNull(interrupted.history?.continuableQuestion)
        assertEquals(1, requests)
        assertEquals(1, calls)
    }

    @Test fun `regenerating private tool activity is visible without replacing the committed reply until success`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val entered = CompletableDeferred<Unit>()
        val releaseTool = CompletableDeferred<Unit>()
        val writingReply = CompletableDeferred<Unit>()
        val releaseReply = CompletableDeferred<Unit>()
        val call = ToolCall("probe", ToolNames.SHELL, """{"command":"git status","wait_ms":30000}""", providerId = "wire-probe")
        val shell = ServerCommandFactory { _, _ ->
            object : ShellExecutionPort {
                override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) = PreparedCommand(".") {
                    entered.complete(Unit)
                    releaseTool.await()
                    ShellExecResult(0, "ok", "")
                }
                override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Unexpected terminal")
            }
        }
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) {
                writingReply.complete(Unit)
                releaseReply.await()
                response(request, "Replacement")
            } else response(request, "Candidate preamble", listOf(call))
        }, shell = shell)
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val question = AgentMessage(role = MessageRole.USER, content = "Inspect")
        val oldReply = AgentMessage(role = MessageRole.ASSISTANT, content = "Original reply")
        val original = HostRun(uuid(), "RUNNING")
        store.begin(create.assistantId, question, original)
        store.finishRun(create.assistantId, original, "SUCCEEDED", "", draft = oldReply)
        val chat = create.copy(action = "chat")
        val before = engine.request(chat)
        val cursor = checkNotNull(before.history)
        val retry = create.copy(action = HostHistoryActions.REGENERATE, runId = uuid(),
            history = HostHistoryRequest(epoch = cursor.epoch, messageId = question.id, expectedTail = cursor.tail))
        val tail = chat.copy(after = before.lastSequence, history = HostHistoryRequest(epoch = cursor.epoch))

        try {
            assertTrue(engine.request(retry).ok)
            awaitRun(engine, retry, "APPROVAL")
            val awaitingApproval = engine.request(tail)
            assertTrue(awaitingApproval.messages.isEmpty())
            val pendingBatch = checkNotNull(awaitingApproval.draft)
            assertEquals(listOf("wire-probe"), pendingBatch.toolCalls.map { it.wireId() })
            assertFalse(pendingBatch.isStreaming)
            assertTrue(pendingBatch.content.isBlank())
            assertNull(engine.request(chat.copy(before = before.lastSequence)).draft)
            assertFalse(entered.isCompleted)
            assertTrue(engine.request(retry.copy(action = "stop")).ok)
            val stopping = engine.request(tail)
            assertNull(stopping.draft)
            assertNull(stopping.toolActivity)
            awaitRun(engine, retry, "STOPPED")
            assertFalse(entered.isCompleted)
            assertEquals(before.messages, engine.request(chat).messages)

            val second = retry.copy(runId = uuid())
            assertTrue(engine.request(second).ok)
            val approval = awaitRun(engine, second, "APPROVAL")
            assertTrue(engine.request(second.copy(action = "approve", approvalId = approval.approvalId, approved = true)).ok)
            withContext(Dispatchers.Default) { withTimeout(5_000) { entered.await() } }
            val running = engine.request(tail)
            val liveBatch = checkNotNull(running.draft)
            val activity = checkNotNull(running.toolActivity)
            assertEquals(second.runId, activity.runId)
            assertEquals(liveBatch.id, activity.batchId)
            assertEquals(setOf("wire-probe"), activity.runningCallIds)
            assertFalse(liveBatch.isStreaming)
            assertTrue(running.messages.isEmpty())
            assertEquals(before.messages, engine.request(chat).messages)

            releaseTool.complete(Unit)
            withContext(Dispatchers.Default) { withTimeout(5_000) { writingReply.await() } }
            val streaming = engine.request(tail)
            assertTrue(checkNotNull(streaming.draft).isStreaming)
            assertNull(streaming.toolActivity)
            assertEquals(before.messages, engine.request(chat).messages)

            releaseReply.complete(Unit)
            awaitRun(engine, second, "SUCCEEDED")
            val finished = engine.request(chat)
            assertNull(finished.draft)
            assertNull(finished.toolActivity)
            assertEquals(listOf(liveBatch.id), finished.messages.filter { it.toolCalls.isNotEmpty() }.map { it.id })
            assertEquals("Replacement", finished.messages.last().content)
            assertFalse(finished.messages.any { it.id == oldReply.id })
        } finally {
            releaseTool.complete(Unit)
            releaseReply.complete(Unit)
        }
    }

    @Test fun `commands follow the assistant permission mode`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val executions = java.util.concurrent.CopyOnWriteArrayList<String>()
        val factory = ServerCommandFactory { _, _ ->
            object : ShellExecutionPort {
                override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) = PreparedCommand(".") {
                    executions.add(command)
                    ShellExecResult(0, "", "")
                }
                override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Not interactive")
            }
        }
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done")
            else response(request, "", listOf(ToolCall("git", ToolNames.SHELL, """{"command":"git status"}""")))
        }, shell = factory)
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val asked = create.copy(action = "send", runId = uuid(), text = "Inspect")
        assertTrue(engine.request(asked).ok)
        val approval = awaitRun(engine, asked, "APPROVAL")
        assertEquals(ToolNames.SHELL, approval.approvalCall?.name)
        assertTrue(executions.isEmpty())
        assertTrue(engine.request(asked.copy(action = "approve", approvalId = approval.approvalId, approved = false)).ok)
        awaitRun(engine, asked, "SUCCEEDED")
        assertTrue(executions.isEmpty())

        val automatic = create.copy(action = "update", mode = ApprovalMode.AUTO, revision = 1)
        assertTrue(engine.request(automatic).ok)
        val direct = automatic.copy(action = "send", runId = uuid(), text = "Inspect again")
        assertTrue(engine.request(direct).ok)
        awaitRun(engine, direct, "SUCCEEDED")
        assertEquals(listOf("git status"), executions.toList())
    }

    @Test fun `a file is fetched only by its owners output receipt and never via an alias`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done")
            else response(request, "", listOf(ToolCall("report", ToolNames.WRITE, """{"path":"report.txt","content":"result"}""")))
        })
        val a = setup(engine).copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = model.id, mode = ApprovalMode.AUTO)
        val b = a.copy(assistantId = uuid())
        assertTrue(engine.request(a).ok && engine.request(b).ok)
        val run = a.copy(action = "send", runId = uuid(), text = "Write a report")
        assertTrue(engine.request(run).ok)
        awaitRun(engine, run, "SUCCEEDED")
        val receipt = store.history(a.assistantId).single { it.role == MessageRole.TOOL }
        val file = HostFileRequest(receipt.id, 0)
        val fetch = a.copy(action = "download", download = file)
        assertEquals("FILE_UNAVAILABLE", engine.request(fetch.copy(assistantId = b.assistantId)).error)
        assertEquals("FILE_UNAVAILABLE", engine.request(fetch.copy(download = file.copy(index = 1))).error)
        assertEquals("AUTH", engine.request(fetch.copy(token = uuid())).error)
        val out = java.io.ByteArrayOutputStream()
        file.copyTo(out) { checkNotNull(engine.request(fetch.copy(download = it)).file) }
        assertEquals("result", out.toString(Charsets.UTF_8))
        val report = store.files.directory(a.assistantId, "workspace").resolve("report.txt")
        val other = Files.writeString(store.files.directory(b.assistantId, "memory").resolve("report.md"), "private")
        Files.delete(report)
        if (windowsHost) {
            withDirectoryAlias(report, other.parent) { assertEquals("FILE_UNAVAILABLE", engine.request(fetch).error) }
        } else {
            Files.createSymbolicLink(report, other)
            assertEquals("FILE_UNAVAILABLE", engine.request(fetch).error)
            Files.delete(report)
        }
        Files.createLink(report, other)
        assertEquals("FILE_UNAVAILABLE", engine.request(fetch).error)
    }

    @Test fun `present binds a binary deliverable to the bytes checked by the assistant`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done")
            else response(request, "", listOf(ToolCall("result", ToolNames.PRESENT, """{"path":"chart.bin"}""")))
        })
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val original = ByteArray(HostFileChunk.BYTES + 5) { (it % 251).toByte() }
        val file = Files.write(store.files.directory(create.assistantId, "workspace").resolve("chart.bin"), original)
        val run = create.copy(action = "send", runId = uuid(), text = "Give me the result")
        assertTrue(engine.request(run).ok)
        awaitRun(engine, run, "SUCCEEDED")
        val receipt = store.history(create.assistantId).single { it.toolName == ToolNames.PRESENT && it.role == MessageRole.TOOL }
        val download = create.copy(action = "download", download = HostFileRequest(receipt.id, 0))
        val chunk = checkNotNull(engine.request(download).file)
        val tail = download.copy(download = HostFileRequest(receipt.id, 0, offset = HostFileChunk.BYTES.toLong()))
        val decoder = java.util.Base64.getDecoder()
        assertTrue(original.copyOf(HostFileChunk.BYTES).contentEquals(decoder.decode(chunk.data)))
        assertTrue(original.copyOfRange(HostFileChunk.BYTES, original.size)
            .contentEquals(decoder.decode(checkNotNull(engine.request(tail).file).data)))
        Files.write(file, original.reversedArray())
        assertEquals("FILE_UNAVAILABLE", engine.request(tail).error)
        assertEquals("FILE_UNAVAILABLE", engine.request(download).error)
    }

    @Test fun `overdue schedule admits once, isolates tool output and retires its journal with the task`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val entered = CompletableDeferred<LlmChatRequest>()
        val release = CompletableDeferred<Unit>()
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done") else {
                entered.complete(request)
                release.await()
                response(request, "", listOf(ToolCall("out", ToolNames.WRITE, """{"path":"task.txt","content":"result"}""")))
            }
        })
        val a = setup(engine).copy(action = "create", assistantId = uuid(), name = "A", modelId = model.id, mode = ApprovalMode.AUTO)
        val b = a.copy(assistantId = uuid(), name = "B")
        assertTrue(engine.request(a).ok && engine.request(b).ok)
        val prior = HostRun(uuid(), "RUNNING")
        store.begin(a.assistantId, AgentMessage(role = MessageRole.USER, content = "private chat"), prior)
        store.publish(a.assistantId, prior.copy(status = "SUCCEEDED"), finished = true)
        val schedule = a.copy(action = "schedule", task = plan(a))
        val first = engine.request(schedule).tasks.single()
        val now = checkNotNull(first.nextAt) + 5 * 60 * 60_000L
        engine.runDue(now)
        val input = withContext(Dispatchers.Default) { withTimeout(5_000) { entered.await() } }
        engine.runDue(now)
        val list = engine.request(a.copy(action = "tasks"))
        val run = list.taskRuns.single()
        val advanced = list.tasks.single()
        assertTrue(checkNotNull(advanced.nextAt) > now)
        assertEquals(run.id, input.conversationId)
        assertEquals(listOf(first.instruction), input.messages.map { it.content })
        assertFalse(input.tools.any { it.name == DELEGATE_TASK_TOOL })
        val chat = engine.request(a.copy(action = "chat"))
        assertEquals(listOf("private chat"), chat.messages.map { it.content })
        assertEquals(1L, chat.lastSequence)
        assertNull(chat.draft)
        val remove = a.copy(action = "deleteTask", task = advanced)
        assertEquals("BUSY", engine.request(remove).error)
        release.complete(Unit)
        val log = a.copy(action = "taskLog", runId = run.id)
        awaitRun(engine, log, "SUCCEEDED")
        engine.runDue(now)
        assertEquals(1, engine.request(a.copy(action = "tasks")).taskRuns.size)
        val receipt = engine.request(log).messages.single { it.role == MessageRole.TOOL }
        assertEquals("NOT_FOUND", engine.request(log.copy(assistantId = b.assistantId)).error)
        val file = HostFileRequest(receipt.id, 0, taskRunId = run.id)
        val fetch = a.copy(action = "download", download = file)
        assertEquals("FILE_UNAVAILABLE", engine.request(fetch.copy(download = file.copy(taskRunId = ""))).error)
        assertTrue(engine.request(fetch).ok)
        assertTrue(engine.request(remove).ok)
        assertEquals("NOT_FOUND", engine.request(log).error)
        assertEquals("FILE_UNAVAILABLE", engine.request(fetch).error)
        assertTrue(store.history(a.assistantId, run.id).isEmpty())
        assertEquals(1L, store.tail(a.assistantId))
        assertEquals("STALE", engine.request(schedule).error)
    }

    @Test fun `permission and service changes pause schedules until explicitly confirmed again`() = runTest {
        val store = open()
        val engine = ServerEngine(store, backgroundScope, fake { error("A paused task cannot run") })
        val a = setup(engine).copy(action = "create", assistantId = uuid(), name = "A", modelId = model.id)
        assertTrue(engine.request(a).ok)
        val original = engine.request(a.copy(action = "schedule", task = plan(a))).tasks.single()
        val automatic = a.copy(action = "update", mode = ApprovalMode.AUTO, revision = 1)
        assertTrue(engine.request(automatic).ok)
        assertEquals("STALE", engine.request(automatic.copy(mode = ApprovalMode.ASK)).error)
        val incomplete = automatic.copy(action = "send", runId = uuid(), text = "Old permission snapshot")
        assertEquals("STALE", engine.request(incomplete.copy(mode = ApprovalMode.ASK)).error)
        assertEquals("STALE", engine.request(incomplete.copy(modelId = "")).error)
        val paused = engine.request(a.copy(action = "tasks")).tasks.single()
        assertTrue(paused.paused)
        assertEquals("STALE", engine.request(a.copy(action = "resumeTask", task = paused.copy(mode = automatic.mode))).error)
        val resume = a.copy(action = "resumeTask", task = paused)
        val confirmed = engine.request(resume).tasks.single()
        assertFalse(confirmed.paused)
        assertEquals(ApprovalMode.ASK, confirmed.mode)
        val revoke = a.copy(action = "sync", itemId = provider.id, revision = 2)
        assertTrue(engine.request(revoke).ok)
        assertTrue(engine.request(revoke.copy(revision = 3, provider = provider)).ok)
        assertEquals("STALE", engine.request(resume).error)
        val latePlan = automatic.copy(action = "schedule", task = plan(automatic))
        assertEquals("STALE", engine.request(latePlan).error)
        assertEquals("STALE", engine.request(incomplete).error)
        assertTrue(store.history(a.assistantId).isEmpty())
        engine.runDue(checkNotNull(original.nextAt))
        val listing = engine.request(a.copy(action = "tasks"))
        assertTrue(listing.tasks.single().paused)
        assertTrue(listing.taskRuns.isEmpty())
    }

    @Test fun `coalesced regrant with identical credentials cannot carry over approvals or schedules`() = runTest {
        val store = open()
        val engine = ServerEngine(store, backgroundScope, fake { awaitCancellation() })
        val owner = setup(engine).copy(action = "create", assistantId = uuid(), name = "A", modelId = model.id)
        assertTrue(engine.request(owner).ok)
        val initial = engine.request(owner.copy(action = "schedule", task = plan(owner))).tasks.single()
        val send = owner.copy(action = "send", runId = uuid(), text = "Start")
        assertEquals("STALE", engine.request(send.copy(modelGrant = null)).error)
        assertTrue(engine.request(send).ok)
        // The phone was offline for revision 2; only its final desired state reaches the server.
        val reshare = owner.copy(action = "sync", itemId = provider.id, revision = 3, provider = provider)
        assertTrue(engine.request(reshare).ok)
        runCurrent()
        awaitRun(engine, send, "INTERRUPTED")
        val paused = store.tasks(owner.assistantId).single()
        assertEquals(initial.pause(), paused)
        assertEquals("STALE", engine.request(send.copy(runId = uuid())).error)
        val resume = owner.copy(action = "resumeTask", task = paused)
        assertEquals("STALE", engine.request(resume).error)
        assertTrue(engine.request(resume.copy(modelGrant = HostModelGrant(provider.id, 3))).ok)
        assertTrue(engine.request(reshare).ok)
        assertFalse(store.tasks(owner.assistantId).single().paused)
    }

    private fun drawingGrant(base: HostRequest) = base.copy(action = "service", itemId = "image", revision = 1,
        text = HostWire.json.encodeToString(com.henry.dalapp.host.HostService(
            image = ImageGenConfig(provider = ImageGenProvider.OPENAI, apiKey = "fixture"))))

    @Test fun `phone drawing needs a committed channel and revoked approval cannot start it`() = runTest {
        val store = open()
        val target = uuid()
        val offered = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            val source = checkNotNull(request.messages.first().delegationSource)
            offered[source.delegationId] = request.tools.map { it.name }.toSet()
            if (request.messages.first().content == "approval" && request.messages.last().role == MessageRole.USER)
                response(request, "", listOf(ToolCall("draw", IMAGE_GENERATE_TOOL_NAME, """{"prompt":"icon"}""")))
            else response(request, "Done")
        })
        val base = setup(engine)
        val artist = base.copy(action = "create", assistantId = target, name = "Artist", modelId = model.id, mode = ApprovalMode.ASK)
        assertTrue(engine.request(artist).ok)
        val image = drawingGrant(base)
        assertTrue(engine.request(image).ok)
        val phone = uuid()
        fun send(text: String, channel: Boolean): HostRequest {
            val id = uuid()
            return artist.copy(action = "send", runId = id, text = text,
                delegationSource = DelegationSource(id, phone, "Owner", DelegationDevice.PHONE),
                handoff = if (channel) com.henry.dalapp.host.HostHandoffRef(id, uuid(), target, phone) else null)
        }
        val noChannel = send("no-channel", false)
        assertTrue(engine.request(noChannel).ok)
        awaitRun(engine, artist.copy(runId = noChannel.runId), "SUCCEEDED")
        assertFalse(IMAGE_GENERATE_TOOL_NAME in offered.getValue(noChannel.runId))
        val bound = send("approval", true)
        val ref = checkNotNull(bound.handoff)
        assertEquals("INVALID", engine.request(bound.copy(handoff = ref.copy(phoneOwnerId = uuid()))).error)
        assertTrue(engine.request(bound).ok)
        val check = artist.copy(runId = bound.runId)
        val pending = awaitRun(engine, check, "APPROVAL")
        assertEquals(IMAGE_GENERATE_TOOL_NAME, pending.approvalCall?.name)
        val names = offered.getValue(bound.runId)
        assertTrue(IMAGE_GENERATE_TOOL_NAME in names)
        assertFalse(DELEGATE_TASK_TOOL in names || GENERATE_SPEECH_TOOL in names || PRESENT_TOOL_NAME in names)
        assertTrue(engine.request(image.copy(revision = 2, text = "")).ok)
        awaitRun(engine, check, "INTERRUPTED")
        assertFalse(engine.request(check.copy(action = "approve", approvalId = pending.approvalId, approved = true)).ok)
        assertTrue(engine.request(check.copy(action = "handoff", handoff = ref)).handoffImages.isEmpty())
        val revoked = send("revoked", true)
        assertTrue(engine.request(revoked).ok)
        awaitRun(engine, artist.copy(runId = revoked.runId), "SUCCEEDED")
        assertFalse(IMAGE_GENERATE_TOOL_NAME in offered.getValue(revoked.runId))
    }

    @Test fun `a committed handoff owns only its peer result and survives recipient deletion`() = runTest {
        val root = folder.newFolder().toPath()
        val store = open(root)
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val sender = uuid()
        val target = uuid()
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.conversationId == sender) {
                if (request.messages.last().role == MessageRole.TOOL) response(request, "Sent")
                else response(request, "", listOf(ToolCall("peer", DELEGATE_TASK_TOOL,
                    """{"targetId":"$target","title":"Report","task":"Check"}""")))
            } else {
                assertEquals(request.messages.first().delegationSource?.delegationId, request.conversationId)
                assertTrue(request.tools.any { it.name == IMAGE_GENERATE_TOOL_NAME })
                assertFalse(request.tools.any { it.name in setOf(DELEGATE_TASK_TOOL, GENERATE_SPEECH_TOOL, PRESENT_TOOL_NAME) })
                val active = store.activeRuns().single { it.first == target }.second
                assertNotNull(store.handoffReceipt(sender, active.id))
                if (request.messages.last().role == MessageRole.TOOL) response(request, "Returned")
                else response(request, "", listOf(ToolCall("note", ToolNames.WRITE,
                    """{"scope":"memory","path":"private.md","content":"private"}""")))
            }
        })
        val a = setup(engine).copy(action = "create", assistantId = sender, name = "Same", modelId = model.id, mode = ApprovalMode.AUTO)
        val b = a.copy(assistantId = target, mode = ApprovalMode.ASK)
        assertTrue(engine.request(drawingGrant(a.copy(assistantId = ""))).ok)
        assertTrue(engine.request(a).ok && engine.request(b).ok)
        val start = a.copy(action = "send", runId = uuid(), text = "Delegate")
        assertTrue(engine.request(start).ok)
        awaitRun(engine, start, "SUCCEEDED")
        val id = store.activeRuns().single { it.first == target }.second.id
        val source = DelegationSource(id, sender, a.name, DelegationDevice.SERVER)
        val question = checkNotNull(store.run(target, id)).question
        assertEquals(source, question.delegationSource)
        assertEquals(delegationText("Report", "Check"), question.content)
        val targetRun = b.copy(action = "run", runId = id)
        val approval = awaitRun(engine, targetRun, "APPROVAL")
        val log = engine.request(targetRun.copy(action = "delegationLog"))
        assertEquals(approval.approvalId, log.run?.approvalId)
        assertEquals("Report", log.run?.delegationTitle)
        assertEquals(source, log.messages.first().delegationSource)
        assertTrue(engine.request(b.copy(action = "chat")).messages.isEmpty())
        assertEquals("NOT_FOUND", engine.request(targetRun.copy(action = "delegationLog", assistantId = sender)).error)
        val lookup = a.copy(action = "handoff", runId = id)
        val waiting = checkNotNull(engine.request(lookup).run)
        assertEquals("APPROVAL", waiting.status)
        assertEquals("", waiting.approvalId)
        assertEquals("", waiting.preview)
        assertEquals("NOT_FOUND", engine.request(lookup.copy(assistantId = target)).error)
        assertEquals("BUSY", engine.request(a.copy(action = "delete")).error)
        assertTrue(engine.request(targetRun.copy(action = "approve", approvalId = approval.approvalId, approved = true)).ok)
        awaitRun(engine, targetRun, "SUCCEEDED")
        assertTrue(engine.request(b.copy(action = "delete")).ok)
        store.close()
        val reopened = ServerEngine(open(root), backgroundScope, fake { error("No replay") })
        assertEquals(HostRun(id, "SUCCEEDED", "Returned"), reopened.request(lookup).run)
        assertEquals("NOT_FOUND", reopened.request(targetRun).error)
    }

    @Test fun `flagged peers coalesce while issuer busy and outcome events never move or repeat`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val issuer = uuid()
        val peers = List(3) { uuid() }
        val b = CompletableDeferred<Unit>()
        val c = CompletableDeferred<Unit>()
        val d = CompletableDeferred<Unit>()
        val busy = CompletableDeferred<Unit>()
        val busyInput = CompletableDeferred<LlmChatRequest>()
        val resumed = CompletableDeferred<LlmChatRequest>()
        val finishResume = CompletableDeferred<Unit>()
        val wakes = java.util.concurrent.atomic.AtomicInteger()
        fun delegate(index: Int, resume: Boolean) = ToolCall("peer-$index", DELEGATE_TASK_TOOL,
            """{"targetId":"${peers[index]}","title":"Item $index","task":"Check $index","resumeOnCompletion":$resume}""")
        val engine = ServerEngine(store, worker, fake { request ->
            val question = request.messages.lastOrNull { it.role == MessageRole.USER }?.content
            when {
                question == delegationText("Item 0", "Check 0") -> { b.await(); response(request, "first-result-271") }
                question == delegationText("Item 1", "Check 1") -> { c.await(); response(request, "") }
                question == delegationText("Item 2", "Check 2") -> { d.await(); response(request, "background-result-182") }
                request.conversationId == issuer -> when {
                    question == "Parallel checks" && request.messages.last().role == MessageRole.USER &&
                        !request.messages.last().isDelegationEvent ->
                        response(request, "", peers.indices.map { delegate(it, it < 2) })
                    question == "Parallel checks" -> response(request, "Waiting for results")
                    question == "Busy owner turn" && !request.messages.last().isDelegationEvent -> {
                        busyInput.complete(request)
                        busy.await(); response(request, "Other work done")
                    }
                    question == "Read latest receipts" -> response(request, "Read")
                    else -> {
                        wakes.incrementAndGet()
                        resumed.complete(request)
                        finishResume.await()
                        response(request, "Combined")
                    }
                }
                else -> error("Unknown lane")
            }
        })
        val a = setup(engine).copy(action = "create", assistantId = issuer, name = "Issuer", modelId = model.id, mode = ApprovalMode.AUTO)
        for (id in peers + issuer) assertTrue(engine.request(a.copy(assistantId = id)).ok)
        val start = a.copy(action = "send", runId = uuid(), text = "Parallel checks")
        assertTrue(engine.request(start).ok)
        awaitRun(engine, start, "SUCCEEDED")
        val peerRuns = store.activeRuns().toMap()
        fun peer(index: Int) = a.copy(action = "run", assistantId = peers[index], runId = peerRuns.getValue(peers[index]).id)
        fun resultId(index: Int) = delegationResultId(peer(index).runId)
        val tick = System.currentTimeMillis()
        b.complete(Unit)
        awaitRun(engine, peer(0), "SUCCEEDED")
        engine.runDue(tick)
        assertTrue(store.activeRuns().none { it.first == issuer })
        assertFalse(store.history(issuer).any { it.isDelegationEvent })
        val otherWork = start.copy(runId = uuid(), text = "Busy owner turn")
        assertTrue(engine.request(otherWork).ok)
        assertEquals(listOf(resultId(0)), store.history(issuer).filter { it.isDelegationEvent }.map { it.id })
        c.complete(Unit)
        awaitRun(engine, peer(1), "FAILED")
        engine.runDue(tick)
        assertEquals(otherWork.runId, store.activeRuns().single { it.first == issuer }.second.id)
        assertEquals(0, wakes.get())
        busy.complete(Unit)
        awaitRun(engine, otherWork, "SUCCEEDED")
        val prefix = store.history(issuer)
        engine.runDue(tick)
        val automatic = store.activeRuns().single { it.first == issuer }.second.id
        val input = withContext(Dispatchers.Default) { withTimeout(5_000) { resumed.await() } }
        val previous = busyInput.await()
        val previousModelMessages = HistoryProjector.projectForModel(previous.messages, previous.preset)
        val nextModelMessages = HistoryProjector.projectForModel(input.messages, input.preset)
        assertEquals(previousModelMessages, nextModelMessages.take(previousModelMessages.size))
        assertEquals(1, input.messages.count { it.id == resultId(0) })
        assertEquals(1, input.messages.count { it.id == resultId(1) })
        assertFalse(input.messages.any { it.id == resultId(2) })
        val marker = checkNotNull(store.run(issuer, automatic)).question
        assertEquals(MessageRole.NOTICE, marker.role)
        assertTrue(marker.isDelegationEvent)
        assertEquals(marker.id, input.messages.last().id)
        assertEquals(prefix, store.history(issuer).take(prefix.size))
        assertEquals(listOf(resultId(1), marker.id), store.history(issuer).drop(prefix.size).map { it.id })
        finishResume.complete(Unit)
        awaitRun(engine, a.copy(runId = automatic), "SUCCEEDED")
        assertEquals(1, wakes.get())
        d.complete(Unit)
        awaitRun(engine, peer(2), "SUCCEEDED")
        repeat(2) { engine.runDue(tick) }
        assertTrue(store.activeRuns().isEmpty())
        val manual = start.copy(runId = uuid(), text = "Read latest receipts")
        assertTrue(engine.request(manual).ok)
        awaitRun(engine, manual, "SUCCEEDED")
        assertEquals(listOf(resultId(0), resultId(1), marker.id, resultId(2)),
            store.history(issuer).filter { it.isDelegationEvent }.map { it.id })
        val historicalReceipt = checkNotNull(store.handoffReceipt(issuer, peer(0).runId))
        assertEquals(resultId(0), delegationResultId(AgentJson.parseToJsonElement(historicalReceipt.content).jsonObject.getValue("id").jsonPrimitive.content))
    }

    @Test fun `waiting hands control to the user while a blocked peer returns its actual failure`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val issuer = uuid()
        val recipient = uuid()
        val releasePeer = CompletableDeferred<Unit>()
        val question = "Which region?"
        val obstacle = "No access to quotes"
        fun handBack(status: String, reason: String): ToolCall {
            val plan = TaskPlan("Check prices", listOf(PlanStep("Check", "in_progress")),
                listOf(PlanCriterion("Current price", false)), status, reason)
            return ToolCall("plan", TASK_PLAN_TOOL_NAME, AgentJson.encodeToString(plan))
        }
        val engine = ServerEngine(store, worker, fake { request ->
            val peer = request.messages.first().delegationSource != null
            when {
                request.messages.last().toolName == TASK_PLAN_TOOL_NAME -> response(request, if (peer) "See details" else question)
                peer -> {
                    releasePeer.await()
                    response(request, "", listOf(handBack("blocked", obstacle)))
                }
                request.messages.last().role == MessageRole.USER -> response(request, "", listOf(
                    ToolCall("peer", DELEGATE_TASK_TOOL,
                        """{"targetId":"$recipient","title":"Check","task":"Read","resumeOnCompletion":true}"""),
                    handBack("waiting", question),
                ))
                else -> error("No automatic follow-up after a handoff")
            }
        })
        val a = setup(engine).copy(action = "create", assistantId = issuer, name = "A", modelId = model.id, mode = ApprovalMode.AUTO)
        assertTrue(engine.request(a).ok && engine.request(a.copy(assistantId = recipient)).ok)
        val start = a.copy(action = "send", runId = uuid(), text = "Dispatch")
        assertTrue(engine.request(start).ok)
        awaitRun(engine, start, "SUCCEEDED")
        assertEquals(0, engine.request(a.copy(action = "chat")).assistants.single().pendingContinuations)
        val peerId = store.activeRuns().single { it.first == recipient }.second.id
        releasePeer.complete(Unit)
        val peer = awaitRun(engine, a.copy(assistantId = recipient, runId = peerId), "FAILED")
        assertEquals(obstacle, peer.detail)
        engine.runDue(System.currentTimeMillis())
        assertTrue(store.activeRuns().isEmpty())
        assertTrue(store.history(issuer).none { it.isDelegationEvent })
    }

    @Test fun `canceling during an issuing run leaves peer work and result intact without admitting a resume`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val issuer = uuid()
        val recipient = uuid()
        val sent = CompletableDeferred<Unit>()
        val finishSender = CompletableDeferred<Unit>()
        val finishReceiver = CompletableDeferred<Unit>()
        val engine = ServerEngine(store, worker, fake { request ->
            when {
                request.messages.first().delegationSource != null -> { finishReceiver.await(); response(request, "Returned") }
                request.messages.last().role == MessageRole.TOOL -> { sent.complete(Unit); finishSender.await(); response(request, "Dispatched") }
                request.messages.last().content == "Dispatch" -> response(request, "", listOf(ToolCall("peer", DELEGATE_TASK_TOOL,
                    """{"targetId":"$recipient","title":"Check","task":"Read","resumeOnCompletion":true}""")))
                else -> response(request, "Read result")
            }
        })
        val a = setup(engine).copy(action = "create", assistantId = issuer, name = "A", modelId = model.id, mode = ApprovalMode.AUTO)
        assertTrue(engine.request(a).ok && engine.request(a.copy(assistantId = recipient)).ok)
        val start = a.copy(action = "send", runId = uuid(), text = "Dispatch")
        assertTrue(engine.request(start).ok)
        withContext(Dispatchers.Default) { withTimeout(5_000) { sent.await() } }
        val peerId = store.activeRuns().single { it.first == recipient }.second.id
        assertEquals(1, engine.request(a.copy(action = "chat")).assistants.single().pendingContinuations)
        assertEquals(0, store.assistants().single { it.id == issuer }.pendingContinuations)
        val cancel = a.copy(action = "cancelContinuations")
        assertEquals(0, engine.request(cancel).assistants.single().pendingContinuations)
        assertEquals(0, engine.request(cancel).assistants.single().pendingContinuations)
        assertTrue(store.activeRuns().any { it.second.id == peerId })
        finishSender.complete(Unit)
        finishReceiver.complete(Unit)
        awaitRun(engine, start, "SUCCEEDED")
        awaitRun(engine, a.copy(assistantId = recipient, runId = peerId), "SUCCEEDED")
        engine.runDue(System.currentTimeMillis())
        assertTrue(store.activeRuns().isEmpty())
        val next = start.copy(runId = uuid(), text = "Read result")
        assertTrue(engine.request(next).ok)
        awaitRun(engine, next, "SUCCEEDED")
        assertEquals(listOf(delegationResultId(peerId)), store.history(issuer).filter { it.isDelegationEvent }.map { it.id })
    }

    @Test fun `restart keeps pending peer outcomes and records delivery only once across further restarts`() = runTest {
        val root = folder.newFolder().toPath()
        val store = open(root)
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val issuer = uuid()
        val recipient = uuid()
        val engine = ServerEngine(store, worker, fake { request ->
            when {
                request.messages.first().delegationSource != null -> response(request, "durable-result-596")
                request.messages.last().role == MessageRole.TOOL -> response(request, "Waiting")
                else -> response(request, "", listOf(ToolCall("peer", DELEGATE_TASK_TOOL,
                    """{"targetId":"$recipient","title":"Lookup","task":"Check","resumeOnCompletion":true}""")))
            }
        })
        val a = setup(engine).copy(action = "create", assistantId = issuer, name = "A", modelId = model.id, mode = ApprovalMode.AUTO)
        assertTrue(engine.request(a).ok && engine.request(a.copy(assistantId = recipient)).ok)
        val start = a.copy(action = "send", runId = uuid(), text = "Find something")
        assertTrue(engine.request(start).ok)
        awaitRun(engine, start, "SUCCEEDED")
        val receipt = store.history(issuer).single { it.toolName == DELEGATE_TASK_TOOL }
        val id = AgentJson.parseToJsonElement(receipt.content).jsonObject.getValue("id").jsonPrimitive.content
        awaitRun(engine, a.copy(assistantId = recipient, runId = id), "SUCCEEDED")
        assertEquals(1, engine.request(a.copy(action = "chat")).assistants.single().pendingContinuations)
        worker.coroutineContext.job.cancelAndJoin()
        store.close()
        repeat(2) { reopening ->
            open(root).use { reopened ->
                val nextWorker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
                val seen = CompletableDeferred<LlmChatRequest>()
                val nextEngine = ServerEngine(reopened, nextWorker, fake { request -> seen.complete(request); response(request, "Read") })
                nextEngine.runDue(System.currentTimeMillis())
                assertTrue(reopened.activeRuns().isEmpty())
                assertFalse(seen.isCompleted)
                val prefix = reopened.history(issuer)
                assertEquals(0, nextEngine.request(a.copy(action = "chat")).assistants.single().pendingContinuations)
                val next = start.copy(runId = uuid(), text = "Read #$reopening")
                assertTrue(nextEngine.request(next).ok)
                awaitRun(nextEngine, next, "SUCCEEDED")
                assertEquals(1, seen.await().messages.count { it.id == delegationResultId(id) })
                assertEquals(prefix, reopened.history(issuer).take(prefix.size))
                assertEquals(listOf(delegationResultId(id)), reopened.history(issuer).filter { it.isDelegationEvent }.map { it.id })
                assertTrue(reopened.history(recipient).isEmpty())
                nextWorker.coroutineContext.job.cancelAndJoin()
            }
        }
    }


    @Test fun `every pending receipt is delivered only at the next main turn boundary`() {
        val store = open()
        val owner = HostAssistant(uuid(), "Issuer", model.id)
        val sender = uuid()
        assertTrue(store.create(owner))
        val turn = HostRun(uuid(), "RUNNING")
        store.begin(owner.id, AgentMessage(role = MessageRole.USER, content = "Delegate work"), turn)
        val receipts = List(30) { uuid() }
        for ((index, id) in receipts.withIndex()) {
            // A durable assignment without a matching peer run is interrupted, not retried.
            val receipt = AgentMessage(role = MessageRole.TOOL, toolName = DELEGATE_TASK_TOOL, createdAt = index + 1L,
                toolStatus = ToolOutcomeStatus.SUCCEEDED,
                content = """{"id":"$id","targetId":"$sender","targetName":"Peer","title":"Check"}""")
            store.publish(owner.id, turn, listOf(receipt), handoffId = id)
        }
        store.finishRun(owner.id, turn, "SUCCEEDED", "Dispatched")
        val prefix = store.history(owner.id)
        val task = plan(HostRequest("create", modelId = model.id)).copy(nextAt = System.currentTimeMillis())
        assertTrue(store.createTask(owner.id, task))
        val scheduled = HostRun(uuid(), "RUNNING", taskId = task.id, startedAt = checkNotNull(task.nextAt))
        store.begin(owner.id, AgentMessage(role = MessageRole.USER, content = task.instruction), scheduled, task)
        store.finishRun(owner.id, scheduled, "SUCCEEDED", "Finished")
        val incoming = HostRun(uuid(), "RUNNING", issuer = "Peer")
        val source = DelegationSource(incoming.id, sender, incoming.issuer, DelegationDevice.PHONE)
        store.begin(owner.id, AgentMessage(role = MessageRole.USER, content = "Incoming", delegationSource = source), incoming)
        store.finishRun(owner.id, incoming, "SUCCEEDED", "Replied")
        assertEquals(prefix, store.history(owner.id))
        assertTrue(store.history(owner.id, scheduled.id).none { it.isDelegationEvent })
        assertTrue(store.history(owner.id, incoming.id).none { it.isDelegationEvent })
        val manual = HostRun(uuid(), "RUNNING")
        val question = AgentMessage(role = MessageRole.USER, content = "Read results")
        store.begin(owner.id, question, manual)
        assertEquals(prefix, store.history(owner.id).take(prefix.size))
        assertEquals(receipts.map(::delegationResultId) + question.id, store.history(owner.id).drop(prefix.size).map { it.id })
    }

    @Test fun `delegation list pages in both directions with stable cursors and distinct titles`() = runTest {
        val store = open()
        val engine = ServerEngine(store, backgroundScope, fake { error("No model calls") })
        val a = setup(engine).copy(action = "create", assistantId = uuid(), name = "Recipient", modelId = model.id)
        assertTrue(engine.request(a).ok)
        val sender = uuid()
        val ids = List(33) { uuid() }
        for ((index, id) in ids.withIndex()) {
            val run = HostRun(id, "RUNNING", issuer = "Peer", startedAt = store.nextDelegationStart(a.assistantId, 1),
                delegationTitle = "Review #$index")
            store.begin(a.assistantId, AgentMessage(role = MessageRole.USER, content = "Work",
                delegationSource = DelegationSource(id, sender, run.issuer, DelegationDevice.PHONE)), run)
            store.finishRun(a.assistantId, run, "SUCCEEDED", "Replied")
        }
        val list = a.copy(action = "delegationRuns")
        val latest = engine.request(list)
        assertEquals(ids.takeLast(30), latest.taskRuns.map { it.id })
        assertEquals((3..32).map { "Review #$it" }, latest.taskRuns.map { it.delegationTitle })
        assertTrue(latest.hasEarlier)
        assertFalse(latest.hasLater)
        val older = engine.request(list.copy(before = latest.firstSequence))
        assertEquals(ids.take(3), older.taskRuns.map { it.id })
        assertFalse(older.hasEarlier)
        assertTrue(older.hasLater)
        assertEquals(latest, engine.request(list.copy(after = older.lastSequence)))
        assertEquals("CURSOR_INVALID", engine.request(list.copy(before = 2, after = 1)).error)
    }

    @Test fun `group persona changes require the matching phone receipt and survive a lost approval reply`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done")
            else response(request, "", listOf(ToolCall("edit", UpdateProfileTool.TOOL_NAME,
                """{"name":"  Renamed  ","identity":"Editor","gender":"女","appearance":"银发","user":"new owner profile"}""")))
        })
        val base = setup(engine)
        val sync = base.copy(action = "user", revision = 1, text = "old owner profile")
        assertTrue(engine.request(sync).ok)
        val assistant = base.copy(action = "create", assistantId = uuid(), name = "Writer", modelId = model.id, mode = ApprovalMode.AUTO)
        assertTrue(engine.request(assistant).ok)
        val send = groupRequest(engine, assistant).first.copy(userGrant = 1)
        assertTrue(engine.request(send).ok)
        val pending = awaitRun(engine, send, "APPROVAL")
        assertEquals(PhoneProposal.User(sync.text, "new owner profile"), pending.phoneProposal())
        val changes = HostWire.json.parseToJsonElement(pending.preview).jsonObject
        assertEquals("女", changes.getValue(UpdateProfileTool.GENDER).jsonPrimitive.content)
        assertEquals("银发", changes.getValue(UpdateProfileTool.APPEARANCE).jsonPrimitive.content)
        assertEquals("", changes.getValue(UpdateProfileTool.BEFORE).jsonObject.getValue(UpdateProfileTool.APPEARANCE).jsonPrimitive.content)
        val roster = checkNotNull(engine.request(base.copy(action = "list")).assistants.single().active)
        assertNull(roster.approvalCall)
        assertTrue(roster.preview.isEmpty())
        val allow = send.copy(action = "approve", groupRef = null, approvalId = pending.approvalId, approved = true)
        assertEquals("INVALID", engine.request(allow).error)
        val approved = allow.copy(phoneEdit = HostPhoneEdit(true, revision = 2))
        assertEquals("STALE", engine.request(approved.copy(approvalId = uuid())).error)
        assertEquals("STALE", engine.request(approved.copy(phoneEdit = HostPhoneEdit(true, revision = 4))).error)
        assertEquals(sync.text, store.config().user)
        assertEquals(assistant.name, store.assistants().single().name)
        assertEquals(2L, engine.request(approved).revision)
        assertEquals("STALE", engine.request(approved).error)
        val retry = sync.copy(revision = 2, text = "new owner profile")
        assertEquals(2L, engine.request(retry).revision)
        assertEquals("STALE", engine.request(sync).error)
        val output = checkNotNull(awaitRun(engine, send, "SUCCEEDED").groupOutput)
        assertEquals("Done", output.text)
        assertTrue(output.mentions.isEmpty())
        assertEquals(retry.text, store.config().user)
        val updated = store.assistants().single()
        assertEquals("Renamed", updated.name)
        assertEquals("Editor", updated.identity)
        assertEquals(FriendExpression(gender = "女", appearance = "银发"), updated.expression)
        assertEquals(1L, updated.revision)
        assertTrue(store.history(updated.id).isEmpty())
    }

    @Test fun `a phone skill creation stays private and an edit replaces only its approved shared revision`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val shared = SkillDocument("guide", "Guide", "Checklist", "Old steps")
        val read = buildJsonObject { put("id", JsonPrimitive(shared.id)) }
        val revision = AgentJson.parseToJsonElement(createReadSkillTool { shared }.execute(read).contentJson)
            .jsonObject.getValue("revision")
        val engine = ServerEngine(store, worker, fake { request ->
            val last = request.messages.last()
            if (last.role == MessageRole.TOOL) response(request, "Done") else {
                val args = buildJsonObject {
                    put("id", JsonPrimitive(last.content)); put("name", JsonPrimitive(shared.name))
                    put("description", JsonPrimitive(shared.description)); put("body", JsonPrimitive("New steps"))
                    if (last.content == shared.id) put("revision", revision)
                }
                response(request, "", listOf(ToolCall(uuid(), SKILL_SAVE_TOOL_NAME, args.toString())))
            }
        })
        val base = setup(engine)
        val grant = base.copy(action = "skill", itemId = shared.id, text = HostWire.json.encodeToString(shared), revision = 1)
        assertTrue(engine.request(grant).ok)
        val assistant = base.copy(action = "create", assistantId = uuid(), name = "Writer", modelId = model.id, mode = ApprovalMode.AUTO)
        assertTrue(engine.request(assistant).ok)
        for (id in listOf("new-guide", shared.id)) {
            val send = assistant.copy(action = "send", runId = uuid(), text = id)
            assertTrue(engine.request(send).ok)
            val run = awaitRun(engine, send, "APPROVAL")
            val proposal = (run.phoneProposal() as PhoneProposal.Skill).proposal
            assertEquals(id, proposal.id)
            assertEquals(id == shared.id, proposal.document.enabled)
            val approve = send.copy(action = "approve", text = "", approvalId = run.approvalId, approved = true)
            assertEquals("INVALID", engine.request(approve).error)
            val document = proposal.document.copy(updatedAt = 123L)
            val receipt = if (proposal.updating) HostPhoneEdit(true, 2, document) else HostPhoneEdit(true)
            assertEquals("INVALID", engine.request(approve.copy(phoneEdit = receipt.copy(skill = document.copy(body = "other")))).error)
            if (proposal.updating) assertEquals("STALE", engine.request(approve.copy(phoneEdit = receipt.copy(revision = 4))).error)
            assertEquals(shared, store.config().skills.getValue(shared.id).item)
            assertTrue(engine.request(approve.copy(phoneEdit = receipt)).ok)
            awaitRun(engine, send, "SUCCEEDED")
            assertEquals(setOf(shared.id), store.config().skills.keys)
            if (proposal.updating) {
                assertEquals(document, store.config().skills.getValue(id).item)
                assertTrue(engine.request(grant.copy(text = HostWire.json.encodeToString(document), revision = 2)).ok)
            }
        }
    }

    @Test fun `phone save failure or decline never applies the other proposed fields`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done")
            else response(request, "", listOf(ToolCall(uuid(), UpdateProfileTool.TOOL_NAME,
                """{"soul":"edited","appearance":"new appearance","user":"changed"}""")))
        })
        val base = setup(engine)
        assertTrue(engine.request(base.copy(action = "user", revision = 1, text = "unchanged")).ok)
        val assistant = base.copy(action = "create", assistantId = uuid(), name = "Writer", modelId = model.id)
        assertTrue(engine.request(assistant).ok)
        for (accept in listOf(false, true)) {
            val send = assistant.copy(action = "send", text = "edit", runId = uuid(), userGrant = 1)
            assertTrue(engine.request(send).ok)
            val pending = awaitRun(engine, send, "APPROVAL")
            assertTrue(engine.request(send.copy(action = "approve", text = "", approvalId = pending.approvalId, approved = accept,
                phoneEdit = if (accept) HostPhoneEdit(false) else null)).ok)
            awaitRun(engine, send, "SUCCEEDED")
            val result = store.history(assistant.assistantId).last { it.role == MessageRole.TOOL }
            assertEquals(if (accept) ToolOutcomeStatus.FAILED else ToolOutcomeStatus.SKIPPED, result.toolStatus)
            assertEquals("unchanged", store.config().user)
            val persisted = store.assistants().single()
            assertEquals("", persisted.soul)
            assertEquals(FriendExpression(), persisted.expression)
        }
    }

    @Test fun `a group file reply downloads the presented version only through its original run`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) {
                assertEquals(ToolOutcomeStatus.SUCCEEDED, request.messages.last().toolStatus)
                response(request, "")
            } else response(request, "", listOf(ToolCall("present", ToolNames.PRESENT, """{"path":"drafts/report.bin"}""")))
        })
        val assistant = setup(engine).copy(action = "create", assistantId = uuid(), name = "Author", modelId = model.id,
            mode = ApprovalMode.AUTO)
        assertTrue(engine.request(assistant).ok)
        val original = ByteArray(HostFileChunk.BYTES + 7) { it.toByte() }
        val folder = Files.createDirectory(store.files.directory(assistant.assistantId, "workspace").resolve("drafts"))
        val workingCopy = Files.write(folder.resolve("report.bin"), original)
        val (send, input) = groupRequest(engine, assistant)
        assertTrue(engine.request(send).ok)
        val done = awaitRun(engine, send, "SUCCEEDED")
        val file = checkNotNull(done.groupOutput).attachments.single()
        assertEquals("report.bin", file.name)
        assertEquals("", file.localPath)
        assertEquals(GroupOutput("", emptyList(), input.triggerId, listOf(file)), done.groupOutput)
        Files.write(workingCopy, original.reversedArray())
        assertEquals(done, engine.request(send).run)
        val request = HostFileRequest(attachmentId = file.id, groupRunId = send.runId)
        suspend fun download(part: HostFileRequest) = engine.request(assistant.copy(action = "download", download = part))
        assertFalse(download(request.copy(groupRunId = "")).ok)
        assertFalse(download(request.copy(groupRunId = uuid())).ok)
        val copy = java.io.ByteArrayOutputStream()
        request.copyTo(copy, file.sizeBytes) { checkNotNull(download(it).file) }
        assertArrayEquals(original, copy.toByteArray())
        assertTrue(store.history(assistant.assistantId).isEmpty())
        assertTrue(engine.request(assistant.copy(action = "groupDelete", groupId = send.groupId)).ok)
        assertFalse(download(request).ok)
    }

    @Test fun `group delivery is private until publication and retries cannot change its requirements`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val requests = java.util.concurrent.CopyOnWriteArrayList<LlmChatRequest>()
        val config = deliveryConfig
        val engine = ServerEngine(store, worker, fake { request ->
            requests += request
            if (requests.size == 1) response(request, "Private draft", listOf(
                ToolCall("delivery", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"Ready."}""")))
            else response(request, "Next reply")
        })
        val assistant = setup(engine).copy(action = "create", assistantId = uuid(), name = "Reviewer", modelId = model.id)
        assertTrue(engine.request(assistant).ok)
        val (plain, input) = groupRequest(engine, assistant)
        val send = plain.copy(groupDelivery = config)
        val poll = plain.copy(action = "groupRun", groupRef = null)
        val encoded = HostWire.json.parseToJsonElement(HostWire.json.encodeToString(plain)).jsonObject
        assertFalse("groupDelivery" in encoded)
        assertEquals("INVALID", engine.request(poll.copy(groupDelivery = config)).error)
        assertEquals("INVALID", engine.request(assistant.copy(action = "send", runId = uuid(), text = "Hi", groupDelivery = config)).error)
        assertEquals("INVALID", engine.request(send.copy(groupDelivery = config.copy(enabled = false))).error)
        assertEquals("INVALID", engine.request(send.copy(groupDelivery = config.copy(
            workRequirements = "x".repeat(HostWire.MAX_CHAT_CHARS + 1)))).error)
        assertEquals("AUTH", engine.request(send.copy(token = uuid())).error)
        assertTrue(store.groupWork(assistant.assistantId, send.groupId, "").isEmpty())
        assertTrue(dispatch(engine, HostWire.json.encodeToString(send).encodeToByteArray()).ok)
        val done = awaitRun(engine, plain, "SUCCEEDED")
        assertEquals(GroupOutput("Ready.", emptyList(), input.triggerId), done.groupOutput)
        assertNull(engine.request(poll).groupProgress)
        assertEquals(done, engine.request(send).run)
        assertEquals("INVALID", engine.request(plain).error)
        assertEquals("INVALID", engine.request(send.copy(groupDelivery = config.copy(workRequirements = "Use two sentences."))).error)
        assertTrue(store.history(assistant.assistantId).isEmpty())
        val records = store.groupWork(assistant.assistantId, send.groupId, "").single().records
        assertEquals(MessageRole.USER, records.first().role)
        val prelude = checkNotNull(DeliverResponseProtocol.matchPreludeAt(records, 1))
        val first = requests.single()
        assertEquals(records.take(1) + prelude.messages, first.messages.takeLast(5))
        assertFalse(first.tools.any { it.name == GROUP_REPLY })
        val read = first.tools.single { it.name == DeliverResponseProtocol.READ_REQUIREMENTS_TOOL }
        assertTrue(config.effectiveWorkRequirements in read.description)
        val deliver = first.tools.single { it.name == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL }
        assertEquals(listOf("body"), deliver.parametersSchema.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertTrue(deliver.parametersSchema.getValue("properties").jsonObject.keys.containsAll(listOf("mentions", "replyTo")))

        val (next, nextInput) = groupRequest(engine, assistant, input.thread)
        assertTrue(engine.request(next).ok)
        awaitRun(engine, next, "SUCCEEDED")
        val replay = requests.last()
        assertTrue(replay.tools.any { it.name == GROUP_REPLY })
        assertFalse(replay.tools.any { it.name in DeliverResponseProtocol.TOOL_NAMES })
        assertEquals(prelude.messages, replay.messages.filter { it.id in prelude.ids })

        val (missing) = groupRequest(engine, assistant, nextInput.thread)
        assertTrue(engine.request(missing.copy(groupDelivery = config)).ok)
        val failed = awaitRun(engine, missing, "FAILED")
        assertNull(failed.groupOutput)
        assertNull(engine.request(missing.copy(action = "groupRun", groupRef = null)).groupProgress)
    }

    @Test fun `group delivery does not force tools on a text only model`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            assertTrue(request.tools.isEmpty())
            response(request, "Ready.")
        })
        val base = setup(engine)
        val textModel = model.copy(id = "text-only", supportsTools = false)
        val service = provider.copy(id = "text-service", models = listOf(textModel))
        assertTrue(engine.request(base.copy(action = "sync", itemId = service.id, revision = 1, provider = service)).ok)
        val assistant = base.copy(action = "create", assistantId = uuid(), name = "Reviewer", modelId = textModel.id,
            modelGrant = HostModelGrant(service.id, 1))
        assertTrue(engine.request(assistant).ok)
        val (group, input) = groupRequest(engine, assistant)
        val send = group.copy(groupDelivery = deliveryConfig)
        assertTrue(engine.request(send).ok)
        assertEquals(GroupOutput("Ready.", emptyList(), input.triggerId), awaitRun(engine, send, "SUCCEEDED").groupOutput)
        val records = store.groupWork(assistant.assistantId, send.groupId, "").single().records
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), records.map { it.role })
    }

    @Test fun `group replies survive reboot and use only that group's private work with a durable public replica`() = runTest {
        val root = folder.newFolder().toPath()
        val store = open(root)
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val requests = java.util.concurrent.CopyOnWriteArrayList<LlmChatRequest>()
        val adapter = fake { request -> requests.add(request); response(request, "Reply ${requests.size}") }
        val engine = ServerEngine(store, worker, adapter)
        val assistant = setup(engine).copy(action = "create", assistantId = uuid(), name = "Reviewer", modelId = model.id)
        assertTrue(engine.request(assistant).ok)
        val (first, input) = groupRequest(engine, assistant)
        assertEquals("INVALID", engine.request(first.copy(groupId = uuid())).error)
        assertEquals("INVALID", engine.request(first.copy(token = uuid(), groupId = uuid(), action = "chat")).error)
        assertEquals("AUTH", engine.request(first.copy(token = uuid())).error)
        assertTrue(dispatch(engine, HostWire.json.encodeToString(first).encodeToByteArray()).ok)
        val done = awaitRun(engine, first, "SUCCEEDED")
        assertEquals(GroupOutput("Reply 1", emptyList(), input.triggerId), done.groupOutput)
        assertEquals(done, engine.request(first).run)
        assertEquals("NOT_FOUND", engine.request(first.copy(action = "run", groupRef = null, groupId = "")).error)
        assertEquals("NOT_FOUND", engine.request(first.copy(action = "delegationLog", groupRef = null, groupId = "")).error)
        assertTrue(engine.request(assistant.copy(action = "chat")).messages.isEmpty())
        assertTrue(engine.request(assistant.copy(action = "delegationRuns")).taskRuns.isEmpty())
        assertTrue(engine.request(assistant.copy(action = "tasks")).taskRuns.isEmpty())
        assertTrue(store.history(assistant.assistantId).isEmpty())
        val privateWork = store.groupWork(assistant.assistantId, first.groupId, "").single()
        assertEquals(input.thread.events.last().id, privateWork.after)
        assertTrue(privateWork.records.none { input.thread.events.last().text in it.content || input.thread.profile.title in it.content })
        assertFalse(requests.single().tools.any { it.name == DELEGATE_TASK_TOOL || it.name == CANCEL_CONTINUATIONS_TOOL })
        assertTrue(requests.single().messages.any { input.thread.events.last().text in it.content })
        assertEquals("INVALID", engine.request(first.copy(itemId = uuid())).error)
        assertEquals(listOf(input.thread), store.authorizedGroups(assistant.assistantId))

        store.close()
        val reopened = open(root)
        val nextEngine = ServerEngine(reopened, worker, adapter)
        assertEquals(done, nextEngine.request(first).run)
        assertEquals(1, requests.size)
        val stale = first.copy(runId = uuid(), groupRef = first.groupRef?.copy(digest = "wrong digest"))
        assertEquals("STALE_GROUP_HISTORY", nextEngine.request(stale).error)
        val (next) = groupRequest(nextEngine, assistant, input.thread)
        assertTrue(nextEngine.request(next).ok)
        awaitRun(nextEngine, next, "SUCCEEDED")
        assertTrue(requests.last().messages.any { it.role == MessageRole.ASSISTANT && it.content == "Reply 1" })
        val (separate) = groupRequest(nextEngine, assistant)
        assertTrue(nextEngine.request(separate).ok)
        awaitRun(nextEngine, separate, "SUCCEEDED")
        assertFalse(requests.last().messages.any { it.role == MessageRole.ASSISTANT && it.content == "Reply 1" })
        val delete = first.copy(action = "groupDelete", groupRef = null, runId = "")
        assertTrue(nextEngine.request(delete).ok)
        assertTrue(nextEngine.request(delete).ok)
        assertTrue(reopened.groupWork(assistant.assistantId, first.groupId, "").isEmpty())
        assertEquals("NOT_FOUND", nextEngine.request(first).error)
        assertEquals("NOT_FOUND", nextEngine.request(first.copy(action = "groupRun", groupRef = null)).error)
        assertNotNull(nextEngine.request(separate.copy(action = "groupRun", groupRef = null)).run?.groupOutput)
        // A stale backup must not restore authorization for the same roster.
        assertEquals("STALE_GROUP_HISTORY", nextEngine.request(first.copy(runId = uuid())).error)
    }

    @Test fun `a completed group upload is bound to the authorized assistant and never shown in another round`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val requests = java.util.concurrent.CopyOnWriteArrayList<LlmChatRequest>()
        val received = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val engine = ServerEngine(store, worker, fake { request ->
            requests += request
            received.addAll(request.messages.flatMap { it.attachments }.map { file -> checkNotNull(file.contentSource)() })
            if (request.tools.any { it.name == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL }) {
                response(request, "", listOf(ToolCall("delivery", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"Done"}""")))
            } else response(request, "Done")
        })
        val assistant = setup(engine).copy(action = "create", assistantId = uuid(), name = "Reviewer", modelId = model.id)
        val other = assistant.copy(assistantId = uuid(), name = "Other")
        assertTrue(engine.request(assistant).ok)
        assertTrue(engine.request(other).ok)
        val input = groupInput(assistant)
        val bytes = "Current file content".encodeToByteArray()
        val encoder = java.util.Base64.getEncoder()
        val ref = com.henry.dalapp.host.HostAttachmentRef(uuid(), "note.txt", "text/plain", bytes.size.toLong(),
            encoder.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)))
        val event = input.thread.events.last().copy(attachmentNames = listOf(ref.name))
        val thread = input.thread.copy(events = input.thread.events.dropLast(1) + event)
        suspend fun stage(target: HostRequest, runId: String) {
            val spec = com.henry.dalapp.host.HostUpload(ref)
            val upload = HostRequest("upload", target.serverId, target.token, target.assistantId, runId = runId, upload = spec)
            assertTrue(engine.request(upload).ok)
            assertTrue(engine.request(upload.copy(upload = spec.copy(data = encoder.encodeToString(bytes)))).ok)
        }
        val sent = groupRequest(engine, assistant, input = input.copy(thread = thread)).first.copy(attachments = listOf(ref),
            groupDelivery = deliveryConfig)
        stage(other, sent.runId)
        stage(assistant, uuid())
        assertEquals("FILE_UNAVAILABLE", engine.request(sent).error)
        stage(assistant, sent.runId)
        assertEquals("INVALID", engine.request(sent.copy(attachments = listOf(ref.copy(name = "wrong.txt")))).error)
        assertTrue(engine.request(sent).ok)
        val done = awaitRun(engine, sent.copy(attachments = emptyList()), "SUCCEEDED")
        assertEquals(done, engine.request(sent).run)
        assertEquals("INVALID", engine.request(sent.copy(attachments = listOf(ref.copy(id = uuid())))).error)
        assertEquals(listOf(ref.id), requests.first().messages.flatMap { it.attachments }.map { it.id })
        assertArrayEquals(bytes, received.single())
        assertNull(store.readTurnAttachment(assistant.assistantId, ref.attachment(), 0L, bytes.size, sent.runId))
        assertNull(store.generatedMediaChunk(assistant.assistantId, HostFileRequest(attachmentId = ref.id)))

        val (next) = groupRequest(engine, assistant, thread)
        assertTrue(engine.request(next).ok)
        awaitRun(engine, next, "SUCCEEDED")
        assertTrue(requests.last().messages.none { it.attachments.any { file -> file.id == ref.id } })
    }

    @Test fun `group context is a read and manual compaction writes only group work`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val count = java.util.concurrent.atomic.AtomicInteger()
        val writer = model.copy(id = "summary", modelId = "summary-only")
        val engine = ServerEngine(store, worker, fake { req ->
            assertEquals(writer.id, req.preset.id)
            count.incrementAndGet()
            response(req, "", listOf(ToolCall("summary-result", "submit_summary", """{"content":"Short group archive"}""")))
        })
        val base = setup(engine)
        val extra = provider.copy(id = "summaries", models = listOf(writer))
        assertTrue(engine.request(base.copy(action = "sync", itemId = extra.id, provider = extra, revision = 1)).ok)
        val policy = HostCompaction(ContextBudget.OFF, writer.id, HostModelGrant(extra.id, 1))
        assertTrue(engine.request(base.copy(action = HOST_COMPACTION_POLICY, revision = 2, compaction = policy)).ok)
        val assistant = base.copy(action = "create", assistantId = uuid(), name = "Reviewer", modelId = model.id)
        assertTrue(engine.request(assistant).ok)
        val original = groupInput(assistant)
        val thread = original.thread.copy(events = original.thread.events.dropLast(1) +
            GroupEvent(text = "文".repeat(12_000)) + original.thread.events.last())
        val (send) = groupRequest(engine, assistant, input = original.copy(thread = thread))
        val read = send.copy(action = com.henry.dalapp.host.HOST_GROUP_CONTEXT, runId = "", itemId = "",
            groupDelivery = deliveryConfig)
        val plain = checkNotNull(engine.request(read.copy(groupDelivery = null)).context)
        val snapshot = checkNotNull(engine.request(read).context)
        assertTrue(checkNotNull(snapshot.estimate) > checkNotNull(plain.estimate))
        assertTrue(store.groupWork(assistant.assistantId, thread.id, "").isEmpty())
        assertTrue(snapshot.canCompact)
        assertNull(snapshot.trigger)
        assertEquals(policy, snapshot.compaction)
        assertEquals(0, count.get())
        val command = read.copy(action = com.henry.dalapp.host.HOST_GROUP_COMPACT, runId = uuid(), compaction = snapshot.compaction)
        assertEquals("COMPACTION_STALE", engine.request(command.copy(compaction = HostCompaction())).error)
        assertEquals("STALE_GROUP_HISTORY", engine.request(command.copy(groupRef = command.groupRef?.copy(digest = "wrong"))).error)
        assertTrue(checkNotNull(engine.request(command).run).compacting)
        val done = awaitRun(engine, command, "SUCCEEDED")
        val calls = count.get()
        assertTrue(calls > 0)
        assertEquals(done, engine.request(command).run)
        assertEquals("INVALID", engine.request(command.copy(groupDelivery = null)).error)
        assertEquals(calls, count.get())
        assertTrue(store.history(assistant.assistantId).isEmpty())
        val work = store.groupWork(assistant.assistantId, thread.id, "").single()
        assertEquals(thread.events.last().id, work.after)
        assertNotNull(work.records.single().compaction)
        val lookup = command.copy(groupRef = null, groupDelivery = null)
        assertTrue(engine.request(lookup.copy(action = "groupDelete")).ok)
        assertTrue(store.groupWork(assistant.assistantId, thread.id, "").isEmpty())
        assertEquals("NOT_FOUND", engine.request(lookup.copy(action = "groupRun")).error)
    }

    @Test fun `group progress is readable before approval and replayed in commit order after completion`() = runTest {
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val engine = ServerEngine(open(), worker, fake { request ->
            val index = calls.incrementAndGet()
            if (index > 2) response(request, "Final") else response(request, "Step $index", listOf(
                ToolCall("write-$index", "write", """{"scope":"memory","path":"progress-$index.md","content":"private"}""")))
        })
        val assistant = setup(engine).copy(action = "create", assistantId = uuid(), name = "Writer", modelId = model.id)
        assertTrue(engine.request(assistant).ok)
        val (group) = groupRequest(engine, assistant)
        assertTrue(engine.request(group).ok)
        val query = group.copy(action = "groupRun", groupRef = null)
        val approval = awaitRun(engine, group, "APPROVAL")
        val first = engine.request(query)
        assertNull(first.draft)
        assertTrue(first.messages.isEmpty())
        assertEquals("Step 1", first.groupProgress?.text)
        assertNull(engine.request(query.copy(after = first.lastSequence)).groupProgress)
        assertTrue(engine.request(query.copy(action = "approve", approvalId = approval.approvalId, approved = true)).ok)
        val second = awaitRun(engine, group, "APPROVAL")
        assertTrue(engine.request(query.copy(action = "approve", approvalId = second.approvalId, approved = true)).ok)
        awaitRun(engine, group, "SUCCEEDED")
        val replay = engine.request(query)
        assertEquals(first.groupProgress, replay.groupProgress)
        assertTrue(replay.hasLater)
        assertNull(replay.run?.groupOutput)
        val next = engine.request(query.copy(after = replay.lastSequence))
        assertEquals("Step 2", next.groupProgress?.text)
        assertFalse(next.hasLater)
        assertEquals("Final", next.run?.groupOutput?.text)
        val last = engine.request(query.copy(after = next.lastSequence))
        assertNull(last.groupProgress)
        assertFalse(last.hasLater)
        assertEquals("Final", last.run?.groupOutput?.text)
    }

    @Test fun `group approvals and stopping are bound to group and run keys`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done")
            else response(request, "", listOf(ToolCall("group-write", "write",
                """{"scope":"memory","path":"group-note.md","content":"private"}""")))
        })
        val assistant = setup(engine).copy(action = "create", assistantId = uuid(), name = "Writer", modelId = model.id)
        assertTrue(engine.request(assistant).ok)
        val (first, input) = groupRequest(engine, assistant)
        assertTrue(engine.request(first).ok)
        val approval = awaitRun(engine, first, "APPROVAL")
        assertTrue(approval.approvalId.isNotEmpty())
        assertEquals("", store.runState(assistant.assistantId, first.runId)?.approvalId)
        val chat = engine.request(assistant.copy(action = "chat"))
        assertNull(chat.draft)
        assertNull(chat.assistants.single().active?.approvalCall)
        val command = first.copy(groupRef = null)
        val approve = command.copy(action = "approve", approvalId = approval.approvalId, approved = true)
        assertEquals("STALE", engine.request(approve.copy(groupId = "")).error)
        assertEquals("STALE", engine.request(approve.copy(groupId = uuid())).error)
        assertEquals("BUSY", engine.request(command.copy(action = "groupDelete")).error)
        assertEquals("NOT_FOUND", engine.request(command.copy(action = "stop", groupId = "")).error)
        assertTrue(engine.request(command.copy(action = "stop")).ok)
        assertNull(awaitRun(engine, first, "STOPPED").groupOutput)
        assertEquals("STALE", engine.request(approve).error)
        val file = store.files.directory(assistant.assistantId, "memory").resolve("group-note.md")
        assertFalse(Files.exists(file))

        val (next) = groupRequest(engine, assistant, input.thread)
        assertTrue(engine.request(next).ok)
        val nextApproval = awaitRun(engine, next, "APPROVAL")
        assertTrue(engine.request(next.copy(action = "approve", groupRef = null,
            approvalId = nextApproval.approvalId, approved = true)).ok)
        assertEquals("Done", awaitRun(engine, next, "SUCCEEDED").groupOutput?.text)
        assertTrue(Files.exists(file))
    }

    @Test fun `stop before group admission fences delayed sends across a restart`() = runTest {
        val root = folder.newFolder().toPath()
        val store = open(root)
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val adapter = fake { request -> calls.incrementAndGet(); response(request, "Done") }
        val engine = ServerEngine(store, worker, adapter)
        val assistant = setup(engine).copy(action = "create", assistantId = uuid(), name = "Reviewer", modelId = model.id)
        assertTrue(engine.request(assistant).ok)
        val (delayed) = groupRequest(engine, assistant)
        val query = delayed.copy(action = "groupRun", groupRef = null)
        assertEquals("NOT_FOUND", engine.request(query).error)
        val stop = query.copy(action = "stop")
        val stopped = HostRun(delayed.runId, "STOPPED", groupId = delayed.groupId)
        assertEquals(stopped, engine.request(stop).run)
        assertEquals("NOT_FOUND", engine.request(delayed).error)
        assertTrue(store.groupWork(assistant.assistantId, delayed.groupId, "").isEmpty())
        assertEquals(0, calls.get())

        store.close()
        val reopened = open(root)
        val next = ServerEngine(reopened, worker, adapter)
        assertEquals("NOT_FOUND", next.request(delayed).error)
        assertEquals(stopped, next.request(stop).run) // An acknowledgement lost in transit can be recovered.
        assertEquals(0, calls.get())
        val newRun = delayed.copy(runId = uuid())
        assertTrue(next.request(newRun).ok)
        assertEquals("Done", awaitRun(next, newRun, "SUCCEEDED").groupOutput?.text)
        assertEquals(1, calls.get())
        assertTrue(next.request(assistant.copy(action = "delete")).ok)
        val retired = stopped.copy(id = newRun.runId)
        assertEquals(retired, next.request(query.copy(runId = newRun.runId)).run)
        assertEquals(retired, next.request(stop.copy(runId = newRun.runId)).run)
        assertEquals("NOT_FOUND", next.request(newRun).error)
    }

    @Test fun `approved group mention returns a structured response for the phone without dispatching peers`() = runTest {
        checkGroupMention(null)
        checkGroupMention(deliveryConfig)
    }

    @Test fun `oversized group mention can be corrected before the phone receives an approval`() = runTest {
        checkGroupMention(deliveryConfig, oversizedFirst = true)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.checkGroupMention(delivery: DeliverResponseConfig?, oversizedFirst: Boolean = false) {
        val worker = CoroutineScope(Dispatchers.Default + SupervisorJob(backgroundScope.coroutineContext[Job]))
        var peer = ""
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val name = if (delivery == null) GROUP_REPLY else DeliverResponseProtocol.DELIVER_RESPONSE_TOOL
        val engine = ServerEngine(open(), worker, fake { request ->
            val attempt = calls.incrementAndGet()
            val oversized = oversizedFirst && attempt == 1
            if (oversizedFirst && attempt == 2) {
                val failed = request.messages.last()
                assertEquals(ToolOutcomeStatus.FAILED, failed.toolStatus)
                assertEquals(JsonPrimitive("approval_too_large"), AgentJson.parseToJsonElement(failed.content).jsonObject["error"])
            }
            val body = if (oversized) "x".repeat(ApprovalLimits.MAX_PREVIEW_CHARS) else "Please review"
            response(request, "", listOf(ToolCall(if (oversized) "oversized" else "public-reply", name, buildJsonObject {
                put(if (delivery == null) "text" else "body", JsonPrimitive(body))
                put("mentions", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(peer))))
            }.toString())))
        })
        val assistant = setup(engine).copy(action = "create", assistantId = uuid(), name = "Reviewer", modelId = model.id)
        assertTrue(engine.request(assistant).ok)
        val (group, input) = groupRequest(engine, assistant)
        val send = group.copy(groupDelivery = delivery)
        peer = input.thread.profile.members.single { it.id != input.memberId }.id
        assertTrue(engine.request(send).ok)
        val waiting = awaitRun(engine, send, "APPROVAL")
        assertNull(waiting.groupOutput)
        assertEquals(name, waiting.approvalCall?.name)
        assertEquals("public-reply", waiting.approvalCall?.id)
        val expected = GroupOutput("Please review", listOf(peer), input.triggerId)
        assertEquals(expected, AgentJson.decodeFromString<GroupOutput>(waiting.preview))
        assertTrue(engine.request(group.copy(action = "approve", groupRef = null,
            approvalId = waiting.approvalId, approved = true)).ok)
        val terminal = awaitRun(engine, group, "SUCCEEDED")
        assertEquals(expected, terminal.groupOutput)
        assertEquals(if (oversizedFirst) 2 else 1, calls.get())
    }

    @Test fun `reopening interrupts an accepted group run without reissuing the model call`() = runTest {
        val root = folder.newFolder().toPath()
        val store = open(root)
        val created = HostAssistant(uuid(), "Reviewer", model.id)
        assertTrue(store.create(created))
        val server = store.config().serverId
        store.pair(token)
        val starting = ServerEngine(store, backgroundScope, fake { error("A recovery must never call the model") })
        val (request, input) = groupRequest(starting, HostRequest("create", server, token, created.id))
        val work = HostRun(request.runId, "APPROVAL", groupId = request.groupId)
        store.beginGroup(created.id, GroupTurn(input).question, work, input.thread.events.last().id,
            checkNotNull(request.groupRef).sendDigest(request.itemId, emptyList()))
        store.close()
        val reopened = open(root)
        val engine = ServerEngine(reopened, backgroundScope, fake { error("A recovery must never call the model") })
        val restored = engine.request(request.copy(action = "groupRun", groupRef = null)).run
        assertEquals("INTERRUPTED", restored?.status)
        assertEquals("", restored?.approvalId)
        assertEquals(restored, engine.request(request).run)
        assertTrue(reopened.history(created.id).isEmpty())
    }

    private suspend fun groupRequest(engine: ServerEngine, assistant: HostRequest, prior: GroupThread? = null,
                                     input: GroupInput = groupInput(assistant, prior)): Pair<HostRequest, GroupInput> {
        val ref = com.henry.dalapp.host.syncGroupReplica(input.thread, assistant.serverId, assistant.assistantId) {
            engine.request(it.copy(token = assistant.token))
        }
        return assistant.copy(action = "groupSend", runId = uuid(), groupId = ref.groupId,
            groupRef = ref, itemId = input.triggerId) to input
    }

    private fun groupInput(assistant: HostRequest, prior: GroupThread? = null): GroupInput {
        val member = com.henry.dalapp.host.HostedId(assistant.serverId, assistant.assistantId).key
        val initial = prior ?: GroupThread(uuid(), listOf(GroupEvent(profile = GroupProfile("Test group title", listOf(
            GroupMember(member, "Reviewer", "VPS"), GroupMember(uuid(), "Peer", "phone"))))))
        val trigger = GroupEvent(text = "A distinct public question ${uuid()}", mentions = listOf(member))
        return GroupInput(initial.copy(events = initial.events + trigger), member, trigger.id)
    }

    private fun plan(assistant: HostRequest) = HostTask(uuid(), "Report", "Scheduled instruction",
        TaskTiming(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(1).toString(), "UTC", TaskRepeat.INTERVAL),
        assistant.modelId, assistant.mode)

    private fun appendLargeHistory(store: ServerStore, owner: String): AgentMessage {
        val prior = HostRun(uuid(), "RUNNING")
        val longReply = AgentMessage(role = MessageRole.ASSISTANT, content = "文".repeat(40_000))
        store.begin(owner, AgentMessage(role = MessageRole.USER, content = "Prior question"), prior)
        store.publish(owner, prior.copy(status = "SUCCEEDED"), listOf(longReply), finished = true)
        return longReply
    }

    private suspend fun awaitRun(engine: ServerEngine, request: HostRequest, expected: String): HostRun =
        withContext(Dispatchers.Default) {
            withTimeout(5_000) {
                val query = if (request.groupId.isEmpty()) request.copy(action = "run")
                    else request.copy(action = "groupRun", groupRef = null, groupDelivery = null)
                var run = checkNotNull(engine.request(query).run)
                while (run.status != expected && run.status in setOf("RUNNING", "APPROVAL")) {
                    delay(10)
                    run = checkNotNull(engine.request(query).run)
                }
                assertEquals(expected, run.status)
                run
            }
        }

    @Test fun `workspace requests are bound to the paired installation and selected assistant`() = runTest {
        val store = open()
        val engine = ServerEngine(store, backgroundScope, fake { error("No generation during file browsing") })
        val base = setup(engine)
        val a = uuid()
        val b = uuid()
        for (id in listOf(a, b)) assertTrue(engine.request(base.copy(action = "create", assistantId = id, modelId = model.id, name = id.take(8))).ok)
        val root = store.files.directory(a, "workspace")
        val command = com.henry.dalapp.host.HostWorkspaceRequest(com.henry.dalapp.host.WorkspaceAction.SAVE, "note.txt", text = "a only")
        val write = base.copy(action = com.henry.dalapp.host.HOST_WORKSPACE_WRITE, assistantId = a, workspace = command)
        val read = write.copy(action = com.henry.dalapp.host.HOST_WORKSPACE_READ,
            workspace = command.copy(op = com.henry.dalapp.host.WorkspaceAction.TEXT, text = ""))
        assertFalse(engine.request(write.copy(serverId = uuid())).ok)
        assertFalse(engine.request(write.copy(token = uuid())).ok)
        assertFalse(engine.request(write.copy(action = com.henry.dalapp.host.HOST_WORKSPACE_READ)).ok)
        assertTrue(engine.request(write).ok)
        assertFalse(engine.request(read.copy(assistantId = b)).ok)
        assertEquals("a only", engine.request(read).workspace?.text)
    }

    @Test fun `attachment-only send commits once and model and download stay bound to the selected assistant`() = runTest {
        val root = folder.newFolder().toPath()
        val store = open(root)
        val seen = CompletableDeferred<LlmChatRequest>()
        val engine = ServerEngine(store, backgroundScope, fake { seen.complete(it); response(it, "Seen") })
        val base = setup(engine)
        val owner = uuid()
        val other = uuid()
        for (id in listOf(owner, other)) {
            assertTrue(engine.request(base.copy(action = "create", assistantId = id, name = "Attachment test", modelId = model.id)).ok)
        }
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val ref = com.henry.dalapp.host.HostAttachmentRef(uuid(), "photo.png", "image/png", bytes.size.toLong(),
            bytes.inputStream().use(::uploadDigest))
        val run = uuid()
        val part = base.copy(action = "upload", assistantId = owner, runId = run,
            upload = com.henry.dalapp.host.HostUpload(ref, 0, java.util.Base64.getEncoder().encodeToString(bytes)))
        val download = base.copy(action = "download", assistantId = owner, download = HostFileRequest(attachmentId = ref.id))
        assertEquals("AUTH", engine.request(part.copy(token = uuid())).error)
        assertEquals("AUTH", engine.request(part.copy(serverId = uuid())).error)
        assertEquals("NOT_FOUND", engine.request(part.copy(assistantId = uuid())).error)
        assertEquals("INVALID", engine.request(part.copy(action = "send")).error)
        assertTrue(dispatch(engine, HostWire.json.encodeToString(part).encodeToByteArray()).upload?.complete == true)
        assertTrue(engine.request(part).upload?.complete == true)
        assertFalse(engine.request(download).ok)
        val send = base.copy(action = "send", assistantId = owner, runId = run, modelId = model.id, attachments = listOf(ref))
        assertFalse(engine.request(send.copy(assistantId = other)).ok)
        assertFalse(engine.request(send.copy(runId = uuid())).ok)
        assertTrue(engine.request(send).ok)
        assertTrue(engine.request(send).ok)
        assertFalse(engine.request(send.copy(attachments = listOf(ref.copy(name = "other.png")))).ok)
        val message = seen.await().messages.last { it.role == MessageRole.USER }
        assertEquals("", message.content)
        assertEquals("", message.attachments.single().localPath)
        assertArrayEquals(bytes, message.attachments.single().contentSource?.invoke())
        runCurrent()
        val reopened = ServerEngine(open(root), backgroundScope, fake { error("Read must not run inference") })
        val page = reopened.request(base.copy(action = "chat", assistantId = owner))
        assertEquals(listOf(ref.attachment()), page.messages.single { it.role == MessageRole.USER }.attachments)
        assertFalse(reopened.request(download.copy(assistantId = other)).ok)
        assertFalse(reopened.request(download.copy(token = uuid())).ok)
        val downloaded = java.io.ByteArrayOutputStream()
        checkNotNull(download.download).copyTo(downloaded, ref.size) { checkNotNull(reopened.request(download.copy(download = it)).file) }
        assertArrayEquals(bytes, downloaded.toByteArray())
    }

    @Test fun `remote translation uses only selected message and current grant and persists on that message`() = runTest {
        val root = folder.newFolder().toPath()
        val store = open(root)
        val requests = mutableListOf<LlmChatRequest>()
        val engine = ServerEngine(store, backgroundScope, fake { request ->
            requests += request
            response(request, if (requests.size == 1) "Assistant private reply" else "Translation ${requests.size}")
        })
        val base = setup(engine).copy(assistantId = uuid(), modelId = model.id)
        assertTrue(engine.request(base.copy(action = "create", name = "Translation test")).ok)
        val other = uuid()
        assertTrue(engine.request(base.copy(action = "create", assistantId = other, name = "Other assistant")).ok)
        val send = base.copy(action = "send", text = "User private question", runId = uuid())
        assertTrue(engine.request(send).ok)
        awaitRun(engine, send, "SUCCEEDED")
        val chat = base.copy(action = "chat")
        val page = engine.request(chat).messages
        val question = page.single { it.role == MessageRole.USER }
        val answer = page.single { it.role == MessageRole.ASSISTANT }
        val translate = base.copy(action = com.henry.dalapp.host.HOST_TRANSLATE_ACTION, itemId = question.id)
        assertEquals("AUTH", engine.request(translate.copy(token = uuid())).error)
        assertEquals("NOT_FOUND", engine.request(translate.copy(assistantId = other)).error)
        assertEquals("STALE", engine.request(translate.copy(modelGrant = HostModelGrant(provider.id, 2))).error)
        assertEquals("INVALID", engine.request(translate.copy(text = "Client supplied source")).error)
        assertEquals(1, requests.size)
        assertEquals("Translation 2", engine.request(translate).messages.single().translation)
        assertEquals("Translation 3", engine.request(translate.copy(itemId = answer.id)).messages.single().translation)
        assertEquals(listOf("User private question", "Assistant private reply"), requests.drop(1).map {
            assertTrue(it.tools.isEmpty())
            assertEquals(ReasoningLevel.OFF, it.reasoningLevel)
            assertEquals(base.assistantId, it.conversationId)
            it.messages.single().content.substringAfter("\n\n")
        })
        val reopened = ServerEngine(open(root), backgroundScope, fake { error("Reading cannot translate") })
        val saved = reopened.request(chat).messages.associateBy { it.id }
        assertEquals(question.copy(translation = "Translation 2"), saved[question.id])
        assertEquals(answer.copy(translation = "Translation 3"), saved[answer.id])
    }

    @Test fun `revoking provider during translation discards the pending result`() = runTest {
        val store = open()
        val started = CompletableDeferred<Unit>()
        var calls = 0
        val engine = ServerEngine(store, backgroundScope, fake { request ->
            if (++calls == 1) response(request, "Answer") else {
                started.complete(Unit)
                awaitCancellation()
            }
        })
        val base = setup(engine).copy(assistantId = uuid(), modelId = model.id)
        assertTrue(engine.request(base.copy(action = "create", name = "Withdrawal test")).ok)
        val send = base.copy(action = "send", text = "Question", runId = uuid())
        assertTrue(engine.request(send).ok)
        awaitRun(engine, send, "SUCCEEDED")
        val chat = base.copy(action = "chat")
        val row = engine.request(chat).messages.single { it.role == MessageRole.USER }
        val translation = async { engine.request(base.copy(action = com.henry.dalapp.host.HOST_TRANSLATE_ACTION, itemId = row.id)) }
        started.await()
        assertTrue(engine.request(base.copy(action = "sync", itemId = provider.id, revision = 2, provider = null)).ok)
        assertEquals("STALE", translation.await().error)
        assertNull(engine.request(chat).messages.single { it.id == row.id }.translation)
    }

    @Test fun `device discovery suppresses only unchanged authorized snapshots`() = runTest {
        val engine = ServerEngine(open(), backgroundScope, fake { error("No inference for discovery") })
        val base = setup(engine)
        val query = base.copy(action = "list")
        val empty = engine.request(query)
        assertTrue(empty.changeToken.isNotEmpty())
        val create = base.copy(action = "create", assistantId = uuid(), name = "A", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val first = engine.request(query.copy(changeToken = empty.changeToken))
        assertNotEquals(empty.changeToken, first.changeToken)
        assertEquals(create.assistantId, first.assistants.single().id)
        val conditional = query.copy(changeToken = first.changeToken)
        val unchanged = engine.request(conditional)
        assertTrue(unchanged.ok)
        assertEquals(first.changeToken, unchanged.changeToken)
        assertTrue(unchanged.assistants.isEmpty())
        assertEquals(first.assistants, engine.request(query).assistants)
        assertFalse(engine.request(conditional.copy(token = uuid())).ok)
        assertTrue(engine.request(base.copy(action = "delete", assistantId = create.assistantId)).ok)
        val removed = engine.request(conditional)
        assertTrue(removed.ok)
        assertNotEquals(first.changeToken, removed.changeToken)
        assertTrue(removed.assistants.isEmpty())
    }

    @Test fun `conditional authorized roster tracks private deliveries, task receipts and deletions independently`() = runTest {
        val store = open()
        val engine = ServerEngine(store, backgroundScope, fake { error("Preview must not call inference") })
        val base = setup(engine)
        val owner = uuid()
        assertTrue(engine.request(base.copy(action = "create", assistantId = owner, name = "A", modelId = model.id)).ok)
        val query = base.copy(action = "list")
        val empty = engine.request(query)
        assertNull(empty.assistants.single().preview)

        val question = AgentMessage(role = MessageRole.USER, content = "Outgoing", createdAt = 30L)
        val first = HostRun(uuid(), "RUNNING")
        store.begin(owner, question, first)
        val delivered = AgentMessage(role = MessageRole.ASSISTANT, content = "Visible interim prose", createdAt = 40L,
            toolCalls = listOf(ToolCall("delivery", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"Hello 🌏"}""")))
        val receipt = AgentMessage(role = MessageRole.TOOL, createdAt = 50L, toolCallId = "delivery",
            toolStatus = ToolOutcomeStatus.SUCCEEDED)
        store.publish(owner, first, listOf(delivered))
        val pending = checkNotNull(engine.request(query).assistants.single().preview)
        assertEquals(question.id, pending.id)
        assertEquals(0, pending.incoming)
        val search = base.copy(action = HostHistoryActions.SEARCH, assistantId = owner,
            history = HostHistoryRequest(query = delivered.content))
        assertTrue(checkNotNull(engine.request(search).history).hits.isEmpty())
        store.publish(owner, first.copy(status = "SUCCEEDED"), listOf(receipt), finished = true)
        val matches = engine.request(search.copy(history = HostHistoryRequest(query = "Hello")))
        assertEquals(delivered.id, checkNotNull(matches.history).hits.single().messageId)
        val answer = engine.request(query.copy(changeToken = empty.changeToken))
        val head = checkNotNull(answer.assistants.single().preview)
        assertEquals(delivered.id, head.lastIncomingId)
        assertEquals(1, head.incoming)
        assertEquals(50L, head.createdAt)
        assertEquals("Hello 🌏", head.text)
        assertNotEquals(empty.changeToken, answer.changeToken)
        assertTrue(engine.request(query.copy(changeToken = answer.changeToken)).assistants.isEmpty())
        assertEquals("AUTH", engine.request(query.copy(token = uuid())).error)
        assertEquals("UNSUPPORTED", engine.request(query.copy(version = HostWire.VERSION - 1)).error)

        val runTask = HostTask(uuid(), "Report", "Private instruction", TaskTiming("2030-01-01T09:00", "UTC", TaskRepeat.INTERVAL),
            model.id, ApprovalMode.ASK, nextAt = 1L)
        assertTrue(store.createTask(owner, runTask))
        val scheduled = HostRun(uuid(), "RUNNING", taskId = runTask.id, taskTitle = runTask.title, startedAt = 200L)
        store.begin(owner, question.copy(id = uuid()), scheduled, runTask)
        assertNull(engine.request(query).assistants.single().latestTask)
        store.publish(owner, scheduled.copy(status = "STOPPED", detail = "Private details"), finished = true)
        val finished = engine.request(query.copy(changeToken = answer.changeToken))
        assertEquals(head, finished.assistants.single().preview)
        val task = checkNotNull(finished.assistants.single().latestTask)
        assertEquals(scheduled.id, task.id)
        assertEquals(runTask.id, task.taskId)
        assertEquals(runTask.title, task.taskTitle)
        assertEquals("STOPPED", task.status)
        assertEquals(200L, task.startedAt)

        assertTrue(store.writeHistory { deletePrivateMessage(owner, delivered.id) })
        val removed = engine.request(query.copy(changeToken = finished.changeToken))
        val current = checkNotNull(removed.assistants.single().preview)
        assertEquals(question.id, current.id)
        assertEquals(0, current.incoming)
        assertNull(current.lastIncomingId)
        assertEquals(task, removed.assistants.single().latestTask)
    }

    private suspend fun setup(engine: ServerEngine): HostRequest {
        val serverId = engine.request(HostRequest("ping")).serverId
        val base = HostRequest("pair", serverId, token)
        assertTrue(engine.request(base).ok)
        assertTrue(engine.request(base.copy(action = "sync", itemId = provider.id, revision = 1, provider = provider)).ok)
        assertTrue(engine.request(base.copy(action = HOST_COMPACTION_POLICY, revision = 1, compaction = HostCompaction())).ok)
        return base.copy(modelGrant = HostModelGrant(provider.id, 1))
    }

    private fun fake(answer: suspend (LlmChatRequest) -> LlmChatResult) = object : LlmAdapter {
        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit) = answer(request)
        override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
    }

    private fun response(request: LlmChatRequest, text: String, calls: List<ToolCall> = emptyList()) = LlmChatResult(text,
        toolCalls = calls, requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"))

    private fun uuid() = UUID.randomUUID().toString()
}
