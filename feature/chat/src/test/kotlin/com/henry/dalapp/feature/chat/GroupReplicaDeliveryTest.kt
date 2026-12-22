package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.host.HostedId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GroupReplicaDeliveryTest {
    private val server = java.util.UUID.randomUUID().toString()
    private val a = HostedId(server, java.util.UUID.randomUUID().toString())
    private val b = HostedId(server, java.util.UUID.randomUUID().toString())
    private val initial = GroupThread("group", listOf(GroupEvent(profile = GroupProfile("G", listOf(
        GroupMember(a.key, "A", "VPS"), GroupMember(b.key, "B", "VPS"),
    )))))
    private fun GroupThread.next(text: String) = copy(events = events + GroupEvent(text = text))
    private fun work(thread: GroupThread, online: Boolean = true) =
        GroupReplicaWork(listOf(GroupReplicaTarget(thread, listOf(a, b))), online, foregroundEpoch = 1, renewalDay = 0)

    @Test fun contiguousChangesBatchLatestPrefixForAllMembersAndRecoveryDoesNotReuploadConfirmedWork() = runTest {
        val input = MutableStateFlow(work(initial))
        val got = mutableListOf<Pair<GroupThread, List<HostedId>>>()
        val confirmations = GroupReplicaConfirmations { testScheduler.currentTime }
        backgroundScope.launch {
            deliverGroupReplicas(server, input, confirmations, sync = { group, members ->
                got += group to members
                for (member in members) confirmations.confirm(group, member)
                ReplicaBatchResult.COMPLETE
            }, report = {}, monotonicMillis = { testScheduler.currentTime })
        }
        backgroundScope.launch {
            confirmations.renewals().collect { day -> input.value = input.value.copy(renewalDay = day) }
        }
        runCurrent()
        val first = initial.next("first")
        input.value = work(first)
        advanceTimeBy(100)
        val second = first.next("second")
        input.value = work(second)
        advanceTimeBy(2_000)
        assertEquals(listOf(second to listOf(a, b)), got)

        input.value = input.value.copy(online = false)
        runCurrent()
        input.value = input.value.copy(online = true, foregroundEpoch = 2)
        advanceTimeBy(2_000)
        assertEquals(listOf(second to listOf(a, b)), got)

        advanceTimeBy(24L * 60 * 60 * 1000)
        assertEquals(listOf(second to listOf(a, b), second to listOf(a, b)), got)
    }

    @Test fun offlineWorkWaitsForRecoveryAndExhaustedRetriesLeaveOnlyFailedRecipientsPending() = runTest {
        val input = MutableStateFlow(work(initial, online = false))
        val got = mutableListOf<Pair<GroupThread, List<HostedId>>>()
        val failure = mutableListOf<Set<String>>()
        var canReachB = false
        val confirmations = GroupReplicaConfirmations { testScheduler.currentTime }
        backgroundScope.launch {
            deliverGroupReplicas(server, input, confirmations, sync = { group, members ->
                got += group to members
                for (member in members) if (member == a || canReachB) confirmations.confirm(group, member)
                ReplicaBatchResult.COMPLETE
            }, report = { failure += it }, monotonicMillis = { testScheduler.currentTime })
        }
        advanceTimeBy(120_000)
        assertTrue(got.isEmpty())
        assertEquals(setOf(initial.id), failure.last())
        val latest = initial.next("while offline")
        input.value = work(latest)
        advanceTimeBy(120_000)
        assertEquals(listOf(latest to listOf(a, b)) + List(3) { latest to listOf(b) }, got)
        assertEquals(setOf(initial.id), failure.last())
        advanceTimeBy(120_000)
        assertEquals(4, got.size)

        val newest = latest.next("new prefix after cooldown")
        input.value = work(newest)
        advanceTimeBy(1_000)
        assertEquals(newest to listOf(a, b), got.last())
        assertEquals(5, got.size)
        val burst1 = newest.next("burst 1")
        input.value = work(burst1)
        advanceTimeBy(1_000)
        assertEquals(burst1 to listOf(a), got.last())
        val burst2 = burst1.next("burst 2")
        input.value = work(burst2)
        advanceTimeBy(5_000)
        assertEquals(burst2 to listOf(a), got.last())
        assertEquals(7, got.size)
        advanceTimeBy(60_000)
        assertEquals(burst2 to listOf(b), got.last())
        assertEquals(8, got.size)

        canReachB = true
        input.value = input.value.copy(foregroundEpoch = 2)
        advanceTimeBy(120_000)
        assertEquals(9, got.size)
        assertEquals(burst2 to listOf(b), got.last())
        assertTrue(failure.last().isEmpty())
    }

    @Test fun explicitCommitWakesExhaustedWorkerWithoutClearingOtherRecipients() = runTest {
        val current = initial.next("latest")
        val other = initial.copy(id = "other")
        val input = MutableStateFlow(work(current).let { it.copy(targets = it.targets + GroupReplicaTarget(other, listOf(a))) })
        val confirmations = GroupReplicaConfirmations { testScheduler.currentTime }
        var attempts = 0
        var incomplete = emptySet<String>()
        backgroundScope.launch {
            deliverGroupReplicas(server, input, confirmations, sync = { _, _ ->
                attempts++
                ReplicaBatchResult.COMPLETE
            }, report = { incomplete = it }, monotonicMillis = { testScheduler.currentTime })
        }
        advanceTimeBy(120_000)
        assertEquals(8, attempts)
        assertEquals(setOf(current.id, other.id), incomplete)
        confirmations.confirm(initial, a) // Wrong prefix in the same group.
        confirmations.confirm(current, b)
        runCurrent()
        assertEquals(setOf(current.id, other.id), incomplete)
        confirmations.confirm(current, a)
        runCurrent()
        assertEquals(setOf(other.id), incomplete)
        confirmations.confirm(initial, b)
        runCurrent()
        assertTrue(confirmations.confirmed(current, b))
        assertEquals(setOf(other.id), incomplete)
        assertEquals(8, attempts)
    }

    @Test fun explicitCommitClearsErrorWhileAnotherGroupIsStillSyncing() = runTest {
        val other = initial.copy(id = "other")
        val input = MutableStateFlow(work(initial))
        val confirmations = GroupReplicaConfirmations { testScheduler.currentTime }
        val otherStarted = CompletableDeferred<Unit>()
        val otherReply = CompletableDeferred<Unit>()
        var incomplete = emptySet<String>()
        backgroundScope.launch {
            deliverGroupReplicas(server, input, confirmations, sync = { thread, _ ->
                if (thread.id == other.id) {
                    otherStarted.complete(Unit)
                    otherReply.await()
                }
                ReplicaBatchResult.COMPLETE
            }, report = { incomplete = it }, monotonicMillis = { testScheduler.currentTime })
        }
        advanceTimeBy(120_000)
        assertEquals(setOf(initial.id), incomplete)
        input.value = input.value.let { it.copy(targets = it.targets + GroupReplicaTarget(other, listOf(a))) }
        advanceTimeBy(1_000)
        assertTrue(otherStarted.isCompleted)
        confirmations.confirm(initial, a)
        confirmations.confirm(initial, b)
        runCurrent()
        assertTrue(incomplete.isEmpty())
    }

    @Test fun deviceFailureStopsTheWholeVpsPassAndRecoveryContinuesPendingGroups() = runTest {
        val other = initial.copy(id = "other")
        val input = MutableStateFlow(work(initial).let { it.copy(targets = it.targets + GroupReplicaTarget(other, listOf(a))) })
        val confirmations = GroupReplicaConfirmations { testScheduler.currentTime }
        val got = mutableListOf<Pair<String, List<HostedId>>>()
        var reachable = false
        backgroundScope.launch {
            deliverGroupReplicas(server, input, confirmations, sync = { thread, members ->
                got += thread.id to members
                if (!reachable) ReplicaBatchResult.DEVICE_INTERRUPTED else {
                    for (member in members) confirmations.confirm(thread, member)
                    ReplicaBatchResult.COMPLETE
                }
            }, report = {}, monotonicMillis = { testScheduler.currentTime })
        }
        advanceTimeBy(120_000)
        // Even if the cached connection hint never flipped, only one group tries per failure/retry pass.
        assertEquals(List(4) { initial.id to listOf(a, b) }, got)
        reachable = true
        input.value = input.value.copy(foregroundEpoch = 2)
        advanceTimeBy(1_000)
        assertEquals(listOf(initial.id to listOf(a, b), other.id to listOf(a)), got.takeLast(2))
        assertEquals(6, got.size)
    }
}
