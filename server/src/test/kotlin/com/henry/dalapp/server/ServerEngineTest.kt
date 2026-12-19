package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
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

    @Test fun `sync versions survive reopen, stale retry cannot restore a revoked service`() = runTest {
        val store = ServerStore(folder.newFolder().toPath())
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
        assertNull(store.config().providers.getValue(provider.id).provider)
    }

    @Test fun `independent handoffs stop and approve only the exact active run`() = runTest {
        val store = ServerStore(folder.newFolder().toPath())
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
        val ra = a.copy(action = "send", runId = uuid(), text = "research", issuer = "小白")
        val rb = b.copy(action = "send", runId = uuid(), text = "artwork", issuer = "小白")
        assertEquals("RUNNING", engine.request(ra).run?.status)
        assertEquals("RUNNING", engine.request(rb).run?.status)
        assertEquals("BUSY", engine.request(ra.copy(runId = uuid())).error)
        val aApproval = awaitRun(engine, ra, "APPROVAL")
        val bApproval = awaitRun(engine, rb, "APPROVAL")
        assertEquals("", store.all().single { it.assistant.id == a.assistantId }.active?.preview)
        assertTrue(aApproval.approvalId.isNotEmpty())
        assertEquals("STALE", engine.request(ra.copy(action = "approve", approvalId = bApproval.approvalId, approved = true)).error)
        assertTrue(engine.request(rb.copy(action = "stop")).ok)
        assertTrue(engine.request(ra.copy(action = "approve", approvalId = aApproval.approvalId, approved = true)).ok)
        val result = awaitRun(engine, ra, "SUCCEEDED")
        assertEquals("Finished research", result.detail)
        assertEquals(result, engine.request(ra).run)
        assertEquals("INVALID", engine.request(ra.copy(text = "Not the same request")).error)
        awaitRun(engine, rb, "STOPPED")
        assertEquals("research", Files.readString(store.files(a.assistantId, "memory").resolve("private.md")))
        assertFalse(Files.exists(store.files(b.assistantId, "memory").resolve("private.md")))
        assertEquals(listOf("artwork"), engine.request(rb.copy(action = "chat")).messages.filter { it.role == MessageRole.USER }.map { it.content })
    }

    @Test fun `revocation cancels an already accepted detached request and blocks new ones`() = runTest {
        val engine = ServerEngine(ServerStore(folder.newFolder().toPath()), backgroundScope, fake { awaitCancellation() })
        val base = setup(engine)
        val create = base.copy(action = "create", assistantId = uuid(), name = "老陈", modelId = model.id)
        assertTrue(engine.request(create).ok)
        val run = create.copy(action = "send", runId = uuid(), text = "Work independently", issuer = "小白")
        assertEquals("RUNNING", engine.request(run).run?.status)
        runCurrent()
        assertEquals(2L, engine.request(base.copy(action = "sync", itemId = provider.id, revision = 2)).revision)
        runCurrent()
        assertEquals("INTERRUPTED", engine.request(run.copy(action = "run")).run?.status)
        assertEquals("MODEL_UNAVAILABLE", engine.request(run.copy(runId = uuid())).error)
    }

    @Test fun `restart interrupts a recorded approval without replay`() = runTest {
        val store = ServerStore(folder.newFolder().toPath())
        val assistant = HostAssistant(uuid(), "老陈", model.id)
        val run = HostRun(uuid(), "APPROVAL", approvalId = uuid(), preview = "private preview")
        val question = AgentMessage(role = MessageRole.USER, content = "authorised request")
        store.save(AssistantRecord(assistant, listOf(question), mapOf(run.id to StoredRun(run, question.id)), activeId = run.id))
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
        val store = ServerStore(folder.newFolder().toPath())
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
        val run = create.copy(action = "send", runId = uuid(), text = "Look it up")
        assertEquals("RUNNING", engine.request(run).run?.status)
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (seen.isEmpty()) delay(10) } }
        val tools = seen.single().tools.map { it.name }
        assertTrue(SKILL_READ_TOOL_NAME in tools && "mcp__search__find" in tools)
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
        return base
    }

    private fun fake(answer: suspend (LlmChatRequest) -> LlmChatResult) = object : LlmAdapter {
        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit) = answer(request)
        override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
    }

    private fun response(request: LlmChatRequest, text: String, calls: List<ToolCall> = emptyList()) = LlmChatResult(text,
        toolCalls = calls, requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"))

    private fun uuid() = UUID.randomUUID().toString()
}
