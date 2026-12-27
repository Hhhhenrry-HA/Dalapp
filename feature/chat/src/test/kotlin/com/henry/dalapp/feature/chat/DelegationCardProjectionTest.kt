package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ToolTimeline
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentRunEvent
import com.henry.dalapp.agent.TASK_PLAN_TOOL_NAME
import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.parity.Artwork
import com.henry.dalapp.agent.generatedHandoffImages
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.storage.Delegation
import com.henry.dalapp.storage.DelegationReceipt
import com.henry.dalapp.storage.DelegationStatus
import com.henry.dalapp.session.TaskAlerts
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DelegationCardProjectionTest {
    private val research = ToolCall("call-1", DELEGATE_TASK_TOOL, "{}")
    private val artwork = ToolCall("call-2", DELEGATE_TASK_TOOL, "{}")
    private val researchId = "b213f431-3014-466a-be7a-899f84d6a410"
    private val artworkId = "7668b0e5-d094-4fcf-bd8b-755c8b4f7bc2"
    private val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(research, artwork))
    private val researchReceipt = receipt(research, researchId, "researcher", "老陈", "项目研究")
    private val artworkReceipt = receipt(artwork, artworkId, "designer", "阿雅", "图标设计")

    @Test fun aStopTargetSurvivesProgressUpdatesButNeverTransfersToAnotherTurn() = runBlocking {
        val task = Delegation(researchId, "owner", "researcher", "老陈", "项目研究", DelegationStatus.RUNNING)
        val work = ChatRun(task.targetId, task.title, delegation = task, fromName = "小白")
        val first = work.activity.first()
        assertEquals(task.ownerId, first.issuerId)
        assertEquals(task.targetId, first.conversationId)
        assertEquals(work.runId, first.runId)
        assertEquals(GenerationPhase.PREPARING, first.phase)
        work.preparing.value = false
        assertEquals(first.copy(phase = GenerationPhase.GENERATING), work.activity.first())
        work.compacting.value = true
        assertEquals(first.copy(phase = GenerationPhase.COMPACTING), work.activity.first())
        val next = ChatRun(task.targetId, task.title).activity.first()
        assertEquals(first.conversationId, next.conversationId)
        assertNotEquals(first.runId, next.runId)
        assertNull(next.issuerId)
    }

    @Test fun approvalEndsOnDecisionAndAStaleCardCannotAnswerTheNextRequest() = runBlocking {
        val requested = mutableListOf<Pair<String, String>>()
        val resolved = mutableListOf<Pair<String, String>>()
        val alerts = object : TaskAlerts {
            override fun localApprovalRequested(sessionId: String, requestId: String) { requested += sessionId to requestId }
            override fun localApprovalResolved(sessionId: String, requestId: String) { resolved += sessionId to requestId }
            override fun localCompleted(sessionId: String, runId: String) = error("Unexpected completion")
            override fun localFailed(sessionId: String, runId: String) = error("Unexpected failure")
        }
        val run = ChatRun("assistant", "task")
        fun ask() = async(start = CoroutineStart.UNDISPATCHED) { run.awaitApproval(research, null, alerts) }
        val first = ask()
        val oldCard = checkNotNull(run.display.first().pendingApproval)
        assertEquals(listOf(run.id), requested.map { it.first })
        run.resolveApproval(oldCard, false)
        // No yield: the waiting coroutine has not resumed to update the task or delegation yet.
        assertEquals(requested, resolved)
        assertEquals(false, first.await().approved)
        val next = ask()
        run.resolveApproval(oldCard, true)
        assertEquals(1, resolved.size)
        assertNotEquals(oldCard, checkNotNull(run.display.first().pendingApproval))
        assertNotEquals(requested.first(), requested.last())
        next.cancelAndJoin()
        assertNull(run.display.first().pendingApproval)
        assertEquals(requested, resolved)
    }

    @Test fun independentHandoffsStayInTheOriginalBatchWhileTheNextTurnContinues() {
        val earlierTools = AgentMessage(role = MessageRole.ASSISTANT,
            toolCalls = listOf(ToolCall("lists", LIST_ASSISTANTS_TOOL, "{}")))
        val newQuestion = AgentMessage(role = MessageRole.USER, content = "Plan tomorrow")
        val newReply = AgentMessage(role = MessageRole.ASSISTANT, content = "Working on it")
        val timeline = ToolTimeline(listOf(earlierTools, batch, researchReceipt, artworkReceipt, newQuestion, newReply))
        assertEquals(listOf(earlierTools.id, batch.id, newQuestion.id, newReply.id), timeline.rows.map { it.id })
        assertEquals(listOf(researchId, artworkId), projection(timeline, batch).cards.map { it.id })
        assertNull(projection(timeline, batch).otherTools)
        assertEquals(emptyList<DelegationReceipt>(), projection(timeline, newReply).cards)
    }

    @Test fun livePlanCountsOnlyReachTheirOwnOpenCardEvenIfTheRecipientIsReused() = runBlocking {
        val timeline = ToolTimeline(listOf(batch, researchReceipt, artworkReceipt))
        val (researchCard, artworkCard) = projection(timeline, batch).cards
        val task = Delegation(researchId, "owner", "researcher", "老陈", "项目研究", DelegationStatus.RUNNING,
            receiptId = researchReceipt.id)
        val icon = Delegation(artworkId, "owner", "designer", "阿雅", "图标设计", DelegationStatus.RUNNING,
            receiptId = artworkReceipt.id)
        val work = ChatRun(task.targetId, task.title, delegation = task)
        val art = ChatRun(icon.targetId, icon.title, delegation = icon)
        suspend fun cards(record: Delegation = task, source: ChatRun = work) = DelegationSnapshot(
            task.ownerId, mapOf(record.id to record, icon.id to icon),
            mapOf(task.targetId to source.activity.first(), icon.targetId to art.activity.first()),
        )
        fun report(run: ChatRun, steps: String) {
            run.plan.onToolFinished(AgentRunEvent.ToolFinished(AgentMessage(role = MessageRole.TOOL,
                toolName = TASK_PLAN_TOOL_NAME, toolCallId = "plan", toolStatus = ToolOutcomeStatus.SUCCEEDED,
                content = """{"goal":"${run.delegation!!.title}","steps":[$steps]}""")))
        }
        assertNull(cards().progress(researchCard))
        report(work, """{"title":"one","status":"completed"},{"title":"two","status":"in_progress"}""")
        report(art, """{"title":"draw","status":"in_progress"}""")
        val both = cards()
        assertEquals(DelegationProgress(researchId, 1, 2), both.progress(researchCard))
        assertEquals(DelegationProgress(artworkId, 0, 1), both.progress(artworkCard))
        assertNull(both.progress(researchCard.copy(messageId = "different-receipt")))
        assertNull(cards(task.copy(status = DelegationStatus.SUCCEEDED)).progress(researchCard))
        val next = ChatRun(task.targetId, task.title, delegation = task.copy(id = "next"))
        report(next, """{"title":"three","status":"in_progress"}""")
        assertNull(cards(source = next).progress(researchCard))
        work.plan.finish()
        assertNull(cards().progress(researchCard))
        assertEquals(DelegationProgress(artworkId, 0, 1), cards().progress(artworkCard))
    }

    @Test fun successfulDeliveryKeepsItsSiblingHandoffVisible() {
        val deliver = ToolCall("deliver", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"Handed off."}""")
        val reply = batch.copy(toolCalls = listOf(research, deliver))
        val delivered = AgentMessage(role = MessageRole.TOOL, toolCallId = deliver.id, toolName = deliver.name,
            toolStatus = ToolOutcomeStatus.SUCCEEDED, content = DeliverResponseProtocol.DELIVERY_RECEIPT)
        val timeline = ToolTimeline(listOf(reply, researchReceipt, delivered))
        assertEquals(listOf(reply), timeline.rows)
        assertEquals("Handed off.", timeline.deliveredBody(reply))
        assertEquals(listOf(researchId), projection(timeline, reply).cards.map { it.id })
        assertNull(projection(timeline, reply).otherTools)
    }

    @Test fun noCardUntilAnAttachedSuccessfulStructuredReceiptExists() {
        val fakeProse = AgentMessage(role = MessageRole.ASSISTANT, content = researchReceipt.content)
        val onlyServerError = researchReceipt.copy(toolStatus = ToolOutcomeStatus.FAILED)
        val fakeSuccessPayload = artworkReceipt.copy(content = artworkReceipt.content.replace("true", "false"))
        val orphan = researchReceipt.copy(id = "orphan", toolCallId = "unmatched")
        val timeline = ToolTimeline(listOf(fakeProse, batch, onlyServerError, fakeSuccessPayload, orphan))
        assertEquals(emptyList<DelegationReceipt>(), projection(timeline, fakeProse).cards)
        assertEquals(emptyList<DelegationReceipt>(), projection(timeline, orphan).cards)
        assertEquals(emptyList<DelegationReceipt>(), projection(timeline, batch).cards)
        assertEquals(listOf(onlyServerError, fakeSuccessPayload), projection(timeline, batch).otherTools?.steps?.map { it.receipt })
    }

    @Test fun receiptRemainsAnAnchorAfterEditsAndOnlyMatchingOwnerAndRecipientCanUpdateIt() {
        val archive = ToolTimeline(listOf(batch, researchReceipt, artworkReceipt))
        val card = projection(archive, batch).cards.first()
        val entity = Delegation(researchId, "owner", "researcher", "老陈", "项目研究", DelegationStatus.APPROVAL,
            receiptId = researchReceipt.id)
        assertNull(card.current("owner", mapOf(researchId to entity.copy(receiptId = artworkReceipt.id))))
        assertEquals(entity, card.current("owner", mapOf(researchId to entity)))
        assertNull(card.current("other-owner", mapOf(researchId to entity)))
        assertNull(card.current("owner", mapOf(researchId to entity.copy(targetId = "designer"))))
        val complete = entity.copy(status = DelegationStatus.SUCCEEDED, detail = "Research complete")
        assertEquals(complete, card.current("owner", mapOf(researchId to complete)))
        assertNull(card.current("owner", emptyMap()))
        assertEquals("researcher", card.assistantId)
    }

    @Test fun onlySuccessfulNewArtworkIsProjectedNotReadImagesOrReferences() {
        val art = Artwork { name ->
            MessageAttachment(name = "$name.png", mimeType = "image/png", localPath = name, kind = AttachmentKind.IMAGE)
        }
        val input = AgentMessage(role = MessageRole.USER, attachments = listOf(art.excluded.first()))
        val prefix = listOf(input, art.batch)
        assertEquals(art.expected, generatedHandoffImages(prefix + art.receipts))
        assertTrue(generatedHandoffImages(prefix + art.receipts + input.copy(id = "another-turn")).isEmpty())
        assertTrue(generatedHandoffImages(listOf(art.batch.copy(privateToTurn = true)) + art.receipts).isEmpty())
        assertTrue(generatedHandoffImages(prefix + art.receipts.map { it.copy(isError = true) }).isEmpty())
    }

    private fun projection(timeline: ToolTimeline, row: AgentMessage) =
        DelegationActivity(timeline.activity(row, generating = false))

    private fun receipt(call: ToolCall, id: String, assistant: String, name: String, title: String) = AgentMessage(
        role = MessageRole.TOOL, toolCallId = call.id, toolName = DELEGATE_TASK_TOOL, toolStatus = ToolOutcomeStatus.SUCCEEDED,
        content = """{"ok":true,"id":"$id","targetId":"$assistant","targetName":"$name","title":"$title","status":"queued"}""",
    )
}
