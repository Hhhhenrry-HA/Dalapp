package com.henry.dalapp.server

import com.henry.dalapp.agent.LlmAdapter
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.host.HostAssistant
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
    shell: ServerCommandFactory = LinuxCommands,
) {
    private val sharing = ServerSharing(store)
    private val subscriptions = java.util.concurrent.Semaphore(32)
    private val replica = ServerReplica(store, sharing::revokeMemory)
    private val turn = ServerTurn(store, adapter, ServerMcp(mcpFactory) { sharing.config.mcps }, shell, replica)
    private val portraitStages = ServerPortraitStages()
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

    private fun lane(profile: HostAssistant) = AssistantLane(profile, store, scope, sharing, turn, assistants, portraitStages)

    suspend fun runDue(now: Long) {
        portraitStages.expire()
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

    suspend fun request(req: HostRequest): HostReply {
        if (req.version != HostWire.VERSION) return error("UNSUPPORTED")
        if (req.delegationSource?.imageReceiptDigest != null || req.delegationSource != null && req.action != "send") return error("INVALID")
        if (req.handoff != null && req.action !in setOf("send", "handoff")) return error("INVALID")
        if (req.phoneEdit != null && (req.action != "approve" || !req.approved)) return error("INVALID")
        if (!validGroupRequest(req)) return error("INVALID")
        val workspaceAction = req.action == com.henry.dalapp.host.HOST_WORKSPACE_READ || req.action == com.henry.dalapp.host.HOST_WORKSPACE_WRITE
        if (workspaceAction != (req.workspace != null)) return error("INVALID")
        if ((req.action == "upload") != (req.upload != null) ||
            req.attachments.isNotEmpty() && req.action !in setOf("send", "groupSend", com.henry.dalapp.host.HOST_WORKSPACE_WRITE)) return error("INVALID")
        val privateMemoryAction = req.action == com.henry.dalapp.host.HOST_PRIVATE_MEMORY_READ || req.action == com.henry.dalapp.host.HOST_PRIVATE_MEMORY_WRITE
        if (privateMemoryAction != (req.privateMemory != null) || privateMemoryAction && req.memory != null) return error("INVALID")
        if ((req.action == HostPortraitActions.SAVE) != (req.persona != null) ||
            (req.action in setOf(HostPortraitActions.READ, HostPortraitActions.STAGE)) != (req.portrait != null)) return error("INVALID")
        if (req.action == "ping") return info()
        if (!sharing.authenticate(req)) return error("AUTH")
        val reply = when (req.action) {
            "pair" -> info()
            "memoryPull", "memoryPush", "memoryAck" -> replica.request(req)
            "sync", "user", "skill", "mcp", "service", com.henry.dalapp.host.HOST_COMPACTION_POLICY -> sharing.sync(req)
            "list" -> {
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
                    changeToken = token, revision = replica.version)
            }
            "create" -> create(req)
            in com.henry.dalapp.host.HostHistoryActions.all -> assistants[req.assistantId]?.request(req) ?: error("NOT_FOUND")
            com.henry.dalapp.host.HOST_CONTEXT_ACTION, com.henry.dalapp.host.HOST_COMPACT_ACTION,
            com.henry.dalapp.host.HOST_GROUP_CONTEXT, com.henry.dalapp.host.HOST_GROUP_COMPACT,
            com.henry.dalapp.host.HOST_GROUP_REPLICA_BEGIN, com.henry.dalapp.host.HOST_GROUP_REPLICA_PAGE,
            com.henry.dalapp.host.HOST_GROUP_REPLICA_COMMIT, com.henry.dalapp.host.HOST_GROUP_ATTACHMENT,
            com.henry.dalapp.host.HOST_TRANSLATE_ACTION,
            "tasks", "taskLog", "schedule", "pauseTask", "resumeTask", "deleteTask", com.henry.dalapp.host.RUN_TASK_NOW,
            "chat", "download", "upload", "handoff", "run", "update", "delete", "send", "approve", "stop",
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

    private fun info() = HostReply(true, serverId = sharing.config.serverId, protocols = ProviderType.entries.map { it.name })

    private fun create(req: HostRequest): HostReply {
        val id = req.assistantId.ifEmpty { UUID.randomUUID().toString() }
        if (!validUuid(id) || !validPersona(req)) return error("INVALID")
        val profile = HostAssistant(id, req.name.trim(), req.modelId, req.mode, identity = req.identity, soul = req.soul)
        if (sharing.config.preset(profile.modelId) == null) return error("MODEL_UNAVAILABLE")
        val lane = assistants.compute(id) { _, current ->
            current ?: if (store.create(profile)) lane(profile) else null
        }
        lane ?: return error("NOT_FOUND")
        val current = lane.view ?: return error("NOT_FOUND")
        if (current.copy(active = null) != profile) return error("STALE")
        return HostReply(true, assistants = listOf(lane.clientView(current)))
    }

    companion object {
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
