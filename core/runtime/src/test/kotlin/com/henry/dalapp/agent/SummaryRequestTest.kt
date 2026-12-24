package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryRequestTest {
    @Test
    fun sourceIsPresentedOnceAndPreparationPairsSurviveProjection() = runTest {
        val fixture = Fixture { request, _ -> submitted(request, "交接") }
        assertEquals("交接", fixture.fold("", listOf(user("source-only-marker"))))
        val request = fixture.requests.single()
        val tools = listOf("read_summary_source", "read_summary_requirements", "request_summary_approval", "submit_summary")
        assertEquals(tools, request.tools.map { it.name })
        val messages = HistoryProjector.projectForModel(request.messages)
        assertEquals(MessageRole.USER, messages.first().role)
        val pairs = messages.drop(1).chunked(2)
        assertEquals(tools.take(3), pairs.map { (call, receipt) ->
            assertEquals(MessageRole.ASSISTANT, call.role)
            assertEquals(MessageRole.TOOL, receipt.role)
            assertEquals("{}", call.toolCalls.single().argumentsJson)
            assertEquals(call.toolCalls.single().id, receipt.toolCallId)
            assertEquals(call.toolCalls.single().name, receipt.toolName)
            receipt.toolName
        })
        assertEquals(1, (messages.map { it.content } + request.tools.map { it.description }).sumOf { line ->
            Regex("source-only-marker").findAll(line).count()
        })
        assertEquals("summary-test", fixture.logs.single().conversationId)
        assertEquals(TokenUsage(promptTokens = 15, completionTokens = 2), fixture.logs.single().usage)
        assertEquals("", fixture.logs.single().requestBodyPreview)
        assertEquals("", fixture.logs.single().responsePreview)
    }

    @Test
    fun summaryEvidenceRetainsIssuerAttributionWithoutPrivateRoutingIds() {
        val from = DelegationSource("private-run", "private-owner", "Reviewer", DelegationDevice.SERVER)
        val archived = user("first").copy(delegationSource = from)
        val pinned = user("second").copy(delegationSource = from.copy(delegationId = "private-run-2"))
        val records = SummaryRecords.from("", listOf(archived, pinned), emptyList(), setOf(pinned.id))
        for ((text, message) in listOf(records.archive to archived, records.background to pinned)) {
            assertTrue(text.lines().any { it.startsWith(DELEGATION_HEADER) && it.contains(from.assistantName) })
            assertTrue(text.contains(message.content))
            assertFalse(text.contains(from.assistantId))
            assertFalse(text.contains(from.delegationId))
        }
    }

    @Test
    fun orderedMediaSurvivesAsSummaryEvidenceWithoutExposingFiles() {
        val image = MessageAttachment(name = "latest.png", mimeType = "image/png", localPath = "/private/unshared.png",
            kind = AttachmentKind.IMAGE)
        val voice = MessageAttachment(name = "spoken.mp3", mimeType = "audio/mpeg", localPath = "/private/unshared.mp3",
            transcript = "I forgot the bread")
        val first = "Look at breakfast"
        val last = "Let's try tomorrow"
        val ordered = AgentMessage(role = MessageRole.ASSISTANT, content = first + ReplyLayout.SEPARATOR + last,
            attachments = listOf(image, voice), expression = ReplyLayout(listOf(
                ReplyPart(ReplyKind.TEXT, first.length), ReplyPart(ReplyKind.IMAGE), ReplyPart(ReplyKind.VOICE),
                ReplyPart(ReplyKind.TEXT, last.length),
            )))
        val pure = AgentMessage(role = MessageRole.ASSISTANT, attachments = listOf(image.copy(name = "prior.png")))
        val records = SummaryRecords.from("", listOf(pure), listOf(ordered), emptySet())
        assertTrue(records.archive.contains("prior.png"))
        assertFalse(records.archive.contains(image.name))
        val background = records.background
        val sequence = listOf(first, image.name, voice.transcript, last).map { background.indexOf(it) }
        assertTrue(sequence.first() >= 0 && sequence.zipWithNext().all { (a, b) -> a < b })
        assertEquals(1, Regex(voice.transcript).findAll(background).count())
        assertFalse(background.contains(image.localPath))
        assertFalse(background.contains(voice.localPath))
    }

    @Test
    fun onlyValidReceiptsAndAttachmentMetadataEnterEvidence() = runTest {
        val path = "/data/user/0/com.example/files/secret-folder/private.bin"
        val evidence = listOf(
            user("request", attachments = listOf(MessageAttachment(name = "public.bin", mimeType = "application/octet-stream", localPath = path, sizeBytes = 17))),
            AgentMessage(role = MessageRole.ASSISTANT, thoughts = listOf(ThoughtBlock(text = "private-thought")), providerPayloadJson = "private-provider-data", toolCalls = listOf(
                ToolCall("save", "write", """{"path":"notes/report.md","attachment":"$path"}"""),
                ToolCall("missing", "edit", "{}"),
                ToolCall("plan", TASK_PLAN_TOOL_NAME, """{"title":"private-plan"}"""),
            )),
            receipt("save", "write", """{"saved":"notes/report.md","b64_json":"Ynl0ZXM="}"""),
            receipt("unpaired", "write", "foreign-receipt"),
            receipt("plan", TASK_PLAN_TOOL_NAME, "private-plan-result"),
            AgentMessage(role = MessageRole.CHECKPOINT, content = "old-checkpoint-marker"),
            user("latest-background", id = "pinned"),
        )
        val fixture = Fixture { request, _ -> submitted(request, "handoff") }
        fixture.fold("earlier-summary", evidence, listOf(user("tail-background")), setOf("pinned"))
        val source = source(fixture.requests.single())
        val archived = source.substringAfter("Conversation records:\n").substringBefore("Retained records")
        val retained = source.substringAfter("Retained records (still available after compaction):\n")
        assertTrue(archived.contains("public.bin (application/octet-stream, BINARY, 17 bytes)"))
        assertTrue(archived.contains("notes/report.md"))
        assertTrue(archived.contains("[unconfirmed]"))
        listOf(path, "secret-folder", "Ynl0ZXM=", "private-plan", "foreign-receipt", "private-thought", "private-provider-data", "old-checkpoint-marker").forEach {
            assertFalse(source.contains(it))
        }
        assertFalse(archived.contains("latest-background"))
        assertTrue(retained.contains("latest-background"))
        assertTrue(retained.contains("tail-background"))
    }

    @Test
    fun nativeRejectsAmbiguousInvalidOrIncompleteSubmissionWithoutResending() = runTest {
        val valid = ToolCall("submit", "submit_summary", """{"content":"good"}""")
        val cases = listOf(
            emptyList<ToolCall>() to CompletionState.COMPLETE,
            listOf(valid, valid) to CompletionState.COMPLETE,
            listOf(valid.copy(name = "read_summary_source")) to CompletionState.COMPLETE,
            listOf(valid) to CompletionState.TRUNCATED,
            listOf(valid) to CompletionState.INCOMPLETE,
        ) + listOf("""{"content":"cut""", """{"content":42}""", """{"content":"good","extra":0}""",
            """{"content":"first","content":"second"}""", """{"content":" "}""", """{"content":"\uD800"}""").map {
            listOf(valid.copy(argumentsJson = it)) to CompletionState.COMPLETE
        }
        for ((calls, completion) in cases) {
            val fixture = Fixture { request, _ -> LlmChatResult("fallback body", toolCalls = calls, completionState = completion, requestLog = log(request)) }
            expectSummaryFailure { fixture.fold("", listOf(user("evidence"))) }
            assertEquals(1, fixture.requests.size)
            assertTrue(fixture.logs.single().errorMessage?.isNotBlank() == true)
        }
    }

    @Test
    fun textPresetAcceptsOneCompleteBodyAndRejectsToolCalls() = runTest {
        val fixture = Fixture(preset.copy(supportsTools = false)) { request, _ ->
            assertTrue(request.tools.isEmpty())
            assertEquals(MessageRole.USER, request.messages.single().role)
            LlmChatResult("  正文  ", requestLog = log(request))
        }
        assertEquals("正文", fixture.fold("", listOf(user("evidence"))))
        val invalid = Fixture(preset.copy(supportsTools = false)) { request, _ -> submitted(request, "unexpected tool") }
        expectSummaryFailure { invalid.fold("", listOf(user("evidence"))) }
        assertEquals(1, invalid.requests.size)
    }

    @Test
    fun escapedArchiveChunksPreserveEveryCodePointInOrderAndFoldIntoLastPaidResult() = runTest {
        val small = preset.copy(contextLength = 4096, maxOutputTokens = 512)
        val sent = ArrayList<Int>()
        val markers = (0 until 3000).map { 0x20000 + it }
        val evidence = markers.joinToString("") { mark -> String(Character.toChars(mark)) + "\\\"\\\"" }
        val fixture = Fixture(small) { request, n ->
            assertTrue(ContextTokens.estimate(request) <= ContextBudget.inputLimit(small))
            val source = source(request)
            assertTrue(source.isWellFormedSummaryUtf16())
            assertTrue(source.contains(if (n == 1) "first-handoff" else "paid-${n - 1}"))
            source.codePoints().filter { it in 0x20000..0x20fff }.forEach { sent.add(it) }
            submitted(request, "paid-$n")
        }
        val result = fixture.fold("first-handoff", listOf(user(evidence)), listOf(user("end-tail")))
        assertTrue(fixture.requests.size > 1)
        assertEquals(fixture.requests.size, fixture.logs.size)
        assertEquals(markers, sent)
        assertTrue(source(fixture.requests.last()).contains("end-tail"))
        assertEquals(1, fixture.requests.count { source(it).contains("end-tail") })
        assertEquals("paid-${fixture.requests.size}", result)
    }

    @Test
    fun retainedOnlyCanUpdatePriorHandoffButOversizedTailLeavesItUntouched() = runTest {
        val fixture = Fixture(preset.copy(contextLength = 4096, maxOutputTokens = 512)) { request, _ ->
            assertTrue(source(request).contains("prior-handoff"))
            assertFalse(source(request).contains("Conversation records:"))
            submitted(request, "new-handoff")
        }
        assertEquals("new-handoff", fixture.fold("prior-handoff", emptyList(), listOf(user("new-tail"))))
        assertEquals("prior-handoff", fixture.fold("prior-handoff", emptyList(), listOf(user("字".repeat(20000)))))
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun errorsAndCancellationStopTheFoldWithoutResendOrSensitiveLog() = runTest {
        val failing = Fixture { request, _ -> throw ProviderRequestException("raw-key-and-body", log(request).copy(errorMessage = "raw-key-and-body")) }
        val error = expectSummaryFailure { failing.fold("", listOf(user("evidence"))) }
        assertEquals(1, failing.requests.size)
        assertFalse(error.message.orEmpty().contains("raw-key-and-body"))
        assertEquals(error.message, failing.logs.single().errorMessage)
        assertEquals("", failing.logs.single().url)
        val cancelled = Fixture { _, _ -> throw CancellationException("cancelled") }
        try {
            cancelled.fold("", listOf(user("evidence")))
            error("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(1, cancelled.requests.size)
            assertTrue(cancelled.logs.isEmpty())
        }
    }

    private class Fixture(
        model: ModelPreset = preset,
        respond: suspend (LlmChatRequest, Int) -> LlmChatResult,
    ) {
        val requests = ArrayList<LlmChatRequest>()
        val logs = ArrayList<RequestLogEntry>()
        private val adapter = object : LlmAdapter {
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                requests += request
                return respond(request, requests.size)
            }
            override suspend fun fetchModels(preset: ModelPreset): List<String> = error("Unexpected model listing")
        }
        val writer = SummaryWriter(adapter, model, "summary-test") { logs += it }
        suspend fun fold(previous: String, archived: List<AgentMessage>, retained: List<AgentMessage> = emptyList(), pinnedIds: Set<String> = emptySet()) =
            writer.fold(previous, archived, retained, pinnedIds)
    }

    private companion object {
        val preset = ModelPreset(name = "summary-model", model = "summary-model")
        fun user(text: String, id: String = java.util.UUID.randomUUID().toString(), attachments: List<MessageAttachment> = emptyList()) =
            AgentMessage(id = id, role = MessageRole.USER, content = text, attachments = attachments)
        fun receipt(id: String, name: String, text: String) = AgentMessage(role = MessageRole.TOOL, content = text,
            toolCallId = id, toolName = name, toolStatus = ToolOutcomeStatus.SUCCEEDED)
        fun source(request: LlmChatRequest) = request.tools.first { it.name == "read_summary_source" }.description.substringAfter("\n\n")
        fun log(request: LlmChatRequest) = RequestLogEntry(provider = request.preset.provider, model = request.preset.model,
            url = "https://example.invalid/private", requestBodyPreview = "private", responsePreview = "private", statusCode = 200)
        fun submitted(request: LlmChatRequest, text: String) = LlmChatResult(
            text = "native prose is incidental", toolCalls = listOf(ToolCall("submit", "submit_summary", buildJsonObject {
                put("content", JsonPrimitive(text))
            }.toString())), usage = TokenUsage(promptTokens = 15, completionTokens = 2), requestLog = log(request),
        )
        suspend fun expectSummaryFailure(action: suspend () -> Unit): SummaryRequestException {
            try { action() } catch (e: SummaryRequestException) { return e }
            error("Expected SummaryRequestException")
        }
    }
}
