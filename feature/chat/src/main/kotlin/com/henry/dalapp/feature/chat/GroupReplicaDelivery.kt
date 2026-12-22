package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.host.HostedId
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class GroupReplicaTarget(val thread: GroupThread, val members: List<HostedId>)

internal data class GroupReplicaWork(
    val targets: List<GroupReplicaTarget>, val online: Boolean, val foregroundEpoch: Long, val renewalDay: Long,
)

internal data class ReplicaRecipient(val group: String, val member: HostedId)
internal data class ReplicaCursor(val generation: String, val tail: String, val through: Int, val renewalDay: Long) {
    fun covers(request: ReplicaCursor) = generation == request.generation && tail == request.tail &&
        through == request.through && renewalDay >= request.renewalDay
}

/** Only a successful COMMIT updates the same confirmation used by explicit and background delivery. */
internal class GroupReplicaConfirmations(private val now: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private val start = now()
    private val entries = MutableStateFlow<Map<ReplicaRecipient, ReplicaCursor>>(emptyMap())
    val changes = entries.asStateFlow()

    private fun day() = (now() - start) / DAY_MS
    fun renewals(): Flow<Long> = flow {
        while (true) {
            emit(day())
            delay(DAY_MS - (now() - start) % DAY_MS)
        }
    }

    fun confirmed(thread: GroupThread, key: HostedId) =
        entries.value[ReplicaRecipient(thread.id, key)]?.covers(thread.replicaCursor(day())) == true

    fun confirm(thread: GroupThread, key: HostedId) {
        val recipient = ReplicaRecipient(thread.id, key)
        val cursor = thread.replicaCursor(day())
        entries.update { existing ->
            val previous = existing[recipient]
            if (previous != null && previous.generation == cursor.generation && previous.renewalDay == cursor.renewalDay &&
                previous.through > cursor.through) existing else existing + (recipient to cursor)
        }
    }

    fun forget(group: String, removed: Set<String>? = null) = entries.update { entries ->
        entries.filterKeys { it.group != group || removed != null && it.member.key !in removed }
    }
}

private const val DAY_MS = 24L * 60 * 60 * 1000
private fun GroupThread.replicaCursor(day: Long) = ReplicaCursor(events.first().id, events.last().id, events.size, day)
private data class ReplicaAttempt(val generation: String, val tail: String, val failures: Int, val retryAt: Long)
internal enum class ReplicaBatchResult { COMPLETE, DEVICE_INTERRUPTED }
private const val COALESCE_MILLIS = 500L
private val RETRY_MILLIS = longArrayOf(1_000, 4_000, 15_000)
// After exhausting the retries, a new prefix may make progress, but cannot reset the backoff.
private const val EXHAUSTED_COOLDOWN_MILLIS = 60_000L

/** One worker per VPS. Only real replica work can cause RPCs; recovery events re-arm failed work. */
internal suspend fun deliverGroupReplicas(
    server: String,
    work: StateFlow<GroupReplicaWork>,
    confirmations: GroupReplicaConfirmations,
    sync: suspend (GroupThread, List<HostedId>) -> ReplicaBatchResult,
    report: (Set<String>) -> Unit,
    monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
): Unit = coroutineScope {
    val failed = mutableMapOf<ReplicaRecipient, ReplicaAttempt>()
    val activeFailures = MutableStateFlow<Map<ReplicaRecipient, ReplicaAttempt>>(emptyMap())
    var observed: GroupReplicaWork? = null
    var seen = emptyMap<ReplicaRecipient, ReplicaCursor>()
    val cursorChanges = confirmations.changes.map { entries -> entries.filterKeys { it.member.server == server } }.distinctUntilChanged()
    val updates = combine(work, cursorChanges, ::Pair)

    fun pending(batch: GroupReplicaWork, target: GroupReplicaTarget, confirmed: Map<ReplicaRecipient, ReplicaCursor>): List<HostedId> {
        val cursor = target.thread.replicaCursor(batch.renewalDay)
        return target.members.filter { confirmed[ReplicaRecipient(target.thread.id, it)]?.covers(cursor) != true }
    }
    fun pending(batch: GroupReplicaWork, target: GroupReplicaTarget) = pending(batch, target, confirmations.changes.value)

    launch {
        combine(updates, activeFailures) { (batch, confirmed), failures ->
            batch.targets.filter { target -> pending(batch, target, confirmed).any { key ->
                !batch.online || failures[ReplicaRecipient(target.thread.id, key)]?.generation == target.thread.events.first().id
            } }.mapTo(hashSetOf()) { it.thread.id }
        }.distinctUntilChanged().collect { report(it) }
    }

    fun scheduled(target: GroupReplicaTarget, member: HostedId): Long? {
        val attempt = failed[ReplicaRecipient(target.thread.id, member)] ?: return Long.MIN_VALUE
        return attempt.retryAt.takeUnless { attempt.failures > RETRY_MILLIS.size && attempt.tail == target.thread.events.last().id }
    }

    fun reconcileFailures(batch: GroupReplicaWork) {
        val pendingGenerations = buildMap {
            for (target in batch.targets) for (member in pending(batch, target)) {
                put(ReplicaRecipient(target.thread.id, member), target.thread.events.first().id)
            }
        }
        failed.entries.removeAll { (key, attempt) -> attempt.generation != pendingGenerations[key] }
    }

    fun fail(thread: GroupThread, key: HostedId, now: Long) {
        val recipient = ReplicaRecipient(thread.id, key)
        val failures = ((failed[recipient]?.failures ?: 0) + 1).coerceAtMost(RETRY_MILLIS.size + 1)
        val backoff = RETRY_MILLIS.getOrNull(failures - 1) ?: EXHAUSTED_COOLDOWN_MILLIS
        failed[recipient] = ReplicaAttempt(thread.events.first().id, thread.events.last().id, failures, now + backoff)
    }

    while (true) {
        val (wake, _) = updates.first { (latest, receipts) -> latest != observed || receipts != seen }
        if (wake != observed && wake.online && wake.targets.any { pending(wake, it).isNotEmpty() }) delay(COALESCE_MILLIS)
        val batch = work.value
        val prior = observed
        observed = batch
        if (prior == null || !prior.online && batch.online || prior.foregroundEpoch != batch.foregroundEpoch || prior.renewalDay != batch.renewalDay) {
            failed.clear()
        }
        while (true) {
            seen = confirmations.changes.value.filterKeys { it.member.server == server }
            reconcileFailures(batch)
            activeFailures.value = failed.toMap()
            if (!batch.online || work.value != batch) break
            val now = monotonicMillis()
            for (target in batch.targets) {
                if (work.value != batch) break
                val ready = pending(batch, target).filter { key -> scheduled(target, key)?.let { it <= now } == true }
                if (ready.isEmpty()) continue
                val result = sync(target.thread, ready)
                val failedAt = monotonicMillis()
                if (result == ReplicaBatchResult.DEVICE_INTERRUPTED) {
                    // The remaining ready recipients share this failed device attempt, not another connection each.
                    for (other in batch.targets) for (key in pending(batch, other)) {
                        if (scheduled(other, key)?.let { it <= now } == true) fail(other.thread, key, failedAt)
                    }
                    break
                }
                val unconfirmed = pending(batch, target).toHashSet()
                for (key in ready) if (key in unconfirmed) fail(target.thread, key, failedAt)
            }
            reconcileFailures(batch)
            activeFailures.value = failed.toMap()
            if (work.value != batch) break
            val nextRetry = batch.targets.minOfOrNull { target ->
                pending(batch, target).mapNotNull { scheduled(target, it) }.minOrNull() ?: Long.MAX_VALUE
            } ?: Long.MAX_VALUE
            if (nextRetry == Long.MAX_VALUE) break
            val wait = (nextRetry - monotonicMillis()).takeIf { nextRetry != Long.MIN_VALUE && it > 0 } ?: 1L
            withTimeoutOrNull(wait) { updates.first { (latest, receipts) -> latest != batch || receipts != seen } }
        }
    }
}
