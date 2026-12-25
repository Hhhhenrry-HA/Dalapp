package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class GroupRoundsTest {
    private val a = GroupMember("a", "A", "phone")
    private val b = GroupMember("b", "B", "remote")
    private val question = GroupEvent(text = "?", mentions = listOf(a.id, b.id))
    private val thread = GroupThread("group", listOf(GroupEvent(profile = GroupProfile("G", listOf(a,b))), question))

    @Test fun foregroundRecoveryOnlyClaimsReachableHostedRepliesOnce() {
        val server = java.util.UUID.randomUUID().toString()
        val member = com.henry.dalapp.host.HostedId(server, java.util.UUID.randomUUID().toString()).key
        val run = com.henry.dalapp.storage.PendingGroupRun(thread.id, member, "original", question.id)
        val recovery = GroupReplyRecovery()
        val online = setOf(server)
        assertFalse(recovery.claim(listOf(run), emptySet()))
        assertFalse(recovery.claim(listOf(run.copy(stopping = true)), online))
        assertFalse(recovery.claim(listOf(run.copy(compacting = true)), online))
        assertFalse(recovery.claim(listOf(run, run.copy(memberId = a.id, runId = "local")), online))
        assertTrue(recovery.claim(listOf(run), online))
        assertFalse(recovery.claim(listOf(run), online))
        assertTrue(GroupReplyRecovery().claim(listOf(run), online))
    }

    @Test fun directMentionKeepsDraftAndSelectsOnlyIntendedRecipients() {
        val original = com.henry.dalapp.storage.GroupDraft(text = "continue", everyone = true, replyTo = question.id)
        val one = original.mention(a.id)
        assertEquals(original.copy(everyone = false, replyTo = null, mentions = listOf(a.id)), one)
        assertEquals(one, one.mention(a.id))
        assertEquals(listOf(a.id, b.id), one.mention(b.id).mentions)
    }

    @Test fun recoveryRequiresConfirmationAndCannotPublishDraftOrWakePeers() = runBlocking {
        val file = MessageAttachment(name = "voice.mp3", mimeType = "audio/mpeg", localPath = "", transcript = "Hi")
        val partial = GroupOutput("draft", listOf(b.id), "other", listOf(file))
        assertNull(confirmGroupMedia(partial, question.id) { false })
        val approved = confirmGroupMedia(partial, question.id) { card ->
            assertEquals(listOf(file.name), (card as GroupApproval.Media).names)
            true
        }
        assertEquals(GroupOutput("", emptyList(), question.id, listOf(file)), approved)
    }

    @Test fun stopOvertakingSuccessStillOffersOnlyTheOriginalFilesAndNeverTheRelay() = runBlocking {
        val waiting = com.henry.dalapp.storage.PendingGroupRun(thread.id, a.id, "original", question.id)
        val stopped = waiting.copy(stopping = true)
        val image = MessageAttachment(name = "p.png", mimeType = "image/png", localPath = "", kind = AttachmentKind.IMAGE, sizeBytes = 1)
        val voice = MessageAttachment(name = "v.mp3", mimeType = "audio/mpeg", localPath = "", transcript = "Hi", sizeBytes = 1)
        val file = MessageAttachment(name = "r.bin", mimeType = GROUP_FILE_MIME, localPath = "", sizeBytes = 1)
        val files = listOf(image, voice, file)
        val answer = GroupOutput("draft", listOf(b.id), "other", files)
        val success = com.henry.dalapp.host.HostRun(waiting.runId, "SUCCEEDED", groupId = waiting.groupId, groupOutput = answer)
        assertNull(waiting.recoveryOffer(success))
        assertNull(stopped.recoveryOffer(success.copy(groupOutput = answer.copy(attachments = emptyList()))))
        assertNull(stopped.recoveryOffer(success.copy(groupOutput = answer.copy(attachments = listOf(image.copy(awaitingReview = true))))))
        assertNull(stopped.recoveryOffer(success.copy(compacting = true)))
        assertTrue(runCatching { stopped.recoveryOffer(success.copy(id = "other")) }.isFailure)
        assertTrue(runCatching { stopped.recoveryOffer(success.copy(groupId = "other")) }.isFailure)
        val expected = GroupOutput("", emptyList(), question.id, files)
        for (status in listOf("FAILED", "INTERRUPTED", "STOPPED", "SUCCEEDED")) {
            val receipt = success.copy(status = status)
            val offer = checkNotNull(stopped.recoveryOffer(receipt))
            assertEquals(expected, offer)
            if (status != "SUCCEEDED") assertEquals(expected, waiting.recoveryOffer(receipt))
            assertNull(confirmGroupMedia(offer, question.id) { false })
            assertEquals(expected, confirmGroupMedia(offer, question.id) { approval ->
                assertEquals(files.map { it.name }, (approval as GroupApproval.Media).names)
                true
            })
        }
    }

    @Test fun stopSuppressesWakeBeforeAndAfterCommitButDoesNotStopASeparateSend() = runBlocking {
        val old = GroupSendAdmission()
        val inFlight = GroupSendAdmission()
        val new = GroupSendAdmission()
        var wakes = 0
        old.stop()
        old.afterCommit({ error("The already stopped message should not wait on another lane") }) { wakes++ }
        inFlight.afterCommit({ inFlight.stop() }) { wakes++ }
        assertEquals(0, wakes)
        new.afterCommit({}) { wakes++ }
        assertEquals(1, wakes)
    }

    @Test fun firstMentionCanBeStoppedWhileItsMessageIsWaitingToCommit() = runBlocking {
        val admission = GroupSendAdmission()
        val writing = GroupActivity(admitting = true)
        val committed = CompletableDeferred<Unit>()
        var wokeAssistant = false
        assertTrue(writing.canStop)
        val send = launch {
            committed.await()
            admission.afterCommit(waitForLane = {}) { wokeAssistant = true }
        }
        admission.stop()
        committed.complete(Unit)
        send.join()
        assertFalse(wokeAssistant)
        assertFalse(writing.copy(admitting = false).canStop)
    }

    @Test fun peerWorkKeepsCpuAwakeWithoutHidingAnApprovalNotice() {
        val approval = GroupApproval.Tool(ToolCall("same", "write", "{}"))
        val peerApproval = GroupApproval.Tool(ToolCall("same", "draw", "{}"))
        val group = GroupActivity(responders = listOf(GroupResponder(a), GroupResponder(b, compacting = true)),
            approvals = mapOf(a to approval))
        fun assertProgress(state: GroupActivity, phase: com.henry.dalapp.session.GenerationPhase, awake: Boolean) {
            val result = state.foregroundProgress("group:test")
            assertEquals(phase, result.phase)
            assertEquals(awake, result.keepsAwake)
        }
        assertProgress(group, com.henry.dalapp.session.GenerationPhase.APPROVAL, true)
        assertProgress(group.copy(responders = group.responders.take(1)), com.henry.dalapp.session.GenerationPhase.APPROVAL, false)
        assertProgress(group.copy(approvals = mapOf(a to approval, b to peerApproval)), com.henry.dalapp.session.GenerationPhase.APPROVAL, false)
        assertProgress(group.copy(approvals = emptyMap()), com.henry.dalapp.session.GenerationPhase.COMPACTING, true)
    }

    @Test fun peersStartIndependentlyAndOnlyFollowUpsSeeTheReplies() = runBlocking {
        val rounds = GroupRounds()
        rounds.enqueue(GroupEvent(text = "no mention"))
        rounds.enqueue(question)
        val started = CompletableDeferred<Unit>()
        val firstReply = CompletableDeferred<Unit>()
        val followUp = GroupEvent(sender = a, text = "A", mentions = listOf(b.id), triggerId = question.id)
        val answer = GroupEvent(sender = b, text = "B", triggerId = question.id)
        var current = thread
        val received = mutableListOf<GroupInput>()
        val modes = mutableListOf<Boolean>()
        withTimeout(5000) {
            rounds.drain({ current }) { inputs, discussion ->
                modes += discussion
                runGroupRound(inputs, { _, e -> throw e }) { input ->
                    if (input.memberId == a.id) {
                        started.await()
                        current = current.copy(events = current.events + followUp)
                        rounds.enqueue(followUp)
                        firstReply.complete(Unit)
                    } else if (!discussion) {
                        started.complete(Unit)
                        firstReply.await()
                        current = current.copy(events = current.events + answer)
                    }
                    received += input
                }
            }
        }
        assertEquals(listOf(false, true), modes)
        assertEquals(listOf(GroupInput(thread, a.id, question.id), GroupInput(thread, b.id, question.id),
            GroupInput(current, b.id, followUp.id)), received)
    }

    @Test fun oneFailureDoesNotCancelOthersButStopCancelsEveryActiveMemberAndQueuedRound() = runBlocking {
        val inputs = question.mentions.map { GroupInput(thread, it, question.id) }
        val failed = mutableListOf<String>()
        val completed = mutableListOf<String>()
        runGroupRound(inputs, { input, _ -> failed += input.memberId }) {
            if (it.memberId == a.id) error("offline")
            completed += it.memberId
        }
        assertEquals(listOf(a.id), failed)
        assertEquals(listOf(b.id), completed)
        val rounds = GroupRounds()
        rounds.enqueue(question)
        rounds.enqueue(question.copy(id = "later"))
        val entered = mutableListOf<String>()
        val cancelled = mutableSetOf<String>()
        val ready = CompletableDeferred<Unit>()
        val job = launch {
            rounds.drain({ thread }) { batch, _ ->
                runGroupRound(batch, { _, e -> throw e }) { input ->
                    entered += input.triggerId
                    if (entered.size == 2) ready.complete(Unit)
                    try { awaitCancellation() } finally { cancelled += input.memberId }
                }
            }
        }
        withTimeout(5000) { ready.await() }
        job.cancelAndJoin()
        assertEquals(listOf(question.id, question.id), entered)
        assertEquals(setOf(a.id, b.id), cancelled)
    }
}
