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
    enum class Lane { RPC, CHAT, DOWNLOAD }
    private class Retired : IOException("Dalapp SSH connection was retired")
    private data class Slot(val sshId: String, val lane: Lane)
    private class Entry<T>(val binding: Binding, val connection: T) {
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
        val slot = Slot(binding.sshId, lane)
        val completion = CompletableDeferred<Unit>()
        val (entry, replaced) = synchronized(guard) {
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
            entry to retired.values
        }
        fun checkCurrent() {
            synchronized(guard) {
                if (closed || slot.sshId in deploying || entries[slot] !== entry) throw Retired()
            }
        }
        try {
            replaced.forEach { it.idle?.cancel(); it.connection.close() }
            // Queue before the failure boundary: a cancelled waiter has not touched this channel.
            return entry.exchange.withLock {
                currentCoroutineContext().ensureActive()
                checkCurrent()
                try {
                    val result = action(entry.connection, ::checkCurrent)
                    checkCurrent()
                    result
                } catch (e: Throwable) {
                    if (e !is Retired) retire(slot, entry)
                    throw e // Never replay a request after dispatch, even if there was no response.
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
                        delay(idleMillis)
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

    private fun retire(slot: Slot, entry: Entry<T>) {
        val retired = synchronized(guard) { if (entries[slot] === entry) entries.remove(slot) else null }
        retired?.let { it.idle?.cancel(); it.connection.close() }
    }

    fun invalidate(matches: (Binding) -> Boolean) {
        val retired = synchronized(guard) {
            entries.filterValues { matches(it.binding) }.also { removed -> removed.keys.forEach(entries::remove) }.values
        }
        retired.forEach { it.idle?.cancel(); it.connection.close() }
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
