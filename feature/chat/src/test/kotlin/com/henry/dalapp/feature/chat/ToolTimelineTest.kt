package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyKind
import com.henry.dalapp.agent.ReplyLayout
import com.henry.dalapp.agent.ReplyPart
import com.henry.dalapp.agent.ThoughtBlock
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.WEB_FETCH_TOOL
import com.henry.dalapp.agent.WEB_READ_MORE_TOOL
import com.henry.dalapp.agent.WEB_SEARCH_TOOL
import com.henry.dalapp.env.ToolNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolTimelineTest {
    private val call = ToolCall("id", ToolNames.READ, """{"path":"notes/persona.md"}""", "external")
    private val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call), createdAt = 1000)
    private val result = AgentMessage(role = MessageRole.TOOL, toolCallId = "external",
        toolStatus = ToolOutcomeStatus.SUCCEEDED, createdAt = 1100)

    @Test fun fiveCallsAcrossFourBatchesKeepTheirOwnResultsAndOneReadingAnchor() {
        val file = MessageAttachment(name = "image", mimeType = "image/png", localPath = "x")
        val first = batch.copy(toolCalls = listOf(call, ToolCall("second", ToolNames.LS, "{}")))
        val last = batch.copy(id = "last", thoughts = listOf(ThoughtBlock(text = "thought")), createdAt = 4000)
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "answer")
        val history = listOf(first, result, result.copy(id = "r2", toolCallId = "second"),
            batch.copy(id = "b2", createdAt = 2000), result.copy(id = "r3", createdAt = 2100, attachments = listOf(file)),
            batch.copy(id = "b3", createdAt = 3000), result.copy(id = "r4", createdAt = 3150),
            last, result.copy(id = "r5", createdAt = 4200), answer)
        val timeline = ToolTimeline(history)
        assertEquals(listOf(first, answer), timeline.rows)
        assertEquals(first.id, timeline.anchor(last.id))
        val group = timeline.activity(first, false, null, null)!!
        assertEquals(4, group.rounds)
        assertTrue(group.steps.all { it.status == ToolOutcomeStatus.SUCCEEDED })
        assertEquals(3200L, group.elapsedMs)
        assertEquals(history.filter { it.role == MessageRole.TOOL }, group.steps.map { it.receipt })
        assertEquals(file, group.steps[2].receipt?.attachments?.single())
        assertEquals(last.thoughts, group.steps.last().batch.thoughts)
        assertEquals("persona.md", group.steps[0].target())
    }

    @Test fun visibleToolGroupReportsLatestPublicReceiptRatherThanTheGroupAnchor() {
        val read = batch.copy(toolCalls = listOf(call))
        val name = com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME
        val generated = batch.copy(id = "generate", toolCalls = listOf(ToolCall("draw", name, "{}"), ToolCall("hidden", name, "{}")))
        val image = MessageAttachment(kind = com.henry.dalapp.agent.AttachmentKind.IMAGE,
            name = "generated.png", mimeType = "image/png", localPath = "", sizeBytes = 123)
        val published = result.copy(id = "public-result", toolName = name, toolCallId = "draw", attachments = listOf(image))
        val hidden = published.copy(id = "hidden-result", toolCallId = "hidden", privateToTurn = true)
        val pending = published.copy(attachments = listOf(image.copy(awaitingReview = true)))
        val reviewing = listOf(generated, pending)
        val preview = ToolTimeline(reviewing)
        assertTrue(preview.activity(generated, false)!!.steps.first().receipt!!.attachments.isEmpty())
        assertNull(preview.formalTail(reviewing))
        val history = listOf(read, result, generated, published, hidden)
        val timeline = ToolTimeline(history)
        assertEquals(listOf(read), timeline.rows)
        assertEquals(FormalTail(read.id, published.id), timeline.formalTail(history))
        assertEquals(FormalTail(read.id, published.id), timeline.formalTail(history, emptySet()))
    }

    @Test fun toolProgressDoesNotReplaceTheLatestFormalMessageEvenWithVisibleProse() {
        val question = AgentMessage(role = MessageRole.USER, content = "Question")
        val history = listOf(question, batch.copy(content = "Checking"), result)
        val timeline = ToolTimeline(history)
        val tail = FormalTail(question.id, question.id)
        assertEquals(tail, timeline.formalTail(history))
        assertEquals(tail, timeline.formalTail(history, emptySet()))
    }

    @Test fun privateChatKeepsOnlyAppliedCheckpointsAndNeverPromotesPartialProse() {
        val partial = AgentMessage(role = MessageRole.ASSISTANT, content = "partial")
        val checkpoint = AgentMessage(role = MessageRole.CHECKPOINT,
            compaction = com.henry.dalapp.agent.CompactionRecord(15, 10, 0))
        val skipped = checkpoint.copy(id = "skip", compaction = checkpoint.compaction?.copy(skipped = true))
        val failed = checkpoint.copy(id = "failed", compaction = checkpoint.compaction?.copy(error = "failure"))
        val stop = AgentMessage(role = MessageRole.NOTICE)
        val issue = stop.copy(id = "error", isError = true, recovery = com.henry.dalapp.agent.ReplyRecovery(0, true))
        val timeline = ToolTimeline(listOf(checkpoint, skipped, failed, stop, partial, issue), privateChat = true)
        assertEquals(listOf(checkpoint, partial), timeline.rows)
        assertNull(timeline.completedReply(turnFinished = true))
    }

    @Test fun automaticDelegationEventsSeparateToolRoundsWithoutAddingChatRows() {
        val received = AgentMessage(role = MessageRole.NOTICE, id = com.henry.dalapp.agent.delegationResultId("task"))
        val resumed = received.copy(id = com.henry.dalapp.agent.delegationResumeId("group"))
        val next = batch.copy(id = "next")
        val warning = AgentMessage(role = MessageRole.NOTICE, isError = true)
        val timeline = ToolTimeline(listOf(batch, result, received, resumed, next, warning))
        assertEquals(listOf(batch, next, warning), timeline.rows)
        assertEquals(next.id, timeline.anchor(next.id))
    }

    @Test fun visibleContentAndUnpairedReceiptsAreNeverAbsorbed() {
        for (boundary in listOf(AgentMessage(role = MessageRole.USER), AgentMessage(role = MessageRole.NOTICE),
            AgentMessage(role = MessageRole.CHECKPOINT), batch.copy(id = "text", content = "explanation"),
            batch.copy(id = "translated", translation = "translation"), result.copy(id = "orphan", toolCallId = "other"))) {
            val next = batch.copy(id = "next")
            val timeline = ToolTimeline(listOf(batch, result, boundary, next))
            assertEquals(listOf(batch, boundary, next), timeline.rows)
            assertEquals(next.id, timeline.anchor(next.id))
        }
    }

    @Test fun reusedIdCannotMoveAnApprovalOntoAPreviousStep() {
        val next = batch.copy(id = "next", toolCalls = listOf(call, call.copy(id = "later", providerId = "later")))
        val timeline = ToolTimeline(listOf(batch, result.copy(toolStatus = ToolOutcomeStatus.SKIPPED), next))
        val running = ActiveToolCalls(next.id, setOf(call.wireId()))
        assertEquals(batch.id, timeline.liveRowId)
        val approval = timeline.activity(batch, true, running, call.wireId())!!
        assertEquals(listOf(ToolOutcomeStatus.SKIPPED, ToolOutcomeStatus.AWAITING_APPROVAL, ToolOutcomeStatus.PENDING),
            approval.steps.map { it.status })
        assertEquals(2, approval.rounds)
        assertEquals(next, approval.steps[1].batch)
        assertEquals(ToolOutcomeStatus.RUNNING, timeline.activity(batch, generating = true, running = running)!!.steps[1].status)
        val restored = timeline.activity(batch, generating = false, running = running)!!
        assertEquals(approval.rounds, restored.rounds)
        assertNull(restored.elapsedMs)
        assertEquals(3, restored.steps.size)
        assertEquals(ToolOutcomeStatus.UNCONFIRMED, restored.steps.last().status)
    }

    @Test fun retryCountsBothRoundsAndPreservesEachResult() {
        val timeline = ToolTimeline(listOf(batch, result.copy(toolStatus = ToolOutcomeStatus.FAILED),
            batch.copy(id = "later"), result.copy(id = "ok")))
        val group = timeline.activity(batch, false, null, null)!!
        assertEquals(2, group.rounds)
        assertEquals(listOf(ToolOutcomeStatus.FAILED, ToolOutcomeStatus.SUCCEEDED), group.steps.map { it.status })
    }

    @Test fun aReceiptWithoutACallDoesNotInventARound() {
        val receipt = ToolTimeline(listOf(result)).activity(result, false, null, null)!!
        assertEquals(0, receipt.rounds)
        assertEquals(result, receipt.steps.single().receipt)
    }

    @Test fun parallelCallsCountAsOneRoundRegardlessOfOutcome() {
        val parallel = batch.copy(toolCalls = listOf(call, ToolCall("second", ToolNames.LS, "{}")))
        for (status in ToolOutcomeStatus.entries) {
            val timeline = ToolTimeline(listOf(parallel, result.copy(toolStatus = status),
                result.copy(id = "second-receipt", toolCallId = "second")))
            val group = timeline.activity(parallel, false, null, null)!!
            assertEquals(1, group.rounds)
            assertEquals(2, group.steps.size)
        }
    }

    @Test fun liveParallelCallsUseTheirBatchAndNeverRemainRunningInStoppedHistory() {
        val second = ToolCall("second", ToolNames.LS, "{}")
        val third = ToolCall("third", ToolNames.READ, "{}")
        val current = batch.copy(id = "current", toolCalls = listOf(call, second, third))
        val activity = ActiveToolCalls(current.id, setOf(call.wireId(), second.wireId()))
        val timeline = ToolTimeline(listOf(batch, current))
        fun statuses(running: ActiveToolCalls?, live: Boolean = true) =
            timeline.activity(batch, generating = live, running = running)!!.steps.map { it.status }

        assertEquals(listOf(ToolOutcomeStatus.UNCONFIRMED, ToolOutcomeStatus.RUNNING,
            ToolOutcomeStatus.RUNNING, ToolOutcomeStatus.PENDING), statuses(activity))
        assertEquals(listOf(ToolOutcomeStatus.UNCONFIRMED, ToolOutcomeStatus.PENDING,
            ToolOutcomeStatus.RUNNING, ToolOutcomeStatus.PENDING), statuses(activity.without(call.wireId())))
        assertEquals(statuses(null), statuses(activity.copy(batchId = batch.id)))
        assertEquals(List(4) { ToolOutcomeStatus.UNCONFIRMED }, statuses(activity, live = false))

        val withReceipt = ToolTimeline(listOf(batch, current, result))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, withReceipt.activity(batch, true, activity)!!.steps[1].status)
        val storedRunning = ToolTimeline(listOf(current, result.copy(toolStatus = ToolOutcomeStatus.RUNNING)))
        assertEquals(ToolOutcomeStatus.UNCONFIRMED,
            storedRunning.activity(current, generating = false, running = activity)!!.steps.first().status)
    }

    @Test fun elapsedEndsAtTheLastCompletionNotTheLastRequestedCall() {
        val parallel = batch.copy(toolCalls = listOf(call, ToolCall("second", ToolNames.LS, "{}")))
        val slow = result.copy(createdAt = 4_000)
        val fast = result.copy(id = "fast", toolCallId = "second", createdAt = 1_100)
        val completed = ToolTimeline(listOf(parallel, slow, fast)).activity(parallel, generating = false)!!
        assertEquals(listOf(slow, fast), completed.steps.map { it.receipt })
        assertEquals(3_000L, completed.elapsedMs)
        assertNull(ToolTimeline(listOf(parallel, fast)).activity(parallel, generating = false)!!.elapsedMs)
    }

    @Test fun mixedWebFetchCountsActualResultsWithoutChangingTheStoredOutcome() {
        val webCall = call.copy(name = WEB_FETCH_TOOL,
            argumentsJson = """{"urls":["https://a.invalid","https://b.invalid","https://a.invalid","https://c.invalid"]}""")
        val webBatch = batch.copy(toolCalls = listOf(webCall))
        val mixed = result.copy(toolName = WEB_FETCH_TOOL, content = """
            {"ok":true,"results":[{"url":"https://a.invalid","content":"page with \"failures\" in its text"}],
            "failures":[{"url":"https://b.invalid","error":"HTTP 404"},{"url":"https://c.invalid","error":"HTTP 503"}]}
        """.trimIndent())
        val step = ToolTimeline(listOf(webBatch, mixed)).activity(webBatch, false, null, null)!!.steps.single()
        assertEquals(PartialWebFetch(succeeded = 1, failed = 2), step.partialWebFetch())
        assertEquals(ToolOutcomeStatus.SUCCEEDED, step.status)
        assertEquals(mixed, step.receipt)
    }

    @Test fun onlySuccessfulWebFetchWithBothResultAndFailureRecordsIsPartial() {
        val mixed = """{"ok":true,"results":[{}],"failures":[{}]}"""
        val ordinaryReceipts = listOf(
            """{"ok":true,"results":[{"content":"mentions \"failures\""}]}""",
            """{"ok":true,"results":[{}],"failures":[]}""",
            """{"ok":true,"url":"https://a.invalid","content":"old receipt"}""",
            """{"ok":true,"results":[{}],"failures":[null]}""",
            """{"ok":true,"results":[],"failures":[{}]}""",
            """{"ok":true,"results":[{}],"failures":"broken"}""",
            """{"ok":true,"failures":[""",
        )
        fun projected(name: String, content: String, status: ToolOutcomeStatus): ToolStep {
            val parent = batch.copy(toolCalls = listOf(call.copy(name = name)))
            val receipt = result.copy(toolName = name, content = content, toolStatus = status)
            return ToolTimeline(listOf(parent, receipt)).activity(parent, false, null, null)!!.steps.single()
        }
        for (content in ordinaryReceipts) {
            val step = projected(WEB_FETCH_TOOL, content, ToolOutcomeStatus.SUCCEEDED)
            assertNull(step.partialWebFetch())
            assertEquals(ToolOutcomeStatus.SUCCEEDED, step.status)
        }
        val failed = projected(WEB_FETCH_TOOL, """{"ok":false,"results":[],"failures":[{}]}""", ToolOutcomeStatus.FAILED)
        assertNull(failed.partialWebFetch())
        assertEquals(ToolOutcomeStatus.FAILED, failed.status)
        for (name in listOf(WEB_READ_MORE_TOOL, WEB_SEARCH_TOOL, ToolNames.READ)) {
            assertNull(projected(name, mixed, ToolOutcomeStatus.SUCCEEDED).partialWebFetch())
        }
    }

    @Test fun consecutiveToolsKeepOneReadingRowFromEmptyStreamThroughReceipt() {
        var history = listOf(batch, result)
        for (round in 2..10) {
            val base = ToolTimeline(history)
            val empty = AgentMessage(id = "batch-$round", role = MessageRole.ASSISTANT, isStreaming = true)
            val thought = empty.copy(thoughts = listOf(ThoughtBlock(text = "thinking")))
            val request = thought.copy(toolCalls = listOf(call))
            val waiting = base.withDraft(empty)
            val thinking = base.withDraft(thought)
            val calling = base.withDraft(request)
            history = history + request.copy(isStreaming = false) + result.copy(id = "receipt-$round")
            val received = ToolTimeline(history)

            for (stage in listOf(waiting, thinking, calling, received)) assertEquals(listOf(batch), stage.rows)
            assertEquals(thought, thinking.pendingThought(batch.id))
            assertEquals(round - 1, thinking.activity(batch, generating = true)?.rounds)
            assertNull(calling.pendingThought(batch.id))
            assertEquals(round, calling.activity(batch, generating = true)?.rounds)
            assertEquals(batch.id, received.anchor(request.id))
            assertEquals(round, received.activity(batch, generating = true)?.rounds)
        }
    }

    @Test fun emptyDraftKeepsItsRunBoundaryButOnlyVisibleContentOrANoticeGetsARow() {
        val empty = AgentMessage(role = MessageRole.ASSISTANT, content = " \n", isStreaming = true)
        val previous = ToolTimeline(listOf(batch))
        val waiting = previous.withDraft(empty)
        assertEquals(ToolOutcomeStatus.UNCONFIRMED,
            waiting.activity(batch, generating = true, waitingId = call.wireId())?.steps?.single()?.status)
        assertEquals(listOf(batch, empty), previous.withDraft(empty, isolated = true).rows)

        val thinking = empty.copy(thoughts = listOf(ThoughtBlock(text = "thinking")))
        val question = AgentMessage(role = MessageRole.USER, content = "question")
        val start = ToolTimeline(listOf(question))
        assertEquals(listOf(question), start.withDraft(empty).rows)
        assertEquals(listOf(question, thinking), start.withDraft(thinking).rows)

        val tools = ToolTimeline(listOf(batch, result))
        val image = MessageAttachment(name = "image", mimeType = "image/png", localPath = "x")
        for (reply in listOf(thinking.copy(content = "answer"), thinking.copy(attachments = listOf(image)),
            empty.copy(expression = ReplyLayout(listOf(ReplyPart(ReplyKind.IMAGE)))))) {
            val timeline = tools.withDraft(reply)
            assertEquals(listOf(batch, reply), timeline.rows)
            assertNull(timeline.pendingThought(batch.id))
        }
    }

    @Test fun draftUpdatesMatchFullProjectionWithoutMutatingOlderSnapshots() {
        val history = listOf(batch, result)
        val committed = ToolTimeline(history)
        val draft = batch.copy(id = "new", isStreaming = true)
        val text = draft.copy(content = "reply", toolCalls = emptyList())
        val partial = draft.copy(toolCalls = listOf(call.copy(argumentsJson = "{")))
        val handoff = draft.copy(toolCalls = listOf(call.copy(name = DELEGATE_TASK_TOOL)))
        val first = committed.withDraft(text)
        for (message in listOf(text, partial, draft, handoff, draft.copy(content = "note"), draft.copy(isStreaming = false))) {
            val incremental = committed.withDraft(message)
            val rebuilt = ToolTimeline(history + message)
            assertEquals(rebuilt.rows, incremental.rows)
            assertEquals(incremental.rows, rebuilt.rows)
            assertEquals(rebuilt.rows.hashCode(), incremental.rows.hashCode())
            assertEquals(rebuilt.anchor(message.id), incremental.anchor(message.id))
            for (row in rebuilt.rows) {
                val running = ActiveToolCalls(message.id, setOf(call.wireId()))
                val expected = rebuilt.activity(row, true, running, call.wireId())
                val actual = incremental.activity(row, true, running, call.wireId())
                assertEquals(expected?.rounds, actual?.rounds)
                assertEquals(expected?.steps, actual?.steps)
            }
        }
        assertEquals(listOf(batch), committed.rows)
        assertEquals(listOf(batch, text), first.rows)
        assertEquals(first.rows, committed.withDraft(text.copy()).rows)
        assertFalse(first.rows == committed.withDraft(text.copy(content = "updated")).rows)
        assertEquals(1, committed.activity(batch, false, null, null)?.rounds)
    }

    @Test fun provisionalArgumentsAndSensitiveCommandTextStayOutOfTargets() {
        for (arg in listOf(call.copy(argumentsJson = "{\"path\":"), call.copy(name = ToolNames.SHELL))) {
            val draft = batch.copy(toolCalls = listOf(arg), isStreaming = true)
            val step = ToolTimeline(listOf(draft)).activity(draft, true, null, null)!!.steps.single()
            assertEquals(ToolOutcomeStatus.PENDING, step.status)
            assertNull(step.target())
        }
    }
}
