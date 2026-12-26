package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class ConversationHistoryToolsTest {
    private val member = GroupMember("mine", "Me", "Phone")
    private val publicMessage = GroupEvent(id = "public", text = "public roadmap", createdAt = 10)
    private val group = GroupThread("one", listOf(GroupEvent(profile = GroupProfile("Roadmap", listOf(member))), publicMessage))
    private val other = GroupThread("two", listOf(GroupEvent(profile = GroupProfile("Other work", listOf(member))),
        GroupEvent(sender = member, text = "scope", createdAt = 20)))
    private val archived = AgentMessage(id = "q", role = MessageRole.USER, content = "archive token", createdAt = 1,
        conversationNotice = ConversationNotice("group:removed", "metadata-only", 0))
    private val last = AgentMessage(id = "a", role = MessageRole.ASSISTANT, content = "answer", createdAt = 23)
    private val marker = AgentMessage(role = MessageRole.CHECKPOINT, content = "archive token summary", createdAt = 24,
        compaction = CompactionRecord(100, 20, 1))
    private val ownWork = AgentMessage(id = "work-1", role = MessageRole.TOOL, toolName = "read", content = "roadmap evidence", createdAt = 15)
    private var granted = listOf(group, other)
    private val source = ConversationHistorySource(member.id, { listOf(archived, last, marker) }, { granted }) {
        if (it == group.id) listOf(GroupWork(publicMessage.id, listOf(ownWork))) else emptyList()
    }

    @Test fun currentGroupFilePositionsSurvivePublicReplayAndHistoryLookup() = runTest {
        val file = MessageAttachment(name = "private/report.txt", mimeType = "text/plain", localPath = "/local/path", kind = AttachmentKind.TEXT_DOCUMENT)
        val first = publicMessage.copy(mentions = listOf(member.id))
        val published = GroupEvent(sender = member, triggerId = first.id,
            attachments = listOf(file, file.copy(id = "other", name = "report.txt")))
        val next = GroupEvent(text = "Review", mentions = listOf(member.id))
        val input = GroupInput(group.copy(events = listOf(group.events.first(), first, published, next)), member.id, next.id)
        val prior = GroupTurn(input.copy(triggerId = first.id)).question
        val names = JsonArray(listOf(JsonPrimitive("report.txt"), JsonPrimitive("report.txt")))
        val replica = input.forServer()
        assertEquals(listOf("report.txt", "report.txt"), replica.thread.events.single { it.id == published.id }.attachmentNames)
        for (view in listOf(input, replica)) {
            val messages = GroupTurn(view).history(listOf(GroupWork(first.id, listOf(prior))))
            val row = messages.single { it.id.endsWith(published.id) }
            assertEquals(names, AgentJson.parseToJsonElement(row.content).jsonObject["files"])
            assertTrue(row.attachments.isEmpty())
            granted = listOf(view.thread)
            val tools = ConversationHistoryTools(source, "group:one").tools().associateBy { it.definition.name }
            val found = tools.getValue("search_messages").execute(args("query" to "report.txt")).rows("matches").single()
            assertEquals(JsonPrimitive(published.id), found["message_id"])
            assertEquals(names, found["files"])
            val read = tools.getValue("read_messages").execute(args("message_id" to published.id)).rows("messages").single()
            assertEquals(names, read["files"])
        }
    }

    @Test fun orderedReplyReadUsesPublishedAnchorAndDoesNotRepeatTheSpokenWords() = runTest {
        val privatePath = "/locally/stored-audio.mp3"
        val transcript = "breakfast was burned"
        val voice = MessageAttachment(name = "thanks.mp3", mimeType = "audio/mpeg", localPath = privatePath, transcript = transcript)
        val first = "Breakfast report"
        val last = "See you later"
        val reply = AgentMessage(role = MessageRole.ASSISTANT, attachments = listOf(voice),
            content = first + ReplyLayout.SEPARATOR + last, expression = ReplyLayout(listOf(
                ReplyPart(ReplyKind.TEXT, first.length), ReplyPart(ReplyKind.VOICE), ReplyPart(ReplyKind.TEXT, last.length),
            )))
        val published = GroupEvent(sender = member, triggerId = publicMessage.id, text = reply.content,
            attachments = reply.attachments, expression = reply.expression).groupReplicaProjection()
        val source = ConversationHistorySource(member.id, { listOf(reply) }, { granted }) {
            listOf(GroupWork(publicMessage.id, listOf(reply)))
        }
        val tools = ConversationHistoryTools(source, "group:one").tools().associateBy { it.definition.name }
        val search = tools.getValue(SEARCH_MESSAGES)
        val read = tools.getValue(READ_MESSAGES)
        suspend fun match() = search.execute(args("query" to transcript)).rows("matches").single()["message_id"]!!.value()
        assertEquals(reply.id, match()) // An unpublished reply is still an addressable record in own work.
        granted = listOf(group.copy(events = group.events + published))
        assertEquals(published.id, match())
        val body = read.execute(args("message_id" to published.id)).rows("messages").single()["text"]!!.value()
        assertTrue(body.indexOf(first) in 0 until body.indexOf(transcript))
        assertTrue(body.indexOf(transcript) in 0 until body.indexOf(last))
        assertEquals(1, Regex(transcript).findAll(body).count())
        assertFalse(body.contains(privatePath))
    }

    @Test fun searchUsesOriginalPrivateAndGroupWorkNotInjectedMetadataOrSummary() = runTest {
        val tools = ConversationHistoryTools(source).tools().associateBy { it.definition.name }
        val search = tools.getValue("search_messages")
        val read = tools.getValue("read_messages")
        val list = tools.getValue("list_conversations")
        assertEquals(listOf("private", "group:one", "group:two"), list.execute(JsonObject(emptyMap())).rows("conversations").map { it["conversation_id"]!!.value() })
        assertEquals(listOf("q"), search.execute(args("query" to "archive token")).rows("matches").map { it["message_id"]!!.value() })
        assertTrue(search.execute(args("query" to "metadata-only")).rows("matches").isEmpty())
        assertEquals(listOf("work-1", "public"), search.execute(args("query" to "roadmap")).rows("matches").map { it["message_id"]!!.value() })
        assertEquals("roadmap evidence", read.execute(args("conversation_id" to "group:one", "message_id" to "work-1")).rows("messages").single()["text"]!!.value())
        assertEquals("archive token", read.execute(args("conversation_id" to "private", "message_id" to "q")).rows("messages").single()["text"]!!.value())
        assertEquals(ToolOutcomeStatus.FAILED, read.execute(args("conversation_id" to "group:ungranted")).status)
        assertEquals(ToolOutcomeStatus.FAILED, read.execute(args("conversation_id" to "private", "owner" to "someone else")).status)
    }

    @Test fun progressAndPrivateWorkHaveDistinctAnchorsAndOnlyOneCopyOfThePublishedBody() = runTest {
        val step = AgentMessage(role = MessageRole.ASSISTANT, content = "public-progress",
            toolCalls = listOf(ToolCall("one", "lookup", """{"key":"private-detail"}""")))
        val progress = checkNotNull(step.groupProgress()).event(member, publicMessage.id)
        val journal = ConversationHistorySource(member.id, { emptyList() }, { granted }) {
            if (it == group.id) listOf(GroupWork(publicMessage.id, listOf(step))) else emptyList()
        }
        val tools = ConversationHistoryTools(journal).tools().associateBy { it.definition.name }
        suspend fun match(text: String) = tools.getValue("search_messages").execute(args("query" to text))
            .rows("matches").single()["message_id"]!!.value()
        suspend fun read(id: String) = tools.getValue("read_messages").execute(args("conversation_id" to "group:one", "message_id" to id))
            .rows("messages").single()["text"]!!.value()
        assertEquals(step.id, match(step.content))
        granted = listOf(group.copy(events = group.events + progress))
        assertNotEquals(step.id, progress.id)
        assertEquals(progress.id, match(step.content))
        assertEquals(step.content, read(progress.id))
        assertEquals(step.id, match("private-detail"))
        assertTrue(read(step.id).contains("private-detail"))
        assertFalse(read(step.id).contains(step.content))
    }

    @Test fun groupAccessRequiresDirectUserTriggerAndExplicitApprovalForOtherWindows() = runTest {
        fun read(direct: Boolean) = ConversationHistoryTools(source, "group:one", direct).tools().single { it.definition.name == "read_messages" }
        val direct = read(true)
        val indirect = read(false)
        val request = args("conversation_id" to "private", "message_id" to "q")
        assertEquals(ToolOutcomeStatus.FAILED, direct.execute(request).status)
        assertEquals(ToolOutcomeStatus.FAILED, indirect.prepare(request).failure!!.status)
        val inGroup = direct.prepare(args("message_id" to "public"))
        assertFalse(inGroup.requiresExplicitApproval)
        assertFalse(inGroup().privateToTurn)
        val across = direct.prepare(request)
        assertTrue(across.requiresExplicitApproval)
        assertNotNull(across.preview)
        assertTrue(across().privateToTurn)
        val revoked = direct.prepare(args("conversation_id" to "group:two"))
        assertNotNull(revoked.preview)
        granted = listOf(group)
        assertEquals(ToolOutcomeStatus.FAILED, revoked().status)
    }

    @Test fun replicaTimestampsAndOriginalWorkStayAvailableWithoutReloadingGrantsPerGroup() = runTest {
        val localFile = MessageAttachment(name = "proposal.pdf", mimeType = "application/pdf", localPath = "/not-visible/")
        val fileGroup = group.copy(events = group.events.dropLast(1) + publicMessage.copy(attachments = listOf(localFile)))
        val call = AgentMessage(id = "call", role = MessageRole.ASSISTANT, createdAt = 12,
            toolCalls = listOf(ToolCall("tool", "lookup", """{"query":"implementation facts"}""")))
        var grantsRead = 0
        val replicated = ConversationHistorySource(member.id, { emptyList() }, { grantsRead++; listOf(fileGroup, other) },
            lastSyncedAt = { if (it == fileGroup.id) 40L else null }, groupWork = {
                if (it == fileGroup.id) listOf(GroupWork(publicMessage.id, listOf(call))) else emptyList()
            })
        val tools = ConversationHistoryTools(replicated).tools().associateBy { it.definition.name }
        val listed = tools.getValue("list_conversations").execute(JsonObject(emptyMap())).rows("conversations")
        assertEquals(JsonPrimitive(40L), listed[1]["synced_at_ms"])
        assertNull(listed[0]["synced_at_ms"])
        assertNull(listed[2]["synced_at_ms"])
        grantsRead = 0
        val search = tools.getValue("search_messages")
        val absent = search.execute(args("query" to "no match"))
        assertTrue(absent.rows("matches").isEmpty())
        assertEquals(JsonPrimitive(40L), absent.rows("replicas").single()["synced_at_ms"])
        assertEquals(2, grantsRead)
        assertEquals(JsonPrimitive("call"), search.execute(args("query" to "implementation facts")).rows("matches").single()["message_id"])
        val matches = search.execute(args("query" to localFile.name)).rows("matches")
        assertEquals(JsonPrimitive(publicMessage.id), matches.single()["message_id"])
        assertTrue(search.execute(args("query" to localFile.localPath)).rows("matches").isEmpty())
        val read = tools.getValue("read_messages").execute(args("conversation_id" to "group:one", "message_id" to "not-synced"))
        assertEquals(ToolOutcomeStatus.FAILED, read.status)
        assertEquals(JsonPrimitive(40L), read.rows("replicas").single()["synced_at_ms"])
    }

    @Test fun autoApprovalModeStillAsksBeforeReadingAnotherWindow() = runTest {
        var reads = 0
        var approvals = 0
        val guardedSource = ConversationHistorySource(member.id, { reads++; listOf(archived) }, { granted }) { emptyList() }
        val adapter = object : LlmAdapter {
            var initial = true
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock")
                if (!initial) return LlmChatResult("Done", requestLog = log)
                initial = false
                return LlmChatResult("", toolCalls = listOf(ToolCall("read", "read_messages", """{"conversation_id":"private","message_id":"q"}""")), requestLog = log)
            }
            override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
        }
        val produced = AgentRunner(adapter).run(ModelPreset(name = "Test", model = "mock"), "", listOf(archived),
            ToolRegistry(ConversationHistoryTools(guardedSource, "group:one", true).tools()), ApprovalMode.AUTO,
            object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Expected source preview")
                override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject): Boolean {
                    approvals++
                    return false
                }
            })
        assertEquals(1, approvals)
        assertEquals(0, reads)
        assertEquals(ToolOutcomeStatus.SKIPPED, produced.single { it.role == MessageRole.TOOL }.toolStatus)
    }

    @Test fun approvedPrivateHistoryReachesOnlyTheCurrentModelRequest() = runTest {
        val trigger = publicMessage.copy(mentions = listOf(member.id))
        val turn = GroupTurn(GroupInput(group.copy(events = listOf(group.events.first(), trigger)), member.id, trigger.id))
        val registry = ToolRegistry(ConversationHistoryTools(source, "group:one", true).tools() + turn.tool(), group = turn)
        val receipts = mutableListOf<AgentMessage>()
        val adapter = object : LlmAdapter {
            override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock")
                val row = request.messages.last()
                if (row.role != MessageRole.TOOL) return LlmChatResult("", toolCalls = listOf(
                    ToolCall("read", READ_MESSAGES, """{"conversation_id":"private","message_id":"q"}""")), requestLog = log)
                assertTrue(row.privateToTurn)
                assertTrue(row.content.contains(archived.content))
                return LlmChatResult("Done", requestLog = log)
            }
        }
        val produced = AgentRunner(adapter).run(ModelPreset(name = "Test", model = "mock"), "", turn.history(emptyList()),
            registry, ApprovalMode.AUTO, object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = true
            }, onEvent = { if (it is AgentRunEvent.ToolFinished) receipts += it.message })
        val retained = receipts.single()
        assertEquals(ToolOutcomeStatus.SUCCEEDED, retained.toolStatus)
        assertEquals(retained, produced.single { it.role == MessageRole.TOOL })
        assertEquals("read", retained.toolCallId)
        assertFalse(retained.privateToTurn)
        assertFalse(retained.content.contains(archived.content))
        assertTrue(retained.attachments.isEmpty())
        assertEquals("Done", turn.result(produced).text)
    }

    @Test fun oneNoticeIsFrozenAndBodyIsUnchangedOnReplay() {
        val next = AgentMessage(role = MessageRole.USER, content = "new question", createdAt = 22)
        val notice = conversationNotice(PRIVATE_CONVERSATION, next, listOf(archived), listOf(archived), granted, member.id)
        assertEquals(ConversationNotice("group:two", "Other work", 20), notice)
        val saved = next.copy(conversationNotice = notice)
        val restored = AgentJson.decodeFromString<AgentMessage>(AgentJson.encodeToString(saved))
        granted = emptyList()
        assertEquals(next.content, restored.content)
        assertEquals(saved.modelUserText(), restored.modelUserText())
        val followup = next.copy(id = "later", createdAt = 25)
        assertNull(conversationNotice(PRIVATE_CONVERSATION, followup, listOf(archived, restored), listOf(archived), listOf(other), member.id))
        val groupQuestion = next.copy(createdAt = 30)
        assertEquals(PRIVATE_CONVERSATION, conversationNotice("group:one", groupQuestion, emptyList(), listOf(last), listOf(other), member.id)?.conversationId)
    }

    private fun args(vararg pairs: Pair<String, String>) = JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })
    private fun ToolExecutionResult.rows(key: String): List<JsonObject> =
        (AgentJson.parseToJsonElement(contentJson).jsonObject[key] as JsonArray).map { it.jsonObject }
    private fun kotlinx.serialization.json.JsonElement.value() = (this as JsonPrimitive).content
}
