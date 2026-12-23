package com.henry.dalapp.ui.screens

import android.net.Uri
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.R
import com.henry.dalapp.agent.ChatPreview
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.agent.chatPreview
import com.henry.dalapp.agent.groupConversation
import com.henry.dalapp.feature.chat.AssistantActivity
import com.henry.dalapp.feature.chat.AssistantPresence
import com.henry.dalapp.feature.chat.GroupActivity
import com.henry.dalapp.feature.chat.LocalChat
import com.henry.dalapp.feature.chat.SystemDestination
import com.henry.dalapp.feature.shell.ShellUiState
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostTaskReceipt
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.integration.SystemTarget
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.storage.*
import com.henry.dalapp.tasks.InboxTaskReceipt
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.ui.components.ChatAvatarCatalog
import com.henry.dalapp.ui.components.ChatAvatarMember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

private const val EMPTY_HEAD = "empty" // A presentation anchor, never a message or viewport ID.

/** A projection, never a second transcript. An approval belongs to the channel that can resolve it. */
internal data class InboxRow(
    val target: SystemTarget,
    val preview: ChatPreview?,
    val prefs: ChatPreferences,
    val draft: InboxDraft? = null,
    val phase: GenerationPhase? = null,
    val reconnect: Boolean = false,
    val connection: AssistantPresence? = null,
    val journal: String? = null,
    val task: InboxTaskReceipt? = null,
    val hostedTask: HostTaskReceipt? = null,
    val members: Int = 0,
    val awaitingImport: Boolean = false,
) {
    val key get() = target.id
    val group get() = target.destination == SystemDestination.GROUP
    val attention get() = phase == GenerationPhase.APPROVAL || reconnect
    val lastId get() = preview?.id ?: EMPTY_HEAD
    val hidden get() = prefs.hiddenUntilId == lastId && phase == null && !attention && !awaitingImport
    val recent get() = !hidden && (preview != null || draft != null || attention || phase != null || awaitingImport ||
        prefs.pinned || prefs.markedUnread || task != null || hostedTask != null)
    val unread: Int get() {
        val head = preview
        if (head == null || prefs.seenIncoming < 0 || head.incoming <= 0 || head.incoming < prefs.seenIncoming ||
            prefs.seenId == head.lastIncomingId)
            return if (prefs.markedUnread) 1 else 0
        // An edited/replaced last incoming message can change identity without changing the count.
        return (head.incoming - prefs.seenIncoming).coerceAtLeast(1)
    }
    val badge get() = if (hidden || prefs.muted) 0 else unread
    // A VPS receipt has a start, not a finish: only infer it is newer if it also started later.
    val taskIsLatest get() = (task?.finishedAt ?: hostedTask?.startedAt)?.let { at ->
        preview?.let { at > it.createdAt } ?: true
    } ?: false
}

internal val inboxOrder = compareByDescending<InboxRow> { it.prefs.pinned }
    .thenByDescending { it.preview?.createdAt }.thenBy { it.key }

internal fun ChatPreferences.readThrough(head: ChatPreview?) = copy(
    seenIncoming = head?.incoming ?: 0, seenId = head?.lastIncomingId, markedUnread = false,
)

private fun ChatPreferences.sameCursor(other: ChatPreferences) =
    seenIncoming == other.seenIncoming && seenId == other.seenId && markedUnread == other.markedUnread

/** The viewport reports a real message ID; even the last incoming ID is not enough if there is a newer head. */
internal fun ChatPreferences.readMeasured(observed: ChatPreferences, head: ChatPreview?, measured: String): ChatPreferences =
    if (head != null && head.id == measured && seenIncoming >= 0 && sameCursor(observed)) readThrough(head) else this

/** Reconcile against an authoritative head only: unknown/failed/cached absence is not a clear. */
internal fun ChatPreferences.reconcileInboxHead(observed: ChatPreferences, head: ChatPreview?): ChatPreferences {
    val history = when {
        !sameCursor(observed) || seenIncoming < 0 -> this
        head == null && (seenIncoming > 0 || seenId != null || markedUnread) -> readThrough(null)
        head != null && head.incoming < seenIncoming -> copy(seenIncoming = head.incoming, seenId = head.lastIncomingId)
        head != null && seenId == head.lastIncomingId && seenIncoming != head.incoming -> copy(seenIncoming = head.incoming)
        else -> this
    }
    val anchor = history.hiddenUntilId
    return if (anchor != null && anchor == observed.hiddenUntilId && anchor != (head?.id ?: EMPTY_HEAD))
        history.copy(hiddenUntilId = null) else history
}

internal class InboxActions(
    private val store: ChatPresentationStore, private val repo: DalappRepository, private val scope: CoroutineScope,
    private val onFailure: () -> Unit, private val reports: InboxReadReports,
) {
    var writeFailed by mutableStateOf(false)
        private set

    suspend fun persist(action: suspend ChatPresentationStore.() -> Unit): Boolean = try {
        store.action()
        true
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { writeFailed = true; onFailure(); false }

    // Only repeatable projections/maintenance use the page retry. An explicit user edit must be
    // issued again from its control: never retain a photo URI or replay a stale toggle after reload.
    private fun save(action: suspend ChatPresentationStore.() -> Unit) = scope.launch {
        try { store.action() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { onFailure() }
    }
    fun markRead(id: String, read: Boolean, head: ChatPreview?, observed: ChatPreferences) {
        reports.invalidate(id)
        save { update(id) { current ->
            if (!read) current.copy(markedUnread = true)
            else if (current.sameCursor(observed)) current.readThrough(head) else current
        } }
    }
    fun change(id: String, edit: (ChatPreferences) -> ChatPreferences) = save { update(id, edit) }
    fun avatar(id: String, uri: Uri?) = save { setAvatar(id, uri) }
    fun nickname(name: String) = save { setSelfNickname(name) }
    fun retry() = save {
        writeFailed = false
        reload()
        if (repo.restoreResetFailure.value != null) repo.retryRestoreReset()
    }
}

internal data class Inbox(
    val byKey: Map<String, InboxRow>, val friends: List<InboxRow>, val messages: List<InboxRow>,
    val globalTask: InboxTaskReceipt?, val presentation: ChatPresentationState,
    val avatars: ChatAvatarCatalog, val actions: InboxActions, val failed: Boolean, val retry: () -> Unit,
    val loading: Boolean, val reports: InboxReadReports,
) {
    val unread = messages.sumOf { it.badge }
    val groups = byKey.values.filter { it.group }.sortedWith(compareBy({ it.target.name }, { it.key }))
}

private data class Projection<T>(val value: T? = null, val failed: Boolean = false)

@Composable
private fun <T> observeProjection(owner: Any, retry: Int, query: () -> Flow<T>): Projection<T> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var projection by remember(owner) { mutableStateOf(Projection<T>()) }
    LaunchedEffect(owner, retry, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            flow { emitAll(query()) }.catch { projection = projection.copy(failed = true) }
                .collect { projection = Projection(it) }
        }
    }
    return projection
}

private fun Collection<HostDevice>.pairedHosts() = filter { it.paired && it.serverId.isNotBlank() }

internal fun expiredInboxPreferences(keys: Set<String>, present: Set<String>, hosts: Collection<HostDevice>): Set<String> {
    return keys.filterTo(mutableSetOf()) { key ->
        val owner = HostedId.parse(key)
        key != "self" && key !in present && (owner == null || hosts.confirmsRemoval(owner))
    }
}

internal fun inboxPhase(
    destination: SystemDestination, local: AssistantActivity? = null, group: GroupActivity? = null,
    device: HostDevice? = null, assistant: HostAssistant? = null,
): GenerationPhase? = when (destination) {
    // Delegation belongs to its executing assistant; local activities are already keyed by that ID.
    SystemDestination.PHONE -> local?.phase
    SystemDestination.GROUP -> when {
        !group?.approvals.isNullOrEmpty() -> GenerationPhase.APPROVAL
        group?.responders?.any { it.compacting } == true -> GenerationPhase.COMPACTING
        group != null && (group.admitting || group.responders.isNotEmpty() || group.waiting.isNotEmpty()) -> GenerationPhase.GENERATING
        else -> null
    }
    SystemDestination.HOST -> assistant?.active?.takeIf {
        device?.hasCurrentRoster == true && it.groupId.isEmpty()
    }?.let { run ->
        when {
            run.status == "APPROVAL" -> GenerationPhase.APPROVAL
            run.compacting -> GenerationPhase.COMPACTING
            else -> GenerationPhase.GENERATING
        }
    }
}

@Composable
internal fun rememberInbox(
    repo: DalappRepository, chat: LocalChat, targets: List<SystemTarget>, hosts: Collection<HostDevice>,
    groups: List<GroupThread>, groupRuns: Map<String, GroupActivity>, runs: Map<String, AssistantActivity>,
    shell: ShellUiState, complete: Boolean, reports: InboxReadReports,
): Inbox {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { ChatPresentationStore.get(context) }
    val presentation by store.state.collectAsStateWithLifecycle()
    val resetFailure by repo.restoreResetFailure.collectAsStateWithLifecycle()
    val groupFailure by chat.groups.rosterFailed.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val actions = remember(store, scope, chat, repo) {
        InboxActions(store, repo, scope, { chat.showToast(context.getString(R.string.inbox_save_failed)) }, reports)
    }
    var retry by remember { mutableIntStateOf(0) }
    val phone = observeProjection(repo, retry) { repo.observeChatPreviews() }
    val drafts = observeProjection(chat, retry) {
        repo.observeInboxDrafts(context, chat.fleet.devices.map { map ->
            map.values.pairedHosts().flatMapTo(mutableSetOf()) { host ->
                host.assistants.map { HostedId(host.serverId, it.id) }
            }
        })
    }
    val receipts = observeProjection(repo, retry) { repo.taskStore.observeInboxTaskReceipts() }
    val publicHeads = observeProjection(chat, retry) {
        chat.groups.roster.filterNotNull().map { threads ->
            threads.associate { groupConversation(it.id) to it.chatPreview() }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }
    val avatars = remember(presentation.avatars, groups, targets) {
        ChatAvatarCatalog(presentation.avatars, groups.associate { group ->
            groupConversation(group.id) to group.profile.members.map { ChatAvatarMember(it.id, it.name) }
        }, targets.associate { it.id to it.chatTitle(context) })
    }
    val latest = remember(receipts.value) {
        receipts.value.orEmpty().filterNot { it.status == RunStatus.QUIET }.groupBy { it.assistantId }
            .mapValues { (_, runs) -> runs.maxWith(compareBy({ it.finishedAt }, { it.runId })) }
    }
    val remote = remember(hosts) {
        hosts.pairedHosts().flatMap { host -> host.assistants.map { HostedId(host.serverId, it.id).key to (host to it) } }.toMap()
    }
    val pendingDrafts by chat.systemDrafts.collectAsStateWithLifecycle()
    val items = remember(targets, remote, avatars.groups, runs, groupRuns, phone.value, publicHeads.value, drafts.value,
        latest, presentation.preferences, pendingDrafts) {
        targets.associate { target ->
            val id = target.id
            val (device, assistant) = remote[id] ?: (null to null)
            val local = runs[id]?.takeIf { target.phone }
            val group = groupRuns[id.removePrefix("group:")].takeIf { target.destination == SystemDestination.GROUP }
            val connection = when {
                device == null -> null
                device.outdated -> AssistantPresence.UPGRADE
                !device.online && device.connectionChecked -> AssistantPresence.OFFLINE
                !device.hasCurrentRoster -> AssistantPresence.CONNECTING
                else -> null
            }
            val preview = when (target.destination) {
                SystemDestination.PHONE -> phone.value?.get(id)
                SystemDestination.GROUP -> publicHeads.value?.get(id)
                SystemDestination.HOST -> assistant?.preview
            }
            id to InboxRow(target, preview, presentation.forChat(id), drafts.value?.get(id),
                inboxPhase(target.destination, local, group, device, assistant), group?.canReconnect == true,
                connection, local?.conversationId?.takeIf { local.scheduled && it != id }, latest[id],
                assistant?.latestTask, avatars.groups[id]?.size ?: 0, awaitingImport = id in pendingDrafts)
        }
    }

    val initialized = presentation.loaded && presentation.readFailure == null
    val knownHeads = buildMap {
        for ((id, row) in items) {
            val known = when (row.target.destination) {
                SystemDestination.PHONE -> phone.value != null && !phone.failed
                SystemDestination.GROUP -> publicHeads.value?.containsKey(id) == true && !publicHeads.failed &&
                    chat.groups.roster.value != null
                SystemDestination.HOST -> remote[id]?.first?.hasCurrentRoster == true
            }
            if (known) put(id, row.preview to row.prefs)
        }
    }
    val draftOwners = hosts.associate { host -> host.sshId to (host.serverId to host.confirmedOwnerIds()) }
    LaunchedEffect(chat.fleet, complete, draftOwners, retry) {
        if (complete) actions.persist { chat.fleet.discardRetiredDrafts() }
    }
    val keysWithPreferences = presentation.preferences.keys + presentation.avatars.keys + pendingDrafts.keys
    val removed = if (!initialized || !complete) emptySet() else
        expiredInboxPreferences(keysWithPreferences, items.keys, hosts)
    LaunchedEffect(repo, removed, retry) {
        if (removed.isEmpty()) return@LaunchedEffect
        actions.persist {
            val fleet = chat.fleet
            if (chat.groups.roster.value == null || !fleet.storageReady.value || fleet.storageFailed.value) return@persist
            val local = if (removed.any { SystemDestination.of(it) == SystemDestination.PHONE })
                repo.observeConversations().first() else emptyList()
            val roster = chat.groups.roster.value ?: return@persist
            val liveHosts = fleet.devices.value.values
            val live = buildSet {
                local.forEach { add(it.id) }
                roster.forEach { add(groupConversation(it.id)) }
                liveHosts.pairedHosts().forEach { host ->
                    host.assistants.forEach { add(HostedId(host.serverId, it.id).key) }
                }
            }
            val confirmed = expiredInboxPreferences(removed, live, liveHosts)
            if (confirmed.isNotEmpty() && !fleet.storageFailed.value) {
                val discarded = confirmed.intersect(chat.systemDrafts.value.keys)
                discarded.forEach(chat::discardPendingDrafts)
                if (discarded.isNotEmpty()) chat.showToast(context.getString(R.string.integration_capture_removed))
                removeAll(confirmed)
            }
        }
    }
    val readyToRead = initialized && resetFailure == null
    LaunchedEffect(repo, knownHeads, readyToRead, retry) {
        if (!readyToRead) return@LaunchedEffect
        actions.persist {
            val unseeded = knownHeads.filterValues { (_, prefs) -> prefs.seenIncoming < 0 }
            if (unseeded.isNotEmpty()) {
                // Restore resets cursors after committing history, which might not have reached the
                // composition yet. Seed from a fresh canonical snapshot, never the old display head.
                val hasLocalSeeds = unseeded.keys.any { SystemDestination.of(it) == SystemDestination.PHONE }
                val livePhone = if (hasLocalSeeds) repo.observeChatPreviews().first() else emptyMap()
                val phoneKeys = if (hasLocalSeeds) repo.observeConversations().first().mapTo(hashSetOf()) { it.id }
                    else emptySet()
                val baselines = buildMap {
                    for (key in unseeded.keys) {
                        val head = when (SystemDestination.of(key)) {
                            SystemDestination.PHONE -> if (key in phoneKeys) livePhone[key] else continue
                            SystemDestination.GROUP -> {
                                val thread = repo.groups.get(key.removePrefix("group:")) ?: continue
                                thread.chatPreview()
                            }
                            SystemDestination.HOST -> {
                                val id = checkNotNull(HostedId.parse(key))
                                val device = chat.fleet.devices.value.values.singleOrNull { it.serverId == id.server && it.hasCurrentRoster }
                                    ?: continue
                                val assistant = device.assistants.singleOrNull { it.id == id.assistant } ?: continue
                                assistant.preview
                            }
                        }
                        put(key, (head?.incoming ?: 0) to head?.lastIncomingId)
                    }
                }
                seedReads(baselines)
            }
            for ((key, value) in knownHeads) {
                val (head, observed) = value
                if (observed.seenIncoming >= 0 && observed.reconcileInboxHead(observed, head) != observed) {
                    update(key) { it.reconcileInboxHead(observed, head) }
                }
            }
        }
    }
    val pending = reports.snapshot()
    val retired = if (complete) expiredInboxPreferences(pending.keys, items.keys, hosts) else emptySet()
    for ((owner, event) in pending) key(owner) {
        val known = knownHeads[owner]
        LaunchedEffect(event, readyToRead, known, owner in retired, retry) {
            if (owner in retired) {
                reports.acknowledge(owner, event)
                return@LaunchedEffect
            }
            if (!readyToRead || known == null) return@LaunchedEffect
            val (head, observed) = known
            when {
                !observed.sameCursor(event.cursor) -> reports.acknowledge(owner, event)
                head?.id != event.id -> Unit // A newer or stale roster is never a receipt for this message.
                observed.readMeasured(observed, head, event.id) == observed -> reports.acknowledge(owner, event)
                actions.persist { update(owner) { it.readMeasured(event.cursor, head, event.id) } } -> reports.acknowledge(owner, event)
            }
        }
    }
    return remember(items, shell.conversations, shell.settings.assistantSidebarOrder, latest, presentation, avatars,
        phone, drafts, receipts, publicHeads, resetFailure, readyToRead, knownHeads, actions, groupFailure, retry, actions.writeFailed) {
        val fallback = shell.conversations.filter { it.isAssistant }.sortedWith(compareBy({ it.createdAt }, { it.id })).map { it.id } +
            items.values.filter { it.target.destination == SystemDestination.HOST }.map { it.key }
        val ordered = AssistantSidebarOrder.reconcile(shell.settings.assistantSidebarOrder.orEmpty(), fallback)
        Inbox(items, ordered.mapNotNull(items::get), items.values.filter { it.recent }.sortedWith(inboxOrder),
            latest[null], presentation, avatars, actions,
            phone.failed || drafts.failed || receipts.failed || publicHeads.failed || groupFailure || presentation.readFailure != null ||
                presentation.photoCleanupFailure != null || resetFailure != null || actions.writeFailed,
            retry = { retry++; chat.groups.retryRoster(); actions.retry() },
            loading = phone.value == null && !phone.failed || publicHeads.value == null && !publicHeads.failed && !groupFailure,
            reports = reports)
    }
}

/** Only the latest formal row is reported by each transcript. Keep its ID while the authoritative
 * projection catches up, even after Back. A later explicit mark-unread invalidates an older report. */
internal class InboxReadReports {
    data class Measurement(val id: String, val cursor: ChatPreferences)
    private val pending = mutableStateMapOf<String, Measurement>()
    fun snapshot() = pending.toMap()
    fun saw(key: String, id: String, prefs: ChatPreferences) {
        if (prefs.seenIncoming >= 0) pending[key] = Measurement(id, prefs)
    }
    fun invalidate(key: String) { pending.remove(key) }
    fun acknowledge(key: String, event: Measurement) {
        if (pending[key] === event) pending.remove(key)
    }
}

@Composable
internal fun rememberReadThrough(key: String, row: InboxRow?, inbox: Inbox, visible: Boolean): (String) -> Unit {
    val reports = inbox.reports
    val prefs = row?.prefs
    return remember(reports, key, visible, prefs) {
        { id -> if (visible && prefs != null) reports.saw(key, id, prefs) }
    }
}
