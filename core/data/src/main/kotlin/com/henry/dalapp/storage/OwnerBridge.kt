package com.henry.dalapp.storage

import com.henry.dalapp.host.*
import com.henry.dalapp.session.GenerationState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** A route follows the pairing, not its current IP, revision or reachability. No credentials
 * are sent to another device. The phone is the only holder of the complete pairing graph. */
internal data class OwnerPeer(val id: String, val server: String, val token: String, val key: String, val name: String, val lan: Boolean) {
    override fun toString() = "OwnerPeer($id)"
}

internal fun Pairing.ownerPeer() = if (paired && unified && removal == null)
    OwnerPeer(sshId, serverId, token, key, name, isLan) else null

/** One return path per paired computer, over LAN or the already configured relay. No listener
 * on the phone and no transfer of the VPS login. Results never become persistent messages here. */
internal class OwnerBridge(
    private val repo: DalappRepository, turns: PhoneTurns, private val generation: GenerationState,
    private val saved: StateFlow<Map<String, Pairing>>, private val disk: Mutex,
    private val phoneId: () -> String, private val storageReady: () -> Boolean,
    private val exchange: suspend (OwnerPeer, OwnerPeer, HostRequest) -> HostReply,
) {
    private val chats = PhoneChats(repo, turns)
    private val rights = ClientRights(send = true, approve = true, stop = true)
    private fun current(peer: OwnerPeer) = storageReady() && saved.value[peer.id]?.ownerPeer() == peer

    suspend fun observe() = coroutineScope {
        val jobs = mutableMapOf<OwnerPeer, Job>()
        saved.map { rows -> rows.values.mapNotNull { it.ownerPeer() }.filter { it.lan }.toSet() }
            .distinctUntilChanged().collect { windows ->
                for (old in jobs.keys - windows) jobs.remove(old)?.cancel()
                for (source in windows) jobs.getOrPut(source) { launch { serve(source) } }
            }
    }

    private suspend fun serve(source: OwnerPeer) = coroutineScope {
        val routes = mutableMapOf<OwnerPeer, OwnerHome>()
        var phone: OwnerHome? = null
        val slots = Semaphore(8)
        while (isActive && current(source)) {
            // Do not take a queued write until a worker can handle it. Otherwise the local
            // caller can time out while this phone is still waiting for another chat to finish.
            slots.acquire()
            var dispatched = false
            try {
                if (!current(source)) break
                val local = phone ?: OwnerHome(phoneId(), "手机", UUID.randomUUID().toString(), phone = true).also { phone = it }
                val peers = saved.value.values.mapNotNull { it.ownerPeer() }.filter { it != source && it.server != local.server }
                routes.keys.retainAll(peers.toSet())
                for (peer in peers) routes.getOrPut(peer) { OwnerHome(peer.server, peer.name, UUID.randomUUID().toString()) }
                val homes = listOf(local) + routes.values
                val poll = HostRequest(OwnerActions.POLL, ownerFrame = OwnerFrame(homes = homes))
                val call = exchange(source, source, poll).ownerFrame ?: continue
                val home = homes.singleOrNull { it.access == call.access } ?: continue
                val target = routes.entries.singleOrNull { it.value == home }?.key
                if (target == null && home != local) continue
                launch {
                    try {
                        if (!current(source) || target != null && !current(target)) return@launch
                        val response = try {
                            val op = call.operation()
                            if (target == null) phoneRequest(source, home, op)
                            else exchange(source, target, op)
                        } catch (e: HostFailure) {
                            // A host may have committed a write before failing to encode its response.
                            val unknown = e.code == "INTERNAL" || e.code == "RESPONSE_TOO_LARGE"
                            HostReply(false, if (unknown) OwnerActions.UNKNOWN else e.code)
                        } catch (_: Exception) { ensureActive(); HostReply(false, OwnerActions.UNKNOWN) }
                        if (!current(source) || target != null && !current(target)) return@launch
                        exchange(source, source, HostRequest(OwnerActions.RESULT, ownerFrame = call.answer(response)))
                    } catch (_: Exception) {
                        // The window checks the original run id after a lost receipt; never replay a write.
                        ensureActive()
                    }
                }.invokeOnCompletion { slots.release() }
                dispatched = true
            } catch (_: Exception) {
                ensureActive()
                delay(5_000)
            } finally {
                if (!dispatched) slots.release()
            }
        }
    }

    private suspend fun phoneRequest(source: OwnerPeer, home: OwnerHome, op: HostRequest): HostReply {
        val owner = op.assistantId
        val residents = repo.phoneResidents()
        if (op.action != "list" && owner !in residents) return HostReply(false, "NOT_FOUND")
        if (op.action == "upload" || op.action == "download" || op.userGrant != null) return HostReply(false, "FORBIDDEN")
        // Keep the receipt namespace stable across reconnection, but not across a new pairing.
        val client = contentDigest("owner:${source.server}:${source.token}")
        val lease = PhoneLease(client, residents.mapValues { rights }, residents[owner], null) { block ->
            disk.withLock {
                if (!current(source)) return@withLock HostReply(false, "AUTH")
                val live = repo.phoneResidents()
                if (owner.isEmpty() && live != residents || owner.isNotEmpty() && live[owner] != residents[owner])
                    HostReply(false, "NOT_FOUND") else block()
            }
        }
        val reply = if (op.action == HOST_SELECT_MODEL) chats.select(lease, op, generation) else chats.request(lease, op)
        return lease.admit { reply.copy(serverId = home.server) }
    }
}
