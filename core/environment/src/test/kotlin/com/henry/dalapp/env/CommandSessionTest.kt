package com.henry.dalapp.env

import com.henry.dalapp.agent.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class CommandSessionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `stream retains each end and pages the exact spilled output on UTF-8 boundaries`() {
        val folder = temp.newFolder()
        val text = "a我𠮷lower-middle段落-end界"
        val bytes = text.encodeToByteArray()
        CommandStream(16, { folder }).use { stream ->
            bytes.toList().chunked(3).forEach { part -> stream.write(part.toByteArray()) }
            val preview = stream.preview()
            assertTrue(preview.text.startsWith("a我"))
            assertTrue(preview.text.endsWith("-end界"))
            assertFalse(preview.text.contains('\uFFFD'))
            assertEquals(bytes.size.toLong(), preview.storedBytes)
            assertEquals((bytes.size - "a我落-end界".encodeToByteArray().size).toLong(), preview.omittedBytes)
            var offset = 0L
            val replay = buildString {
                while (offset < bytes.size) {
                    val page = stream.page(offset, 5, finished = true)
                    assertTrue(page.nextOffset > offset)
                    assertEquals(0L, page.skippedBytes)
                    append(page.text)
                    offset = page.nextOffset
                }
            }
            assertEquals(text, replay)
        }
        assertTrue(checkNotNull(folder.list()).isEmpty())
    }

    @Test fun `cap never grows on disk and an unavailable middle is reported as a gap`() {
        val folder = temp.newFolder()
        CommandStream(16, { folder }, fileLimit = 22).use { stream ->
            val all = "a".repeat(30) + "tail-1234567"
            stream.write(all.encodeToByteArray())
            assertEquals(22L, stream.preview().storedBytes)
            assertEquals(22L, checkNotNull(folder.listFiles()).single().length())
            val prefix = stream.page(0, 30, finished = true)
            assertEquals("a".repeat(22), prefix.text)
            val suffix = stream.page(prefix.nextOffset, 24, finished = true)
            assertEquals("tail-1234567", suffix.text)
            assertEquals(8L, suffix.skippedBytes)
            assertEquals(all.length.toLong(), suffix.nextOffset)
        }
    }

    @Test fun `a page ending exactly at the memory head can continue a character from disk`() {
        val folder = temp.newFolder()
        CommandStream(16, { folder }).use { stream ->
            stream.write("abc界0123456789abcdef".encodeToByteArray())
            val first = stream.page(0, 4, finished = true)
            assertEquals("abc", first.text)
            assertEquals(3L, first.nextOffset)
            assertEquals(0L, first.skippedBytes)
            val second = stream.page(first.nextOffset, 4, finished = true)
            assertEquals("界0", second.text)
            assertEquals(0L, second.skippedBytes)
        }
    }

    @Test fun `page reads a whole character when the spill cap splits it inside the retained tail`() {
        val folder = temp.newFolder()
        CommandStream(16, { folder }, fileLimit = 18).use { stream ->
            val prefix = "a".repeat(16)
            stream.write((prefix + "界abcdef").encodeToByteArray())
            val first = stream.page(0, 17, finished = true)
            assertEquals(prefix, first.text)
            assertEquals(16L, first.nextOffset)
            val second = stream.page(first.nextOffset, 16, finished = true)
            assertEquals("界abcdef", second.text)
            assertEquals(25L, second.nextOffset)
            assertEquals(0L, second.skippedBytes)
        }
    }

    @Test fun `one invocation yields then continues the same output and rejects other workspaces and turns`() = runBlocking {
        val starts = AtomicInteger()
        val proceed = CompletableDeferred<Unit>()
        val shell = fake { capture ->
            starts.incrementAndGet()
            capture.stdout.write("first".encodeToByteArray())
            capture.started()
            proceed.await()
            capture.stdout.write("-last".encodeToByteArray())
        }
        CommandSession().use { session ->
            val tools = createCommandTools(shell, session, "a").associateBy { it.definition.name }
            val start = tools.getValue(ToolNames.SHELL)
            assertTrue(start.requiresApproval(ApprovalMode.ASK))
            val prepared = start.prepare(args("""{"command":"report","wait_ms":0,"timeout_ms":180000}"""))
            assertEquals(JsonPrimitive(180000), prepared.preview?.get("timeout_ms"))
            assertEquals(0, starts.get())
            val result = withTimeout(5_000) { prepared() }.body()
            assertEquals(JsonPrimitive("running"), result["state"])
            val id = result.getValue("command_id").jsonPrimitive.content
            val reader = tools.getValue(SHELL_OUTPUT)
            val page = reader.execute(args("""{"command_id":"$id"}""")).body()
            assertEquals(JsonPrimitive("first"), page["text"])
            val otherTarget = createCommandTools(shell, session, "b").single { it.definition.name == SHELL_OUTPUT }
            assertEquals(JsonPrimitive("command_unavailable"), otherTarget.execute(args("""{"command_id":"$id"}""")).body()["error"])
            CommandSession().use { other ->
                val otherTurn = createCommandTools(shell, other, "a").single { it.definition.name == SHELL_OUTPUT }
                assertEquals(JsonPrimitive("command_unavailable"), otherTurn.execute(args("""{"command_id":"$id"}""")).body()["error"])
            }
            proceed.complete(Unit)
            val rest = reader.execute(args("""{"command_id":"$id","offset":${page["nextOffset"]},"wait_ms":5000}""")).body()
            assertEquals(JsonPrimitive("-last"), rest["text"])
            assertEquals(JsonPrimitive(0), rest["exitCode"])
            assertEquals(1, starts.get())
        }
    }

    @Test fun `stopping and closing cancel the original operation and retire its ID`() = runBlocking {
        val stopped = CompletableDeferred<Unit>()
        val shell = fake { capture ->
            try { capture.started(); awaitCancellation() } finally { stopped.complete(Unit) }
        }
        val session = CommandSession()
        try {
            val tools = createCommandTools(shell, session).associateBy { it.definition.name }
            val running = tools.getValue(ToolNames.SHELL).execute(args("""{"command":"report","wait_ms":0}""")).body()
            val id = running.getValue("command_id").jsonPrimitive.content
            val stop = tools.getValue(SHELL_STOP)
            assertFalse(stop.requiresApproval(ApprovalMode.ASK))
            assertEquals(JsonPrimitive("stopped"), withTimeout(5_000) { stop.execute(args("""{"command_id":"$id"}""")).body()["state"] })
            assertTrue(stopped.isCompleted)
            val another = tools.getValue(ToolNames.SHELL).execute(args("""{"command":"another","wait_ms":0}""")).body()
            session.close()
            session.awaitClosed()
            val read = tools.getValue(SHELL_OUTPUT).execute(args("""{"command_id":${another["command_id"]}}""")).body()
            assertEquals(JsonPrimitive("command_unavailable"), read["error"])
        } finally { session.close() }
    }

    @Test fun `stop reports an unconfirmed transport outcome without converting it to success`() = runBlocking {
        val shell = fake { capture ->
            capture.markStopUnconfirmed()
            capture.started()
            awaitCancellation()
        }
        CommandSession().use { session ->
            val tools = createCommandTools(shell, session).associateBy { it.definition.name }
            val start = tools.getValue(ToolNames.SHELL).execute(args("""{"command":"report","wait_ms":0}""")).body()
            val stop = tools.getValue(SHELL_STOP).execute(args("""{"command_id":${start["command_id"]}}"""))
            assertEquals(com.henry.dalapp.agent.ToolOutcomeStatus.UNCONFIRMED, stop.status)
            assertEquals(JsonPrimitive("unconfirmed"), stop.body()["state"])
            assertEquals(JsonPrimitive(false), stop.body()["terminationConfirmed"])
        }
    }

    @Test fun `a readable page and a later stop never turn an unknown SSH timeout into success`() = runBlocking {
        val shell = object : ShellExecutionPort {
            override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) =
                PreparedCommand.capturing(".") { capture ->
                    capture.markStopUnconfirmed()
                    capture.stdout.write("partial".encodeToByteArray())
                    capture.result(-1, timedOut = true)
                }
            override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Unexpected terminal")
        }
        CommandSession().use { session ->
            val tools = createCommandTools(shell, session).associateBy { it.definition.name }
            val start = tools.getValue(ToolNames.SHELL).execute(args("""{"command":"report"}"""))
            val query = args("""{"command_id":${start.body().getValue("command_id")}}""")
            val read = tools.getValue(SHELL_OUTPUT).execute(query)
            val stop = tools.getValue(SHELL_STOP).execute(query)
            for (result in listOf(start, read, stop)) {
                assertEquals(com.henry.dalapp.agent.ToolOutcomeStatus.UNCONFIRMED, result.status)
                assertEquals(JsonPrimitive(false), result.body()["ok"])
                assertEquals(JsonPrimitive(true), result.body()["timedOut"])
                assertEquals(JsonPrimitive(false), result.body()["terminationConfirmed"])
            }
            assertEquals(JsonPrimitive(true), read.body()["outputRead"])
            assertEquals(JsonPrimitive("partial"), read.body()["text"])
            val blocked = tools.getValue(ToolNames.SHELL).prepare(args("""{"command":"again"}"""))
            assertEquals(JsonPrimitive("command_outcome_unconfirmed"), blocked.failure?.body()?.get("error"))
        }
    }

    @Test fun `a reported timeout blocks both final text and delivery in either batch order`() = runBlocking {
        val launch = ToolCall("start", ToolNames.SHELL, """{"command":"report"}""")
        val delivery = ToolCall("answer", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"done"}""")
        val present = ToolCall("present", ToolNames.PRESENT, """{"path":"report.txt"}""")
        val workspace = LocalDirectoryWorkspace(temp.newFolder().apply { resolve("report.txt").writeText("draft") })
        for (calls in listOf(listOf(launch), listOf(launch, delivery), listOf(delivery, launch),
            listOf(present, launch), listOf(launch, present))) {
            CommandSession().use { session ->
                val shell = object : ShellExecutionPort {
                    override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) =
                        PreparedCommand(".") { ShellExecResult(-1, "", "", timedOut = true) }
                    override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Unexpected terminal")
                }
                val registry = ToolRegistry(createCommandTools(shell, session) +
                    WorkProductTools(workspace, session, null, null).tools() +
                    createDeliverResponseTools(DeliverResponseConfig(enabled = true)))
                var rounds = 0
                val adapter = object : LlmAdapter {
                    override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
                    override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                        val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock")
                        if (++rounds == 1) return LlmChatResult("", toolCalls = calls, requestLog = log)
                        check(registry.hasPendingWork)
                        return LlmChatResult("done", requestLog = log)
                    }
                }
                val events = mutableListOf<AgentRunEvent>()
                val failure = runCatching {
                    AgentRunner(adapter).run(ModelPreset(name = "Test", model = "mock"), "", emptyList(), registry,
                        ApprovalMode.AUTO, object : ApprovalRequester {
                            override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Unexpected approval")
                        }, onEvent = { events += it })
                }.exceptionOrNull()
                assertTrue(failure is IncompleteToolWork && failure.unconfirmed)
                assertEquals(1, rounds) // No further model call after an unknown outcome, even without a delivery tool.
                assertEquals(1, events.filterIsInstance<AgentRunEvent.AssistantCommitted>().size)
                assertTrue(events.none { it is AgentRunEvent.WorkFinished })
                val receipts = events.filterIsInstance<AgentRunEvent.ToolFinished>().map { it.message }
                assertEquals(calls.map { it.id }, receipts.map { it.toolCallId })
                assertEquals(ToolOutcomeStatus.UNCONFIRMED, receipts.single { it.toolCallId == launch.id }.toolStatus)
                if (delivery in calls) assertEquals(ToolOutcomeStatus.FAILED, receipts.single { it.toolCallId == delivery.id }.toolStatus)
                if (present in calls) {
                    val refused = receipts.single { it.toolCallId == present.id }
                    assertEquals(ToolOutcomeStatus.FAILED, refused.toolStatus)
                    assertTrue(localWorkspaceOutputs(refused).isEmpty())
                }
            }
        }
    }

    @Test fun `reading stderr preserves the failed exit status`() = runBlocking {
        val shell = object : ShellExecutionPort {
            override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) =
                PreparedCommand(".") { ShellExecResult(17, "", "diagnostic") }
            override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Unexpected terminal")
        }
        CommandSession().use { session ->
            val tools = createCommandTools(shell, session).associateBy { it.definition.name }
            val start = tools.getValue(ToolNames.SHELL).execute(args("""{"command":"report"}""")).body()
            val read = tools.getValue(SHELL_OUTPUT).execute(args("""{"command_id":${start["command_id"]},"stream":"stderr"}"""))
            assertEquals(ToolOutcomeStatus.FAILED, read.status)
            assertEquals(JsonPrimitive(true), read.body()["outputRead"])
            assertEquals(JsonPrimitive(17), read.body()["exitCode"])
            assertEquals(JsonPrimitive("diagnostic"), read.body()["text"])
        }
    }

    @Test fun `same workspace files are fenced before preparation and other targets can continue`() = runBlocking {
        val root = temp.newFolder()
        val peer = temp.newFolder()
        val shell = fake { capture -> capture.started(); awaitCancellation() }
        val phone = LocalDirectoryWorkspace(root)
        val remote = LocalDirectoryWorkspace(peer, EnvironmentStatus("peer", "remote", EnvironmentKind.SSH_REMOTE, "/", true))
        CommandSession().use { session ->
            val tools = TurnWorkspaces(phone, "peer", listOf(RemoteTarget("peer", "remote") {
                WorkspaceEndpoint(remote, shell)
            }), session).createTools().associateBy { it.definition.name }
            val launch = tools.getValue(ToolNames.SHELL).execute(args("""{"command":"run","wait_ms":0}""")).body()
            val write = tools.getValue(ToolNames.WRITE)
            val update = args("""{"path":"result","content":"x"}""")
            val blocked = write.prepare(update)
            assertNull(blocked.preview)
            assertEquals(launch.getValue("command_id"), blocked.failure?.body()?.get("command_id"))
            assertEquals(JsonPrimitive("command_running"), tools.getValue(ToolNames.LS).execute(args("{}")).body()["error"])
            assertFalse(peer.resolve("result").exists())
            write.execute(JsonObject(update + ("workspace" to JsonPrimitive("local"))))
            assertEquals("x", root.resolve("result").readText())
            tools.getValue(SHELL_STOP).execute(args("""{"command_id":${launch.getValue("command_id")}}"""))
            write.execute(update)
            assertEquals("x", peer.resolve("result").readText())
        }
    }

    @Test fun `a window handoff preserves a capped prefix and rotated tail with the same gap`() {
        val folder = temp.newFolder()
        val snapshot = java.io.ByteArrayOutputStream()
        val pages = CommandStream(16, { folder }, fileLimit = 22).use { stream ->
            repeat(14) { stream.write("段ab".encodeToByteArray()) }
            stream.save(java.io.DataOutputStream(snapshot))
            (0L..70L).map { stream.page(it, 9, finished = true) }
        }
        assertTrue(pages.any { it.skippedBytes > 0 })
        CommandStream(16, { folder }, fileLimit = 22).use { restored ->
            restored.restore(java.io.DataInputStream(snapshot.toByteArray().inputStream()))
            assertEquals(pages, (0L..70L).map { restored.page(it, 9, finished = true) })
        }
        assertTrue(checkNotNull(folder.list()).isEmpty())
    }

    @Test fun `a stopped command can hand off only its output not its process handle`() = runBlocking {
        val shell = fake { capture ->
            capture.stderr.write("partial output".encodeToByteArray())
            capture.started()
            awaitCancellation()
        }
        val snapshot = java.io.ByteArrayOutputStream()
        val args = CommandSession().use { session ->
            val tools = createCommandTools(shell, session, "server").associateBy { it.definition.name }
            val launch = tools.getValue(ToolNames.SHELL).execute(args("""{"command":"work","wait_ms":0}""")).body()
            val key = args("""{"command_id":${launch.getValue("command_id")}}""")
            assertTrue(runCatching { session.saveOutputs("turn") { java.io.DataOutputStream(snapshot) } }.isFailure)
            val stop = tools.getValue(SHELL_STOP).execute(key)
            session.recorded(AgentMessage(role = MessageRole.TOOL, content = stop.contentJson, toolStatus = stop.status))
            assertTrue(session.saveOutputs("turn") { java.io.DataOutputStream(snapshot) })
            key
        }
        CommandSession().use { next ->
            fun input() = java.io.DataInputStream(snapshot.toByteArray().inputStream())
            assertTrue(runCatching { next.restoreOutputs("other-turn", input()) }.isFailure)
            next.restoreOutputs("turn", input())
            fun tools(target: String) = createCommandTools(shell, next, target).associateBy { it.definition.name }
            val stderr = JsonObject(args + ("stream" to JsonPrimitive("stderr")))
            assertEquals(ToolOutcomeStatus.FAILED, tools("other").getValue(SHELL_OUTPUT).execute(stderr).status)
            assertEquals(ToolOutcomeStatus.FAILED, tools("server").getValue(SHELL_STOP).execute(args).status)
            val read = tools("server").getValue(SHELL_OUTPUT).execute(stderr)
            assertEquals(ToolOutcomeStatus.STOPPED, read.status)
            assertEquals(JsonPrimitive("partial output"), read.body()["text"])
            val receipt = AgentMessage(role = MessageRole.TOOL, toolCallId = "read", toolName = SHELL_OUTPUT,
                content = read.contentJson, toolStatus = read.status)
            assertTrue(receipt.isConfirmedStoppedOutput())
            assertFalse(receipt.copy(toolCallId = null).isConfirmedStoppedOutput())
            assertFalse(receipt.copy(toolName = SHELL_STOP).isConfirmedStoppedOutput())
            assertFalse(next.pending || next.unconfirmed)
            assertTrue(next.settle().isEmpty())
        }
    }

    @Test fun `live tail follows the step that started or read a command and ends with the turn`() = runBlocking {
        val proceed = CompletableDeferred<Unit>()
        val shell = fake { capture ->
            capture.stdout.write(("x".repeat(CommandTail.BYTES) + "-now界").encodeToByteArray())
            capture.stderr.write("warn".encodeToByteArray())
            capture.started()
            proceed.await()
            capture.stdout.write("-done".encodeToByteArray())
        }
        val session = CommandSession()
        val tools = createCommandTools(shell, session, "a").associateBy { it.definition.name }
        val started = kotlinx.coroutines.withContext(CurrentToolCall(ToolCall("local", ToolNames.SHELL, "{}", providerId = "start"))) {
            withTimeout(5_000) { tools.getValue(ToolNames.SHELL).execute(args("""{"command":"report","wait_ms":0}""")) }
        }.body()
        val id = started.getValue("command_id").jsonPrimitive.content
        assertNull(session.tail("local"))
        val running = checkNotNull(session.tail("start"))
        assertFalse(running.finished)
        assertNull(running.exitCode)
        assertTrue(running.stdout.endsWith("-now界"))
        assertTrue(running.stdout.encodeToByteArray().size <= CommandTail.BYTES)
        assertEquals(CommandTail.BYTES + "-now界".encodeToByteArray().size.toLong(), running.stdoutBytes)
        assertEquals("warn", running.stderr)
        proceed.complete(Unit)
        kotlinx.coroutines.withContext(CurrentToolCall(ToolCall("read", SHELL_OUTPUT, "{}"))) {
            tools.getValue(SHELL_OUTPUT).execute(args("""{"command_id":"$id","wait_ms":5000}"""))
        }
        val done = checkNotNull(session.tail("read"))
        assertTrue(done.finished)
        assertEquals(0, done.exitCode)
        assertTrue(done.stdout.endsWith("-now界-done"))
        session.close()
        assertNull(session.tail("start"))
    }

    private fun fake(run: suspend (CommandCapture) -> Unit) = object : ShellExecutionPort {
        override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) =
            PreparedCommand.capturing(".") { capture -> run(capture); capture.result(0) }
        override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Unexpected terminal")
    }

    private fun ToolExecutionResult.body() = args(contentJson)
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject
}
