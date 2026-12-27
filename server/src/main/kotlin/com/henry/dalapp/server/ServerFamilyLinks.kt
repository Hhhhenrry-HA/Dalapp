package com.henry.dalapp.server

import com.henry.dalapp.agent.AssistantAvailability
import com.henry.dalapp.agent.AssistantConnection
import com.henry.dalapp.agent.AssistantWork
import com.henry.dalapp.agent.DelegationBlock
import com.henry.dalapp.agent.DelegationDevice
import com.henry.dalapp.agent.DelegationHandoff
import com.henry.dalapp.agent.DelegationSource
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.agent.delegationText
import com.henry.dalapp.env.ClientLoginKey
import com.henry.dalapp.host.ClientIdentity
import com.henry.dalapp.host.FamilyLinkActions
import com.henry.dalapp.host.FamilyLinkOffer
import com.henry.dalapp.host.FamilyLinkTarget
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.server.ServerEngine.Companion.error
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Longest admitted task text: a delegation title, a blank line and the task. */
internal const val MAX_LINK_TASK_CHARS = 8_200

/** An assistant on a linked host as this host last saw it. */
internal data class RemoteTarget(val link: StoredFamilyLink, val target: FamilyLinkTarget, val availability: AssistantAvailability)

/**
 * Issuer side of family delegation links: setup requested by the managing phone, the remote targets
 * offered to this host's assistants, dispatch, and result reconciliation.
 *
 * A dispatch is retried with the same run id only within this process, because the target admits a
 * run id once per link. After a restart nothing is sent again: outstanding handoffs are only asked
 * for their status, and a run the target confirms missing becomes interrupted.
 */
internal class ServerFamilyLinks(
    private val home: () -> String,
    private val links: ServerFamilyLinkStore,
    private val scope: CoroutineScope,
) {
    private class Offer(val keys: KeyPair, val login: ClientLoginKey, val created: Long)
    private class Dispatch(val link: String, val request: HostRequest)
    private val offers = LinkedHashMap<String, Offer>()
    /** Process state: dispatches still being delivered. Never persisted, so never replayed. */
    private val dispatching = ConcurrentHashMap<Pair<String, String>, Dispatch>()
    /** Process state: last target list per link, shown as unreachable while a link cannot be reached. */
    private val seen = ConcurrentHashMap<String, List<FamilyLinkTarget>>()
    private val reconciling = AtomicBoolean()
    private val lastRound = AtomicLong()

    fun manage(req: HostRequest): HostReply = when (req.action) {
        FamilyLinkActions.LIST -> view()
        FamilyLinkActions.PREPARE -> prepare()
        FamilyLinkActions.INSTALL -> install(req)
        FamilyLinkActions.REMOVE -> remove(req.itemId)
        else -> error("UNSUPPORTED")
    }

    @Synchronized fun retire() {
        offers.clear()
        for (link in links.links()) remove(link.link.id)
    }

    private fun view() = HostReply(true, familyLinks = links.links().map { it.link })

    /** Keys are made here and only their public halves leave. An unused offer lasts this process only. */
    @Synchronized private fun prepare(): HostReply {
        val now = System.nanoTime()
        offers.values.removeIf { now - it.created >= OFFER_LIFETIME_NANOS }
        while (offers.size >= MAX_OFFERS) offers.remove(offers.keys.first())
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val login = ClientLoginKey.generate()
        val id = UUID.randomUUID().toString()
        offers[id] = Offer(keys, login, now)
        return HostReply(true, familyLinkOffer = FamilyLinkOffer(id, ClientIdentity.encode(keys.public), login.publicKey))
    }

    /** The target has already granted the fingerprint. Saving the same link again is a no-op. */
    private fun install(req: HostRequest): HostReply {
        val link = req.familyLink ?: return error("INVALID")
        if (link.route.serverId == home()) return error("INVALID")
        links.links().firstOrNull { it.link.id == link.id }?.let { return if (it.link == link) view() else error("STALE") }
        val offer = synchronized(this) {
            offers[link.id]?.takeIf { System.nanoTime() - it.created < OFFER_LIFETIME_NANOS }
        } ?: return error("STALE")
        val login = if (link.route.sshUser != null) offer.login.encodeForStorage() else null
        val record = try {
            StoredFamilyLink(link, Base64.getEncoder().encodeToString(offer.keys.private.encoded),
                ClientIdentity.encode(offer.keys.public), login?.let(Base64.getEncoder()::encodeToString))
        } finally { login?.fill(0) }
        if (!record.matchesGrant()) return error("INVALID")
        if (!links.insert(record)) return error("STALE")
        synchronized(this) { offers.remove(link.id) }
        return view()
    }

    private fun remove(id: String): HostReply {
        links.remove(id, LinkText.REMOVED)
        dispatching.entries.removeIf { it.value.link == id }
        seen.remove(id)
        return view()
    }

    /** Asks every link for its assistants. An unreachable link keeps its last list, marked unavailable. */
    suspend fun targets(): List<RemoteTarget> = links.links().flatMap { link ->
        val reply = try {
            withTimeoutOrNull(LIST_TIMEOUT_MS) { link.connect { it.request(HostRequest(FamilyLinkActions.TARGETS)) } }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        val listed = reply?.takeIf { it.ok }?.familyTargets?.filter {
            validUuid(it.id) && ResidentProfile.validName(it.name)
        }
        if (listed != null) {
            seen[link.link.id] = listed
            listed.map { RemoteTarget(link, it, AssistantAvailability.observed(AssistantWork.fromLiveRun(it.status),
                AssistantConnection.ONLINE, it.ready)) }
        } else {
            val reason = when (reply?.error) {
                null -> DelegationBlock.SERVER_UNREACHABLE
                "AUTH", "FORBIDDEN" -> DelegationBlock.PAIRING_REQUIRED
                "UNSUPPORTED" -> DelegationBlock.SERVER_INCOMPATIBLE
                else -> DelegationBlock.CONNECTION_UNCONFIRMED
            }
            seen[link.link.id].orEmpty().map {
                RemoteTarget(link, it, AssistantAvailability(AssistantWork.UNKNOWN, AssistantConnection.OFFLINE, reason))
            }
        }
    }

    /**
     * Called after the issuer's receipt committed. Mark the dispatch in flight before its row exists,
     * so reconciliation never asks the target about a run that has not been sent yet.
     */
    fun dispatch(owner: String, issuer: String, item: DelegationHandoff, link: StoredFamilyLink, task: String): HostReply {
        val key = owner to item.id
        val dispatch = Dispatch(link.link.id, HostRequest(FamilyLinkActions.DELEGATE, assistantId = item.targetId,
            runId = item.id, text = delegationText(item.title, task), delegationTitle = item.title,
            delegationSource = DelegationSource(item.id, owner, issuer, DelegationDevice.HOST)))
        dispatching[key] = dispatch
        try {
            links.queue(owner, item.id, link.link.id, item.targetId)
        } catch (e: Exception) {
            dispatching.remove(key, dispatch)
            if (e !is java.sql.SQLException && e !is IllegalStateException) throw e
            return error("NOT_FOUND")
        }
        scope.launch { deliver(key, link, dispatch) }
        return HostReply(true)
    }

    /** Same run id on every attempt: the target admits it once and reports the existing run after that. */
    private suspend fun deliver(key: Pair<String, String>, link: StoredFamilyLink, dispatch: Dispatch) {
        val (owner, id) = key
        try {
            repeat(DISPATCH_ATTEMPTS) {
                if (dispatching[key] !== dispatch || !links.queued(owner, id)) return
                val reply = try {
                    withTimeoutOrNull(REQUEST_TIMEOUT_MS) { link.connect { it.request(dispatch.request) } }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
                when {
                    reply == null -> Unit
                    reply.ok -> {
                        links.report(owner, id, reply.run?.takeIf { it.id == id } ?: HostRun(id, ServerEngine.RUNNING))
                        return
                    }
                    // The outcome is unknown. Reconciliation asks for the status instead of sending again.
                    reply.error == "INTERNAL" -> return
                    else -> {
                        links.report(owner, id, HostRun(id, ServerEngine.FAILED, LinkText.refused(reply.error)))
                        return
                    }
                }
                delay(DISPATCH_RETRY_MS)
            }
        } finally {
            dispatching.remove(key, dispatch)
        }
    }

    /** Status only. Started from the daemon's periodic round; at most one round runs at a time. */
    fun reconcile() {
        val now = System.nanoTime()
        if (now - lastRound.get() < RECONCILE_INTERVAL_NANOS || !reconciling.compareAndSet(false, true)) return
        lastRound.set(now)
        scope.launch {
            try {
                val rows = links.outstanding().filter { !dispatching.containsKey(it.owner to it.id) }
                if (rows.isEmpty()) return@launch
                val records = links.links().associateBy { it.link.id }
                for ((linkId, group) in rows.groupBy { it.link }) {
                    val link = records[linkId] ?: continue
                    try {
                        withTimeoutOrNull(REQUEST_TIMEOUT_MS * group.size) {
                            link.connect { connection ->
                                for (row in group) {
                                    val reply = connection.request(HostRequest(FamilyLinkActions.STATUS,
                                        assistantId = row.target, runId = row.id))
                                    when {
                                        reply.ok -> reply.run?.takeIf { it.id == row.id }?.let { links.report(row.owner, row.id, it) }
                                        reply.error in GONE -> links.report(row.owner, row.id,
                                            HostRun(row.id, ServerEngine.INTERRUPTED, LinkText.LOST))
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* Unreachable now; ask again next round. */ }
                }
            } finally {
                reconciling.set(false)
            }
        }
    }

    /** Result details the issuer's assistant and the owner read on the handoff card. */
    private object LinkText {
        const val REMOVED = "委托链接已移除，无法再取回结果。没有回执的操作需要先到对方主机核对。"
        const val LOST = "对方主机找不到这项委托或已不再允许查看，未能取回结果。没有回执的操作需要先到对方主机核对。"
        fun refused(code: String) = when (code) {
            "BUSY" -> "接手助手正在忙，未开始执行。"
            "MODEL_UNAVAILABLE", "STALE" -> "接手助手的模型暂时不可用，未开始执行。"
            "AUTH", "FORBIDDEN" -> "委托链接已失效，未开始执行。"
            "NOT_FOUND" -> "接手助手已不在对方主机上，未开始执行。"
            else -> "对方主机没有接受这项委托，未开始执行。"
        }
    }

    private companion object {
        const val MAX_OFFERS = 4
        const val OFFER_LIFETIME_NANOS = 10 * 60 * 1_000_000_000L
        const val LIST_TIMEOUT_MS = 15_000L
        const val REQUEST_TIMEOUT_MS = 60_000L
        const val DISPATCH_ATTEMPTS = 12
        const val DISPATCH_RETRY_MS = 10_000L
        const val RECONCILE_INTERVAL_NANOS = 10 * 1_000_000_000L
        val GONE = setOf("NOT_FOUND", "AUTH", "FORBIDDEN")
    }
}
