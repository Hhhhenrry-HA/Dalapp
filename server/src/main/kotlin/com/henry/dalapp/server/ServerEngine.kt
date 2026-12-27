package com.henry.dalapp.server

import com.henry.dalapp.agent.LlmAdapter
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.host.ClientActions
import com.henry.dalapp.host.ClientDirectory
import com.henry.dalapp.host.HOST_UNPAIR
import com.henry.dalapp.host.OwnerActions
import com.henry.dalapp.host.permits
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HOST_DEFAULT_MODEL
import com.henry.dalapp.host.HOST_SELECT_MODEL
import com.henry.dalapp.host.HostPortraitActions
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.contentDigest
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.CoroutineScope
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Device endpoint. Only authenticated requests can select an assistant or change a grant. */
internal class ServerEngine(
    private val store: ServerStore,
    private val scope: CoroutineScope,
    adapter: LlmAdapter,
    mcpFactory: ServerMcpFactory = TlsServerMcpFactory,
    shell: ServerCommandFactory? = null,
    private val phones: PhoneListener? = null,
    logins: com.henry.dalapp.host.VpsLogins? = null,
    private val onShutdown: () -> Unit = {},
) {
    private val sharing = ServerSharing(store)
    private val inbox = OwnerInbox()
    private val pairingGate = Any()
    private var managerCalls = 0
    private val clients = ClientDirectory(sharing.config.serverId, store.clientRegistry(), logins)
    val serverId get() = sharing.config.serverId
    val paired get() = sharing.config.token.isNotEmpty()
    private val subscriptions = java.util.concurrent.Semaphore(32)
    private val replica = ServerReplica(store, sharing::revokeMemory)
    private val commands = shell?.let(serverPlatform.commands::withShell) ?: serverPlatform.commands
    private val projects = ServerProjects(store, scope, commands)
    private val turn = ServerTurn(store, adapter, ServerMcp(mcpFactory) { sharing.config.mcps }, commands, replica, projects)
    private val portraitStages = ServerPortraitStages()
    private val links = ServerFamilyLinks({ sharing.config.serverId }, store.familyLinkStore(), scope)
    private val assistants = ConcurrentHashMap<String, AssistantLane>()

    init {
        // A reboot never replays a prompt, tool or approval. A deleted identity cannot be reused.
        for (profile in store.assistants()) assistants[profile.id] = lane(profile)
        for ((owner, run) in store.activeRuns()) {
            check(owner in assistants.keys)
            store.finishRun(owner, run, INTERRUPTED, "服务器上的 Dalapp 已重启，未能确认上次任务完成。没有回执的操作需要先核对。",
                requiresReview = run.isOrdinaryPrivateReply)
        }
        for (id in store.retired()) {
            store.files.remove(id)
            store.uploads.discardOwner(id)
        }
        store.uploads.sweepIfDue()
    }

    private fun lane(profile: HostAssistant) = AssistantLane(profile, store, scope, sharing, turn, assistants, portraitStages, links)

    suspend fun runDue(now: Long) {
        portraitStages.expire()
        links.reconcile()
        try { store.uploads.sweepIfDue() }
        catch (e: java.io.IOException) { System.err.println("Upload cleanup failed (${e.javaClass.simpleName}).") }
        try { store.sweepGroupReplica(now) }
        catch (e: java.sql.SQLException) { System.err.println("Group replica cleanup failed (${e.javaClass.simpleName}).") }
        for (lane in assistants.values) {
            try { lane.resumeDue() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { System.err.println("Continuation admission failed (${e.javaClass.simpleName}).") }
        }
        for ((owner, task) in store.due(now)) {
            try { assistants[owner]?.runDue(task, now) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { System.err.println("Task admission failed (${e.javaClass.simpleName}).") }
        }
    }

    suspend fun request(req: HostRequest, peer: HostPeer = HostPeer.PAIRED_DEVICE): HostReply {
        if (req.version != HostWire.VERSION) return error("UNSUPPORTED")
        // A forced SSH bridge is not the account owner's RPC channel. Even a valid pairing token,
        // a fresh unpaired database or a stolen invitation must not cross this boundary.
        if (peer is HostPeer.SshClient) {
            if (!paired || peer.home != serverId || req.token.isNotEmpty()) return error("AUTH")
            if (req == HostRequest("ping")) return HostReply(true, serverId = serverId, restrictedClient = peer.client)
            if (req.serverId != serverId || req.action == ClientActions.JOIN) return error("AUTH")
            val client = if (req.action == ClientActions.CHALLENGE) req.itemId else req.proof?.id
            if (client != peer.client) return error("AUTH")
            return clientRequest(req, viaSsh = true)
        }
        // A signed frame must never fall through to the pairing path, even if it carries a token.
        if (req.proof != null || req.action == ClientActions.CHALLENGE || req.action == ClientActions.JOIN) {
            if (peer == HostPeer.LOCAL_WINDOWS_USER || peer == HostPeer.LAN_PHONE && phones == null || !paired) return error("AUTH")
            return clientRequest(req)
        }
        if ((req.action in OwnerActions.phone || req.action == OwnerActions.CALL) != (req.ownerFrame != null)) return error("INVALID")
        if (req.action in OwnerActions.local && peer != HostPeer.LOCAL_WINDOWS_USER ||
            (req.action in OwnerActions.phone || req.action == HOST_UNPAIR) && peer != HostPeer.LAN_PHONE) return error("AUTH")
        val linkGrant = req.action == com.henry.dalapp.host.FamilyLinkActions.GRANT
        if (req.clientLogin != null && !linkGrant || req.action in ClientActions.vpsManagement && peer != HostPeer.PAIRED_DEVICE) return error("AUTH")
        if (req.clientGrant != null && req.action != ClientActions.CONFIRM && !linkGrant || linkGrant && req.clientGrant == null) return error("INVALID")
        if ((req.action == com.henry.dalapp.host.FamilyLinkActions.INSTALL) != (req.familyLink != null)) return error("INVALID")
        if (req.delegationSource?.imageReceiptDigest != null || req.delegationSource != null && req.action != "send") return error("INVALID")
        if (req.handoff != null && req.action !in setOf("send", "handoff")) return error("INVALID")
        if (req.phoneEdit != null && (req.action != "approve" || !req.approved)) return error("INVALID")
        if (req.defaultModel != null && req.action != HOST_DEFAULT_MODEL) return error("INVALID")
        if (!validGroupRequest(req)) return error("INVALID")
        val workspaceAction = req.action == com.henry.dalapp.host.HOST_WORKSPACE_READ || req.action == com.henry.dalapp.host.HOST_WORKSPACE_WRITE
        if (workspaceAction != (req.workspace != null)) return error("INVALID")
        if ((req.action == "upload") != (req.upload != null) ||
            req.attachments.isNotEmpty() && req.action !in setOf("send", "groupSend", com.henry.dalapp.host.HOST_WORKSPACE_WRITE)) return error("INVALID")
        val privateMemoryAction = req.action == com.henry.dalapp.host.HOST_PRIVATE_MEMORY_READ || req.action == com.henry.dalapp.host.HOST_PRIVATE_MEMORY_WRITE
        if (privateMemoryAction != (req.privateMemory != null) || privateMemoryAction && req.memory != null) return error("INVALID")
        if ((req.action == HostPortraitActions.SAVE) != (req.persona != null) ||
            (req.action in setOf(HostPortraitActions.READ, HostPortraitActions.STAGE)) != (req.portrait != null)) return error("INVALID")
        if (req.project != null && req.action != com.henry.dalapp.host.HostProjectActions.SAVE &&
            req.action != com.henry.dalapp.host.HostProjectActions.REMOVE) return error("INVALID")
        if ((req.action == com.henry.dalapp.host.HostProjectActions.CALL) != (req.projectCall != null)) return error("INVALID")
        if ((req.action == com.henry.dalapp.host.HostRelayActions.SET) != (req.relay != null)) return error("INVALID")
        if (req.action == "ping") return info()
        when (peer) {
            is HostPeer.SshClient -> return error("AUTH")
            HostPeer.PAIRED_DEVICE -> if (!sharing.authenticate(req) { true }) return error("AUTH")
            HostPeer.LAN_PHONE -> {
                val listener = phones ?: return error("AUTH")
                synchronized(pairingGate) {
                    if (!sharing.authenticate(req) { listener.consume(req.text) }) {
                        return error(if (req.action == "pair" && req.serverId == serverId && !paired) "PAIR_CODE" else "AUTH")
                    }
                    if (req.action == HOST_UNPAIR) return unpair(listener)
                    if (req.action !in OwnerActions.phone) managerCalls++
                }
            }
            HostPeer.LOCAL_WINDOWS_USER -> {
                if (req.serverId != serverId || req.token.isNotEmpty() || req.groupId.isNotEmpty() ||
                    req.phoneEdit != null || req.delegationSource != null || req.handoff != null) return error("AUTH")
                if (req.action == com.henry.dalapp.host.LOCAL_PAIRING && phones != null) {
                    // Leaving the QR page for usage-only mode retires only that window's visible
                    // offer. A refreshed offer in another window and any live pairing are untouched.
                    if (req.itemId.isNotEmpty()) {
                        if (req.text.isNotEmpty()) return error("INVALID")
                        phones.consume(req.itemId)
                    }
                    return info().copy(localPairing = phones.pairing(req.text))
                }
                if (req.action == com.henry.dalapp.host.LOCAL_SHUTDOWN) {
                    // The process stops after this reply is written. Unfinished runs read as interrupted on restart.
                    onShutdown()
                    return HostReply(true, serverId = serverId)
                }
                if (req.action !in desktopActions && req.action !in OwnerActions.local) return error("AUTH")
            }
        }
        return try { authenticated(req, peer) } finally {
            if (peer == HostPeer.LAN_PHONE && req.action !in OwnerActions.phone) synchronized(pairingGate) { managerCalls-- }
        }
    }

    private suspend fun authenticated(req: HostRequest, peer: HostPeer): HostReply {
        val reply = when (req.action) {
            in OwnerActions.local -> inbox.local(req)
            in OwnerActions.phone -> inbox.phone(req) { sharing.config.token == req.token }
            in ClientActions.management, in ClientActions.vpsManagement, com.henry.dalapp.host.FamilyLinkActions.GRANT ->
                clients.manage(req) { assistants.values.mapNotNull { it.view?.id }.toSet() }.also { reply ->
                    if (req.action == ClientActions.REVOKE && reply.ok) assistants.values.forEach { it.stopLinkRun(req.itemId) }
                }
            in com.henry.dalapp.host.FamilyLinkActions.issuerManagement -> links.manage(req)
            "pair" -> info()
            in com.henry.dalapp.host.HostProjectActions.all -> projects.request(req)
            com.henry.dalapp.host.HostProjectActions.CALL -> projects.call(req)
            in com.henry.dalapp.host.HostRelayActions.all -> phones?.relay(req)?.copy(serverId = serverId) ?: error("UNSUPPORTED")
            "memoryPull", "memoryPush", "memoryAck" -> replica.request(req)
            "sync", "user", "skill", "mcp", "service", HOST_DEFAULT_MODEL, com.henry.dalapp.host.HOST_COMPACTION_POLICY -> sharing.sync(req)
            "list", OwnerActions.ROSTER -> {
                val forWindow = peer == HostPeer.LOCAL_WINDOWS_USER || req.action == OwnerActions.ROSTER
                val (previews, tasks) = store.rosterRecords()
                val roster = assistants.values.mapNotNull { lane ->
                    val current = lane.view ?: return@mapNotNull null
                    lane.clientView(current.copy(identity = "", soul = "", active = current.active?.withoutApproval(),
                        preview = previews[current.id], latestTask = tasks[current.id],
                        expression = com.henry.dalapp.agent.FriendExpression(voice = current.expression.voice)))
                }.sortedBy { it.id }
                // Token and payload must describe the same sanitized snapshot, including real removals.
                val token = contentDigest(HostWire.json.encodeToString(roster))
                info().copy(assistants = if (req.changeToken == token) emptyList() else roster,
                    changeToken = token, revision = replica.version,
                    desktopServices = if (forWindow) sharing.config.desktopView() else null,
                    // The phone learns its project grants here, so building a turn never connects.
                    projects = if (forWindow) null else store.projects())
            }
            "create" -> synchronized(sharing) {
                if (peer == HostPeer.LOCAL_WINDOWS_USER && req.modelId.isNotEmpty() &&
                    (req.modelGrant == null || sharing.config.grant(req.modelId) != req.modelGrant)) return error("STALE")
                create(req)
            }
            in com.henry.dalapp.host.HostHistoryActions.all -> assistants[req.assistantId]?.request(req) ?: error("NOT_FOUND")
            com.henry.dalapp.host.HOST_CONTEXT_ACTION, com.henry.dalapp.host.HOST_COMPACT_ACTION,
            com.henry.dalapp.host.HOST_GROUP_CONTEXT, com.henry.dalapp.host.HOST_GROUP_COMPACT,
            com.henry.dalapp.host.HOST_GROUP_REPLICA_BEGIN, com.henry.dalapp.host.HOST_GROUP_REPLICA_PAGE,
            com.henry.dalapp.host.HOST_GROUP_REPLICA_COMMIT, com.henry.dalapp.host.HOST_GROUP_ATTACHMENT,
            com.henry.dalapp.host.HOST_TRANSLATE_ACTION, com.henry.dalapp.host.HOST_COMMAND_TAIL,
            "tasks", "taskLog", "schedule", "pauseTask", "resumeTask", "deleteTask", com.henry.dalapp.host.RUN_TASK_NOW,
            "chat", "download", "upload", "handoff", "run", "update", HOST_SELECT_MODEL, "delete", "send", "approve", "stop",
            com.henry.dalapp.host.HOST_WORKSPACE_READ, com.henry.dalapp.host.HOST_WORKSPACE_WRITE,
            com.henry.dalapp.host.HOST_PRIVATE_MEMORY_READ, com.henry.dalapp.host.HOST_PRIVATE_MEMORY_WRITE,
            HostPortraitActions.READ, HostPortraitActions.STAGE, HostPortraitActions.DISCARD, HostPortraitActions.SAVE,
            "delegationLog", "delegationRuns", "cancelContinuations", "groupSend", "groupRun", "groupDelete" -> {
                val lane = assistants[req.assistantId] ?: run {
                    if (req.action == "groupDelete" && validUuid(req.groupId) && req.assistantId in store.retired()) {
                        return HostReply(true, serverId = sharing.config.serverId)
                    }
                    // A permanently retired identity cannot accept even a delayed group send.
                    if ((req.action == "stop" || req.action == "groupRun") && validUuid(req.groupId) &&
                        validUuid(req.runId) && req.assistantId in store.retired()) {
                        return HostReply(true, serverId = sharing.config.serverId,
                            run = HostRun(req.runId, STOPPED, groupId = req.groupId))
                    }
                    return error("NOT_FOUND")
                }
                if (req.action == "delete") {
                    try { lane.delete() } finally {
                        if (lane.view == null) assistants.remove(req.assistantId, lane)
                    }
                } else if (req.action in setOf("chat", "delegationLog", "groupRun") && req.waitMillis > 0) {
                    if (!subscriptions.tryAcquire()) return error("BUSY")
                    try { lane.request(req) } finally { subscriptions.release() }
                } else if (req.action == "send" && req.handoff != null) {
                    val ref = checkNotNull(req.handoff)
                    val source = req.delegationSource ?: return error("INVALID")
                    if (source.assistantId != ref.phoneOwnerId || req.assistantId != ref.targetId ||
                        req.runId != ref.runId || !validUuid(ref.receiptId)) return error("INVALID")
                    lane.request(req.copy(handoff = null, delegationSource = source.copy(imageReceiptDigest = ref.digest)))
                } else lane.request(req)
            }
            else -> error("UNSUPPORTED")
        }
        return if (reply.ok) reply.copy(serverId = sharing.config.serverId) else reply
    }

    /** The pairing gate is held. Client admission takes the directory before sharing, never the
     * opposite order. An idle return poll does not block unpair and cannot cross its token check. */
    private fun unpair(listener: PhoneListener): HostReply {
        if (managerCalls != 0) return error("BUSY")
        val result = synchronized(clients) {
            synchronized(projects) {
                sharing.unpair retire@{
                    val clear = HostRequest(com.henry.dalapp.host.HostRelayActions.CLEAR, serverId)
                    if (listener.relay(clear)?.ok == false) return@retire false
                    clients.retire()
                    links.retire()
                    projects.revokePhone()
                    true
                }
            }
        }
        if (result.ok) {
            replica.resetAfterUnpair()
            inbox.retire()
            listener.pairing("")
        }
        return result
    }

    private suspend fun clientRequest(req: HostRequest, viaSsh: Boolean = false): HostReply {
        if (req.action == ClientActions.JOIN) return clients.join(req)
        if (req.action == ClientActions.CHALLENGE) return clients.challenge(req, viaSsh)
        val grant = clients.authenticate(req, viaSsh) ?: return error("AUTH")
        if (!grant.permits(req)) return error("FORBIDDEN")
        val result = when {
            grant.delegation && req.action == com.henry.dalapp.host.FamilyLinkActions.TARGETS ->
                clients.whileCurrent(grant) { HostReply(true, familyTargets = linkTargets(grant)) } ?: error("AUTH")
            grant.delegation -> assistants[req.assistantId]?.linkRequest(req, clients, grant) ?: error("NOT_FOUND")
            req.action == "list" -> store.clientRoster(req, grant, assistants, sharing.config)
            else -> {
                val lane = assistants[req.assistantId] ?: return error("NOT_FOUND")
                val polling = req.action == "chat" && req.waitMillis > 0
                if (polling && !subscriptions.tryAcquire()) return error("BUSY")
                try { lane.clientRequest(req, clients, grant) } finally { if (polling) subscriptions.release() }
            }
        }
        // In particular, data read before a revocation may not return from a suspended subscription.
        return clients.whileCurrent(grant) { if (result.ok) result.copy(serverId = serverId) else result } ?: error("AUTH")
    }

    private fun info() = HostReply(true, serverId = sharing.config.serverId, protocols = ProviderType.entries.map { it.name })

    /** Only the granted assistants that still exist, with no persona, preview or history. */
    private fun linkTargets(grant: com.henry.dalapp.host.ClientGrant) = grant.assistants.keys.sorted().mapNotNull { id ->
        val current = assistants[id]?.view ?: return@mapNotNull null
        com.henry.dalapp.host.FamilyLinkTarget(current.id, current.name, current.mode, current.active?.status,
            sharing.config.preset(current.modelId) != null)
    }

    private fun create(req: HostRequest): HostReply {
        val id = req.assistantId.ifEmpty { UUID.randomUUID().toString() }
        if (!validUuid(id) || !validPersona(req)) return error("INVALID")
        val config = sharing.config
        if (req.modelId.isEmpty() && req.modelGrant != null) return error("INVALID")
        if (req.modelId.isNotEmpty() && config.preset(req.modelId) == null) return error("MODEL_UNAVAILABLE")
        // No catalog fallback: a missing, ambiguous or reissued grant leaves a perfectly usable empty chat.
        val modelId = req.modelId.ifEmpty {
            config.defaultModel.item?.takeIf { it.grant != null && it.grant == config.grant(it.id) }?.id.orEmpty()
        }
        val profile = HostAssistant(id, req.name.trim(), modelId, req.mode, identity = req.identity, soul = req.soul)
        val lane = assistants.compute(id) { _, current ->
            current ?: if (store.create(profile)) lane(profile) else null
        }
        lane ?: return error("NOT_FOUND")
        val current = lane.view ?: return error("NOT_FOUND")
        // Rechecking the same name-only create after a default change must not rebind the original chat.
        val expected = if (req.modelId.isEmpty()) profile.copy(modelId = current.modelId) else profile
        if (current.copy(active = null) != expected) return error("STALE")
        return HostReply(true, assistants = listOf(lane.clientView(current)))
    }

    companion object {
        private val desktopActions = setOf(
            "list", "create", HOST_SELECT_MODEL, "chat", "run", "send", "approve", "stop", "upload", "download",
            "tasks", "taskLog", "delegationLog", "delegationRuns", "cancelContinuations",
            com.henry.dalapp.host.HOST_CONTEXT_ACTION, com.henry.dalapp.host.HOST_COMPACT_ACTION,
            com.henry.dalapp.host.HOST_WORKSPACE_READ, com.henry.dalapp.host.HOST_WORKSPACE_WRITE,
            com.henry.dalapp.host.HOST_COMMAND_TAIL,
        ) + com.henry.dalapp.host.HostProjectActions.all
        internal const val RUNNING = "RUNNING"
        internal const val APPROVAL = "APPROVAL"
        internal const val SUCCEEDED = "SUCCEEDED"
        internal const val FAILED = "FAILED"
        internal const val STOPPED = "STOPPED"
        internal const val INTERRUPTED = "INTERRUPTED"
        internal const val INTERRUPTED_DETAIL = "运行被中断。没有回执的操作需要先核对。"
        internal fun validPersona(req: HostRequest) = ResidentProfile.validName(req.name) &&
            req.identity.length <= MAX_PROFILE && req.soul.length <= MAX_PROFILE
        internal fun error(code: String) = HostReply(false, error = code)
    }
}
