package com.henry.dalapp.storage

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.IOException

/** Distinct exec channels share a login only while the full pairing binding matches. */
internal class DalappConnectionPool<T : Closeable>(
    private val scope: CoroutineScope,
    private val idleMillis: Long = 25_000L,
) {
    data class Binding(val sshId: String, val endpoint: String, val key: String, val serverId: String, val token: String) {
        override fun toString() = "DalappBinding($sshId)"
    }
    /** PROJECT carries a phone assistant's file and command calls, apart from management and chat. */
    enum class Lane { RPC, CONTROL, CHAT, DOWNLOAD, DISCOVERY, PROJECT, OWNER_POLL, OWNER_RESULT }
    private class Retired : IOException("Dalapp SSH connection was retired")
    private data class Slot(val sshId: String, val lane: Lane)
    private class Entry<T>(val binding: Binding, var connection: T?) {
        val exchange = Mutex()
        var users = 0
        var idle: Job? = null
    }

    private val guard = Any()
    private val entries = mutableMapOf<Slot, Entry<T>>()
    private val active = mutableMapOf<String, MutableSet<CompletableDeferred<Unit>>>()
    private val deploying = mutableSetOf<String>()
    private var closed = false

    init {
        require(idleMillis > 0)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally {
                synchronized(guard) { closed = true }
                invalidate { true }
            }
        }
    }

    suspend fun <R> use(
        binding: Binding, lane: Lane, open: (sibling: T?) -> T,
        action: suspend (T, checkCurrent: () -> Unit) -> R,
    ): R {
        val completion = CompletableDeferred<Unit>()
        val (slot, entry, replaced) = synchronized(guard) {
            // Select and reserve in one critical section: another RPC must not slip in between.
            val rpc = Slot(binding.sshId, Lane.RPC)
            val slot = if (lane == Lane.CONTROL && entries[rpc]?.let {
                    it.binding == binding && it.users == 0 && it.connection != null
                } == true) rpc else Slot(binding.sshId, lane)
            check(!closed && slot.sshId !in deploying)
            val previous = entries[slot]?.takeIf { it.binding == binding }
            val entry = previous ?: Entry(binding, open(entries.values.firstOrNull { it.binding == binding }?.connection))
            val retired = entries.filter { (key, value) -> key.sshId == slot.sshId && value.binding != binding }
            retired.keys.forEach(entries::remove)
            entries[slot] = entry
            entry.idle?.cancel()
            entry.idle = null
            entry.users++
            active.getOrPut(slot.sshId) { mutableSetOf() }.add(completion)
            Triple(slot, entry, retired.values)
        }
        fun checkCurrent() {
            synchronized(guard) {
                if (closed || slot.sshId in deploying || entries[slot] !== entry) throw Retired()
            }
        }
        try {
            replaced.forEach { it.idle?.cancel(); it.connection?.close() }
            return entry.exchange.withLock {
                currentCoroutineContext().ensureActive()
                checkCurrent()
                val connection = synchronized(guard) {
                    checkCurrent()
                    entry.connection ?: open(entries.values.firstOrNull { it.binding == binding && it !== entry }?.connection)
                        .also { entry.connection = it }
                }
                try {
                    val result = action(connection, ::checkCurrent)
                    checkCurrent()
                    result
                } catch (error: Throwable) {
                    // Keep the entry as the queue's identity, but never let a later waiter use
                    // a channel whose response/dispatch state is unknown. It may reopen only
                    // while this entry remains current; explicit invalidation removes the queue.
                    val close = synchronized(guard) {
                        if (entries[slot] === entry && entry.connection === connection) {
                            entry.connection = null
                            true
                        } else false
                    }
                    if (close) connection.close()
                    throw error
                }
            }
        } finally {
            synchronized(guard) {
                active[slot.sshId]?.let { users ->
                    users.remove(completion)
                    if (users.isEmpty()) active.remove(slot.sshId)
                }
                entry.users--
                if (entry.users == 0 && entries[slot] === entry) {
                    entry.idle = scope.launch {
                        delay(if (slot.lane == Lane.DISCOVERY) DISCOVERY_IDLE_MS + idleMillis else idleMillis)
                        expire(slot, entry, currentCoroutineContext()[Job])
                    }
                }
            }
            completion.complete(Unit)
        }
    }

    private fun expire(slot: Slot, entry: Entry<T>, timer: Job?) {
        val expired = synchronized(guard) {
            // A canceled timer from an earlier idle period must not evict a newly-idle entry.
            if (entries[slot] === entry && entry.users == 0 && entry.idle === timer) {
                entries.remove(slot)
            } else null
        }
        expired?.connection?.close()
    }

    fun invalidate(matches: (Binding) -> Boolean) {
        val retired = synchronized(guard) {
            entries.filterValues { matches(it.binding) }.also { removed -> removed.keys.forEach(entries::remove) }.values
        }
        retired.forEach { it.idle?.cancel(); it.connection?.close() }
    }

    /** Reject new reads, drain started execs (which hold the remote shared flock), then deploy unpooled. */
    suspend fun <R> exclusive(sshId: String, action: suspend () -> R): R {
        val underway = synchronized(guard) {
            check(!closed && deploying.add(sshId))
            active[sshId].orEmpty().toList()
        }
        try {
            underway.joinAll()
            invalidate { it.sshId == sshId }
            return action()
        } finally {
            try { invalidate { it.sshId == sshId } }
            finally { synchronized(guard) { deploying.remove(sshId) } }
        }
    }
}
