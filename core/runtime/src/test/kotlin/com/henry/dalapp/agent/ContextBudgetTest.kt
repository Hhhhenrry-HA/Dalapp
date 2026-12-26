package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class ContextBudgetTest {
    private val main = ModelPreset(name = "main", model = "chat", contextLength = 4000, maxOutputTokens = 400)
    private val auxiliary = ModelPreset(name = "summary", model = "aux", supportsTools = false)
    private val previous = listOf(user("prior"), answer("文".repeat(12000)))
    private fun user(text: String) = AgentMessage(role = MessageRole.USER, content = text)
    private fun answer(text: String) = AgentMessage(role = MessageRole.ASSISTANT, content = text)
    private fun request(history: List<AgentMessage>) = LlmChatRequest(main, "system", history)
    private class Model(val respond: suspend (LlmChatRequest) -> String) : LlmAdapter {
        val requests = mutableListOf<LlmChatRequest>()
        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
            requests += request
            return LlmChatResult(respond(request), usage = TokenUsage(20, 4), requestLog =
                RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = ""))
        }
        override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
    }

    @Test fun replyReserveAlwaysWinsAndAutoCanBeDisabled() {
        val full = main.copy(contextLength = 256_000)
        assertEquals(228_000, ContextBudget.trigger(full, ContextBudget.DEFAULT_THRESHOLD))
        assertEquals(114_000, ContextBudget.trigger(full.copy(contextLength = 128_000), -1))
        assertEquals(3200, ContextBudget.trigger(main, 80))
        assertEquals(3000, ContextBudget.trigger(main.copy(maxOutputTokens = 1000), 90))
        assertEquals(0, ContextBudget.inputLimit(main.copy(maxOutputTokens = 6000)))
        assertEquals(Int.MAX_VALUE, ContextBudget.trigger(main, ContextBudget.OFF))
        val manual = main.copy(provider = ProviderType.ANTHROPIC, model = "claude-sonnet-4-5",
            maxOutputTokens = 1024, reasoningLevel = ReasoningLevel.HIGH)
        assertEquals(4000 - 2048, ContextBudget.inputLimit(manual))
        assertEquals(ReasoningLevel.OFF, manual.summaryReasoning())
        assertEquals(4000 - 1024, ContextBudget.inputLimit(manual.copy(reasoningLevel = manual.summaryReasoning())))
        assertEquals(ReasoningLevel.HIGH, manual.copy(model = "claude-opus-4-7").summaryReasoning())
    }

    @Test fun pendingQuestionIsPricedButNeverIncludedInAuxiliaryTraffic() = runTest {
        val adapter = Model { "small" }
        val run = ContextCompactor(adapter).newRun(80, auxiliary, {}, {})
        val question = user("not-yet-sent")
        val history = previous + listOf(user("recent"), answer("reply"))
        val marker = checkNotNull(run.prepare(request(history), pending = question))
        val saved = history + marker + question
        assertTrue(adapter.requests.isNotEmpty())
        assertTrue(adapter.requests.all { it.preset == auxiliary && !it.toString().contains(question.content) })
        assertEquals(listOf(marker) + history.takeLast(2) + question, HistoryProjector.activeSlice(saved))
        assertEquals(ContextTokens.estimate(request(saved)), marker.compaction?.after)
        assertEquals(adapter.requests.size * 24, marker.usage?.totalTokens)
        assertNull(run.prepare(request(saved)))
        val attempt = runCatching { run.prepare(request(emptyList()), pending = user("文".repeat(40000))) }
        assertTrue(attempt.exceptionOrNull() is CompactionFailure)
    }

    @Test fun deliveryPreludeIsFixedInputButNeverSummaryMaterial() = runTest {
        val model = Model { "small" }
        val run = ContextCompactor(model).newRun(80, auxiliary, {}, {})
        val question = user("unsent-question")
        val prelude = DeliverResponseProtocol.buildPreludeMessages(callPrefix = "test1234")
        val pending = listOf(question) + prelude
        val history = previous + listOf(user("recent"), answer("reply"))
        val marker = checkNotNull(run.prepare(request(history), pending = question, pendingTail = prelude))
        assertEquals(ContextTokens.estimate(request(history + pending)), marker.compaction?.before)
        assertEquals(ContextTokens.estimate(request(history + marker + pending)), marker.compaction?.after)
        assertEquals(listOf(marker) + history.takeLast(2) + pending, HistoryProjector.activeSlice(history + marker + pending))
        assertTrue(model.requests.isNotEmpty())
        assertTrue(model.requests.all { summary ->
            summary.messages.none { question.content in it.content || "test1234" in it.content ||
                DeliverResponseProtocol.DELIVERY_CHECKLIST in it.content || DeliverResponseProtocol.READ_RESULT in it.content }
        })
    }

    @Test fun laterCutsKeepOrArchiveBothPreludePairsTogether() = runTest {
        val prelude = DeliverResponseProtocol.buildPreludeMessages(callPrefix = "prior123")
        val tail = listOf(answer("文".repeat(350)), user("next"))
        val history = previous + user("earlier") + prelude + tail
        val wide = main.copy(contextLength = 16_000)
        val range = CompactionRange(history, wide)
        val price = ContextTokens.replayCosts(prelude + tail, wide, hasTools = true).dropLast(1).sum()
        assertEquals(prelude + tail, history.drop(range.select(price, false).end))
        assertEquals(tail, history.drop(range.select(price - 1, false).end))

        // In the small window only the second pair would fit beside the answer. A later cut
        // must not feed an orphaned approval to the next handoff either.
        val model = Model { "summary" }
        val run = ContextCompactor(model).newRun(80, auxiliary, {}, {})
        val first = checkNotNull(run.prepare(request(history)))
        assertEquals(listOf(first) + tail, HistoryProjector.activeSlice(history + first))
        val next = history + first + answer("文".repeat(12000)) + user("last")
        val second = checkNotNull(run.prepare(request(next)))
        assertTrue(second.compaction?.applied == true)
        val names = prelude.mapNotNull { it.toolName }
        assertTrue(model.requests.isNotEmpty())
        assertTrue(model.requests.all { req -> names.none { it in req.messages.single().content } })
    }

    @Test fun groupCompressionPricesOneReviewWithoutArchivingItOrInventingAQuestion() = runTest {
        val member = GroupMember("a", "A", "phone")
        val roster = GroupEvent(profile = GroupProfile("Team", listOf(member)))
        val trigger = GroupEvent(text = "Next", mentions = listOf(member.id))
        val thread = GroupThread("group", listOf(roster, GroupEvent(text = "文".repeat(12000)), trigger))
        val config = DeliverResponseConfig(true, "Check units.")
        val idle = GroupTurn.idle(thread, member.id, remote = false, delivery = config)
        val active = GroupTurn(GroupInput(thread, member.id, trigger.id), delivery = config)
        for (turn in listOf(idle, active)) {
            val adapter = Model { "summary" }
            val compression = ContextCompactor(adapter).newRun(80, auxiliary, {}, {})
            val history = turn.history(emptyList())
            val review = turn.prelude(main)
            val messages = if (turn == idle) history else history + review
            val marker = checkNotNull(turn.prepare(request(messages), compression) { })
            val cost = checkNotNull(marker.compaction)
            assertTrue(cost.applied)
            assertEquals(ContextTokens.estimate(request(history + review)), cost.before)
            assertEquals(ContextTokens.estimate(request(history + marker + review)), cost.after)
            val visible = HistoryProjector.activeSlice(messages + marker)
            assertEquals(if (turn == idle) emptyList() else review, visible.filter { it in review })
            assertEquals(history.last(), visible.last { it.startsModelTurn })
            assertTrue(adapter.requests.all { req -> req.messages.none { DeliverResponseProtocol.READ_RESULT in it.content } })
        }
    }

    @Test fun aQuestionThatFitsAloneCanOverflowWithItsDeliveryPrelude() = runTest {
        val model = Model { error("No history to summarize") }
        val question = user("文".repeat(2000))
        val prelude = DeliverResponseProtocol.buildPreludeMessages()
        val total = ContextTokens.estimate(request(listOf(question) + prelude))
        val input = request(emptyList()).copy(preset = main.copy(contextLength = total + main.maxOutputTokens - 1))
        for (percent in listOf(80, ContextBudget.OFF)) {
            val run = ContextCompactor(model).newRun(percent, auxiliary, {}, {})
            assertNull(run.prepare(input, pending = question))
            val failure = runCatching { run.prepare(input, pending = question, pendingTail = prelude) }.exceptionOrNull()
            assertTrue(failure is CompactionFailure)
            assertTrue(model.requests.isEmpty())
        }
    }

    @Test fun manualCutKeepsTheLastTurnAndRewindNeverContainsItsAnswer() = runTest {
        val model = Model { if (it.messages.single().content.contains("new-answer")) "with-new-answer" else "prior-only" }
        val run = ContextCompactor(model).newRun(ContextBudget.OFF, auxiliary, {}, {})
        val lastTurn = listOf(user("new-question"), answer("new-answer"))
        val history = previous + lastTurn
        assertTrue(runCatching { run.prepare(request(history)) }.exceptionOrNull() is CompactionFailure)
        assertTrue(model.requests.isEmpty())
        val marker = checkNotNull(run.prepare(request(history), manual = true))
        assertEquals("prior-only", marker.compaction?.turnStart?.content)
        assertEquals("with-new-answer", marker.content)
        assertEquals(listOf(marker) + lastTurn, HistoryProjector.activeSlice(history + marker))
        assertNull(run.prepare(request(history + marker), manual = true))
    }

    @Test fun toolContinuationChecksTheWholeBatchBeforeRequestAndPinsTheQuestion() = runTest {
        val question = user("keep-question")
        val model = Model { "archived work" }
        val run = ContextCompactor(model).newRun(80, auxiliary, {}, {})
        val tool = object : AgentTool {
            override val definition = ToolDefinition("lookup", "lookup", JsonObject(emptyMap()))
            override suspend fun execute(arguments: JsonObject) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "文".repeat(10000))
        }
        val outgoing = mutableListOf<List<AgentMessage>>()
        val chat = object : LlmAdapter {
            override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                outgoing += HistoryProjector.projectForModel(request.messages)
                val calls = if (outgoing.size == 1) listOf(ToolCall("a", "lookup", "{}"), ToolCall("b", "lookup", "{}")) else emptyList()
                return LlmChatResult("ok", toolCalls = calls, requestLog = RequestLogEntry(provider = main.provider, model = main.model, url = ""))
            }
        }
        AgentRunner(chat).run(main, "", listOf(question), ToolRegistry(listOf(tool)), ApprovalMode.AUTO,
            object : ApprovalRequester { override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = true },
            beforeRequest = { run.prepare(it) })
        assertEquals(2, outgoing.size)
        assertEquals(listOf(question), outgoing.first())
        assertEquals(2, outgoing.last().size)
        assertEquals(question, outgoing.last().last())
        assertTrue(outgoing.last().first().content.contains("archived work"))
        assertTrue(model.requests.any { it.messages.single().content.contains("文") })
    }

    @Test fun archivedGoalKeepsItsCriteriaButNotFailedUpdatesOrTransientHints() = runTest {
        val run = ContextCompactor(Model { "archived work" }).newRun(80, auxiliary, {}, {})
        val goal = TaskPlan("Verify the quote", listOf(PlanStep("Read the quote", "completed")),
            listOf(PlanCriterion("Price includes tax", false)))
        val valid = AgentJson.encodeToString(goal)
        val calls = listOf(ToolCall("plan", TASK_PLAN_TOOL_NAME, valid),
            ToolCall("rejected", TASK_PLAN_TOOL_NAME, "{}"), ToolCall("large", "lookup", "{}"))
        val history = listOf(user("Check my quote"), answer("").copy(toolCalls = calls),
            AgentMessage(role = MessageRole.TOOL, toolName = TASK_PLAN_TOOL_NAME, toolCallId = "plan",
                toolStatus = ToolOutcomeStatus.SUCCEEDED, content = valid.dropLast(1) + ""","reminder":"transient"}"""),
            AgentMessage(role = MessageRole.TOOL, toolName = TASK_PLAN_TOOL_NAME, toolCallId = "rejected",
                toolStatus = ToolOutcomeStatus.FAILED, content = "{}"),
            AgentMessage(role = MessageRole.TOOL, toolName = "lookup", toolCallId = "large",
                toolStatus = ToolOutcomeStatus.SUCCEEDED, content = "文".repeat(10_000)))
        val marker = checkNotNull(run.prepare(request(history)))
        val saved = checkNotNull(marker.compaction?.plan)
        assertEquals(AgentJson.parseToJsonElement(valid), AgentJson.parseToJsonElement(saved))
    }

    @Test fun autoCompactionDoesNotArchiveAnUnseenImageEvidenceBatch() = runTest {
        for (tool in listOf(READ_IMAGE_TOOL_NAME, BROWSER_CAPTURE_TOOL_NAME, READ_OFFICE_TOOL_NAME)) {
            val model = Model { "earlier work" }
            val run = ContextCompactor(model).newRun(80, auxiliary, {}, {})
            val question = user("look at the image")
            val calls = listOf(ToolCall("old-photo", tool, "{}"), ToolCall("new-photo", tool, "{}"), ToolCall("files", "list_dir", "{}"))
            val image = MessageAttachment(name = "snap.png", mimeType = "image/png", localPath = "/private/snap.png",
                kind = AttachmentKind.IMAGE, sizeBytes = 11L * 1024 * 1024, contentSource = { error("Budgeting does not load bytes") })
            val batch = listOf(answer("").copy(toolCalls = calls)) + calls.map { call ->
                AgentMessage(role = MessageRole.TOOL, toolCallId = call.id, toolName = call.name, content = "{}",
                    toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = if (call.name == tool) listOf(image) else emptyList())
            }
            val smallWindow = main.copy(contextLength = 2600)
            val current = LlmChatRequest(smallWindow, "system", listOf(question) + batch)
            requireContextFits(current)
            assertNull(run.prepare(current))
            assertTrue(model.requests.isEmpty())

            val history = previous + current.messages
            val full = current.copy(messages = history)
            val marker = checkNotNull(run.prepare(full))
            assertTrue(marker.compaction?.applied == true)
            val compacted = full.copy(messages = history + marker)
            assertEquals(ContextTokens.estimate(compacted), marker.compaction?.after)
            requireContextFits(compacted)
            assertEquals(batch, HistoryProjector.projectForModel(compacted.messages).takeLast(batch.size))
            assertTrue(model.requests.none { summary -> summary.messages.any { it.attachments.isNotEmpty() } })
        }
    }

    @Test fun aFittingRequestIsNotRejectedWhenCompactionWouldAdmitMoreImages() = runTest {
        val image = MessageAttachment(name = "input.png", mimeType = "image/png", localPath = "/private/input.png",
            kind = AttachmentKind.IMAGE, sizeBytes = MessageAttachment.MAX_BYTES)
        val inputs = listOf(user("earlier").copy(attachments = listOf(image)), answer("文".repeat(700)), user("inspect"))
        val call = ToolCall("photo", BROWSER_CAPTURE_TOOL_NAME, "{}")
        val captured = image.copy(name = "frame.png", sizeBytes = 1024L * 1024)
        val batch = listOf(answer("").copy(toolCalls = listOf(call)), AgentMessage(role = MessageRole.TOOL,
            toolCallId = call.id, toolStatus = ToolOutcomeStatus.SUCCEEDED, content = "{}", attachments = listOf(captured, captured)))
        val original = request(inputs + batch)
        val cost = ContextTokens.estimate(original)
        val constrained = original.copy(preset = main.copy(contextLength = cost + main.maxOutputTokens))
        assertTrue(cost > ContextBudget.trigger(constrained.preset, 70))
        assertTrue(ContextTokens.estimate(constrained.copy(messages = inputs.takeLast(1) + batch)) > cost)
        val model = Model { error("The fitting original request does not need a summary") }
        assertNull(ContextCompactor(model).newRun(70, auxiliary, {}, {}).prepare(constrained))
        assertTrue(model.requests.isEmpty())
    }

    @Test fun unhelpfulSummaryHasNoEffectAndSameRunDoesNotBuyItTwice() = runTest {
        val model = Model { "文".repeat(15000) }
        val run = ContextCompactor(model).newRun(70, auxiliary, {}, {})
        val question = user("current")
        val input = request(previous + question)
        val measured = ContextTokens.estimate(input)
        val sized = input.copy(preset = main.copy(contextLength = measured + 800))
        val skipped = checkNotNull(run.prepare(sized))
        assertTrue(skipped.compaction?.skipped == true)
        assertEquals(input.messages, HistoryProjector.activeSlice(input.messages + skipped))
        val attempts = model.requests.size
        assertNull(run.prepare(sized.copy(messages = sized.messages + skipped)))
        assertEquals(attempts, model.requests.size)
    }

    @Test fun missingModelAndCancellationNeverCommitAnArchive() = runTest {
        val adapter = Model { throw CancellationException() }
        val compactor = ContextCompactor(adapter)
        val history = previous + user("last")
        val missing = compactor.newRun(80, null, {}, {})
        val error = runCatching { missing.prepare(request(history)) }.exceptionOrNull() as CompactionFailure
        assertTrue(adapter.requests.isEmpty())
        assertEquals(history, HistoryProjector.activeSlice(history + checkNotNull(error.marker)))
        val phases = mutableListOf<Boolean>()
        val cancelled = compactor.newRun(80, auxiliary, {}, { phases += it })
        assertTrue(runCatching { cancelled.prepare(request(history)) }.exceptionOrNull() is CancellationException)
        assertEquals(listOf(true, false), phases)
    }
}
