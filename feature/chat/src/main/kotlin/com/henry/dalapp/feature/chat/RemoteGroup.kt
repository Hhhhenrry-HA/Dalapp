package com.henry.dalapp.feature.chat

import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.GroupOutput
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.env.SshHostChanged
import com.henry.dalapp.env.SshHostUnverified
import com.henry.dalapp.host.*
import com.henry.dalapp.storage.GroupStore
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.HostedModel
import com.henry.dalapp.storage.PendingGroupRun
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.approveGroupGuests
import com.henry.dalapp.storage.readGroupGuestPortrait
import com.henry.dalapp.storage.uploadAttachments
import com.henry.dalapp.storage.summaryModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal open class GroupIssue(val reason: String) : Exception(reason)
internal class GroupDeliveryTooLong(reason: String) : GroupIssue(reason)

private val groupTerminalStatuses = setOf("SUCCEEDED", "FAILED", "STOPPED", "INTERRUPTED")

/** A stop can overtake a successful server commit. Neither its text nor its routing survives the stop. */
internal fun PendingGroupRun.recoveryOffer(state: HostRun): GroupOutput? {
    check(state.id == runId && state.groupId == groupId && state.status in groupTerminalStatuses)
    if (compacting || state.compacting || !stopping && state.status == "SUCCEEDED") return null
    val files = state.groupOutput?.attachments?.takeIf { it.isNotEmpty() && it.validGroupMedia() } ?: return null
    return GroupOutput("", emptyList(), triggerId, files)
}

/** Persist only the identity needed to query an uncertain remote write. Never replay a send. */
internal class RemoteGroup(
    private val resources: android.content.res.Resources,
    private val fleet: HostFleet, private val store: GroupStore, private val confirmations: GroupReplicaConfirmations,
    private val repository: DalappRepository,
) {
    private val attachments = repository.attachmentStore
    private fun device(key: HostedId) = fleet.devices.value.values.singleOrNull { it.paired && it.serverId == key.server }
        ?: throw GroupIssue("找不到原设备，请检查配对。")

    private suspend fun availableForNewOperation(key: HostedId): HostDevice {
        val cached = device(key)
        if (cached.hasCurrentRoster) return cached
        val refreshed = try {
            fleet.ensureAvailable(cached.sshId)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw e.groupConnectionIssue() }
        if (!refreshed.paired || refreshed.serverId != key.server) throw GroupIssue("找不到原设备，请检查配对。")
        return refreshed
    }

    private fun Exception.groupConnectionIssue() = GroupIssue(when (this) {
        is SshHostChanged, is SshHostUnverified -> "无法验证原设备身份，请在设备管理中核对。"
        is HostFailure -> when (code) {
            "AUTH" -> "原设备未通过验证，请检查配对。"
            "OUTDATED", "UNSUPPORTED" -> "原设备版本不匹配，请检查手机和服务器更新。"
            else -> "原设备未接受请求，请检查设备和好友授权。"
        }
        else -> "暂时无法连接原设备，请稍后重试。"
    })

    // Serialize uploads of the same public prefix on one host, not model turns or other hosts.
    private val routes = mutableMapOf<Pair<String, String>, Mutex>()
    private fun route(id: String, server: String) = synchronized(routes) { routes.getOrPut(id to server) { Mutex() } }

    suspend fun manage(thread: GroupThread, block: suspend () -> Unit) {
        val locks = thread.profile.members.mapNotNull { HostedId.parse(it.id)?.server }.distinct().sorted().map { route(thread.id, it) }
        var acquired = 0
        try {
            for (lock in locks) { lock.lock(); acquired++ }
            block()
        } finally {
            while (acquired > 0) locks[--acquired].unlock()
        }
    }

    suspend fun sync(thread: GroupThread, key: HostedId): HostGroupRef = withContext(Dispatchers.IO) {
        val prepared = lazy { prepareGroupReplica(thread) }
        try {
            checkNotNull(commitReplica(thread, key, prepared, background = false) { store.readSyncSnapshot(thread.id, null) })
        } catch (e: CancellationException) { throw e }
        catch (e: DeviceReplicaInterrupted) { throw (e.failure as? GroupIssue ?: e.failure.groupConnectionIssue()) }
        catch (e: HostFailure) {
            throw if (e.code == "STALE_GROUP_HISTORY") GroupIssue("两端群记录不一致，请检查原设备和恢复记录。")
                else e.groupConnectionIssue()
        } catch (_: IllegalArgumentException) {
            throw GroupIssue("群消息无法同步，请检查单条消息的大小。")
        } catch (e: GroupIssue) { throw e }
        catch (e: Exception) { throw e.groupConnectionIssue() }
    }

    suspend fun syncBackground(thread: GroupThread, keys: List<HostedId>): ReplicaBatchResult = withContext(Dispatchers.IO) {
        val prepared = lazy { prepareGroupReplica(thread) }
        var previous: GroupStore.SyncSnapshot? = null
        for (key in keys) {
            try {
                commitReplica(thread, key, prepared, background = true) {
                    store.readSyncSnapshot(thread.id, previous).also { previous = it }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: DeviceReplicaInterrupted) { return@withContext ReplicaBatchResult.DEVICE_INTERRUPTED }
            catch (_: Exception) { /* No confirmation for this recipient; continue with the others. */ }
        }
        ReplicaBatchResult.COMPLETE
    }

    private class DeviceReplicaInterrupted(val failure: Exception) : Exception(failure)

    private suspend fun commitReplica(
        thread: GroupThread, key: HostedId, prepared: Lazy<PreparedGroupReplica>, background: Boolean,
        readSnapshot: suspend () -> GroupStore.SyncSnapshot?,
    ): HostGroupRef? = route(thread.id, key.server).withLock {
        val host = try { device(key) } catch (e: GroupIssue) { throw DeviceReplicaInterrupted(e) }
        val snapshot = readSnapshot() ?: throw GroupIssue("群聊已删除。")
        val current = snapshot.thread.events
        if (current.first().id != thread.events.first().id || key.key !in snapshot.memberIds ||
            current.getOrNull(thread.events.lastIndex)?.id != thread.events.last().id) {
            throw GroupIssue("群记录已变化，请刷新后重试。")
        }
        if (background && confirmations.confirmed(thread, key)) return@withLock null
        val ref = prepared.value.sync(key.server, key.assistant) { request ->
            try { fleet.request(host.sshId, request) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (e is java.io.IOException || e is HostFailure && e.code in setOf("AUTH", "OUTDATED", "UNAVAILABLE", "UNSUPPORTED") ||
                    e !is HostFailure && fleet.devices.value[host.sshId]?.online != true) {
                    throw DeviceReplicaInterrupted(e)
                }
                throw e
            }
        }
        confirmations.confirm(thread, key)
        ref
    }

    private fun DeliverResponseConfig.forRemote(model: HostedModel): DeliverResponseConfig? {
        if (!enabled || model.draftPreset?.supportsTools != true) return null
        if (workRequirements.orEmpty().length > HostWire.MAX_CHAT_CHARS) {
            throw GroupDeliveryTooLong(resources.getString(R.string.group_delivery_requirements_limit, HostWire.MAX_CHAT_CHARS))
        }
        return this
    }

    suspend fun context(thread: GroupThread, key: HostedId, confirmed: GroupCompaction?, delivery: DeliverResponseConfig): GroupMemberContext {
        val host = availableForNewOperation(key)
        val member = host.assistants.singleOrNull { it.id == key.assistant } ?: throw GroupIssue("这位成员已不在原设备上。")
        val profiles = repository.getProviderProfiles()
        val models = host.models(profiles)
        val model = models.singleOrNull { it.id == member.modelId }
            ?: throw GroupIssue(resources.getString(R.string.hosted_group_model_missing))
        val groupDelivery = delivery.forRemote(model)
        val policy = host.compactionPolicy(repository.preferences.settings.first(), profiles)
        val target = policy.summaryModel(model, models)?.let { GroupCompaction(policy, it.id, it.name, it.service, grant = it.grant) }
        if (confirmed != null && confirmed != target) throw GroupIssue(resources.getString(R.string.group_compact_changed))
        val ref = sync(thread, key)
        val request = HostRequest(HOST_GROUP_CONTEXT, key.server, assistantId = key.assistant, groupId = thread.id,
            groupRef = ref, modelId = model.id, modelGrant = model.grant, revision = member.revision, groupDelivery = groupDelivery)
        if (confirmed != null) {
            val pending = PendingGroupRun(thread.id, key.key, UUID.randomUUID().toString(), thread.events.last().id, compacting = true)
            admit(host.sshId, pending, request.copy(action = HOST_GROUP_COMPACT, runId = pending.runId, compaction = confirmed.policy))
            await(pending, {}, sharedChannel = false) { false }
        }
        return try {
            val context = checkNotNull(fleet.request(host.sshId, request).context)
            context.forMember(target, policy)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw e.groupConnectionIssue() }
    }

    suspend fun delete(id: String, key: HostedId) {
        fleet.request(device(key).sshId, HostRequest("groupDelete", key.server, assistantId = key.assistant, groupId = id))
    }

    suspend fun publish(run: PendingGroupRun, event: GroupEvent) {
        val key = checkNotNull(HostedId.parse(run.memberId))
        val ssh = device(key).sshId
        store.publishHosted(run, event) { request ->
            checkNotNull(fleet.request(ssh, HostRequest("download", key.server, assistantId = key.assistant, download = request)).file)
        }
    }

    suspend fun start(input: GroupInput, delivery: DeliverResponseConfig, progress: (Long, Long) -> Unit): PendingGroupRun {
        val key = checkNotNull(HostedId.parse(input.memberId))
        val host = availableForNewOperation(key)
        val member = host.assistants.singleOrNull { it.id == key.assistant } ?: throw GroupIssue("这位成员已不在原设备上。")
        val model = host.models(fleet.profiles.value).singleOrNull { it.id == member.modelId }
            ?: throw GroupIssue(resources.getString(R.string.hosted_group_model_missing))
        val groupDelivery = delivery.forRemote(model)
        val pending = PendingGroupRun(input.thread.id, input.memberId, UUID.randomUUID().toString(), input.triggerId)
        val ref = sync(input.thread, key)
        val files = input.authorizedAttachments()
        val refs = if (files.isEmpty()) emptyList() else try {
            fleet.uploadAttachments(host.sshId, key.server, key.assistant, pending.runId, files, progress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw GroupIssue("本轮附件未完整送达，该成员未开始回复。请检查文件和原设备后再发送。")
        }
        val req = HostRequest("groupSend", key.server, assistantId = key.assistant, groupId = pending.groupId,
            runId = pending.runId, groupRef = ref, itemId = input.triggerId, modelId = model.id, modelGrant = model.grant,
            mode = member.mode, attachments = refs, groupDelivery = groupDelivery)
        return admit(host.sshId, pending, req)
    }

    private suspend fun admit(ssh: String, pending: PendingGroupRun, req: HostRequest): PendingGroupRun {
        store.track(pending)
        try {
            fleet.request(ssh, req)
        } catch (e: CancellationException) { throw e }
        catch (e: HostFailure) {
            if (e.code in setOf("BUSY", "STALE", "STALE_GROUP_HISTORY", "MODEL_UNAVAILABLE", "NOT_FOUND", "INVALID", "FILE_UNAVAILABLE",
                    "NO_COMPACTION", "COMPACTION_STALE", "COMPACTION_UNAVAILABLE")) {
                store.forget(pending.runId)
                throw GroupIssue(when (e.code) {
                    "COMPACTION_STALE" -> resources.getString(if (pending.compacting) R.string.group_compact_changed else R.string.context_policy_pending)
                    "COMPACTION_UNAVAILABLE" -> resources.getString(R.string.context_model_unavailable)
                    "MODEL_UNAVAILABLE" -> resources.getString(R.string.hosted_group_model_missing)
                    "NO_COMPACTION" -> "暂时没有可压缩的早期内容。"
                    "BUSY" -> resources.getString(DesignR.string.status_busy)
                    "STALE_GROUP_HISTORY" -> "群记录与服务器已有工作不一致，未开始新任务。"
                    "FILE_UNAVAILABLE" -> "服务器无法读取本轮附件，该成员未开始回复。请检查文件和原设备后再发送。"
                    else -> resources.getString(R.string.hosted_group_unavailable)
                })
            }
            throw e
        }
        return pending
    }

    private suspend fun stop(run: PendingGroupRun, ssh: String, base: HostRequest): HostRun {
        val reply = fleet.request(ssh, base.copy(action = "stop"))
        return checkNotNull(reply.run).also { check(it.id == run.runId && it.groupId == run.groupId) }
    }

    /** Cancelling a running round must not open an approval or erase its recoverable media. */
    suspend fun settleStop(run: PendingGroupRun, sharedChannel: Boolean): Boolean {
        check(run.stopping)
        return await(run, {}, sharedChannel, settleStop = true) { error("Stop settlement cannot request approval") } == null
    }

    private data class GuestReview(val creation: String, val speaker: com.henry.dalapp.agent.GroupMember,
                                   val people: List<com.henry.dalapp.agent.GroupMember>) {
        fun external(key: HostedId): List<com.henry.dalapp.agent.GroupMember> {
            val ids = crossHostGuests(key, people.map { it.id }).toSet()
            return people.filter { it.id in ids }
        }
    }

    private suspend fun reviewGuests(run: PendingGroupRun, key: HostedId, preview: kotlinx.serialization.json.JsonObject?) =
        withContext(Dispatchers.IO) {
            if (preview == null || run !in store.pending()) return@withContext null
            val thread = store.get(run.groupId) ?: return@withContext null
            val people = preparedGroupSubjects(preview, key, thread.profile.members) ?: return@withContext null
            val speaker = thread.profile.members.singleOrNull { it.id == key.key } ?: return@withContext null
            if (people.isNotEmpty() && thread.events.none { it.id == run.triggerId && it.sender == null && key.key in it.mentions }) {
                return@withContext null
            }
            GuestReview(thread.events.first().id, speaker, people)
        }

    suspend fun await(run: PendingGroupRun, publishProgress: suspend (com.henry.dalapp.agent.GroupProgress) -> Unit,
                      sharedChannel: Boolean, settleStop: Boolean = false, ask: suspend (GroupApproval) -> Boolean): GroupOutput? {
        check(!settleStop || run.stopping)
        var guestProblem: String? = null
        suspend fun terminal(state: HostRun): GroupOutput? {
            if (!run.stopping && state.status == "SUCCEEDED") {
                check(state.compacting == run.compacting)
                if (!run.compacting) return checkNotNull(state.groupOutput)
                store.forget(run.runId)
                return null
            }
            val offer = run.recoveryOffer(state)
            if (settleStop) return offer
            if (offer != null) return confirmGroupMedia(offer, run.triggerId, ask)
            if (run.stopping) return null
            store.forget(run.runId)
            val detail = state.detail.takeIf { state.status == "FAILED" && it.isNotBlank() }
            throw GroupIssue(guestProblem ?: detail ?: "服务器上的任务未完成，请核对已执行的操作。")
        }
        val key = checkNotNull(HostedId.parse(run.memberId))
        val ssh = device(key).sshId
        val base = HostRequest("groupRun", key.server, assistantId = key.assistant, groupId = run.groupId, runId = run.runId)
        if (run.stopping) {
            // An unregistered run only returns a terminal stop receipt after the VPS has fenced the send.
            val state = stop(run, ssh, base)
            if (state.status in groupTerminalStatuses) return terminal(state)
        }
        // Group readers on one VPS share a serial SSH channel; give peers a turn even during a quiet generation.
        val wait = if (sharedChannel) 1_000 else HostWire.MAX_WAIT_MILLIS
        var token = ""
        var after = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val reply = try {
                fleet.request(ssh, base.copy(after = after, changeToken = token, waitMillis = if (token.isEmpty()) 0 else wait))
            } catch (e: HostFailure) {
                if (e.code != "NOT_FOUND") throw e
                // A read may overtake a send on a different bridge; it cannot confirm non-execution.
                throw GroupIssue("暂未查到原任务。可再次核对，或停止该任务；不会重发。")
            } catch (e: java.io.IOException) {
                currentCoroutineContext().ensureActive()
                if (e is SshHostChanged || e is SshHostUnverified) throw e.groupConnectionIssue()
                throw GroupIssue("暂时无法取回回复，任务可能仍在运行。恢复连接后可核对原任务。")
            }
            val state = checkNotNull(reply.run)
            check(state.id == run.runId && state.groupId == run.groupId)
            reply.groupProgress?.let { progress ->
                check(reply.lastSequence > after && progress.id != run.runId && !run.compacting)
                if (!run.stopping && state.status != "STOPPED") publishProgress(progress)
            }
            after = reply.lastSequence
            if (reply.hasLater) {
                check(reply.groupProgress != null)
                token = ""
                continue
            }
            token = reply.changeToken
            when (state.status) {
                in groupTerminalStatuses -> return terminal(state)
                "RUNNING" -> {
                    check(token.isNotBlank())
                    val request = reply.groupAttachment
                    if (request != null && !run.stopping && !run.compacting) {
                        check(!state.compacting && request.validFor(run.runId))
                        val answer = groupAttachmentAnswer(run, request, attachments, snapshot = {
                            withContext(Dispatchers.IO) {
                                if (run in store.pending()) store.get(run.groupId) else null
                            }
                        }, ask = ask) { file ->
                            fleet.uploadAttachments(ssh, key.server, key.assistant, request.transferId, listOf(file)).single()
                        }
                        suspend fun respond(value: HostGroupAttachmentAnswer) {
                            fleet.request(ssh, base.copy(action = HOST_GROUP_ATTACHMENT, groupAttachment = value))
                        }
                        try {
                            respond(answer)
                        } catch (e: HostFailure) {
                            // A terminal transition can overtake a phone confirmation or file transfer.
                            when (e.code) {
                                "STALE" -> Unit
                                "FILE_UNAVAILABLE" -> respond(HostGroupAttachmentAnswer(request.transferId,
                                    failure = GroupAttachmentFailure.UNAVAILABLE))
                                else -> throw e
                            }
                        }
                        token = ""
                    }
                }
                "APPROVAL" -> {
                    if (run.stopping) { check(token.isNotBlank()); continue }
                    val call = checkNotNull(state.approvalCall)
                    val preview = state.preview.toolJson()
                    val expression = call.name == com.henry.dalapp.agent.SEND_EXPRESSION
                    val reviewed = if (expression) reviewGuests(run, key, preview) else null
                    val yes = ask(GroupApproval.Tool(call, preview))
                    val decision = base.copy(action = "approve", approvalId = state.approvalId, approved = yes)
                    if (!expression || !yes) fleet.approve(ssh, decision, state)
                    else {
                        try {
                            val sent = fleet.approveGroupGuests(key, decision, state) load@{
                                if (reviewed == null) return@load null
                                val external = reviewed.external(key)
                                if (external.size > MAX_CROSS_HOST_GUESTS) {
                                    guestProblem = com.henry.dalapp.agent.ExpressionProblem.LIMIT
                                    return@load null
                                }
                                if (reviewGuests(run, key, preview) != reviewed) return@load null
                                val input = try {
                                    external.map { guest ->
                                        currentCoroutineContext().ensureActive()
                                        val portrait = repository.readGroupGuestPortrait(fleet, run.groupId, run.memberId, guest)
                                        HostGuestPortrait.from(guest, portrait)
                                    }
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { return@load null }
                                input.takeIf { reviewGuests(run, key, preview) == reviewed }
                            }
                            if (!sent && guestProblem == null) guestProblem = com.henry.dalapp.agent.ExpressionProblem.PORTRAIT
                        } catch (e: HostFailure) {
                            if (e.code != "STALE") throw e
                        }
                    }
                    token = ""
                }
                else -> throw GroupIssue("无法确认服务器上的任务状态。")
            }
        }
    }
}
