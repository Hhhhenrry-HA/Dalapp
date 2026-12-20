package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.isDelegationEvent

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.storage.HostedModel
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.host.CommandScope
import com.henry.dalapp.host.HostCommands
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.Delegation
import com.henry.dalapp.storage.DelegationReceipt
import com.henry.dalapp.storage.DelegationStatus
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.ui.chat.ChatNotice
import com.henry.dalapp.ui.chat.GeneratingIndicator
import com.henry.dalapp.ui.chat.ThoughtCard
import com.henry.dalapp.ui.chat.UserMessageBubble
import com.henry.dalapp.ui.components.DalappDialogBody
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.dalappPageWidth
import com.henry.dalapp.ui.markdown.MarkdownText
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val RUNNING = "RUNNING"
private const val APPROVAL = "APPROVAL"
private val finishedStatuses = setOf("SUCCEEDED", "FAILED", "STOPPED", "INTERRUPTED")

@Composable
fun HostedChatScreen(
    fleet: HostFleet,
    sshId: String,
    assistantId: String,
    onOpenDrawer: () -> Unit,
    onOpenProviders: () -> Unit,
    onDeleted: () -> Unit,
    onOpenRecipient: (String) -> Unit,
) {
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val profiles by fleet.profiles.collectAsStateWithLifecycle()
    val storageFailed by fleet.storageFailed.collectAsStateWithLifecycle()
    val device = devices[sshId]
    val owner: HostedSessions = viewModel { HostedSessions() }
    val session = remember(owner, fleet, device?.serverId, device?.paired, sshId, assistantId) {
        device?.takeIf { it.paired }?.let { owner.session(fleet, it, assistantId) }
    }
    if (device == null || session == null) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            HostedTopBar(device?.name ?: stringResource(R.string.hosted_chat_title), "", onOpenDrawer)
            Box(Modifier.fillMaxSize().padding(DalappSpacing.Page), contentAlignment = Alignment.Center) {
                ChatNotice(stringResource(if (storageFailed) R.string.hosted_chat_storage else R.string.hosted_chat_pair), true)
            }
        }
        return
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val notifyDeleted by rememberUpdatedState(onDeleted)
    LaunchedEffect(session, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { session.observe() } }
    val deleted = session.deleted
    LaunchedEffect(session, deleted) {
        if (deleted) {
            owner.forget(session)
            notifyDeleted()
        }
    }
    val models = remember(device, profiles) { device.models(profiles) }
    HostedContent(session, device, models, onOpenDrawer, onOpenProviders, onOpenRecipient)
}

private data class HostedKey(val sshId: String, val serverId: String, val assistantId: String)

/** Drafts and unresolved writes survive navigation and Activity recreation, not process death. */
private class HostedSessions : ViewModel() {
    private val sessions = mutableMapOf<HostedKey, HostedSession>()
    fun session(fleet: HostFleet, device: HostDevice, assistantId: String): HostedSession {
        val key = HostedKey(device.sshId, device.serverId, assistantId)
        return sessions.getOrPut(key) { HostedSession(fleet, key, viewModelScope) }
    }

    fun forget(session: HostedSession) { sessions.remove(session.key, session) }
}

private data class HostedTranscript(val rows: List<AgentMessage>, val attachments: Set<String>)

private enum class HostedDialog { MODEL, EDIT, COMMANDS, TASKS, DELETE, RELEASE }
private enum class HostedCommand(val wire: String) {
    CANCEL("cancelContinuations"), SEND("send"), APPROVE("approve"), STOP("stop"), UPDATE("update"), COMMANDS("commands"), DELETE("delete")
}

private data class HostedPersona(val name: String, val identity: String, val soul: String, val mode: ApprovalMode)
private fun HostAssistant.persona() = HostedPersona(name, identity, soul, mode)
private data class HostedPending(val command: HostedCommand, val req: HostRequest, val stopping: Boolean = false, val releasable: Boolean = false)

/** Chat writes are user actions. The subscription reads state; device refresh delegates authorized sync to HostFleet. */
private class HostedSession(private val fleet: HostFleet, val key: HostedKey, private val scope: CoroutineScope) {
    private var readJob: Job? = null
    private var readGeneration = 0L
    private var needsLatest = true
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var rosterNeeded = true
    private var dialogBeforeRelease: HostedDialog? = null
    val positions = ChatReadingPositions()
    val servers get() = fleet.servers
    var pages by mutableStateOf(HostedChatPages())
        private set
    val assistant get() = pages.head?.assistant
    var loadingEarlier by mutableStateOf(false)
        private set
    var earlierFailed by mutableStateOf(false)
        private set
    var draft by mutableStateOf("")
        private set
    var dialog by mutableStateOf<HostedDialog?>(null)
        private set
    var edit by mutableStateOf<HostedPersona?>(null)
        private set
    private var editBase: HostedPersona? = null
    var working by mutableStateOf(false)
        private set
    var verified by mutableStateOf(false)
        private set
    var deleted by mutableStateOf(false)
        private set
    var connectionIssue by mutableStateOf<Int?>(null)
        private set
    var actionIssue by mutableStateOf<Int?>(null)
        private set
    var pending by mutableStateOf<HostedPending?>(null)
        private set

    val actionable get() = verified && !working && !deleted && pending == null
    val manageable get() = actionable && assistant?.let { it.active == null } == true

    suspend fun observe() = coroutineScope {
        wake.tryReceive()
        try {
            while (!deleted) {
                if (!working) {
                    val generation = readGeneration
                    readJob = launch { readLoop(generation) }
                }
                wake.receive()
                cancelRead()
            }
        } finally {
            cancelRead()
            verified = false
        }
    }

    private fun cancelRead() {
        ++readGeneration
        readJob?.cancel()
        readJob = null
    }

    private fun restartRead() { cancelRead(); wake.trySend(Unit) }

    private suspend fun currentRead(generation: Long) =
        currentCoroutineContext().isActive && generation == readGeneration && !working && !deleted

    fun refresh() { rosterNeeded = true; verified = false; restartRead() }

    fun loadEarlier() {
        if (!pages.hasEarlier || loadingEarlier || deleted || working) return
        loadingEarlier = true
        earlierFailed = false
        restartRead()
    }

    private fun rpc(action: String) = HostRequest(action, serverId = key.serverId, assistantId = key.assistantId)
    private suspend fun HostRequest.exchange() = fleet.request(key.sshId, this)
    suspend fun handoff(id: String) = checkNotNull(rpc("handoff").copy(runId = id).exchange().run?.takeIf { it.id == id })
    val tasks = HostedTaskState(scope) { it.copy(serverId = key.serverId, assistantId = key.assistantId).exchange() }

    suspend fun download(file: com.henry.dalapp.host.HostFileRequest) = try {
        checkNotNull(rpc("download").copy(download = file).exchange().file)
    } catch (e: HostFailure) {
        if (e.code == "FILE_LIMIT") throw com.henry.dalapp.ui.components.FileDeliveryLimit()
        throw e
    }

    private data class Lookup(val run: HostRun? = null, val missing: Boolean = false)
    private suspend fun lookup(id: String): Lookup = try {
        Lookup(rpc("run").copy(runId = id).exchange().run?.takeIf { it.id == id })
    } catch (e: CancellationException) { throw e }
    catch (e: HostFailure) { Lookup(missing = e.code == "NOT_FOUND") }
    catch (_: Exception) { Lookup() }

    private suspend fun readLoop(generation: Long) {
        var subscribe = false
        var backoff = 3_000L
        while (currentRead(generation)) {
            if (loadingEarlier && !needsLatest && !pages.hasLater) {
                readEarlier(generation)
                if (!currentRead(generation)) return
            }
            val latest = needsLatest
            try {
                // The snapshot used to enable controls must not predate a pending operation lookup.
                val waiting = pending
                val outcome = waiting?.req?.runId?.takeIf(String::isNotEmpty)?.let { lookup(it) }
                if (!currentRead(generation)) return
                val reply = pages.tailRequest(rpc("chat"), latest, subscribe).exchange()
                if (!currentRead(generation)) return
                val next = pages.acceptTail(reply, key.assistantId, latest)
                if (next.hasLater) {
                    pages = next
                    needsLatest = false
                    verified = false
                    subscribe = false
                    continue
                }
                val previous = assistant
                val confirmed = checkNotNull(next.head).assistant
                if (!verified || previous?.active?.id != confirmed.active?.id || previous?.active?.status != confirmed.active?.status ||
                    previous?.revision != confirmed.revision ||
                    previous?.commands != confirmed.commands) {
                    rosterNeeded = true
                }
                pages = next
                needsLatest = false
                connectionIssue = null
                verified = true
                if (waiting != null && pending === waiting) reconcile(waiting, outcome, confirmed)
                if (rosterNeeded && confirmed.active == null) refreshRoster(generation)
                backoff = 3_000L
                subscribe = true
                if (!loadingEarlier) delay(350L)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!currentRead(generation)) return
                subscribe = false
                val code = (e as? HostFailure)?.code
                if (code == "CURSOR_INVALID" && !latest) {
                    needsLatest = true
                    verified = false
                    continue
                }
                if (code == "NOT_FOUND") { markDeleted(); return }
                disconnected(code?.let(::readIssue) ?: R.string.hosted_chat_offline)
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    private suspend fun readEarlier(generation: Long) {
        if (!pages.hasEarlier) { loadingEarlier = false; return }
        try {
            val reply = rpc("chat").copy(before = pages.first).exchange()
            if (!currentRead(generation)) return
            pages = pages.prepend(reply)
            loadingEarlier = false
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (!currentRead(generation)) return
            loadingEarlier = false
            if (e is HostFailure && e.code == "CURSOR_INVALID") {
                needsLatest = true
                verified = false
            } else earlierFailed = true
        }
    }

    private fun reconcile(item: HostedPending, outcome: Lookup?, assistant: HostAssistant) {
        val exactRun = outcome?.run
        val current = assistant.active?.takeIf { it.id == item.req.runId }
        val resolved = when (item.command) {
            HostedCommand.CANCEL -> assistant.pendingContinuations == 0
            HostedCommand.SEND -> exactRun != null || current != null
            HostedCommand.APPROVE -> current == null || (current.status != APPROVAL || current.approvalId != item.req.approvalId)
            HostedCommand.STOP -> current == null || exactRun?.let { it.status in finishedStatuses } == true
            HostedCommand.UPDATE -> matches(assistant, item.req)
            HostedCommand.COMMANDS -> assistant.commands == item.req.commands
            HostedCommand.DELETE -> false // Absence is confirmed by NOT_FOUND on chat, not by a cached roster.
        }
        if (resolved) accept(item)
        else {
            val checked = when (item.command) {
                HostedCommand.SEND -> outcome?.missing == true
                HostedCommand.APPROVE, HostedCommand.STOP -> exactRun != null || outcome?.missing == true
                HostedCommand.CANCEL, HostedCommand.UPDATE, HostedCommand.COMMANDS, HostedCommand.DELETE -> true
            }
            pending = item.copy(releasable = checked && !item.stopping)
        }
    }

    private suspend fun refreshRoster(generation: Long) {
        try { fleet.refresh(key.sshId) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (currentRead(generation)) connectionIssue =
                if (e is HostFailure && e.code == "AUTH") R.string.hosted_chat_auth else R.string.hosted_chat_list_stale
        }
        if (currentRead(generation)) rosterNeeded = false
    }

    fun updateDraft(text: String) { if (!working && pending?.command != HostedCommand.SEND) draft = text }
    fun updateEdit(value: HostedPersona) { if (!working && pending == null) edit = value }
    fun show(which: HostedDialog) {
        when (which) {
            HostedDialog.MODEL -> if (deleted) return
            HostedDialog.EDIT -> {
                if (!manageable) return
                val base = assistant?.persona() ?: return
                editBase = base
                edit = base
            }
            HostedDialog.TASKS, HostedDialog.COMMANDS -> if (!actionable) return
            HostedDialog.DELETE -> if (!manageable) return
            HostedDialog.RELEASE -> {
                if (!verified || pending?.releasable != true) return
                dialogBeforeRelease = dialog
            }
        }
        actionIssue = null
        dialog = which
    }

    fun close() {
        if (working) return
        if (dialog == HostedDialog.RELEASE) {
            dialog = dialogBeforeRelease
            dialogBeforeRelease = null
            return
        }
        if (dialog == HostedDialog.EDIT) { edit = null; editBase = null }
        dialog = null
    }

    fun release() {
        if (!verified || pending?.releasable != true || working) return
        pending = null
        close()
        verified = false
        restartRead()
    }

    fun send(model: HostedModel) {
        val assistant = this.assistant ?: return
        if (!manageable || draft.isBlank() || model.id != assistant.modelId) return
        val req = rpc(HostedCommand.SEND.wire).copy(runId = UUID.randomUUID().toString(), text = draft,
            modelId = assistant.modelId, mode = assistant.mode, commands = assistant.commands, modelGrant = model.grant)
        submit(HostedCommand.SEND, req) {
            it.active == null && it.modelId == assistant.modelId && it.mode == assistant.mode &&
                it.commands == assistant.commands && currentModel(it.modelId) == model
        }
    }

    fun approve(run: HostRun, allowed: Boolean) {
        if (run.status != APPROVAL || run.approvalId.isBlank()) return
        submit(HostedCommand.APPROVE, rpc(HostedCommand.APPROVE.wire).copy(
            runId = run.id, approvalId = run.approvalId, approved = allowed,
        )) { it.active?.let { next -> next.id == run.id && next.status == APPROVAL && next.approvalId == run.approvalId } == true }
    }

    fun stop(run: HostRun) = submit(HostedCommand.STOP, rpc(HostedCommand.STOP.wire).copy(runId = run.id)) { it.active?.id == run.id }

    fun choose(modelId: String) {
        val assistant = this.assistant ?: return
        if (!manageable || currentModel(modelId) == null) return
        if (assistant.modelId == modelId) { close(); return }
        update(assistant, assistant.persona(), modelId)
    }

    fun saveEdits() {
        val assistant = this.assistant ?: return
        val value = edit ?: return
        if (!manageable || !ResidentProfile.validName(value.name)) return
        if (assistant.persona() != editBase) { actionIssue = R.string.hosted_chat_edit_changed; return }
        update(assistant, value, assistant.modelId)
    }

    private fun update(assistant: HostAssistant, persona: HostedPersona, modelId: String) {
        submit(HostedCommand.UPDATE, rpc(HostedCommand.UPDATE.wire).copy(
            name = persona.name.trim(), identity = persona.identity, soul = persona.soul, modelId = modelId,
            mode = persona.mode, revision = assistant.revision + 1,
        )) { it == assistant && it.active == null && (it.modelId == modelId || currentModel(modelId) != null) }
    }

    fun commands(value: HostCommands) {
        submit(HostedCommand.COMMANDS, rpc(HostedCommand.COMMANDS.wire).copy(commands = value)) {
            value.revision == it.commands.revision + 1 && (it.active == null || value.scope == CommandScope.OFF)
        }
    }

    fun cancelContinuations() = submit(HostedCommand.CANCEL, rpc(HostedCommand.CANCEL.wire)) { it.pendingContinuations > 0 }

    suspend fun received(): List<Communication> = buildList {
        var before: Long? = null
        do {
            val page = rpc("delegationRuns").copy(before = before).exchange()
            addAll(page.taskRuns.sortedByDescending { it.startedAt }.map { run ->
                Communication(run.id, listOf(run.issuer, run.delegationTitle).filter { it.isNotBlank() }.joinToString(" · "))
            })
            if (!page.hasEarlier) break
            check(page.firstSequence in 1L until (before ?: Long.MAX_VALUE))
            before = page.firstSequence
        } while (true)
    }

    suspend fun communication(id: String): List<AgentMessage> {
        val pages = ArrayDeque<List<AgentMessage>>()
        var before: Long? = null
        do {
            val page = rpc("delegationLog").copy(runId = id, before = before).exchange()
            check(page.run?.id == id)
            pages.addFirst(page.messages)
            if (!page.hasEarlier) break
            check(page.firstSequence in 1L until (before ?: Long.MAX_VALUE))
            before = page.firstSequence
        } while (true)
        return pages.flatten()
    }

    fun delete() = submit(HostedCommand.DELETE, rpc(HostedCommand.DELETE.wire)) { it.active == null }

    private fun currentModel(id: String): HostedModel? {
        val device = fleet.devices.value[key.sshId]?.takeIf { it.paired && it.serverId == key.serverId } ?: return null
        return device.models(fleet.profiles.value).singleOrNull { it.id == id }
    }

    private fun submit(command: HostedCommand, req: HostRequest, applies: (HostAssistant) -> Boolean) {
        if (!actionable || assistant?.let(applies) != true) return
        if (command == HostedCommand.SEND) positions.openLatest = key.assistantId
        working = true
        verified = false
        actionIssue = null
        cancelRead()
        val item = HostedPending(command, req)
        scope.launch {
            try {
                val reply = req.exchange()
                when (command) {
                    HostedCommand.SEND, HostedCommand.APPROVE -> {
                        check(reply.run?.id == req.runId)
                        accept(item)
                    }
                    HostedCommand.STOP -> {
                        val run = checkNotNull(reply.run?.takeIf { it.id == req.runId })
                        if (run.status !in finishedStatuses) pending = item.copy(stopping = true)
                    }
                    HostedCommand.UPDATE -> {
                        check(matches(reply.assistants.single { it.id == key.assistantId }, req))
                        accept(item)
                    }
                    HostedCommand.COMMANDS -> {
                        check(reply.assistants.single { it.id == key.assistantId }.commands == req.commands)
                        accept(item)
                    }
                    HostedCommand.CANCEL -> accept(item)
                    HostedCommand.DELETE -> markDeleted()
                }
            } catch (e: CancellationException) { pending = item; throw e }
            catch (e: HostFailure) {
                val known = actionFailure(e.code)
                if (known == null) pending = item
                else {
                    actionIssue = known
                    if (e.code == "MODEL_UNAVAILABLE") rosterNeeded = true
                }
            } catch (_: Exception) { pending = item }
            finally {
                if (command == HostedCommand.DELETE && !deleted) dialog = null
                working = false
                wake.trySend(Unit)
            }
        }
    }

    private fun accept(item: HostedPending) {
        pending = null
        if (dialog == HostedDialog.RELEASE) {
            dialog = dialogBeforeRelease
            dialogBeforeRelease = null
        }
        when (item.command) {
            HostedCommand.SEND -> if (draft == item.req.text) draft = ""
            HostedCommand.UPDATE, HostedCommand.COMMANDS -> { closeAfterUpdate(); rosterNeeded = true }
            else -> Unit
        }
    }

    private fun closeAfterUpdate() {
        if (dialog == HostedDialog.EDIT) { edit = null; editBase = null }
        if (dialog == HostedDialog.EDIT || dialog == HostedDialog.MODEL || dialog == HostedDialog.COMMANDS) dialog = null
    }

    private fun disconnected(issue: Int) {
        verified = false
        pending = pending?.copy(releasable = false)
        connectionIssue = issue
    }

    private fun markDeleted() {
        pages = HostedChatPages()
        draft = ""
        edit = null
        editBase = null
        pending = null
        dialog = null
        deleted = true
        wake.trySend(Unit)
        scope.launch { refreshRoster(readGeneration) }
    }
}

private fun matches(assistant: HostAssistant, req: HostRequest) = assistant.revision == req.revision && assistant.name == req.name &&
    assistant.identity == req.identity && assistant.soul == req.soul && assistant.modelId == req.modelId && assistant.mode == req.mode

private fun readIssue(code: String) = when (code) {
    "AUTH" -> R.string.hosted_chat_auth
    "UNSUPPORTED" -> R.string.hosted_chat_unsupported
    else -> R.string.hosted_chat_offline
}

private fun actionFailure(code: String) = when (code) {
    "AUTH", "UNSUPPORTED" -> readIssue(code)
    "BUSY" -> R.string.hosted_chat_busy
    "INVALID" -> R.string.hosted_chat_invalid
    "ISOLATION_UNAVAILABLE" -> R.string.hosted_commands_unavailable
    "MODEL_UNAVAILABLE" -> R.string.hosted_chat_model_missing
    "STALE", "NOT_FOUND" -> R.string.hosted_chat_changed
    else -> null
}

@Composable
private fun HostedTopBar(title: String, subtitle: String, onDrawer: () -> Unit, actions: @Composable () -> Unit = {}) {
    Row(Modifier.dalappPageWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        DalappIconButton(Icons.Rounded.Menu, stringResource(R.string.hosted_chat_drawer), onDrawer)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, maxLines = 2,
                overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        actions()
    }
    HorizontalDivider()
}

@Composable
private fun HostedContent(session: HostedSession, device: HostDevice, models: List<HostedModel>, onDrawer: () -> Unit,
    onProviders: () -> Unit, onOpenRecipient: (String) -> Unit) {
    val pages = session.pages
    val assistant = session.assistant
    val visibleDraft = pages.head?.draft?.takeUnless { pages.hasLater }
    val snap = remember(pages.history) {
        HostedTranscript(pages.history.map { it.row }, pages.history.filter { it.hasAttachments }.mapTo(mutableSetOf()) { it.row.id })
    }
    val draftCommitted = rememberDraftCommitted(snap.rows, visibleDraft?.row?.id)
    val draft = visibleDraft.takeUnless { draftCommitted }
    val run = assistant?.active
    val model = models.firstOrNull { it.id == assistant?.modelId }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val approvalId = run?.takeIf { it.status == APPROVAL && session.verified }?.approvalId?.takeIf(String::isNotBlank)
    LaunchedEffect(approvalId) {
        if (approvalId != null) {
            focus.clearFocus()
            keyboard?.hide()
        }
    }
    val cachedName = device.assistants.firstOrNull { it.id == session.key.assistantId }?.name
    val stateLabel = when {
        !session.verified -> R.string.hosted_chat_checking
        run?.status == APPROVAL -> R.string.hosted_chat_approving
        run?.status == RUNNING -> R.string.hosted_chat_running
        run != null -> R.string.hosted_chat_checking
        else -> R.string.hosted_chat_ready
    }
    var subtitle = stringResource(R.string.hosted_chat_status, device.name, stringResource(stateLabel))
    run?.taskTitle?.takeIf(String::isNotBlank)?.let {
        subtitle = stringResource(R.string.hosted_chat_status, subtitle, stringResource(R.string.hosted_chat_task_running, it))
    }
    run?.issuer?.takeIf(String::isNotBlank)?.let {
        subtitle = stringResource(R.string.hosted_chat_status, subtitle, stringResource(R.string.hosted_chat_issuer, it))
    }
    run?.takeIf { it.total > 0 }?.let {
        subtitle = stringResource(R.string.hosted_chat_status, subtitle, stringResource(R.string.hosted_chat_progress, it.done, it.total))
    }
    var menu by remember { mutableStateOf(false) }
    var showLogs by remember(session) { mutableStateOf(false) }
    if (showLogs) key(session) { CommunicationsDialog(session::received, session::communication) { showLogs = false } }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        HostedTopBar(assistant?.name ?: cachedName ?: stringResource(R.string.hosted_chat_title), subtitle, onDrawer) {
            DalappIconButton(Icons.Rounded.Refresh, stringResource(R.string.hosted_chat_refresh), session::refresh)
            Box {
                DalappIconButton(Icons.Rounded.MoreVert, stringResource(R.string.hosted_chat_menu), { menu = true })
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.hosted_chat_model)) }, onClick = {
                        menu = false; session.show(HostedDialog.MODEL)
                    })
                    DropdownMenuItem(text = { Text(stringResource(R.string.hosted_chat_edit)) }, enabled = session.manageable, onClick = {
                        menu = false; session.show(HostedDialog.EDIT)
                    })
                    DropdownMenuItem(text = { Text(stringResource(R.string.communication_title)) }, enabled = session.verified,
                        onClick = { menu = false; showLogs = true })
                    DropdownMenuItem(text = { Text(stringResource(R.string.hosted_chat_tasks)) }, enabled = session.actionable, onClick = {
                        menu = false; session.show(HostedDialog.TASKS)
                    })
                    DropdownMenuItem(text = { Text(stringResource(R.string.hosted_commands_menu)) }, enabled = session.actionable, onClick = {
                        menu = false; session.show(HostedDialog.COMMANDS)
                    })
                    DropdownMenuItem(text = { Text(stringResource(R.string.hosted_chat_delete)) }, enabled = session.manageable, onClick = {
                        menu = false; session.show(HostedDialog.DELETE)
                    })
                }
            }
        }
        ContinuationBar(assistant?.pendingContinuations ?: 0, session.actionable, session::cancelContinuations)
        if (pages.hasEarlier) {
            TextButton(onClick = session::loadEarlier, enabled = !session.loadingEarlier && !session.working,
                modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(stringResource(if (session.loadingEarlier) R.string.hosted_chat_loading_earlier else R.string.hosted_chat_earlier))
            }
            if (session.earlierFailed) ChatNotice(stringResource(R.string.hosted_chat_earlier_failed), true)
        }
        Box(Modifier.dalappPageWidth().weight(1f)) {
            if (snap.rows.isEmpty() && draft == null) {
                Box(Modifier.fillMaxSize().padding(DalappSpacing.Page), contentAlignment = Alignment.Center) {
                    if (session.connectionIssue == null && !session.deleted) {
                        if (assistant == null) GeneratingIndicator(stringResource(R.string.hosted_chat_loading))
                        else Text(stringResource(R.string.hosted_chat_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else HostedMessages(session, snap, draft, run?.takeIf { it.taskId.isEmpty() && it.groupId.isEmpty() }, session.verified, onOpenRecipient)
        }
        Column(Modifier.dalappPageWidth().padding(horizontal = DalappSpacing.Page, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val issue = session.connectionIssue ?: session.actionIssue
            if (issue != null) ChatNotice(stringResource(issue), true)
            HostedPendingNotice(session)
            if (run?.status == APPROVAL && run.groupId.isEmpty() && run.approvalId.isNotBlank() && session.dialog == null) {
                val call = run.approvalCall
                if (session.actionable && call != null && assistant != null) {
                    val owner = stringResource(R.string.hosted_chat_status, device.name, assistant.name)
                    val target = listOfNotNull(owner,
                        if (run.taskId.isNotBlank()) stringResource(R.string.hosted_chat_task_running, run.taskTitle) else null,
                        if (call.name == ToolNames.SHELL) stringResource(R.string.hosted_commands_confirm,
                            stringResource(assistant.commands.scope.label)) else null,
                    ).joinToString("\n")
                    ToolApprovalInlineCard(approvalKey = run.approvalId, call = call, preview = run.preview.toolJson(),
                        hostedTarget = target, compact = true, onOpenDetails = { focus.clearFocus(); keyboard?.hide() },
                        onApprove = { session.approve(run, true) }, onDecline = { session.approve(run, false) })
                } else if (session.pending == null && !session.working) {
                    ChatNotice(stringResource(R.string.hosted_chat_approval_stale), false)
                }
            }
            if (assistant != null && model == null && run == null && session.verified && issue != R.string.hosted_chat_model_missing) {
                ChatNotice(stringResource(R.string.hosted_chat_model_missing), false)
            }
            HostedComposer(session, model, run?.takeIf { it.groupId.isEmpty() })
        }
    }
    HostedDialogs(session, device, models, onProviders)
}

@Composable
private fun BoxScope.HostedMessages(session: HostedSession, snap: HostedTranscript, draft: HostedMessage?,
    run: HostRun?, verified: Boolean, onOpenRecipient: (String) -> Unit) {
    val timeline = rememberTranscript(snap.rows, draft?.row)
    val rows = timeline.rows
    val navigation = rememberMessageNavigation(session.key.assistantId, timeline, session.positions,
        turnFinished = verified && run == null, searchMessageId = null, onSearchLanded = {})
    // LazyColumn keeps ordinary keys stable across prepends. A receipt can disappear as a standalone
    // row when its parent batch arrives on an earlier page: keep the reader on that batch instead.
    val mergedAnchor = remember(navigation, session.pages.first) {
        val list = navigation.listState
        val visible = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }?.key as? String
        visible?.let { timeline.anchor(it) }?.takeIf { it != visible }
    }
    LaunchedEffect(navigation, session.pages.first) {
        if (mergedAnchor != null && !navigation.follow.active && !navigation.listState.isScrollInProgress) {
            val index = rows.indexOfFirst { it.id == mergedAnchor }
            if (index >= 0) navigation.listState.scrollToItem(index)
        }
    }
    LazyColumn(Modifier.fillMaxSize().then(navigation.gestureModifier), state = navigation.listState,
        contentPadding = PaddingValues(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(rows, key = { it.id }) { row ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (row.role) {
                    MessageRole.USER -> if (row.content.isNotBlank()) {
                        HostedUserMessage(row)
                    }
                    MessageRole.ASSISTANT, MessageRole.TOOL -> {
                        val active = verified && run != null
                        if (row.thoughts.isNotEmpty() && !row.isToolOnly) ThoughtCard(
                            row.thoughts.joinToString("\n\n") { it.text }, active && row.isStreaming, row.id,
                        )
                        val activity = remember(timeline.activityKey(row.id), row.id, active) {
                            timeline.activity(row, active, runningId = null, waitingId = null)
                        }
                        if (activity != null) {
                            val delegation = remember(activity) { DelegationActivity(activity) }
                            for (card in delegation.cards) key(card.id) { HostedHandoff(session, card, verified, onOpenRecipient) }
                            delegation.otherTools?.let { ToolHistory(it) }
                            HostedFileDeliveries(activity.steps, session.manageable, session::download)
                        }
                        val delivered = timeline.deliveredBody(row)
                        if (row.role == MessageRole.ASSISTANT && row.content.isNotBlank()) MarkdownText(row.content,
                            color = if (delivered != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                        if (delivered != null) MarkdownText(delivered)
                        if (active && row.isStreaming && row.content.isBlank() && row.thoughts.isEmpty() && activity == null) {
                            GeneratingIndicator(stringResource(R.string.hosted_chat_running))
                        }
                        if (row.id in snap.attachments || (draft?.hasAttachments == true && row.id == draft.row.id) || activity?.steps?.any { step ->
                            step.receipt?.id?.let { it in snap.attachments } == true
                        } == true) {
                            HostedAttachmentNotice()
                        }
                    }
                    MessageRole.NOTICE -> if (row.isDelegationEvent) DelegationDivider(row) else ChatNotice(row.content, row.isError)
                    MessageRole.CHECKPOINT -> CheckpointDividerCard(row)
                }
                if (row.role == MessageRole.USER && row.id in snap.attachments) HostedAttachmentNotice()
            }
        }
    }
    MessageNavigation(navigation, Modifier.align(Alignment.BottomEnd).padding(end = DalappSpacing.Page))
}

@Composable
private fun HostedHandoff(session: HostedSession, receipt: DelegationReceipt, verified: Boolean, onOpen: (String) -> Unit) {
    val key = session.key
    val target = HostedId.parse("host:${key.serverId}:${receipt.assistantId}") ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var record by remember(key, receipt) { mutableStateOf<Delegation?>(null) }
    var failed by remember(key, receipt) { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(key, receipt, verified, refresh, lifecycle) {
        if (!verified) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                do {
                    val run = session.handoff(receipt.id)
                    val status = DelegationStatus.valueOf(run.status)
                    record = Delegation(receipt.id, key.assistantId, target.assistant, receipt.assistant, receipt.title,
                        status, run.detail, receiptId = receipt.messageId)
                    failed = false
                    if (!status.active) break
                    delay(5_000L)
                } while (isActive)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
    }
    DelegationCard(receipt, record?.takeUnless { it.status.active && (!verified || failed) }, null,
        onOpen = { onOpen(target.key) }, onSaveImage = {})
    if (failed && verified) TextButton(onClick = { refresh++ }) { Text(stringResource(R.string.hosted_chat_refresh)) }
}

@Composable
private fun HostedUserMessage(message: AgentMessage) {
    var actions by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val source = message.delegationSource
    val onToggleActions: () -> Unit = { actions = !actions }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (source == null) Alignment.End else Alignment.Start) {
        if (source == null) UserMessageBubble(message.content, onClick = onToggleActions)
        else DelegatedMessageBubble(message.content, source, onClick = onToggleActions)
        if (actions) TextButton(onClick = {
            clipboard.setText(AnnotatedString(message.content))
            actions = false
        }) { Text(stringResource(R.string.hosted_chat_copy)) }
    }
}

@Composable
private fun HostedAttachmentNotice() {
    Text(stringResource(R.string.hosted_chat_attachment), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun HostedPendingNotice(session: HostedSession) {
    val pending = session.pending
    when {
        session.working -> GeneratingIndicator(stringResource(R.string.hosted_chat_working))
        pending?.stopping == true -> ChatNotice(stringResource(R.string.hosted_chat_stopping), false)
        pending != null -> {
            ChatNotice(stringResource(R.string.hosted_chat_unknown), false)
            if (pending.releasable && session.verified) TextButton(onClick = { session.show(HostedDialog.RELEASE) }) {
                Text(stringResource(R.string.hosted_chat_release))
            }
        }
    }
}

@Composable
private fun HostedComposer(session: HostedSession, model: HostedModel?, run: HostRun?) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val canSend = session.manageable && model != null && session.draft.isNotBlank()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = session.draft, onValueChange = session::updateDraft, modifier = Modifier.weight(1f),
            label = { Text(stringResource(R.string.hosted_chat_input)) }, minLines = 1, maxLines = 4,
            readOnly = session.working || session.pending?.command == HostedCommand.SEND, enabled = !session.deleted)
        ComposerSendButton(
            running = run != null,
            enabled = if (run != null) session.actionable else canSend,
            onClick = {
                if (run != null) session.stop(run)
                else { focus.clearFocus(); keyboard?.hide(); model?.let(session::send) }
            },
        )
    }
    TextButton(onClick = { session.show(HostedDialog.MODEL) }) {
        Text(model?.name ?: stringResource(R.string.hosted_chat_model), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun HostedDialogs(session: HostedSession, device: HostDevice, models: List<HostedModel>, onProviders: () -> Unit) {
    val assistant = session.assistant
    val cancel: @Composable () -> Unit = { TextButton(onClick = session::close, enabled = !session.working) {
        Text(stringResource(R.string.hosted_chat_cancel))
    } }
    when (session.dialog) {
        HostedDialog.MODEL -> AlertDialog(
            onDismissRequest = session::close,
            title = { Text(stringResource(R.string.hosted_chat_model)) },
            text = {
                DalappDialogBody {
                    val issue = session.actionIssue ?: session.connectionIssue
                    if (issue != null) ChatNotice(stringResource(issue), true)
                    if (session.pending != null || session.working) HostedPendingNotice(session)
                    if (models.isEmpty()) Text(stringResource(R.string.hosted_chat_models_empty))
                    else if (assistant?.active != null && session.verified) Text(stringResource(R.string.hosted_chat_busy))
                    else if (models.any { it.id != assistant?.modelId }) Text(stringResource(R.string.hosted_schedule_grant_change))
                    for (model in models) {
                        val selected = model.id == assistant?.modelId
                        ListItem(headlineContent = { Text(model.name) }, supportingContent = { Text(model.service) },
                            leadingContent = { RadioButton(selected = selected, onClick = null, enabled = session.manageable) },
                            modifier = Modifier.selectable(selected, enabled = session.manageable, role = Role.RadioButton,
                                onClick = { session.choose(model.id) }))
                    }
                }
            },
            confirmButton = { TextButton(onClick = onProviders, enabled = !session.working) { Text(stringResource(R.string.hosted_chat_providers)) } },
            dismissButton = { TextButton(onClick = session::close, enabled = !session.working) { Text(stringResource(R.string.hosted_chat_close)) } },
        )
        HostedDialog.EDIT -> session.edit?.let { edit ->
            AlertDialog(onDismissRequest = session::close, title = { Text(stringResource(R.string.hosted_chat_edit)) }, text = {
                DalappDialogBody {
                    val issue = session.actionIssue ?: session.connectionIssue
                    if (issue != null) ChatNotice(stringResource(issue), true)
                    if (session.pending != null || session.working) HostedPendingNotice(session)
                    val enabled = !session.working && session.pending == null
                    OutlinedTextField(edit.name, { session.updateEdit(edit.copy(name = it)) }, Modifier.fillMaxWidth(), singleLine = true,
                        enabled = enabled, label = { Text(stringResource(R.string.hosted_chat_assistant_name)) })
                    OutlinedTextField(edit.identity, { session.updateEdit(edit.copy(identity = it)) }, Modifier.fillMaxWidth(), maxLines = 4,
                        enabled = enabled, label = { Text(stringResource(R.string.hosted_chat_identity)) })
                    OutlinedTextField(edit.soul, { session.updateEdit(edit.copy(soul = it)) }, Modifier.fillMaxWidth(), maxLines = 5,
                        enabled = enabled, label = { Text(stringResource(R.string.hosted_chat_soul)) })
                    Text(stringResource(R.string.hosted_tool_approval), style = MaterialTheme.typography.titleSmall)
                    for (mode in ApprovalMode.entries) {
                        ApprovalChoice(if (mode == ApprovalMode.ASK) R.string.local_tasks_approval_ask else R.string.local_tasks_approval_auto,
                            mode == edit.mode, enabled) { session.updateEdit(edit.copy(mode = mode)) }
                    }
                    Text(stringResource(R.string.hosted_tool_approval_detail))
                    if (edit.mode != assistant?.mode) Text(stringResource(R.string.hosted_schedule_grant_change))
                }
            }, confirmButton = { TextButton(onClick = session::saveEdits,
                enabled = session.manageable && ResidentProfile.validName(edit.name)) { Text(stringResource(R.string.hosted_chat_save)) } },
                dismissButton = cancel)
        }
        HostedDialog.TASKS -> if (assistant != null) {
            val model = models.singleOrNull { it.id == assistant.modelId }
            HostedTasksDialog(assistant, device.name, model, session.actionable,
                session.tasks, session::download, session::close)
        }
        HostedDialog.COMMANDS -> if (assistant != null) {
            val servers by session.servers.collectAsStateWithLifecycle()
            val account = servers.singleOrNull { it.id == device.sshId }?.let { "${it.username}@${it.host}:${it.port}" }
            HostedCommandDialog(assistant, account, session.actionable, session.working, session::commands, session::close) {
                (session.actionIssue ?: session.connectionIssue)?.let { ChatNotice(stringResource(it), true) }
                if (session.pending != null || session.working) HostedPendingNotice(session)
            }
        }
        HostedDialog.DELETE -> if (assistant != null) AlertDialog(
            onDismissRequest = session::close, title = { Text(stringResource(R.string.hosted_chat_delete)) },
            text = { Text(stringResource(R.string.hosted_chat_delete_detail, device.name, assistant.name)) },
            confirmButton = { TextButton(onClick = session::delete, enabled = session.manageable) {
                Text(stringResource(R.string.hosted_chat_delete_button), color = if (session.manageable) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant)
            } }, dismissButton = cancel,
        )
        HostedDialog.RELEASE -> AlertDialog(onDismissRequest = session::close,
            title = { Text(stringResource(R.string.hosted_chat_release)) },
            text = { Text(stringResource(R.string.hosted_chat_release_detail)) },
            confirmButton = { TextButton(onClick = session::release, enabled = session.verified && session.pending?.releasable == true) {
                Text(stringResource(R.string.hosted_chat_release))
            } }, dismissButton = { TextButton(onClick = session::close) { Text(stringResource(R.string.hosted_chat_keep_checking)) } },
        )
        null -> Unit
    }
}
