package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

class ServerExpressionMediaTest {
    @get:Rule val folder = TemporaryFolder()
    private fun uuid() = UUID.randomUUID().toString()
    private val question = AgentMessage(role = MessageRole.USER, content = "Hello")
    private val bytes = byteArrayOf(7, 1, 26)

    @Test fun `pure media is a stable private answer and an interrupted redo never replaces it`() {
        val root = folder.newFolder().toPath()
        val owner = uuid()
        val first = HostRun(uuid(), ServerEngine.RUNNING)
        val redo = HostRun(uuid(), ServerEngine.RUNNING)
        lateinit var original: AgentMessage
        lateinit var partial: AgentMessage
        lateinit var uncommitted: MessageAttachment
        ServerStore(root).use { store ->
            assertTrue(store.create(HostAssistant(owner, "Friend", "m")))
            store.begin(owner, question, first)
            original = picture(store, owner, first)
            store.publish(owner, first.copy(status = ServerEngine.SUCCEEDED), listOf(original), finished = true)
            val operation = HistoryOperation(HostHistoryActions.REGENERATE, question.id, HISTORY_INITIAL, original.id)
            store.begin(owner, question, redo, history = operation)
            partial = voice(store, owner, redo)
            uncommitted = store.saveGeneratedMedia(owner, redo.id, "incomplete.png", "image/png", bytes)
            val preview = original.copy(id = uuid(), isStreaming = true)
            store.finishRun(owner, redo, ServerEngine.STOPPED, "Stopped", draft = preview, interruptedReply = partial)
        }
        ServerStore(root).use { store ->
            assertEquals(listOf(question, original), store.history(owner))
            assertEquals(original.id, store.rosterRecords().first.getValue(owner).id)
            val version = store.readHistory { historyVersions(owner, question.id, Long.MAX_VALUE) }.single()
            assertTrue(version.interrupted)
            assertEquals(listOf(partial), store.history(owner, versionJournal(version.id)).filter { it.role == MessageRole.ASSISTANT })
            assertArrayEquals(bytes, store.readGeneratedMedia(owner, original.attachments.single()))
            assertArrayEquals(bytes, store.readGeneratedMedia(owner, partial.attachments.single()))
            assertNull(store.generatedMediaChunk(owner, HostFileRequest(attachmentId = uncommitted.id)))
            assertTrue(store.writeHistory { deletePrivateMessage(owner, original.id) })
            assertNull(store.generatedMediaChunk(owner, HostFileRequest(attachmentId = original.attachments.single().id)))
            assertNotNull(store.generatedMediaChunk(owner, HostFileRequest(attachmentId = partial.attachments.single().id)))
            assertTrue(store.writeHistory { deletePrivateMessage(owner, question.id) })
            assertNull(store.generatedMediaChunk(owner, HostFileRequest(attachmentId = partial.attachments.single().id)))
            store.readHistory { assertEquals(emptyList<String>(), query("SELECT id FROM generated_media WHERE owner=?", owner) { it.getString(1) }) }
        }
    }

    @Test fun `stopped group run exposes only completed native media on its exact run and only after terminal commit`() = runTest {
        val root = folder.newFolder().toPath()
        val owner = uuid()
        val other = uuid()
        val group = HostRun(uuid(), ServerEngine.RUNNING, groupId = uuid())
        val token = uuid()
        lateinit var partial: AgentMessage
        ServerStore(root).use { store ->
            store.pair(token)
            assertTrue(store.create(HostAssistant(owner, "Friend", "m")))
            assertTrue(store.create(HostAssistant(other, "Friend", "m")))
            store.beginGroup(owner, question, group, uuid(), "snapshot")
            partial = voice(store, owner, group)
            assertNull(store.generatedMediaChunk(owner, HostFileRequest(attachmentId = partial.attachments.single().id, groupRunId = group.id)))
            store.finishRun(owner, group, ServerEngine.STOPPED, "Stopped", interruptedReply = partial)
        }
        ServerStore(root).use { store ->
            val engine = ServerEngine(store, backgroundScope, object : LlmAdapter {
                override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult = error("Read only")
                override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
            })
            val route = HostRequest("groupRun", store.config().serverId, token, assistantId = owner, runId = group.id, groupId = group.groupId)
            for (action in listOf("groupRun", "stop")) {
                val state = checkNotNull(engine.request(route.copy(action = action)).run)
                assertEquals(ServerEngine.STOPPED, state.status)
                assertEquals(GroupOutput("", emptyList(), attachments = partial.attachments), state.groupOutput)
            }
            assertTrue(store.history(owner).isEmpty())
            val file = HostFileRequest(attachmentId = partial.attachments.single().id)
            assertNull(store.generatedMediaChunk(owner, file))
            assertNull(store.generatedMediaChunk(other, file.copy(groupRunId = group.id)))
            assertNull(store.generatedMediaChunk(owner, file.copy(groupRunId = uuid())))
            assertNotNull(store.generatedMediaChunk(owner, file.copy(groupRunId = group.id)))
            store.deleteGroup(owner, group.groupId)
            assertNull(store.generatedMediaChunk(owner, file.copy(groupRunId = group.id)))
        }
    }

    @Test fun stoppedOrderedMediaCannotBypassTheLastCommittedReviewDecision() {
        val owner = uuid()
        ServerStore(folder.newFolder().toPath()).use { store ->
            assertTrue(store.create(HostAssistant(owner, "Friend", "m")))
            val active = TaskPlan("Draw", listOf(PlanStep("Check", "pending")), listOf(PlanCriterion("Done", false)))
            for (decision in listOf(active, active.copy(status = "waiting", reason = "Need input"))) {
                val run = HostRun(uuid(), ServerEngine.RUNNING, groupId = uuid())
                store.beginGroup(owner, question.copy(id = uuid()), run, uuid(), "snapshot")
                val plan = ToolCall("p", TASK_PLAN_TOOL_NAME, AgentJson.encodeToString(TaskPlan.serializer(), decision))
                val receipt = AgentMessage(role = MessageRole.TOOL, toolName = plan.name, toolCallId = plan.id,
                    toolStatus = ToolOutcomeStatus.SUCCEEDED, content = plan.argumentsJson)
                store.publish(owner, run, listOf(AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(plan)), receipt))
                val reply = picture(store, owner, run)
                store.finishRun(owner, run, ServerEngine.STOPPED, "", interruptedReply = reply)
                val original = checkNotNull(store.runState(owner, run.id))
                assertNull(store.withRecoverableMedia(owner, original).groupOutput)
                assertNull(store.generatedMediaChunk(owner, HostFileRequest(groupRunId = run.id, attachmentId = reply.attachments.single().id)))
            }
        }
    }

    @Test fun `successful group native output carries its layout and downloadable bytes`() {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val owner = uuid()
            val group = HostRun(uuid(), ServerEngine.RUNNING, groupId = uuid())
            assertTrue(store.create(HostAssistant(owner, "Friend", "m")))
            store.beginGroup(owner, question, group, uuid(), "snapshot")
            val reply = picture(store, owner, group)
            val file = HostFileRequest(attachmentId = reply.attachments.single().id, groupRunId = group.id)
            store.publish(owner, group, listOf(reply))
            assertNull(store.generatedMediaChunk(owner, file))
            val output = GroupOutput("", emptyList(), attachments = reply.attachments, expression = reply.expression)
            store.finishRun(owner, group.copy(groupOutput = output), ServerEngine.SUCCEEDED, "")
            assertEquals(output, store.runState(owner, group.id)?.groupOutput)
            assertNotNull(store.generatedMediaChunk(owner, file))
        }
    }

    private fun picture(store: ServerStore, owner: String, run: HostRun) = AgentMessage(role = MessageRole.ASSISTANT,
        attachments = listOf(store.saveGeneratedMedia(owner, run.id, "picture.png", "image/png", bytes)),
        expression = ReplyLayout(listOf(ReplyPart(ReplyKind.IMAGE))))

    private fun voice(store: ServerStore, owner: String, run: HostRun) = AgentMessage(role = MessageRole.ASSISTANT,
        attachments = listOf(store.saveGeneratedMedia(owner, run.id, "voice.mp3", "audio/mpeg", bytes, "Interrupted speech")),
        expression = ReplyLayout(listOf(ReplyPart(ReplyKind.VOICE))))
}
