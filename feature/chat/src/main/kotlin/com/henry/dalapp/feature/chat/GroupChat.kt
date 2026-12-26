package com.henry.dalapp.feature.chat

import com.henry.dalapp.designsystem.R as DesignR
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.henry.dalapp.agent.*
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.media.AttachmentImporter
import com.henry.dalapp.session.*
import com.henry.dalapp.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonObject
import java.util.UUID

internal class GroupReplyRecovery {
    private val attempted = mutableSetOf<String>()

    fun claim(runs: List<PendingGroupRun>, servers: Set<String>): Boolean {
        if (runs.isEmpty() || runs.any { it.stopping || it.compacting || it.runId in attempted ||
                HostedId.parse(it.memberId)?.server !in servers }) return false
        runs.forEach { attempted.add(it.runId) }
        return true
    }
}

internal enum class GroupDecision { DENY, ALLOW, REMEMBER_SITE }

/** Each local ticket is unique, even if two members reuse a tool call or server approval ID. */
sealed class GroupApproval {
    internal class Tool(val call: ToolCall, val preview: JsonObject? = null) : GroupApproval()
    internal class Media(val names: List<String>) : GroupApproval()
    internal class Upload(val name: String, val index: Int, val sentAt: Long) : GroupApproval()
    internal val decision = CompletableDeferred<GroupDecision>()
}

/** A failed turn may offer committed media, but never publish a draft or start another round. */
internal suspend fun confirmGroupMedia(output: GroupOutput, trigger: String,
                                       ask: suspend (GroupApproval) -> Boolean): GroupOutput? {
    require(output.attachments.isNotEmpty())
    val card = GroupApproval.Media(output.attachments.map { it.name })
    return if (ask(card)) GroupOutput("", emptyList(), trigger, output.attachments) else null
}
data class GroupResponder(val member: GroupMember, val compacting: Boolean = false,
                          val uploadPercent: Int? = null)
data class GroupActivity(
    val responders: List<GroupResponder> = emptyList(),
    val approvals: Map<GroupMember, GroupApproval> = emptyMap(),
    val discussing: Boolean = false,
    val waiting: List<GroupMember> = emptyList(),
    val error: String? = null,
    val canReconnect: Boolean = false,
    val admitting: Boolean = false,
    val managing: Boolean = false,
    val syncError: String? = null,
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
    private val resources: android.content.res.Resources,
    private val repo: DalappRepository,
    private val fleet: HostFleet,
    private val generation: GenerationState,
    private val host: GenerationHost,
    private val messages: UiMessages,
    private val importer: AttachmentImporter,
    private val draftInbox: SystemDraftInbox,
    private val local: suspend (GroupTurn, PendingGroupRun, ApprovalRequester, () -> Unit, (Boolean) -> Unit) -> GroupOutput,
    private val localContext: suspend (GroupTurn, GroupCompaction?) -> GroupMemberContext,
    private val onReplyCommitted: (String, GroupEvent) -> Unit,
) {
    private val store = repo.groups
    internal val readingPositions = ChatReadingPositions()
    internal val contextDelivery = repo.preferences.settings.map { it.deliverResponse.takeIf { config -> config.enabled } }.distinctUntilChanged()
    private val confirmations = GroupReplicaConfirmations()
    private val remote = RemoteGroup(resources, fleet, store, confirmations, repo)
    private val rosterAttempt = MutableStateFlow(0)
    private val rosterError = MutableStateFlow(false)
    val rosterFailed = rosterError.asStateFlow()
    fun retryRoster() { if (rosterError.value) rosterAttempt.update { it + 1 } }

    /** Null is unknown; an empty list is an authoritative empty roster. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val roster: StateFlow<List<GroupThread>?> = rosterAttempt.flatMapLatest {
        store.threads.map<List<GroupThread>, List<GroupThread>?> { rosterError.value = false; it }
            .flowOn(Dispatchers.IO).catch { rosterError.value = true; emit(null) }
    }.stateIn(scope, SharingStarted.Eagerly, null)
    val threads = roster.map { it.orEmpty() }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    private val states = MutableStateFlow<Map<String, GroupActivity>>(emptyMap())
    val activity = states.asStateFlow()
    private val lanes = mutableMapOf<String, Lane>()
    private var editing by mutableStateOf(emptySet<String>())
    private val sending = mutableMapOf<String, GroupSendAdmission>()
    private var creating = false
    private val onlineServers = fleet.devices.map { devices ->
        devices.values.filter { it.online && it.paired }.mapTo(hashSetOf()) { it.serverId }
    }.distinctUntilChanged()

    init {
        scope.launch { syncReplicas() }
        scope.launch { resumeHostedReplies() }
        scope.launch {
            try {
                for (run in store.pending()) if (run.groupId !in lanes) {
                    change(run.groupId) { it.copy(error = UNCONFIRMED_REPLY, canReconnect = true) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { messages.error("无法读取群聊中的服务器任务。") }
        }
    }

    private suspend fun resumeHostedReplies() {
        val unresolved = states.map { map -> map.filterValues { it.canReconnect }.keys }.distinctUntilChanged()
        fleet.foreground.collectLatest { visible ->
            if (!visible) return@collectLatest
            // One automatic attempt per original run per foreground visit. A failed lookup can
            // toggle device reachability; that must not start an endless series of workers.
            val recovery = GroupReplyRecovery()
            combine(unresolved, onlineServers) { groups, servers -> groups to servers }.collect { (groups, servers) ->
                if (groups.isEmpty() || servers.isEmpty()) return@collect
                val pending = try { store.pending() } catch (e: CancellationException) { throw e }
                catch (_: Exception) { messages.error("无法读取群聊中的服务器任务。"); return@collect }
                for ((id, runs) in pending.groupBy { it.groupId }) {
                    if (id !in groups || states.value[id]?.canReconnect != true || id in lanes || id in editing || id in sending) continue
                    if (recovery.claim(runs, servers)) reconnect(id)
                }
            }
        }
    }

    private suspend fun syncReplicas() = coroutineScope {
        val online = onlineServers
        val foreground = flow {
            var epoch = 0L
            emit(epoch)
            fleet.foreground.collect { if (it) emit(++epoch) }
        }
        val renewal = confirmations.renewals()
        val workers = mutableMapOf<String, Pair<MutableStateFlow<GroupReplicaWork>, Job>>()
        val incomplete = mutableMapOf<String, Set<String>>()
        fun report(server: String, groups: Set<String>) {
            val changed = incomplete[server].orEmpty() + groups
            if (groups.isEmpty()) incomplete.remove(server) else incomplete[server] = groups
            for (id in changed) if (threads.value.any { it.id == id }) {
                val error = if (incomplete.values.any { id in it })
                    "部分设备尚未同步最新群记录。可刷新成员上下文重试。" else null
                if (states.value[id]?.syncError != error) change(id) { it.copy(syncError = error) }
            }
        }
        combine(threads, online, foreground, renewal) { groups, servers, epoch, day ->
            val targets = buildMap<String, MutableList<GroupReplicaTarget>> {
                for (thread in groups) {
                    val byServer = thread.profile.members.mapNotNull { HostedId.parse(it.id) }.groupBy { it.server }
                    for ((server, members) in byServer) getOrPut(server) { mutableListOf() }.add(GroupReplicaTarget(thread, members))
                }
            }
            targets.mapValues { (server, groups) -> GroupReplicaWork(groups, server in servers, epoch, day) }
        }.collect { batches ->
            for (server in workers.keys - batches.keys) {
                workers.remove(server)?.second?.cancel()
                report(server, emptySet())
            }
            for ((server, work) in batches) {
                val worker = workers[server]
                if (worker != null) worker.first.value = work else {
                    val input = MutableStateFlow(work)
                    val job = launch {
                        deliverGroupReplicas(server, input, confirmations, sync = remote::syncBackground,
                            report = { report(server, it) })
                    }
                    workers[server] = input to job
                }
            }
        }
    }

    private fun change(id: String, block: (GroupActivity) -> GroupActivity) {
        states.value += id to block(states.value[id] ?: GroupActivity())
    }

    private val composers = mutableMapOf<String, GroupComposer>()
    internal fun composer(id: String) = composers.getOrPut(id) { GroupComposer(id) { id in editing } }
    internal fun attach(draft: GroupComposer) {
        draft.readers++
        if (!draft.loaded && draft.work == null) retry(draft)
    }

    internal fun detach(draft: GroupComposer) {
        draft.readers--
        trimEditor(draft)
    }

    private fun trimEditor(draft: GroupComposer) {
        if (draft.readers == 0 && draft.work == null && !draft.importing && !draft.sending && draft.value == draft.persisted) {
            composers.remove(draft.groupId, draft)
        }
    }

    internal fun retry(draft: GroupComposer) {
        if (draft.disposed || draft.work != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!draft.loaded) {
                    draft.persisted = withContext(Dispatchers.IO) { store.loadDraft(draft.groupId) }
                    draft.apply(draft.persisted)
                    draft.loaded = true
                }
                while (draft.value != draft.persisted && !draft.disposed) {
                    val snapshot = draft.value
                    withContext(Dispatchers.IO) { store.saveDraft(draft.groupId, snapshot) }
                    draft.persisted = snapshot
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (draft.loaded) draft.saveFailed = true else draft.loadFailed = true
            } finally {
                draft.work = null
                trimEditor(draft)
            }
        }
        draft.loadFailed = false
        draft.saveFailed = false
        draft.work = job
        job.start()
    }

    internal fun updateDraft(draft: GroupComposer, update: (GroupDraft) -> GroupDraft) {
        if (!draft.canEdit) return
        draft.apply(update(draft.value))
        if (draft.value != draft.persisted) retry(draft)
    }

    internal fun removeAttachment(draft: GroupComposer, id: String) {
        val file = draft.files.singleOrNull { it.id == id } ?: return
        if (!draft.canEdit || draft.importing) return
        updateDraft(draft) { it.copy(attachments = it.attachments - file) }
    }

    internal suspend fun importInto(draft: GroupComposer, item: SystemDraft): DraftImportResult {
        if (item.target != groupConversation(draft.groupId) || composers[draft.groupId] !== draft ||
            !draftInbox.isHead(item)) return DraftImportResult.Obsolete
        if (!draft.canImport) return DraftImportResult.Wait
        draft.importing = true
        try {
            return item.importOnPhone(repo, importer) { files ->
                draft.committing = true
                try {
                    draft.work?.join()
                    if (draft.disposed || composers[draft.groupId] !== draft || !draftInbox.isHead(item)) {
                        return@importOnPhone false
                    }
                    val before = draft.value
                    val next = before.copy(text = item.appendTo(before.text), attachments = before.attachments + files)
                    withContext(Dispatchers.IO) { store.saveDraft(draft.groupId, next, item.id) }
                    draft.apply(next)
                    draft.persisted = next
                    draft.saveFailed = false
                    true
                } finally { draft.committing = false }
            }
        } finally {
            draft.importing = false
            trimEditor(draft)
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

    private fun edit(id: String, block: suspend (GroupThread) -> Unit): kotlinx.coroutines.Deferred<Boolean>? {
        if (id in lanes || id in sending || id in editing || composers[id]?.importing == true) {
            messages.toast("请等群内工作结束再修改。")
            return null
        }
        editing += id
        change(id) { it.copy(managing = true) }
        return scope.async {
            val release = generation.tryAcquireChatOperation("group:$id")
            try {
                check(release != null)
                if (store.pending().any { it.groupId == id }) throw GroupIssue(UNCONFIRMED_REPLY)
                val thread = checkNotNull(store.get(id))
                remote.manage(thread) { block(thread) }
                true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.toast((e as? GroupIssue)?.reason ?: "未能修改群聊，请稍后重试。"); false }
            finally {
                release?.invoke()
                editing -= id
                if (id in states.value) change(id) { it.copy(managing = false) }
            }
        }
    }

    private suspend fun revoke(id: String, members: Collection<String>) {
        for (key in members.distinct().mapNotNull { HostedId.parse(it) }) try { remote.delete(id, key) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw GroupIssue("未能确认所有设备的清理结果。手机记录仍保留，部分设备可能已清理，请连接原设备后重试。") }
    }

    suspend fun saveAnnouncement(id: String, original: String, draft: String): Boolean = edit(id) { thread ->
        val profile = thread.profile
        check(profile.announcement == original)
        val next = profile.copy(announcement = draft.trim())
        require(next.isValid())
        if (next != profile) store.append(id, GroupEvent(profile = next))
    }?.await() == true

    fun update(id: String, profile: GroupProfile) = edit(id) { thread ->
        require(profile.isValid())
        if (thread.profile != profile) {
            val removed = thread.profile.members.map { it.id }.toSet() - profile.members.map { it.id }.toSet()
            revoke(id, removed)
            store.append(id, GroupEvent(profile = profile))
            if (removed.isNotEmpty()) confirmations.forget(id, removed)
        }
    }

    private fun GroupThread.remoteOwners() = profile.members.map { it.id } + events.flatMap { it.mentions }

    fun clear(id: String) = edit(id) { thread ->
        val draft = composers[id]
        draft?.sending = true
        try {
            draft?.work?.join()
            if (draft?.saveFailed == true) throw GroupIssue("请先保存草稿再清空群记录。")
            revoke(id, thread.remoteOwners())
            store.clear(id, thread.events.last().id)
            readingPositions.forget(id)
            confirmations.forget(id)
            if (draft != null) {
                draft.persisted = draft.persisted.copy(replyTo = null)
                draft.apply(draft.value.copy(replyTo = null))
            }
            change(id) { GroupActivity(managing = true) }
            messages.toast("群记录已清空，群资料和草稿已保留。")
        } finally { draft?.sending = false }
    }

    fun delete(id: String, onDeleted: () -> Unit) = edit(id) { thread ->
        revoke(id, thread.remoteOwners())
        store.delete(id)
        draftInbox.remove(groupConversation(id))
        onDeleted()
        readingPositions.forget(id)
        confirmations.forget(id)
        composers.remove(id)?.let { draft ->
            draft.disposed = true
            draft.work?.join()
        }
        states.value -= id
    }

    internal suspend fun loadMemberContext(thread: GroupThread, member: GroupMember, allowRemote: Boolean): GroupMemberContext? {
        if (!allowRemote && HostedId.parse(member.id) != null) return null
        return inspect(thread, member, null)
    }

    internal suspend fun compactMemberContext(thread: GroupThread, member: GroupMember, target: GroupCompaction): GroupMemberContext? =
        scope.async { inspect(thread, member, target) }.await()

    private suspend fun inspect(thread: GroupThread, member: GroupMember, target: GroupCompaction?): GroupMemberContext? {
        val compact = target != null
        val id = thread.id
        val owner = "group:$id"
        if (id in editing || id in lanes || id in sending || (compact && composers[id]?.importing == true) ||
            member !in thread.profile.members) return null
        val release = generation.tryAcquireChatOperation(owner) ?: return null
        val free = generation.tryAcquireChatOperation(member.id)
        if (free == null) { release(); return null }
        if (compact) {
            editing += id
            change(id) { it.copy(managing = true) }
        }
        var stopped = false
        try {
            if (store.pending().any { it.groupId == id }) throw GroupIssue(UNCONFIRMED_REPLY)
            if (store.get(id)?.events?.lastOrNull()?.id != thread.events.last().id) throw GroupIssue("群记录已变化，请刷新。")
            suspend fun read() = withContext(Dispatchers.Default) {
                val key = HostedId.parse(member.id)
                val delivery = repo.preferences.settings.first().deliverResponse
                if (key == null) localContext(GroupTurn.idle(thread, member.id, remote = false, delivery = delivery), target)
                else remote.context(thread, key, target, delivery)
            }
            return if (!compact) read() else {
                var task: Job? = null
                host.run(GenerationProgress(owner, GenerationPhase.COMPACTING), requestStop = {
                    stopped = true
                    task?.cancel(GenerationStopped())
                }) {
                    coroutineScope {
                        task = currentCoroutineContext().job
                        if (stopped) throw GenerationStopped()
                        read()
                    }
                }
            }
        } catch (e: GenerationStopped) {
            currentCoroutineContext().ensureActive()
            return null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (compact || e is GroupDeliveryTooLong) messages.toast(when (e) {
                is GroupIssue -> e.reason
                is CompactionFailure -> e.reason
                else -> "未能确认压缩结果，请先刷新核对。"
            })
            return null
        } finally {
            try {
                if (compact) withContext(NonCancellable) {
                    try {
                        if (stopped) for (run in store.stopPending(id)) {
                            if (remote.settleStop(run, sharedChannel = false)) store.forget(run.runId)
                        }
                        if (store.pending().any { it.groupId == id }) change(id) { it.copy(error = UNCONFIRMED_REPLY, canReconnect = true) }
                    } catch (_: Exception) { change(id) { it.copy(error = UNCONFIRMED_REPLY, canReconnect = true) } }
                }
            } finally {
                free()
                release()
                if (compact) {
                    editing -= id
                    change(id) { it.copy(managing = false) }
                }
            }
        }
    }

    internal fun send(draft: GroupComposer, mentions: List<String>,
                      authorizedRemotes: Set<String>, expectedDraft: GroupDraft = draft.value) {
        val id = draft.groupId
        if (!draft.canImport || composers[id] !== draft || id in sending) return
        val snapshot = draft.value
        if (snapshot != expectedDraft) return
        val expectedRemotes = if (snapshot.attachments.isEmpty()) emptySet() else
            mentions.filter { HostedId.parse(it) != null }.toSet()
        // A queued round must never infer consent from the current UI, a later roster or an assistant reply.
        if (authorizedRemotes != expectedRemotes) return
        val event = GroupEvent(text = snapshot.text.trim(), mentions = mentions.distinct(),
            attachments = snapshot.attachments, remoteAttachmentRecipients = authorizedRemotes.toList())
        if (event.text.isBlank() && event.mentions.isEmpty() && event.attachments.isEmpty()) return
        val admission = GroupSendAdmission().also { sending[id] = it }
        draft.sending = true
        if (event.mentions.isNotEmpty()) change(id) { it.copy(admitting = true) }
        scope.launch {
            try {
                try {
                    draft.work?.join()
                    check(draft.persisted == snapshot && !draft.saveFailed) { "Unsaved group draft" }
                    // Never append to a queue after its worker has finished draining it.
                    lanes[id]?.takeIf { it.closing || it.job?.isActive == false }?.job?.join()
                    if (!admission.stopped && event.mentions.isNotEmpty() && id !in lanes &&
                        store.pending().any { it.groupId == id } && !admission.stopped) {
                        throw GroupIssue(UNCONFIRMED_REPLY)
                    }
                    val release = if (id in lanes) null else generation.acquireChatOperationWhenFree("group:$id")
                    try {
                        currentCoroutineContext().ensureActive()
                        withContext(NonCancellable) {
                            store.sendDraft(id, snapshot, event)
                            draft.persisted = GroupDraft()
                            draft.apply(draft.persisted)
                        }
                    } finally { release?.invoke() }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    change(id) { it.copy(error = (e as? GroupIssue)?.reason ?: "消息未发送，请核对群成员和附件。") }
                    return@launch
                }
                currentCoroutineContext().ensureActive()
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
            } finally {
                sending.remove(id)
                draft.sending = false
                if (states.value[id]?.admitting == true) change(id) { it.copy(admitting = false) }
                trimEditor(draft)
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

    internal fun approve(id: String, card: GroupApproval, decision: GroupDecision) {
        if (card in states.value[id]?.approvals.orEmpty().values) card.decision.complete(decision)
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
                    canReconnect = unresolved, admitting = it.admitting, syncError = it.syncError) }
            } catch (_: Exception) {
                change(id) { GroupActivity(error = "未能确认回复状态，请稍后核对。", canReconnect = true,
                    admitting = it.admitting, syncError = it.syncError) }
            }
        }

        private suspend fun stopRemote() = coroutineScope {
            for (run in store.stopPending(id)) launch {
                try {
                    withTimeout(20_000) {
                        if (remote.settleStop(run, sharedChannel = true)) store.forget(run.runId)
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

        // A name is public only once the owner host actually saved it. Keep this round's
        // sender snapshots stable and refresh after all its responders have published.
        private val checkNames = mutableSetOf<String>()

        private suspend fun ask(member: GroupMember, card: GroupApproval): Boolean {
            change(id) { it.copy(approvals = it.approvals + (member to card)) }
            try {
                progress()
                return when (card.decision.await()) {
                    GroupDecision.DENY -> false
                    GroupDecision.ALLOW -> {
                        if (card is GroupApproval.Tool && card.call.name == UpdateProfileTool.TOOL_NAME &&
                            card.preview?.containsKey(UpdateProfileTool.NAME) == true) checkNames += member.id
                        true
                    }
                    GroupDecision.REMEMBER_SITE -> {
                        check(card is GroupApproval.Tool && HostedId.parse(member.id) == null)
                        com.henry.dalapp.feature.chat.browser.rememberBrowserSite(member.id, card.call, checkNotNull(card.preview))
                        true
                    }
                }
            } finally {
                card.decision.cancel()
                change(id) { it.copy(approvals = it.approvals - member) }
                progress()
            }
        }
        private fun approvals(member: GroupMember) = object : ApprovalRequester {
            override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) =
                ask(member, GroupApproval.Tool(call))
            override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject) =
                ask(member, GroupApproval.Tool(call, preview))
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
            // All members of a new round share one setting, independent of where or when they start.
            val delivery = if (prior.isEmpty()) repo.preferences.settings.first().deliverResponse else DeliverResponseConfig()
            val roster = inputs.first().thread.profile.members.associateBy { it.id }
            change(id) { state -> state.copy(responders = inputs.map { GroupResponder(roster.getValue(it.memberId)) },
                discussing = discussion, waiting = rounds.waiting.mapNotNull(roster::get)) }
            progress()
            val servers = inputs.mapNotNull { HostedId.parse(it.memberId)?.server }.groupingBy { it }.eachCount()
            runGroupRound(inputs, { input, e ->
                val name = roster.getValue(input.memberId).name
                val reason = when (e) {
                    is GroupIssue -> e.reason
                    is InterruptedReply -> e.issue.label
                    is com.henry.dalapp.agent.ExpressionProblem -> e.detail
                    is com.henry.dalapp.agent.UnfinishedGoal -> e.detail
                    is com.henry.dalapp.agent.IncompleteToolWork -> e.detail
                    else -> "未能完成回复，请检查这位成员的模型和权限。"
                }
                change(id) { it.copy(error = listOfNotNull(it.error, "$name：$reason").joinToString("\n")) }
            }) { input ->
                val member = input.memberId
                val sharedChannel = (HostedId.parse(member)?.server?.let(servers::get) ?: 0) > 1
                try { execute(input, roster.getValue(member), prior[member], sharedChannel, delivery) }
                finally {
                    change(id) { state -> state.copy(responders = state.responders.filterNot { it.member.id == member }) }
                    progress()
                }
            }
            if (checkNames.isNotEmpty() || prior.isNotEmpty()) {
                val serversToCheck = (checkNames + prior.keys).mapNotNull { HostedId.parse(it)?.server }.toSet()
                checkNames.clear()
                for (device in fleet.devices.value.values.filter { it.paired && it.serverId in serversToCheck }) {
                    try { fleet.ensureAvailable(device.sshId, refreshRoster = true) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        change(id) { it.copy(error = it.error ?: "未能刷新成员名称，请检查原设备连接。") }
                    }
                }
                snapshot(refresh = true)
            }
        }

        private suspend fun execute(input: GroupInput, sender: GroupMember, prior: PendingGroupRun?, sharedChannel: Boolean,
                                    delivery: DeliverResponseConfig) {
            if (prior != null && input.thread.events.any { it.id == prior.runId }) {
                store.forget(prior.runId)
                return
            }
            val release = generation.tryAcquireChatOperation(sender.id) ?: throw GroupIssue(resources.getString(DesignR.string.status_busy))
            try {
                val hosted = HostedId.parse(sender.id) != null
                val run = prior ?: if (hosted) remote.start(input, delivery) { sent, total ->
                    update(sender.id) { it.copy(uploadPercent = if (total > 0) (sent * 100 / total).toInt() else null) }
                }.also { update(sender.id) { it.copy(uploadPercent = null) } } else
                    PendingGroupRun(id, sender.id, UUID.randomUUID().toString(), input.triggerId)
                suspend fun recover(): GroupOutput? {
                    val media = GroupTurn(input).recoverMedia(store.work(id, sender.id)) ?: return null
                    return confirmGroupMedia(media, input.triggerId) { ask(sender, it) }
                }
                var notified = false
                fun reportOversizedProgress() {
                    if (notified) return
                    notified = true
                    val notice = "${sender.name} 的进度消息过长，未发到群里。"
                    change(id) { it.copy(error = listOfNotNull(it.error, notice).joinToString("\n")) }
                }
                val output = when {
                    hosted -> remote.await(run, { update ->
                        val progress = update.bounded()
                        if (progress.text == null) reportOversizedProgress()
                        else store.append(id, progress.event(sender, input.triggerId))
                    }, sharedChannel = sharedChannel) { ask(sender, it) }
                    prior != null -> recover()
                    else -> {
                        if (pending().any { it.memberId == sender.id }) throw GroupIssue("请先核对上一次回复。")
                        try {
                            local(GroupTurn(input, delivery = delivery), run, approvals(sender), ::reportOversizedProgress) { active ->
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
                if (output == null) {
                    // An explicit refusal closes this original offer, even if Stop follows immediately.
                    withContext(NonCancellable) { store.forget(run.runId) }
                    return
                }
                currentCoroutineContext().ensureActive()
                require((output.text.isNotBlank() || output.attachments.isNotEmpty()) && sender.id !in output.mentions)
                val event = GroupEvent(id = run.runId, sender = sender,
                    text = output.text, mentions = output.mentions.distinct(), replyTo = output.replyTo, triggerId = input.triggerId,
                    attachments = output.attachments, expression = output.expression)
                if (hosted) remote.publish(run, event) else store.publishLocal(run, event)
                currentCoroutineContext().ensureActive()
                if (prior == null) {
                    onReplyCommitted(id, event)
                    enqueue(event)
                } else if (event.mentions.isNotEmpty()) change(id) {
                    it.copy(error = "已取回回复。如需其他成员回答，请重新点名。")
                }
            } finally { release() }
        }
    }
}
