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
