package com.henry.dalapp.feature.chat

import android.net.Uri
import com.henry.dalapp.agent.*
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.media.AttachmentImporter
import com.henry.dalapp.session.*
import com.henry.dalapp.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonObject
import java.util.UUID

data class GroupApproval(val id: String, val tool: String, val arguments: String)
data class GroupActivity(
    val active: GroupMember? = null,
    val waiting: List<GroupMember> = emptyList(),
    val approval: GroupApproval? = null,
    val draft: String = "",
    val error: String? = null,
    val canReconnect: Boolean = false,
)

/** Main-confined FIFO per group. Only newly committed mentions enter it; opening history never does. */
class GroupChat internal constructor(
    private val scope: CoroutineScope,
    private val repo: DalappRepository,
    private val fleet: HostFleet,
    private val generation: GenerationState,
    private val host: GenerationHost,
    private val messages: UiMessages,
    private val importer: AttachmentImporter,
    private val local: suspend (GroupInput, ApprovalRequester, (String) -> Unit) -> GroupOutput,
) {
    private val store = repo.groups
    private val remote = RemoteGroup(fleet, store)
    val threads = store.threads.flowOn(Dispatchers.IO).catch { messages.error("读取群聊失败，请重新打开应用。") }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
    private val states = MutableStateFlow<Map<String, GroupActivity>>(emptyMap())
    val activity = states.asStateFlow()
    private val lanes = mutableMapOf<String, Lane>()
    private val editing = mutableSetOf<String>()
    private val sending = mutableSetOf<String>()
    private var creating = false
    private val saving = mutableSetOf<String>()
    private val abandoned = mutableSetOf<String>()

    init {
        scope.launch {
            try {
                for (run in store.pending()) if (run.groupId !in lanes) {
                    change(run.groupId) { it.copy(error = "有一项服务器工作待核对，不会重新派发。", canReconnect = true) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.error("无法读取群聊中的服务器任务。") }
        }
    }

    private fun change(id: String, block: (GroupActivity) -> GroupActivity) {
        states.value += id to block(states.value[id] ?: GroupActivity())
    }

    suspend fun importAttachment(uri: Uri): MessageAttachment = importer.import(uri)
    fun discardAttachment(attachment: MessageAttachment) {
        if (attachment.localPath in saving) { abandoned += attachment.localPath; return }
        scope.launch {
            try { store.discard(attachment) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.toast("未能清理群聊草稿附件。") }
        }
    }

    suspend fun groupForNotification(owner: String): String? {
        if (!owner.startsWith("group:")) return null
        return store.get(owner.removePrefix("group:"))?.id
    }

    fun create(profile: GroupProfile, onCreated: (String) -> Unit) {
        if (creating) return
        creating = true
        scope.launch {
            try { onCreated(store.create(profile)) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.toast("未能创建群聊，请检查群名和成员。") }
            finally { creating = false }
        }
    }

    private fun edit(id: String, block: suspend (GroupThread) -> Unit) {
        if (id in lanes || id in sending || !editing.add(id)) return messages.toast("请等群内工作结束再修改。")
        scope.launch {
            val release = generation.tryAcquireChatOperation("group:$id")
            try {
                check(release != null)
                if (store.pending().any { it.groupId == id }) throw GroupIssue("请先核对服务器上的任务。")
                block(checkNotNull(store.get(id)))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.toast((e as? GroupIssue)?.reason ?: "未能修改群聊，请稍后重试。") }
            finally { release?.invoke(); editing.remove(id) }
        }
    }

    fun update(id: String, profile: GroupProfile) = edit(id) {
        if (it.profile != profile) store.append(id, GroupEvent(profile = profile))
    }

    fun delete(id: String, onDeleted: () -> Unit) = edit(id) { thread ->
        // Only members who were called could own remote work, including members who since left.
        val targets = thread.events.flatMap { it.mentions }.distinct().mapNotNull { HostedId.parse(it) }
        for (key in targets) try { remote.delete(id, key) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw GroupIssue("未能清除服务器工作记录，群聊仍保留。请连接原设备后重试。") }
        store.delete(id)
        states.value -= id
        onDeleted()
    }

    fun send(id: String, text: String, mentions: List<String>, replyTo: String? = null,
             attachments: List<MessageAttachment> = emptyList(), onSent: () -> Unit = {}, onFailure: () -> Unit = {}) {
        if (id in editing || (text.isBlank() && mentions.isEmpty() && attachments.isEmpty()) || !sending.add(id)) return onFailure()
        val event = GroupEvent(text = text, mentions = mentions.distinct(), replyTo = replyTo, attachments = attachments)
        saving += attachments.map { it.localPath }
        scope.launch {
            try {
                // Never append to a queue after its worker has finished draining it.
                lanes[id]?.takeIf { it.closing || it.job?.isActive == false }?.job?.join()
                if (event.mentions.isNotEmpty() && id !in lanes && store.pending().any { it.groupId == id }) {
                    throw GroupIssue("请先核对上一次服务器任务，再点名。")
                }
                val release = if (id in lanes) null else generation.acquireChatOperationWhenFree("group:$id")
                try { store.append(id, event) } finally { release?.invoke() }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                change(id) { it.copy(error = (e as? GroupIssue)?.reason ?: "消息未发送，请核对群成员和附件。") }
                onFailure()
                return@launch
            } finally {
                sending.remove(id)
                for (file in attachments) {
                    saving.remove(file.localPath)
                    if (abandoned.remove(file.localPath)) discardAttachment(file)
                }
            }
            if (event.mentions.isNotEmpty()) {
                lanes[id]?.takeIf { it.closing || it.job?.isActive == false }?.job?.join()
                if (states.value[id]?.canReconnect == true && id !in lanes) {
                    change(id) { it.copy(error = "消息已保存。请先核对服务器任务，再重新点名。") }
                    onSent()
                    return@launch
                }
                val lane = lanes.getOrPut(id) { Lane(id) }
                lane.enqueue(event)
                lane.start()
            }
            onSent()
        }
    }

    fun reconnect(id: String) {
        if (id !in lanes && id !in editing && id !in sending) Lane(id).also { lanes[id] = it; it.start() }
    }

    fun stop(id: String) {
        val lane = lanes[id]
        if (lane != null) lane.job?.cancel(GenerationStopped())
        else if (states.value[id]?.canReconnect == true) Lane(id).also { lanes[id] = it; it.start(stopOnly = true) }
    }

    fun approve(id: String, approvalId: String, approved: Boolean) {
        if (states.value[id]?.approval?.id == approvalId) lanes[id]?.answer?.complete(approved)
    }

    private data class Wake(val member: String, val trigger: String)

    private inner class Lane(val id: String) {
        val queue = ArrayDeque<Wake>()
        var job: Job? = null
        var closing = false
        var answer: CompletableDeferred<Boolean>? = null
        val owner = "group:$id"
        fun enqueue(event: GroupEvent) {
            for (member in event.mentions) queue.addLast(Wake(member, event.id))
            val roster = threads.value.firstOrNull { it.id == id }?.profile?.members.orEmpty()
            change(id) { it.copy(waiting = waiting(roster)) }
        }
        private fun waiting(roster: List<GroupMember>) = queue.mapNotNull { key -> roster.find { it.id == key.member } }
        private suspend fun pending() = store.pending().singleOrNull { it.groupId == id }
        fun start(stopOnly: Boolean = false) {
            if (job != null) return
            val worker = scope.launch(start = CoroutineStart.LAZY) {
                var release: (() -> Unit)? = null
                var stopped = false
                try {
                    release = generation.acquireChatOperationWhenFree(owner)
                    change(id) { it.copy(error = null, canReconnect = false) }
                    host.run(GenerationProgress(owner)) {
                        val prior = pending()
                        if (prior != null) execute(Wake(prior.memberId, prior.triggerId),
                            if (stopOnly) prior.copy(stopping = true) else prior)
                        while (queue.isNotEmpty()) {
                            currentCoroutineContext().ensureActive()
                            val wake = queue.removeFirst()
                            try { execute(wake, null) }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                if (pending() != null) throw e
                                val name = states.value[id]?.active?.name.orEmpty()
                                val reason = (e as? GroupIssue)?.reason ?: "未能完成回复，请检查助手的模型和权限。"
                                change(id) { it.copy(error = "$name：$reason") }
                            }
                        }
                        closing = true
                    }
                } catch (e: CancellationException) {
                    stopped = e is GenerationStopped
                    throw e
                } catch (e: Exception) {
                    change(id) { it.copy(error = (e as? GroupIssue)?.reason ?: "群内接力已暂停，请检查连接和运行权限。") }
                } finally {
                    closing = true
                    withContext(NonCancellable) {
                        try {
                            val activeRun = pending()
                            if (activeRun != null && stopped) {
                                withTimeout(20_000) {
                                    remote.await(activeRun.copy(stopping = true), {}, { false })
                                    store.forget(activeRun.runId)
                                }
                            }
                            val run = pending()
                            change(id) { GroupActivity(error = when {
                                run != null -> "请核对服务器上的任务，不会重复派发。"
                                stopped -> "已停止群内接力。"
                                else -> it.error
                            }, canReconnect = run != null) }
                        } catch (_: Exception) {
                            change(id) { GroupActivity(error = "未能确认服务器任务状态，请恢复连接后核对。", canReconnect = true) }
                        } finally {
                            release?.invoke()
                            lanes.remove(id)
                        }
                    }
                }
            }
            job = worker
            worker.start()
        }

        private suspend fun ask(card: GroupApproval): Boolean {
            val result = CompletableDeferred<Boolean>()
            answer = result
            change(id) { it.copy(approval = card) }
            host.update(GenerationProgress(owner, GenerationPhase.APPROVAL))
            try { return result.await() } finally {
                answer = null
                change(id) { it.copy(approval = null) }
                host.update(GenerationProgress(owner, GenerationPhase.GENERATING))
            }
        }
        private val approvals = object : ApprovalRequester {
            override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) =
                ask(GroupApproval(UUID.randomUUID().toString(), call.name, call.argumentsJson))
            override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject) =
                ask(GroupApproval(UUID.randomUUID().toString(), call.name, call.argumentsJson + "\n" + preview))
        }
        private fun draft(text: String) = change(id) { it.copy(draft = text) }
        private suspend fun execute(wake: Wake, prior: PendingGroupRun?) {
            var thread = checkNotNull(store.get(id))
            if (prior == null) {
                val profile = thread.profile
                val current = profile.members.map { member ->
                    val key = HostedId.parse(member.id)
                    if (key == null) {
                        val name = repo.getConversation(member.id)?.takeIf { it.isAssistant }?.title
                        if (name == null) member else member.copy(name = name)
                    } else {
                        val device = fleet.devices.value.values.singleOrNull { it.paired && it.serverId == key.server }
                        val assistant = device?.assistants?.singleOrNull { it.id == key.assistant }
                        if (device == null || assistant == null) member else member.copy(name = assistant.name, device = device.name)
                    }
                }
                if (current != profile.members) {
                    store.append(id, GroupEvent(profile = profile.copy(members = current)))
                    thread = checkNotNull(store.get(id))
                }
            }
            val roster = thread.profile.members
            val sender = roster.single { it.id == wake.member }
            change(id) { it.copy(active = sender, waiting = waiting(roster), draft = "") }
            if (prior != null && thread.events.any { it.id == prior.runId }) {
                store.forget(prior.runId)
                return
            }
            val input = GroupInput(thread, sender.id, wake.trigger)
            val release = generation.tryAcquireChatOperation(sender.id) ?: throw GroupIssue("正在忙，请稍后再点名。")
            try {
                host.update(GenerationProgress(owner, GenerationPhase.GENERATING))
                val run = prior ?: if (HostedId.parse(sender.id) == null) null else remote.start(input)
                val output = if (run == null) local(input, approvals, ::draft) else remote.await(run, ::draft, ::ask)
                currentCoroutineContext().ensureActive()
                if (output != null) {
                    require(output.text.isNotBlank() && sender.id !in output.mentions)
                    val event = GroupEvent(id = run?.runId ?: UUID.randomUUID().toString(), sender = sender,
                        text = output.text, mentions = output.mentions.distinct(), replyTo = output.replyTo, triggerId = wake.trigger)
                    store.append(id, event)
                    if (prior == null) enqueue(event) else if (event.mentions.isNotEmpty()) change(id) { it.copy(error = "已取回回复。接力此前已中断，请重新点名需要回应的成员。") }
                }
                if (run != null) store.forget(run.runId)
            } finally { release() }
        }
    }
}
