package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.ShellExecResult
import com.henry.dalapp.env.PreparedCommand
import com.henry.dalapp.host.CommandScope
import com.henry.dalapp.host.HostCommands
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.copyTo
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostModelGrant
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
    private val token = uuid()
    private val openedStores = mutableListOf<ServerStore>()
    private fun open(root: java.nio.file.Path = folder.newFolder().toPath()) = ServerStore(root).also(openedStores::add)

    @org.junit.After fun closeStores() = openedStores.forEach { it.close() }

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
        assertEquals("MODEL_UNAVAILABLE", reopened.request(create.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "Start")).error)
        assertEquals(listOf(create.assistantId), reopened.request(create.copy(action = "list")).assistants.map { it.id })
        assertNull(store.config().providers.getValue(provider.id).item)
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
        val ra = a.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "research")
        val rb = b.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "artwork")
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
        assertTrue(engine.request(ra.copy(action = "approve", approvalId = aApproval.approvalId, approved = true)).ok)
        val result = awaitRun(engine, ra, "SUCCEEDED")
        assertEquals("Finished research", result.detail)
        assertEquals(result, engine.request(delegated(ra)).run)
        assertEquals("INVALID", engine.request(ra).error)
        assertEquals("INVALID", engine.request(delegated(ra).copy(text = "Not the same request")).error)
        awaitRun(engine, rb, "STOPPED")
        assertEquals("research", Files.readString(store.files.directory(a.assistantId, "memory").resolve("private.md")))
        assertFalse(Files.exists(store.files.directory(b.assistantId, "memory").resolve("private.md")))
        assertEquals(listOf("artwork"), engine.request(rb.copy(action = "chat")).messages.filter { it.role == MessageRole.USER }.map { it.content })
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
        val run = target.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "Check the report")
        val from = DelegationSource(run.runId, uuid(), "Sender", DelegationDevice.PHONE)
        val delegated = run.copy(delegationSource = from)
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
        assertFalse(requests.single().tools.any { it.name == DELEGATE_TASK_TOOL })
        assertEquals(from, requests.single().messages.single().delegationSource)
        assertEquals("INVALID", send(run.copy(delegationSource = from.copy(assistantId = uuid()))).error)
        assertEquals("INVALID", send(run.copy(delegationSource = from.copy(assistantName = "Changed"))).error)
        store.close()
        val reopened = ServerEngine(open(root), worker, adapter)
        assertEquals(result, reopened.request(delegated).run)
        val question = reopened.request(target.copy(action = "chat")).messages.first()
        assertEquals(from, question.delegationSource)
        assertEquals(run.text, question.content)
        val followUp = run.copy(runId = uuid(), text = "Continue")
        assertTrue(reopened.request(followUp).ok)
        awaitRun(reopened, followUp, "SUCCEEDED")
        assertEquals(2, requests.size)
        assertEquals(requests.first().systemPrompt, requests.last().systemPrompt)
        assertEquals(question, requests.last().messages.first())
        assertNull(requests.last().messages.last().delegationSource)
        assertTrue(requests.last().tools.any { it.name == DELEGATE_TASK_TOOL })
        val plain = HostWire.json.encodeToJsonElement(AgentMessage.serializer(), requests.last().messages.last()) as JsonObject
        assertFalse("delegationSource" in plain)
    }

    @Test fun `revocation cancels an already accepted detached request and blocks new ones`() = runTest {
        val engine = ServerEngine(open(), backgroundScope, fake { awaitCancellation() })
        val base = setup(engine)
        val create = base.copy(action = "create", assistantId = uuid(), name = "老陈", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val run = create.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "Work independently")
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
        assertEquals(recovered, engine.request(request.copy(action = "send", commands = HostCommands(), text = question.content)).run)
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
                override suspend fun tools() = listOf(object : AgentTool {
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
        val run = create.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "Look it up")
        assertEquals("RUNNING", engine.request(run).run?.status)
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (seen.isEmpty()) delay(10) } }
        val tools = seen.single().tools.map { it.name }
        assertTrue(tools.containsAll(listOf(ToolNames.READ, ToolNames.WRITE, TASK_PLAN_TOOL_NAME, SKILL_READ_TOOL_NAME, "mcp__search__find")))
        assertTrue(tools.none { it in setOf(ToolNames.SHELL, SKILL_SAVE_TOOL_NAME, DeliverResponseProtocol.DELIVER_RESPONSE_TOOL) })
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

    @Test fun `text only assistant sends no tools and does not open configured MCP`() = runTest {
        val store = open()
        val seen = CompletableDeferred<LlmChatRequest>()
        val engine = ServerEngine(store, backgroundScope, fake { request ->
            seen.complete(request)
            response(request, "Done")
        }, ServerMcpFactory { error("MCP must not be opened for a text-only model") })
        val base = setup(engine)
        assertTrue(engine.request(base.copy(action = "sync", itemId = provider.id, revision = 2,
            provider = provider.copy(models = listOf(model.copy(supportsTools = false))))).ok)
        val mcp = McpServerConfig(id = "search", name = "Search", url = "https://mcp.example/rpc")
        assertTrue(engine.request(base.copy(action = "mcp", itemId = mcp.id, revision = 1,
            text = HostWire.json.encodeToString(mcp))).ok)
        val create = base.copy(action = "create", assistantId = uuid(), name = "老陈", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val run = create.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "Hello",
            modelGrant = HostModelGrant(provider.id, 2))
        assertEquals("RUNNING", engine.request(run).run?.status)
        val request = seen.await()
        awaitRun(engine, run, "SUCCEEDED")
        assertTrue(request.tools.isEmpty())
    }

    @Test fun `subscription releases control and reconnect returns only committed rows`() = runTest {
        val started = CompletableDeferred<Unit>()
        val engine = ServerEngine(open(), backgroundScope, fake { started.complete(Unit); awaitCancellation() })
        val base = setup(engine)
        val create = base.copy(action = "create", assistantId = uuid(), name = "测试", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val read = create.copy(action = "chat")
        val initial = engine.request(read)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            engine.request(read.copy(after = 0, changeToken = initial.changeToken, waitMillis = HostWire.MAX_WAIT_MILLIS))
        }
        assertFalse(waiting.isCompleted)
        val send = create.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "hello")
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
            engine.request(read.copy(after = 1, changeToken = streaming.changeToken, waitMillis = HostWire.MAX_WAIT_MILLIS))
        }
        assertFalse(update.isCompleted)
        assertTrue(engine.request(send.copy(action = "stop")).ok)
        runCurrent()
        val finished = update.await()
        assertNull(finished.assistants.single().active)
        assertNull(finished.draft)
        assertEquals(2L, finished.firstSequence)
        assertEquals(MessageRole.NOTICE, finished.messages.single().role)
        assertEquals(finished.messages, engine.request(read.copy(after = 1)).messages)
        val deleting = async(start = CoroutineStart.UNDISPATCHED) {
            engine.request(read.copy(after = finished.lastSequence, changeToken = finished.changeToken, waitMillis = 12_000))
        }
        assertFalse(deleting.isCompleted)
        assertTrue(engine.request(read.copy(action = "delete")).ok)
        assertEquals("NOT_FOUND", deleting.await().error)
        assertEquals("NOT_FOUND", engine.request(create).error)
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

        val first = base.copy(action = "send", commands = HostCommands(), modelId = shared.id,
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
        val run = base.copy(action = "send", commands = HostCommands(), modelId = shared.id,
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
        val run = base.copy(action = "send", commands = HostCommands(), modelId = shared.id,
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

    @Test fun `commands require an independent current grant and revoking cancels a pending approval`() = runTest {
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val executions = java.util.concurrent.CopyOnWriteArrayList<CommandScope>()
        val factory = ServerCommandFactory { scope, _ ->
            object : ShellExecutionPort {
                override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) = PreparedCommand(".") {
                    if (command != ":") executions.add(scope)
                    ShellExecResult(0, "", "")
                }
                override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Not interactive")
            }
        }
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL || request.tools.none { it.name == ToolNames.SHELL }) response(request, "Done")
            else response(request, "", listOf(ToolCall("git", ToolNames.SHELL, """{"command":"git status"}""")))
        }, shell = factory)
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = model.id, mode = ApprovalMode.AUTO)
        assertTrue(engine.request(create).ok)
        val initial = create.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "Inspect")
        assertTrue(engine.request(initial).ok)
        awaitRun(engine, initial, "SUCCEEDED")
        assertTrue(executions.isEmpty())
        val grant = HostCommands(CommandScope.WORKSPACE, ApprovalMode.ASK, 1)
        val change = create.copy(action = "commands", commands = grant)
        assertTrue(engine.request(change).ok)
        assertEquals("STALE", engine.request(initial.copy(runId = uuid())).error)
        val run = initial.copy(runId = uuid(), commands = grant)
        assertTrue(engine.request(run).ok)
        val approval = awaitRun(engine, run, "APPROVAL")
        assertEquals(ToolNames.SHELL, approval.approvalCall?.name)
        assertNull(store.run(create.assistantId, run.runId)?.state?.approvalCall)
        assertEquals("BUSY", engine.request(change.copy(commands = HostCommands(CommandScope.ACCOUNT, revision = 2))).error)
        val off = HostCommands(revision = 2)
        assertTrue(engine.request(change.copy(commands = off)).ok)
        awaitRun(engine, run, "STOPPED")
        assertEquals("STALE", engine.request(run.copy(action = "approve", approvalId = approval.approvalId, approved = true)).error)
        assertEquals("STALE", engine.request(change).error)
        assertEquals(off, store.assistants().single().commands)
        assertEquals(off, engine.request(run.copy(action = "chat")).assistants.single().commands)
        assertTrue(executions.isEmpty())
        val auto = HostCommands(CommandScope.WORKSPACE, ApprovalMode.AUTO, 3)
        assertTrue(engine.request(change.copy(commands = auto)).ok)
        val last = initial.copy(runId = uuid(), commands = auto)
        assertTrue(engine.request(last).ok)
        awaitRun(engine, last, "SUCCEEDED")
        assertEquals(listOf(CommandScope.WORKSPACE), executions.toList())
    }

    @Test fun `failed isolation never grants commands or falls back to a different scope`() = runTest {
        val store = open()
        val engine = ServerEngine(store, backgroundScope, fake { error("Unexpected model call") },
            shell = ServerCommandFactory { scope, _ ->
                assertEquals(CommandScope.WORKSPACE, scope)
                throw java.io.IOException()
            })
        val create = setup(engine).copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val request = create.copy(action = "commands", commands = HostCommands(CommandScope.WORKSPACE, revision = 1))
        assertEquals("ISOLATION_UNAVAILABLE", engine.request(request).error)
        assertEquals(HostCommands(), store.assistants().single().commands)
    }

    @Test fun `a file is fetched only by its owners output receipt and never via an alias`() = runTest {
        org.junit.Assume.assumeTrue(System.getProperty("os.name") == "Linux")
        val store = open()
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
        val engine = ServerEngine(store, worker, fake { request ->
            if (request.messages.last().role == MessageRole.TOOL) response(request, "Done")
            else response(request, "", listOf(ToolCall("report", ToolNames.WRITE, """{"path":"report.txt","content":"result"}""")))
        })
        val a = setup(engine).copy(action = "create", assistantId = uuid(), name = "Assistant", modelId = model.id, mode = ApprovalMode.AUTO)
        val b = a.copy(assistantId = uuid())
        assertTrue(engine.request(a).ok && engine.request(b).ok)
        val run = a.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "Write a report")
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
        Files.createSymbolicLink(report, other)
        assertEquals("FILE_UNAVAILABLE", engine.request(fetch).error)
        Files.delete(report)
        Files.createLink(report, other)
        assertEquals("FILE_UNAVAILABLE", engine.request(fetch).error)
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
        if (System.getProperty("os.name") == "Linux") assertTrue(engine.request(fetch).ok)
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
        val incomplete = automatic.copy(action = "send", runId = uuid(), text = "No grant snapshot")
        assertEquals("STALE", engine.request(incomplete).error)
        assertEquals("STALE", engine.request(incomplete.copy(modelId = "", commands = HostCommands())).error)
        val paused = engine.request(a.copy(action = "tasks")).tasks.single()
        assertTrue(paused.paused)
        assertEquals("STALE", engine.request(a.copy(action = "resumeTask", task = paused)).error)
        val resume = a.copy(action = "resumeTask", task = paused.copy(mode = automatic.mode))
        assertFalse(engine.request(resume).tasks.single().paused)
        val revoke = a.copy(action = "sync", itemId = provider.id, revision = 2)
        assertTrue(engine.request(revoke).ok)
        assertTrue(engine.request(revoke.copy(revision = 3, provider = provider)).ok)
        assertEquals("STALE", engine.request(resume).error)
        val latePlan = automatic.copy(action = "schedule", task = plan(automatic))
        assertEquals("STALE", engine.request(latePlan).error)
        assertEquals("STALE", engine.request(incomplete.copy(commands = HostCommands())).error)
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
        val send = owner.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "Start")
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
                assertEquals(target, request.conversationId)
                assertFalse(request.tools.any { it.name == DELEGATE_TASK_TOOL })
                val active = store.activeRuns().single { it.first == target }.second
                assertNotNull(store.handoffReceipt(sender, active.id))
                if (request.messages.last().role == MessageRole.TOOL) response(request, "Returned")
                else response(request, "", listOf(ToolCall("note", ToolNames.WRITE,
                    """{"scope":"memory","path":"private.md","content":"private"}""")))
            }
        })
        val a = setup(engine).copy(action = "create", assistantId = sender, name = "Same", modelId = model.id, mode = ApprovalMode.AUTO)
        val b = a.copy(assistantId = target, mode = ApprovalMode.ASK)
        assertTrue(engine.request(a).ok && engine.request(b).ok)
        val start = a.copy(action = "send", commands = HostCommands(), runId = uuid(), text = "Delegate")
        assertTrue(engine.request(start).ok)
        awaitRun(engine, start, "SUCCEEDED")
        val id = store.activeRuns().single { it.first == target }.second.id
        val source = DelegationSource(id, sender, a.name, DelegationDevice.SERVER)
        val question = checkNotNull(store.run(target, id)).question
        assertEquals(source, question.delegationSource)
        assertEquals(delegationText("Report", "Check"), question.content)
        val targetRun = b.copy(action = "run", runId = id)
        val approval = awaitRun(engine, targetRun, "APPROVAL")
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

    private fun plan(assistant: HostRequest) = HostTask(uuid(), "Report", "Scheduled instruction",
        TaskTiming(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(1).toString(), "UTC", TaskRepeat.INTERVAL),
        assistant.modelId, assistant.mode, HostCommands())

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
                var run = checkNotNull(engine.request(request.copy(action = "run")).run)
                while (run.status != expected && run.status in setOf("RUNNING", "APPROVAL")) {
                    delay(10)
                    run = checkNotNull(engine.request(request.copy(action = "run")).run)
                }
                assertEquals(expected, run.status)
                run
            }
        }

    private suspend fun setup(engine: ServerEngine): HostRequest {
        val serverId = engine.request(HostRequest("ping")).serverId
        val base = HostRequest("pair", serverId, token)
        assertTrue(engine.request(base).ok)
        assertTrue(engine.request(base.copy(action = "sync", itemId = provider.id, revision = 1, provider = provider)).ok)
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
