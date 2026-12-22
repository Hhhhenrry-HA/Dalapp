package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.GroupOutput
import com.henry.dalapp.host.*
import com.henry.dalapp.storage.GroupStore
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.PendingGroupRun
import com.henry.dalapp.storage.uploadAttachments
import kotlinx.coroutines.*
import com.henry.dalapp.agent.GroupThread
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal class GroupIssue(val reason: String) : Exception(reason)

/** Persist only the identity needed to query an uncertain remote write. Never replay a send. */
internal class RemoteGroup(private val fleet: HostFleet, private val store: GroupStore) {
    private fun device(key: HostedId) = fleet.devices.value.values.singleOrNull { it.paired && it.serverId == key.server }
        ?: throw GroupIssue("找不到原设备，请检查配对。")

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

    suspend fun sync(thread: GroupThread, key: HostedId): HostGroupRef = sync(thread, listOf(key)).getValue(key).getOrThrow()

    suspend fun sync(thread: GroupThread, keys: List<HostedId>): Map<HostedId, Result<HostGroupRef>> = withContext(Dispatchers.IO) {
        val prepared by lazy { runCatching { prepareGroupReplica(thread) } }
        var previous: GroupStore.SyncSnapshot? = null
        buildMap {
            for (key in keys) {
                val result = try {
                    route(thread.id, key.server).withLock {
                        val host = device(key)
                        if (!host.online) throw GroupIssue("设备离线，暂时无法同步群记录。")
                        val snapshot = store.readSyncSnapshot(thread.id, previous).also { previous = it }
                            ?: throw GroupIssue("群聊已删除。")
                        val current = snapshot.thread.events
                        if (current.first().id != thread.events.first().id || key.key !in snapshot.memberIds ||
                            current.getOrNull(thread.events.lastIndex)?.id != thread.events.last().id) {
                            throw GroupIssue("群记录已变化，请刷新后重试。")
                        }
                        Result.success(prepared.getOrThrow().sync(key.server, key.assistant) { fleet.request(host.sshId, it) })
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: HostFailure) {
                    Result.failure(if (e.code == "STALE_GROUP_HISTORY") GroupIssue("两端群记录不一致，请检查原设备和恢复记录。")
                        else GroupIssue("未能同步群记录，请检查原设备和助手授权。"))
                } catch (_: IllegalArgumentException) {
                    Result.failure(GroupIssue("群消息无法同步，请检查单条消息的大小。"))
                } catch (e: Exception) { Result.failure(e) }
                put(key, result)
            }
        }
    }

    suspend fun context(thread: GroupThread, key: HostedId, compact: Boolean): HostContext {
        val host = device(key)
        val member = host.assistants.singleOrNull { it.id == key.assistant } ?: throw GroupIssue("助手已不在原设备上。")
        val model = host.models(fleet.profiles.value).singleOrNull { it.id == member.modelId }
            ?: throw GroupIssue("请先在设备管理中共享这位助手使用的模型。")
        val ref = sync(thread, key)
        val request = HostRequest(HOST_GROUP_CONTEXT, key.server, assistantId = key.assistant, groupId = thread.id,
            groupRef = ref, modelId = model.id, modelGrant = model.grant, revision = member.revision)
        if (compact) {
            val pending = PendingGroupRun(thread.id, key.key, UUID.randomUUID().toString(), thread.events.last().id, compacting = true)
            admit(host.sshId, pending, request.copy(action = HOST_GROUP_COMPACT, runId = pending.runId))
            await(pending, {}, sharedChannel = false) { false }
        }
        return checkNotNull(fleet.request(host.sshId, request).context)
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

    suspend fun start(input: GroupInput, progress: (Long, Long) -> Unit): PendingGroupRun {
        val key = checkNotNull(HostedId.parse(input.memberId))
        val host = device(key)
        if (!host.online) throw GroupIssue("设备离线，暂时无法回复。")
        val member = host.assistants.singleOrNull { it.id == key.assistant } ?: throw GroupIssue("助手已不在原设备上。")
        val model = host.models(fleet.profiles.value).singleOrNull { it.id == member.modelId }
            ?: throw GroupIssue("请先在设备管理中共享这位助手使用的模型。")
        val pending = PendingGroupRun(input.thread.id, input.memberId, UUID.randomUUID().toString(), input.triggerId)
        val ref = sync(input.thread, key)
        val files = input.authorizedAttachments()
        val refs = if (files.isEmpty()) emptyList() else try {
            fleet.uploadAttachments(host.sshId, key.server, key.assistant, pending.runId, files, progress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw GroupIssue("本轮附件未完整送达，该助手未开始回答。请检查文件和原设备后再发送。")
        }
        val req = HostRequest("groupSend", key.server, assistantId = key.assistant, groupId = pending.groupId,
            runId = pending.runId, groupRef = ref, itemId = input.triggerId, modelId = model.id, modelGrant = model.grant,
            mode = member.mode, attachments = refs)
        return admit(host.sshId, pending, req)
    }

    private suspend fun admit(ssh: String, pending: PendingGroupRun, req: HostRequest): PendingGroupRun {
        store.track(pending)
        try {
            fleet.request(ssh, req)
        } catch (e: HostFailure) {
            if (e.code in setOf("BUSY", "STALE", "STALE_GROUP_HISTORY", "MODEL_UNAVAILABLE", "NOT_FOUND", "INVALID", "FILE_UNAVAILABLE", "NO_COMPACTION")) {
                store.forget(pending.runId)
                throw GroupIssue(when (e.code) {
                    "NO_COMPACTION" -> "暂时没有可压缩的早期内容。"
                    "BUSY" -> "助手正在处理其他任务，请稍后再点名。"
                    "STALE_GROUP_HISTORY" -> "群记录与服务器已有工作不一致，未开始新任务。"
                    "FILE_UNAVAILABLE" -> "服务器无法读取本轮附件，该助手未开始回答。请检查文件和原设备后再发送。"
                    else -> "服务器未接手，请检查助手和共享配置。"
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

    suspend fun await(run: PendingGroupRun, publishProgress: suspend (com.henry.dalapp.agent.GroupProgress) -> Unit,
                      sharedChannel: Boolean, ask: suspend (GroupApproval) -> Boolean): GroupOutput? {
        val key = checkNotNull(HostedId.parse(run.memberId))
        val ssh = device(key).sshId
        val base = HostRequest("groupRun", key.server, assistantId = key.assistant, groupId = run.groupId, runId = run.runId)
        if (run.stopping) {
            // An unregistered run only returns a terminal stop receipt after the VPS has fenced the send.
            if (stop(run, ssh, base).status in setOf("STOPPED", "SUCCEEDED", "FAILED", "INTERRUPTED")) return null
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
            }
            val state = checkNotNull(reply.run)
            check(state.id == run.runId && state.groupId == run.groupId)
            reply.groupProgress?.let { progress ->
                check(reply.lastSequence > after && progress.id != run.runId && !run.compacting)
                if (!run.stopping) publishProgress(progress)
            }
            after = reply.lastSequence
            if (reply.hasLater) {
                check(reply.groupProgress != null)
                token = ""
                continue
            }
            token = reply.changeToken
            when (state.status) {
                "SUCCEEDED" -> {
                    if (run.compacting) {
                        check(state.compacting)
                        store.forget(run.runId)
                        return null
                    }
                    return if (run.stopping) null else checkNotNull(state.groupOutput)
                }
                "RUNNING" -> check(token.isNotBlank())
                "APPROVAL" -> {
                    if (run.stopping) { check(token.isNotBlank()); continue }
                    val call = checkNotNull(state.approvalCall)
                    val yes = ask(GroupApproval(call.name,
                        listOf(call.argumentsJson, state.preview).filter { it.isNotBlank() }.joinToString("\n")))
                    fleet.request(ssh, base.copy(action = "approve", approvalId = state.approvalId, approved = yes))
                    token = ""
                }
                "FAILED", "STOPPED", "INTERRUPTED" -> {
                    val media = state.groupOutput
                    if (!run.stopping && state.status != "STOPPED" && media != null && media.attachments.isNotEmpty() &&
                        media.attachments.all { it.isGroupMediaDescriptor() }) {
                        return confirmGroupMedia(media, run.triggerId, ask)
                    }
                    store.forget(run.runId)
                    if (run.stopping) return null
                    throw GroupIssue("服务器上的任务未完成，请核对已执行的操作。")
                }
                else -> throw GroupIssue("无法确认服务器上的任务状态。")
            }
        }
    }
}
