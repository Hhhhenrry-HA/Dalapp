package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ActiveToolCalls
import com.henry.dalapp.host.ToolTimeline
import com.henry.dalapp.host.ToolStep
import com.henry.dalapp.host.ToolActivity
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyRecovery
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostHistoryReply
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostToolActivity
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.HostedChatPages
import com.henry.dalapp.host.HostedMessage
import org.junit.Assert.*
import org.junit.Test

class HostedChatPagesTest {
    private val request = HostRequest("chat", assistantId = "assistant")
    private val assistant = HostAssistant(request.assistantId, "Assistant", "model")
    private fun message(sequence: Long) = AgentMessage("m$sequence", MessageRole.ASSISTANT)
    private fun page(first: Long, last: Long, later: Boolean = false, token: String = "token") = HostReply(
        true, assistants = listOf(assistant), messages = (first..last).map { message(it) },
        firstSequence = first, lastSequence = last, hasEarlier = first > 1, hasLater = later, changeToken = token,
    )
    private fun latest(reply: HostReply) = HostedChatPages().acceptTail(reply, assistant.id, latest = true)
    private fun HostedChatPages.ids() = history.map { it.row.id }

    @Test fun emptyChatSubscribesFromZeroWithoutCountingItsDraft() {
        val draft = message(1).copy(isStreaming = true)
        val empty = latest(HostReply(true, assistants = listOf(assistant), changeToken = "empty", draft = draft))
        assertTrue(empty.history.isEmpty())
        assertEquals(draft, empty.head?.draft?.row)
        assertEquals(request.copy(after = 0, changeToken = "empty", waitMillis = HostWire.MAX_WAIT_MILLIS),
            empty.tailRequest(request, latest = false, subscribe = true))
    }

    @Test fun reconnectContinuesTheConfirmedPrefixWithoutApplyingIntermediateActionState() {
        val original = latest(page(3, 4, token = "original").copy(draft = message(6)))
        val waiting = assistant.copy(active = HostRun("run", "APPROVAL", approvalId = "approval"))
        val partial = original.acceptTail(
            page(5, 6, later = true, token = "ignore").copy(assistants = listOf(waiting), draft = message(8)),
            assistant.id, latest = false,
        )
        assertEquals(listOf("m3", "m4", "m5", "m6"), partial.ids())
        assertEquals(original.head, partial.head)
        assertEquals(request.copy(after = 6), partial.tailRequest(request, latest = false, subscribe = false))
        val caughtUp = partial.acceptTail(
            page(7, 7, token = "final").copy(assistants = listOf(waiting), draft = message(8)), assistant.id, latest = false,
        )
        assertFalse(caughtUp.hasLater)
        assertEquals(7L, caughtUp.last)
        assertEquals(waiting, caughtUp.head?.assistant)
        assertEquals("m8", caughtUp.head?.draft?.row?.id)
        assertEquals("final", caughtUp.tailRequest(request, latest = false, subscribe = true).changeToken)
    }

    @Test fun hostedRunningToolsRequireAFreshSnapshotForTheSameRun() {
        val run = HostRun("run", "RUNNING")
        val owner = assistant.copy(active = run)
        val activity = HostToolActivity(run.id, "m3", setOf("first", "second"))
        val reply = page(3, 3).copy(assistants = listOf(owner), toolActivity = activity)
        val running = latest(reply)
        assertEquals(ActiveToolCalls("m3", setOf("first", "second")), running.runningTools(run, verified = true))
        assertNull(running.runningTools(run, verified = false))
        assertNull(running.runningTools(run.copy(id = "new-run"), verified = true))
        assertNull(running.runningTools(run.copy(status = "STOPPED"), verified = true))
        assertNull(latest(reply.copy(toolActivity = null)).runningTools(run, verified = true))
        assertNull(latest(reply.copy(toolActivity = activity.copy(runId = "old-run"))).runningTools(run, verified = true))

        val catchingUp = running.acceptTail(page(4, 4, later = true).copy(assistants = listOf(owner)), assistant.id, latest = false)
        assertNull(catchingUp.runningTools(run, verified = true))
        val stopped = catchingUp.acceptTail(page(5, 5), assistant.id, latest = false)
        assertNull(stopped.runningTools(run, verified = true))
    }

    @Test fun failedRegenerationBelongsOnlyToTheRetainedVersionAndExactRun() {
        val pages = latest(page(1, 3).copy(history = HostHistoryReply("epoch", tail = "m3")))
        val retry = request.copy(action = com.henry.dalapp.host.HostHistoryActions.REGENERATE, runId = "r1",
            history = com.henry.dalapp.host.HostHistoryRequest(epoch = "epoch", expectedTail = "m3"))
        val failed = HostRun("r1", "FAILED")
        assertTrue(pages.retainsFailedRegeneration(retry, failed))
        assertFalse(pages.retainsFailedRegeneration(retry, failed.copy(status = "STOPPED")))
        assertTrue(pages.retainsFailedRegeneration(retry.copy(action = com.henry.dalapp.host.HostHistoryActions.RESUBMIT), failed))
        val resume = retry.copy(action = com.henry.dalapp.host.HostHistoryActions.CONTINUE)
        assertFalse(pages.retainsFailedRegeneration(resume, failed))
        assertTrue(pages.retainsFailedRegeneration(resume.copy(history = checkNotNull(resume.history).copy(versionId = "v")), failed))
        assertFalse(pages.retainsFailedRegeneration(retry, failed.copy(status = "SUCCEEDED")))
        assertFalse(pages.retainsFailedRegeneration(retry, failed.copy(id = "r2")))
        assertFalse(pages.retainsFailedRegeneration(retry.copy(action = "send"), failed))
        val nextRun = assistant.copy(active = HostRun("r2", "RUNNING"))
        assertFalse(pages.copy(head = pages.head?.copy(assistant = nextRun)).retainsFailedRegeneration(retry, failed))
        assertFalse(pages.copy(epoch = "replacement").retainsFailedRegeneration(retry, failed))
        assertFalse(pages.copy(tail = "m4").retainsFailedRegeneration(retry, failed))
    }

    @Test fun anInterruptedReplacementOwnsFeedbackOnlyAtTheVerifiedTail() {
        val warning = AgentMessage(role = MessageRole.NOTICE, requiresReview = true)
        val metadata = HostHistoryReply("epoch", tail = "m3", candidateNotice = warning, hasToolActivity = true)
        val retained = latest(page(2, 3).copy(history = metadata))
        assertEquals(warning, retained.latestFeedback)
        assertTrue(retained.hasToolActivity)
        assertNull(retained.copy(hasLater = true).latestFeedback)
        assertNull(retained.copy(tail = "m4").latestFeedback)
        val running = assistant.copy(active = HostRun("run", "RUNNING"))
        val preview = retained.acceptTail(HostReply(true, assistants = listOf(running), changeToken = "draft",
            history = metadata.copy(candidateNotice = null, draftQuestion = "changed")), assistant.id, latest = false)
        assertNull(preview.latestFeedback)
        assertEquals("changed", preview.draftQuestion)
        assertNull(preview.candidateNotice)
        val replaced = preview.acceptTail(page(1, 3).copy(history = HostHistoryReply("new", tail = "m3")), assistant.id, latest = true)
        assertNull(replaced.draftQuestion)
        assertEquals("m3", replaced.latestFeedback?.id)
    }

    @Test fun hostedRecoveryUsesServerMetadataEvenWhenThePhoneHasOnlyTheFailureRow() {
        val failure = message(4).copy(role = MessageRole.NOTICE, isError = true, recovery = ReplyRecovery(3, false))
        val metadata = HostHistoryReply("epoch", replaceableQuestion = "m1", tail = failure.id, continuableQuestion = "m1")
        val pages = latest(page(4, 4).copy(messages = listOf(failure), history = metadata))
        val dismissals = ChatIssueDismissals(startedAt = 0)
        assertEquals(failure.id, pages.continuationFeedbackId)
        assertFalse(pages.freshIssue)
        assertEquals(R.string.message_resume, dismissals.select("chat", pages.latestFeedback, null,
            pages.continuationFeedbackId, pages.freshIssue)?.recoveryLabel)
        assertNull(pages.copy(hasLater = true).continuationFeedbackId)
        assertNull(pages.copy(continuableQuestion = "stale-question").continuationFeedbackId)
        assertNull(pages.copy(tail = "stale-tail").continuationFeedbackId)
    }

    @Test fun candidateHistorySupersedesItsTerminalDetailBeforeAndAfterDismissal() {
        val failure = AgentMessage(id = "failure", role = MessageRole.NOTICE, isError = true, recovery = ReplyRecovery(3, false))
        val metadata = HostHistoryReply("epoch", replaceableQuestion = "m1", tail = "m3", continuableQuestion = "m1",
            continuationVersion = "run", candidateNotice = failure)
        val pages = latest(page(3, 3).copy(history = metadata))
        val terminal = HostRun("run", "FAILED", detail = "operation failed")
        val dismissals = ChatIssueDismissals(startedAt = 0)
        fun visible() = dismissals.select("chat", pages.latestFeedback, pages.terminalIssueFallback(terminal),
            pages.continuationFeedbackId, pages.freshIssue)
        assertEquals(failure, visible()?.issue)
        assertEquals(R.string.message_resume, visible()?.recoveryLabel)
        dismissals.dismiss("chat", failure)
        assertNull(visible())
        assertEquals(failure.id, pages.continuationFeedbackId)
        assertEquals(terminal.detail, pages.copy(candidateNotice = null).terminalIssueFallback(terminal))
        assertEquals(terminal.detail, pages.terminalIssueFallback(terminal.copy(compacting = true)))
    }

    @Test fun onlyNewFailuresAreFreshAcrossMultiplePagesAndSearch() {
        val old = message(2).copy(role = MessageRole.NOTICE, isError = true)
        val initial = latest(page(2, 2).copy(messages = listOf(old), history = HostHistoryReply("epoch", tail = old.id)))
        assertFalse(initial.freshIssue)
        val earlier = initial.acceptLocated(page(1, 1, later = true).copy(history = HostHistoryReply("epoch", tail = old.id)),
            assistant.id, "m1")
        val back = earlier.acceptTail(page(2, 2).copy(messages = listOf(old), history = HostHistoryReply("epoch", tail = old.id)),
            assistant.id, latest = false)
        assertFalse(back.freshIssue)
        val failure = old.copy(id = "m4")
        val next = HostHistoryReply("epoch", tail = failure.id)
        val partial = back.acceptTail(page(3, 3, later = true).copy(history = next), assistant.id, latest = false)
        assertFalse(partial.freshIssue)
        val caughtUp = partial.acceptTail(page(4, 4).copy(messages = listOf(failure), history = next), assistant.id, latest = false)
        assertTrue(caughtUp.freshIssue)
        assertTrue(caughtUp.acceptTail(HostReply(true, assistants = listOf(assistant), history = next, changeToken = "again"),
            assistant.id, latest = false).freshIssue)
    }

    @Test fun currentPlanOnlyUsesTheVerifiedPrivateRunSnapshot() {
        val run = HostRun("run", "RUNNING")
        val owner = assistant.copy(active = run)
        val receipt = planReceipt()
        val reply = page(3, 3).copy(assistants = listOf(owner), planReceipt = receipt)
        val active = latest(reply)
        val display = active.visibleTaskPlan(run, verified = true)
        assertEquals(run.id, display?.runId)
        assertEquals("整理可交付的调研报告", display?.plan?.goal)
        assertNull(active.visibleTaskPlan(run, verified = false))
        assertNull(active.visibleTaskPlan(run.copy(id = "new-run"), verified = true))
        assertNull(active.visibleTaskPlan(run.copy(status = "STOPPED"), verified = true))
        for (excluded in listOf(run.copy(taskId = "task"), run.copy(groupId = "group"),
                run.copy(issuer = "peer"), run.copy(compacting = true))) {
            assertNull(latest(reply.copy(assistants = listOf(assistant.copy(active = excluded))))
                .visibleTaskPlan(excluded, verified = true))
        }

        val oldPage = page(1, 2).copy(planReceipt = planReceipt(status = "waiting", reason = "旧计划"))
        assertEquals(display, active.prepend(oldPage).visibleTaskPlan(run, verified = true))
        assertNull(active.acceptLocated(reply, assistant.id, "m3").visibleTaskPlan(run, verified = true))
        val delta = page(4, 4, later = true).copy(assistants = listOf(owner), planReceipt = receipt)
        val catchingUp = active.acceptTail(delta, assistant.id, latest = false)
        assertNull(catchingUp.visibleTaskPlan(run, verified = true))
        assertNull(catchingUp.head?.plan)
        val committed = page(5, 5).copy(assistants = listOf(owner), messages = listOf(receipt))
        val caughtUp = catchingUp.acceptTail(committed, assistant.id, latest = false)
        assertNull(caughtUp.visibleTaskPlan(run, verified = true)) // A historical row is not a live snapshot.
        assertNull(active.acceptTail(page(4, 4), assistant.id, latest = false).visibleTaskPlan(run, verified = true))
    }

    @Test fun regenerationPreviewShowsOnlyVerifiedLiveToolsOutsideCommittedHistory() {
        val call = ToolCall("local", "read_file", "{}", providerId = "wire-call")
        val oldBatch = message(3).copy(toolCalls = listOf(call))
        val oldReceipt = message(4).copy(role = MessageRole.TOOL, toolCallId = call.wireId(), toolStatus = ToolOutcomeStatus.SUCCEEDED)
        val preview = message(5).copy(toolCalls = listOf(call))
        val waiting = HostRun("regen", "APPROVAL", approvalId = "decision", approvalCall = call)
        val reply = page(3, 4).copy(assistants = listOf(assistant.copy(active = waiting)), messages = listOf(oldBatch, oldReceipt), draft = preview)
        val pages = latest(reply)
        val waitingRow = checkNotNull(pages.visibleDraft(verified = true)).row
        val timeline = ToolTimeline(pages.history.map { it.row }).withDraft(waitingRow, isolated = true)
        assertEquals(listOf(oldBatch, preview), timeline.rows)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, timeline.activity(oldBatch, generating = true, waitingId = call.wireId())?.steps?.single()?.status)
        assertEquals(ToolOutcomeStatus.AWAITING_APPROVAL, timeline.activity(preview, generating = true, waitingId = call.wireId())?.steps?.single()?.status)

        val run = waiting.copy(status = "RUNNING", approvalId = "", approvalCall = null)
        val running = latest(reply.copy(assistants = listOf(assistant.copy(active = run)),
            toolActivity = HostToolActivity(run.id, preview.id, setOf(call.wireId()))))
        val runningRow = checkNotNull(running.visibleDraft(verified = true)).row
        val runningTimeline = ToolTimeline(running.history.map { it.row }).withDraft(runningRow, isolated = true)
        assertEquals(ToolOutcomeStatus.RUNNING, runningTimeline.activity(runningRow, generating = true,
            running = running.runningTools(run, verified = true))?.steps?.single()?.status)
        assertEquals(listOf(oldBatch.id, oldReceipt.id), running.ids())
        assertEquals(4L, running.last)
        assertNull(running.visibleDraft(verified = false))
        assertNull(running.copy(hasLater = true).visibleDraft(verified = true))
        assertNull(latest(reply.copy(assistants = listOf(assistant))).visibleDraft(verified = true))
        assertNull(latest(reply.copy(draft = null)).visibleDraft(verified = true))
    }

    @Test fun olderHistoryMustBeAdjacentAndMustNotReplaceTheHead() {
        val loaded = latest(page(5, 7).copy(draft = message(8)))
        val older = loaded.prepend(page(1, 4).copy(draft = message(100), changeToken = "older"))
        assertEquals((1..7).map { "m$it" }, older.ids())
        assertFalse(older.hasEarlier)
        assertEquals(loaded.head, older.head)
        assertEquals(loaded.last, older.last)
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 3)) }
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 4).copy(lastSequence = 5)) }
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 4).copy(assistants = listOf(assistant.copy(id = "other")))) }
    }

    @Test fun repeatedOrGappedDeltaCannotAdvanceTheCursorAndLatestCanReplaceTheWindow() {
        val loaded = latest(page(5, 7))
        assertThrows(IllegalStateException::class.java) { loaded.acceptTail(page(7, 8), assistant.id, latest = false) }
        assertThrows(IllegalStateException::class.java) { loaded.acceptTail(page(9, 10), assistant.id, latest = false) }
        assertEquals(7L, loaded.last)
        val reset = loaded.acceptTail(page(1, 2), assistant.id, latest = true)
        assertEquals(listOf("m1", "m2"), reset.ids())
        assertEquals(2L, reset.last)
    }
    @Test fun rewrittenHistoryRequiresAResetAndLocateProvidesAValidDeltaHead() {
        val old = HostHistoryReply("before", versionQuestions = listOf("m3"))
        val rewritten = HostHistoryReply("after", versionQuestions = listOf("m4"))
        val loaded = latest(page(3, 4).copy(history = old))
        assertEquals("before", loaded.tailRequest(request, latest = false, subscribe = true).history?.epoch)
        assertEquals("before", loaded.readEarlierRequest(request).history?.epoch)
        assertThrows(IllegalStateException::class.java) {
            loaded.acceptTail(page(5, 6).copy(history = rewritten), assistant.id, latest = false)
        }
        assertThrows(IllegalStateException::class.java) { loaded.prepend(page(1, 2).copy(history = rewritten)) }
        val found = loaded.acceptLocated(page(2, 4, later = true).copy(history = rewritten), assistant.id, "m4")
        assertTrue(found.hasLater)
        assertEquals("after", found.tailRequest(request, latest = false, subscribe = false).history?.epoch)
        assertEquals(setOf("m4"), found.versionQuestions)
        assertEquals(assistant, found.head?.assistant)
    }

    @Test fun hostedMediaKeepsTheTranscriptAndNeverUsesAServerPath() {
        val voice = MessageAttachment(name = "voice.mp3", mimeType = "audio/mpeg", localPath = "", sizeBytes = 1024, transcript = "你好")
        val image = MessageAttachment(name = "picture.png", mimeType = "image/png", localPath = "", sizeBytes = 4096, kind = AttachmentKind.IMAGE)
        val opaque = MessageAttachment(name = "notes.txt", mimeType = "text/plain", localPath = "")
        val oldImage = image.copy(id = "old-image", localPath = "/not-a-device-path.png")
        val row = message(1).copy(attachments = listOf(voice, image, opaque, oldImage), providerPayloadJson = "hidden")
        val receipt = row.copy(role = MessageRole.TOOL)
        val step = ToolStep(message(2), null, receipt, com.henry.dalapp.agent.ToolOutcomeStatus.SUCCEEDED)
        assertEquals(listOf(voice, image), ToolActivity(listOf(step, step), 1).hostedMedia)
        val projected = HostedMessage.from(row)
        assertEquals(listOf(voice, image), projected.row.attachments)
        assertEquals("你好", projected.row.attachments.first().transcript)
        assertTrue(projected.hasAttachments)
        val document = opaque.copy(sizeBytes = 48, kind = AttachmentKind.TEXT_DOCUMENT)
        val user = HostedMessage.from(row.copy(role = MessageRole.USER, attachments = listOf(document, oldImage)))
        assertEquals(listOf(document), user.row.attachments)
        assertTrue(user.hasAttachments)
        assertNull(projected.row.providerPayloadJson)
        assertFalse(HostedMessage.from(row.copy(attachments = listOf(voice))).hasAttachments)
        assertTrue(voice.copy(mimeType = "audio/wav").isVoiceMessage)
        assertFalse(voice.copy(mimeType = "audio/ogg").isVoiceMessage)
    }

    @Test fun autoReadingUsesOnlyNewCommittedAnswerTextAndNeverDraftsOrOlderPages() {
        val old = message(2).copy(content = "Older answer")
        val committed = message(3).copy(content = "")
        val newTool = message(4).copy(role = MessageRole.TOOL, content = "tool result")
        val draft = message(5).copy(content = "Draft", isStreaming = true)
        val loaded = latest(page(2, 4).copy(messages = listOf(old, committed, newTool), draft = draft))
        val older = loaded.prepend(page(1, 1).copy(messages = listOf(message(1).copy(content = "History"))))
        val owner = "qualified-owner"
        fun delivered(row: AgentMessage) = "Delivered text".takeIf { row.id == committed.id }
        assertNull(hostedAutoRead(older, 2L, owner))
        assertEquals(ChatWrittenReply(committed.id, "Delivered text", owner), hostedAutoRead(older, 2L, owner, ::delivered))
        assertNull(hostedAutoRead(older, 3L, owner, ::delivered))
        assertNull(hostedAutoRead(older, loaded.last, owner, ::delivered))
        val stopped = latest(page(2, 4).copy(messages = listOf(old, committed, message(4).copy(role = MessageRole.NOTICE))))
        assertNull(hostedAutoRead(stopped, 2L, owner, ::delivered))
    }
}
