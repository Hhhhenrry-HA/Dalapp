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

data class GroupApproval(val tool: String, val arguments: String, val id: String = UUID.randomUUID().toString(),
                         val recovering: Boolean = false)

/** A failed turn may offer committed media, but never publish a draft or start another round. */
internal suspend fun confirmGroupMedia(output: GroupOutput, trigger: String,
                                       ask: suspend (GroupApproval) -> Boolean): GroupOutput? {
    require(output.attachments.isNotEmpty())
    val card = GroupApproval("", output.attachments.joinToString("\n") { it.name }, recovering = true)
    return if (ask(card)) GroupOutput("", emptyList(), trigger, output.attachments) else null
}
data class GroupResponder(val member: GroupMember, val draft: String = "", val compacting: Boolean = false)
data class GroupActivity(
    val responders: List<GroupResponder> = emptyList(),
    val approvals: Map<GroupMember, GroupApproval> = emptyMap(),
    val discussing: Boolean = false,
    val waiting: List<GroupMember> = emptyList(),
    val error: String? = null,
    val canReconnect: Boolean = false,
    val admitting: Boolean = false,
) {
    val canStop: Boolean get() = admitting || responders.isNotEmpty() || waiting.isNotEmpty() || canReconnect
}

internal fun GroupActivity.foregroundProgress(owner: String) = GenerationProgress(owner,
    phase = when {
        approvals.isNotEmpty() -> GenerationPhase.APPROVAL
        responders.any { it.compacting } -> GenerationPhase.COMPACTING
        else -> GenerationPhase.GENERATING
    },
    keepsAwake = approvals.isEmpty() || responders.any { it.member !in approvals },
)

/** A sent message may commit even if Stop withdrew its permission to wake assistants. */
internal class GroupSendAdmission {
    var stopped = false
        private set

    fun stop() { stopped = true }

    suspend fun afterCommit(waitForLane: suspend () -> Unit, dispatch: () -> Unit) {
        if (stopped) return
        waitForLane()
        if (!stopped) dispatch()
    }
}

private const val UNCONFIRMED_REPLY = "有未完成的回复，请核对。不会重复发送。"

/** Main-confined group lifetime. Only newly committed mentions schedule replies. */
class GroupChat internal constructor(
    private val scope: CoroutineScope,
    private val repo: DalappRepository,
    private val fleet: HostFleet,
    private val generation: GenerationState,
    private val host: GenerationHost,
    private val messages: UiMessages,
    private val importer: AttachmentImporter,
    private val local: suspend (GroupInput, PendingGroupRun, ApprovalRequester, (String) -> Unit, (Boolean) -> Unit) -> GroupOutput,
) {
    private val store = repo.groups
    private val remote = RemoteGroup(fleet, store)
    private val loaded = MutableStateFlow(false)
    val rosterLoaded = loaded.asStateFlow()
    val threads = store.threads.flowOn(Dispatchers.IO).onEach { loaded.value = true }.catch { messages.error("读取群聊失败，请重新打开应用。") }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())
    private val states = MutableStateFlow<Map<String, GroupActivity>>(emptyMap())
    val activity = states.asStateFlow()
    private val lanes = mutableMapOf<String, Lane>()
    private val editing = mutableSetOf<String>()
    private val sending = mutableMapOf<String, GroupSendAdmission>()
    private var creating = false
    private val saving = mutableSetOf<String>()
    private val abandoned = mutableSetOf<String>()

    init {
        scope.launch {
            try {
                for (run in store.pending()) if (run.groupId !in lanes) {
                    change(run.groupId) { it.copy(error = UNCONFIRMED_REPLY, canReconnect = true) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.error("无法读取群聊中的服务器任务。") }
        }
    }

    private fun change(id: String, block: (GroupActivity) -> GroupActivity) {
        states.value += id to block(states.value[id] ?: GroupActivity())
    }

    // Draft ownership follows the group, not the currently visible navigation entry.
    private val composers = mutableMapOf<String, GroupAttachments>()
    internal fun composer(id: String) = composers.getOrPut(id) { GroupAttachments() }
    internal fun importInto(draft: GroupAttachments, uris: List<Uri>) {
        if (uris.isEmpty() || draft.disposed || draft.sending || draft.importing) return
        draft.importing = true
        draft.failed = false
        scope.launch {
            try {
                for (uri in uris.distinct()) {
                    if (draft.disposed) break
                    try {
                        val file = importer.import(uri)
                        if (draft.disposed) discardAttachment(file) else draft.files = draft.files + file
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { draft.failed = true }
                }
            } finally { draft.importing = false }
        }
    }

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
                if (store.pending().any { it.groupId == id }) throw GroupIssue(UNCONFIRMED_REPLY)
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
        composers.remove(id)?.let { it.disposed = true; it.discard(::discardAttachment) }
        states.value -= id
        onDeleted()
    }

    fun send(id: String, text: String, mentions: List<String>, replyTo: String? = null,
             attachments: List<MessageAttachment> = emptyList(), onSent: () -> Unit = {}, onFailure: () -> Unit = {}) {
        if (id in editing || id in sending || (text.isBlank() && mentions.isEmpty() && attachments.isEmpty())) return onFailure()
        val admission = GroupSendAdmission().also { sending[id] = it }
        val event = GroupEvent(text = text, mentions = mentions.distinct(), replyTo = replyTo, attachments = attachments)
        if (event.mentions.isNotEmpty()) change(id) { it.copy(admitting = true) }
        saving += attachments.map { it.localPath }
        scope.launch {
            try {
                try {
                    // Never append to a queue after its worker has finished draining it.
                    lanes[id]?.takeIf { it.closing || it.job?.isActive == false }?.job?.join()
                    if (!admission.stopped && event.mentions.isNotEmpty() && id !in lanes &&
                        store.pending().any { it.groupId == id } && !admission.stopped) {
                        throw GroupIssue(UNCONFIRMED_REPLY)
                    }
                    val release = if (id in lanes) null else generation.acquireChatOperationWhenFree("group:$id")
                    try { store.append(id, event) } finally { release?.invoke() }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    change(id) { it.copy(error = (e as? GroupIssue)?.reason ?: "消息未发送，请核对群成员和附件。") }
                    onFailure()
                    return@launch
                }
                if (event.mentions.isNotEmpty()) admission.afterCommit(
                    waitForLane = { lanes[id]?.takeIf { it.closing || it.job?.isActive == false }?.job?.join() },
                    dispatch = {
                        if (states.value[id]?.canReconnect == true && id !in lanes) {
                            change(id) { it.copy(error = "消息已保存。$UNCONFIRMED_REPLY") }
                        } else {
                            val lane = lanes.getOrPut(id) { Lane(id) }
                            lane.enqueue(event)
                            lane.start()
                        }
                    },
                )
                onSent()
            } finally {
                sending.remove(id)
                if (states.value[id]?.admitting == true) change(id) { it.copy(admitting = false) }
                for (file in attachments) {
                    saving.remove(file.localPath)
                    if (abandoned.remove(file.localPath)) discardAttachment(file)
                }
            }
        }
    }

    fun reconnect(id: String) {
        if (id !in lanes && id !in editing && id !in sending) Lane(id).also { lanes[id] = it; it.start() }
    }

    private fun stopSending(id: String) {
        sending[id]?.stop()
        if (states.value[id]?.admitting == true) change(id) { it.copy(admitting = false) }
    }

    fun stop(id: String) {
        stopSending(id)
        val lane = lanes[id]
        if (lane != null) lane.requestStop()
        else if (states.value[id]?.canReconnect == true) Lane(id).also { lanes[id] = it; it.start(stopOnly = true) }
    }

    fun approve(id: String, approvalId: String, approved: Boolean) {
        lanes[id]?.answers?.get(approvalId)?.complete(approved)
    }

    private inner class Lane(val id: String) {
        private val rounds = GroupRounds()
        var job: Job? = null
        var closing = false
        private var stopRequested = false
        private var answering: Job? = null
        fun requestStop() {
            stopSending(id)
            if (stopRequested) return
            stopRequested = true
            // Notification and in-app stop both cancel just the answer, not the foreground lease.
            host.update(GenerationProgress(owner))
            answering?.cancel(GenerationStopped())
        }
        val answers = mutableMapOf<String, CompletableDeferred<Boolean>>()
        private val owner = "group:$id"
        fun enqueue(event: GroupEvent) {
            rounds.enqueue(event)
            val roster = threads.value.firstOrNull { it.id == id }?.profile?.members.orEmpty()
            change(id) { it.copy(waiting = roster.filter { member -> member.id in rounds.waiting }) }
        }
        private suspend fun pending() = store.pending().filter { it.groupId == id }
        fun start(stopOnly: Boolean = false) {
            if (job != null) return
            stopRequested = stopOnly
            val worker = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var release: (() -> Unit)? = null
                var enteredForeground = false
                try {
                    currentCoroutineContext().ensureActive()
                    release = generation.acquireChatOperationWhenFree(owner)
                    change(id) { it.copy(error = null, canReconnect = false) }
                    host.run(GenerationProgress(owner), requestStop = ::requestStop) {
                        enteredForeground = true
                        try {
                            coroutineScope {
                                answering = currentCoroutineContext().job
                                if (!stopRequested) {
                                    val prior = pending()
                                    if (prior.isNotEmpty()) {
                                        val thread = snapshot(refresh = false)
                                        respond(prior.map { GroupInput(thread, it.memberId, it.triggerId) }, false,
                                            prior.associateBy { it.memberId })
                                    }
                                    rounds.drain({ snapshot(refresh = true) }) { inputs, discussion ->
                                        respond(inputs, discussion, emptyMap())
                                    }
                                }
                            }
                        } catch (e: GenerationStopped) {
                            if (!stopRequested) throw e
                            currentCoroutineContext().ensureActive()
                        } finally {
                            answering = null
                            closing = true
                            withContext(NonCancellable) { settle(canStopRemote = true) }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    change(id) { it.copy(error = (e as? GroupIssue)?.reason ?: "未能继续回答，请检查连接和运行权限。") }
                } finally {
                    closing = true
                    try {
                        // If foreground startup was denied, surface pending work without doing network IO.
                        if (!enteredForeground) withContext(NonCancellable) { settle(canStopRemote = false) }
                    } finally {
                        release?.invoke()
                        lanes.remove(id)
                    }
                }
            }
            job = worker
        }

        private suspend fun settle(canStopRemote: Boolean) {
            try {
                // A Stop can arrive while the closing lane reads unresolved work.
                var unresolved = pending().isNotEmpty()
                if (stopRequested && unresolved) {
                    if (canStopRemote) stopRemote() else store.stopPending(id)
                    unresolved = pending().isNotEmpty()
                }
                change(id) { GroupActivity(error = if (unresolved) it.error ?: UNCONFIRMED_REPLY else it.error,
                    canReconnect = unresolved, admitting = it.admitting) }
            } catch (_: Exception) {
                change(id) { GroupActivity(error = "未能确认回复状态，请稍后核对。", canReconnect = true,
                    admitting = it.admitting) }
            }
        }

        private suspend fun stopRemote() = coroutineScope {
            for (run in store.stopPending(id)) launch {
                try {
                    withTimeout(20_000) {
                        remote.await(run, {}, sharedChannel = true) { false }
                        store.forget(run.runId)
                    }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    // Any unconfirmed stop stays in pending() for explicit reconciliation.
                }
            }
        }

        private fun update(member: String, transform: (GroupResponder) -> GroupResponder) {
            change(id) { state -> state.copy(responders = state.responders.map {
                if (it.member.id == member) transform(it) else it
            }) }
        }

        private fun progress() {
            if (!stopRequested) states.value[id]?.let { host.update(it.foregroundProgress(owner)) }
        }

        private suspend fun ask(member: GroupMember, card: GroupApproval): Boolean {
            // A server approval id is only unique in its own run. Route UI answers by a local ticket.
            val result = CompletableDeferred<Boolean>()
            answers[card.id] = result
            change(id) { it.copy(approvals = it.approvals + (member to card)) }
            progress()
            try { return result.await() } finally {
                answers.remove(card.id)
                change(id) { it.copy(approvals = it.approvals - member) }
                progress()
            }
        }
        private fun approvals(member: GroupMember) = object : ApprovalRequester {
            override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) =
                ask(member, GroupApproval(call.name, call.argumentsJson))
            override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject) =
                ask(member, GroupApproval(call.name, call.argumentsJson + "\n" + preview))
        }
        private suspend fun snapshot(refresh: Boolean): GroupThread {
            var thread = checkNotNull(store.get(id))
            if (refresh) {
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
            return thread
        }

        private suspend fun respond(inputs: List<GroupInput>, discussion: Boolean, prior: Map<String, PendingGroupRun>) {
            val roster = inputs.first().thread.profile.members.associateBy { it.id }
            change(id) { state -> state.copy(responders = inputs.map { GroupResponder(roster.getValue(it.memberId)) },
                discussing = discussion, waiting = rounds.waiting.mapNotNull(roster::get)) }
            progress()
            val servers = inputs.mapNotNull { HostedId.parse(it.memberId)?.server }.groupingBy { it }.eachCount()
            runGroupRound(inputs, { input, e ->
                val name = roster.getValue(input.memberId).name
                val reason = (e as? GroupIssue)?.reason ?: "未能完成回复，请检查助手的模型和权限。"
                change(id) { it.copy(error = listOfNotNull(it.error, "$name：$reason").joinToString("\n")) }
            }) { input ->
                val member = input.memberId
                val sharedChannel = (HostedId.parse(member)?.server?.let(servers::get) ?: 0) > 1
                try { execute(input, roster.getValue(member), prior[member], sharedChannel) }
                finally {
                    change(id) { state -> state.copy(responders = state.responders.filterNot { it.member.id == member }) }
                    progress()
                }
            }
        }

        private suspend fun execute(input: GroupInput, sender: GroupMember, prior: PendingGroupRun?, sharedChannel: Boolean) {
            if (prior != null && input.thread.events.any { it.id == prior.runId }) {
                store.forget(prior.runId)
                return
            }
            val release = generation.tryAcquireChatOperation(sender.id) ?: throw GroupIssue("正在忙，请稍后再点名。")
            try {
                val draft: (String) -> Unit = { text -> update(sender.id) { it.copy(draft = text) } }
                val hosted = HostedId.parse(sender.id) != null
                val run = prior ?: if (hosted) remote.start(input) else
                    PendingGroupRun(id, sender.id, UUID.randomUUID().toString(), input.triggerId)
                suspend fun recover(): GroupOutput? {
                    val media = checkNotNull(GroupTurn(input).recoverMedia(store.work(id, sender.id)))
                    return confirmGroupMedia(media, input.triggerId) { ask(sender, it) }
                }
                val output = when {
                    hosted -> remote.await(run, draft, sharedChannel = sharedChannel) { ask(sender, it) }
                    prior != null -> recover()
                    else -> {
                        if (pending().any { it.memberId == sender.id }) throw GroupIssue("请先核对上一次回复。")
                        try {
                            local(input, run, approvals(sender), draft) { active ->
                                update(sender.id) { it.copy(compacting = active) }
                                progress()
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            if (run !in pending()) throw e
                            recover()
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                if (output != null) {
                    require((output.text.isNotBlank() || output.attachments.isNotEmpty()) && sender.id !in output.mentions)
                    val event = GroupEvent(id = run.runId, sender = sender,
                        text = output.text, mentions = output.mentions.distinct(), replyTo = output.replyTo, triggerId = input.triggerId,
                        attachments = output.attachments)
                    if (hosted) remote.publish(run, event) else store.publishLocal(run, event)
                    if (prior == null) enqueue(event) else if (event.mentions.isNotEmpty()) change(id) {
                        it.copy(error = "已取回回复。如需其他成员回答，请重新点名。")
                    }
                }
                if (output == null) store.forget(run.runId)
            } finally { release() }
        }
    }
}
