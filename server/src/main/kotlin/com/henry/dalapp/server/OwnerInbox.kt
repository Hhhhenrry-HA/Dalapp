package com.henry.dalapp.server

import com.henry.dalapp.host.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** In-memory rendezvous only. Exactly one poll can take a call; a disconnect after take is an
 * unknown outcome, never permission to enqueue the write again. No monitor spans a network wait. */
internal class OwnerInbox(private val now: () -> Long = System::nanoTime) {
    private class Pending(val frame: OwnerFrame) {
        var taken = false
        val result = CompletableDeferred<OwnerFrame?>()
    }
    private var homes = emptyList<OwnerHome>()
    private var lastSeen = 0L
    private val waiting = linkedMapOf<String, Pending>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Synchronized private fun replace(next: List<OwnerHome>) {
        homes = next
        for (call in waiting.values) if (next.none { it.access == call.frame.access }) call.result.complete(null)
    }

    @Synchronized fun retire() { replace(emptyList()); wake.trySend(Unit) }

    // Silence is not a withdrawal. Block calls and discard outstanding work without telling the
    // desktop to erase a draft. Only a fresh roster (or unpair) can remove a route.
    private fun expired(): Boolean {
        if (homes.isEmpty() || now() - lastSeen <= 30_000_000_000L) return false
        waiting.values.forEach { it.result.complete(null) }
        return true
    }

    suspend fun local(req: HostRequest): HostReply {
        if (req.action == OwnerActions.HOMES) return synchronized(this) {
            if (expired()) HostReply(false, "OFFLINE") else HostReply(true, ownerFrame = OwnerFrame(homes = homes))
        }
        val frame = req.ownerFrame ?: return HostReply(false, "INVALID")
        if (frame.id.isNotEmpty() || frame.homes.isNotEmpty() || runCatching { frame.operation() }.isFailure)
            return HostReply(false, "FORBIDDEN")
        val call = Pending(frame.copy(id = UUID.randomUUID().toString()))
        synchronized(this) {
            if (expired()) return HostReply(false, "OFFLINE")
            if (homes.none { it.access == frame.access }) return HostReply(false, "AUTH")
            if (waiting.size >= 16) return HostReply(false, "BUSY")
            waiting[call.frame.id] = call
            wake.trySend(Unit)
        }
        try {
            val result = withTimeoutOrNull(35_000) { call.result.await() }
            return synchronized(this) {
                if (result == null || expired() || homes.none { it.access == frame.access }) HostReply(false, OwnerActions.UNKNOWN)
                else HostReply(true, ownerFrame = result)
            }
        } finally { synchronized(this) { waiting.remove(call.frame.id) } }
    }

    suspend fun phone(req: HostRequest, current: () -> Boolean): HostReply {
        val frame = req.ownerFrame ?: return HostReply(false, "INVALID")
        synchronized(this) {
            if (!current()) return HostReply(false, "AUTH")
            if (req.action == OwnerActions.RESULT) {
                val call = waiting[frame.id] ?: return HostReply(false, "STALE")
                if (!call.taken || call.frame.access != frame.access || frame.payload == null || frame.homes.isNotEmpty() ||
                    expired() || homes.none { it.access == frame.access } || !call.result.complete(frame)) return HostReply(false, "STALE")
                return HostReply(true)
            }
            val next = frame.homes
            if (frame.payload != null || frame.id.isNotEmpty() || frame.access.isNotEmpty() ||
                next.map { it.server }.distinct().size != next.size || next.map { it.access }.distinct().size != next.size ||
                next.any { !validUuid(it.server) || !validUuid(it.access) || it.server == req.serverId || it.name.isBlank() })
                return HostReply(false, "INVALID")
            expired() // An old queued write must never be picked up when the phone comes back.
            lastSeen = now()
            replace(next)
        }
        val work = withTimeoutOrNull(10_000L) {
            var selected: OwnerFrame? = null
            while (selected == null) {
                synchronized(this@OwnerInbox) {
                    if (!current() || homes != frame.homes) return@withTimeoutOrNull null
                    val call = waiting.values.firstOrNull { !it.taken && !it.result.isCompleted }
                    if (call != null) { call.taken = true; selected = call.frame }
                }
                if (selected == null) wake.receive()
            }
            selected
        }
        return if (current()) HostReply(true, ownerFrame = work) else HostReply(false, "AUTH")
    }
}
