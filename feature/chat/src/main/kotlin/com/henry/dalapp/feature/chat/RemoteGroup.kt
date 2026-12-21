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
import kotlinx.serialization.encodeToString
import java.util.UUID

internal class GroupIssue(val reason: String) : Exception(reason)

/** Persist only the identity needed to query an uncertain remote write. Never replay a send. */
internal class RemoteGroup(private val fleet: HostFleet, private val store: GroupStore) {
    private fun device(key: HostedId) = fleet.devices.value.values.singleOrNull { it.paired && it.serverId == key.server }
        ?: throw GroupIssue("找不到原设备，请检查配对。")

    suspend fun delete(id: String, key: HostedId) {
        try {
            fleet.request(device(key).sshId, HostRequest("groupDelete", key.server, assistantId = key.assistant, groupId = id))
        } catch (e: HostFailure) {
            if (e.code != "NOT_FOUND") throw e
        }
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
        // Always scrub the transcript, including the triggering event; upload bodies on their own route.
        val snapshot = input.forServer()
        if (withContext(Dispatchers.Default) { HostWire.json.encodeToString(snapshot).encodeToByteArray().size } > HostWire.MAX_GROUP_INPUT_BYTES) {
            throw GroupIssue("群记录已超出服务器传输上限，本次未发送。")
        }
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
            runId = pending.runId, group = snapshot, modelId = model.id, modelGrant = model.grant,
            mode = member.mode, attachments = refs)
        store.track(pending)
        try {
            fleet.request(host.sshId, req)
        } catch (e: HostFailure) {
            if (e.code in setOf("BUSY", "STALE", "STALE_GROUP_HISTORY", "MODEL_UNAVAILABLE", "NOT_FOUND", "INVALID", "FILE_UNAVAILABLE")) {
                store.forget(pending.runId)
                throw GroupIssue(when (e.code) {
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

    suspend fun await(run: PendingGroupRun, draft: (String) -> Unit, sharedChannel: Boolean, ask: suspend (GroupApproval) -> Boolean): GroupOutput? {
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
        while (true) {
            currentCoroutineContext().ensureActive()
            val reply = try {
                fleet.request(ssh, base.copy(changeToken = token, waitMillis = if (token.isEmpty()) 0 else wait))
            } catch (e: HostFailure) {
                if (e.code != "NOT_FOUND") throw e
                // A read may overtake a send on a different bridge; it cannot confirm non-execution.
                throw GroupIssue("暂未查到原任务。可再次核对，或停止该任务；不会重发。")
            }
            val state = checkNotNull(reply.run)
            check(state.id == run.runId && state.groupId == run.groupId)
            draft(reply.draft?.content.orEmpty())
            token = reply.changeToken
            when (state.status) {
                "SUCCEEDED" -> return if (run.stopping) null else checkNotNull(state.groupOutput)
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
