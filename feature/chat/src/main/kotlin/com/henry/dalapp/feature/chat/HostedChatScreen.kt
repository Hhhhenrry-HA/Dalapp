package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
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
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.ui.chat.ChatNotice
import com.henry.dalapp.ui.chat.GeneratingIndicator
import com.henry.dalapp.ui.chat.ThoughtCard
import com.henry.dalapp.ui.chat.ToolApprovalCard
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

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
    val models = remember(device, profiles) { hostedModels(device, profiles) }
    HostedContent(session, device, models, onOpenDrawer, onOpenProviders)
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

private data class HostedTranscript(val assistant: HostAssistant, val rows: List<AgentMessage>, val attachments: Set<String>) {
    companion object {
        fun from(assistant: HostAssistant, messages: List<AgentMessage>) = HostedTranscript(
            assistant,
            messages.map { row -> row.copy(attachments = emptyList(), providerPayloadJson = null) },
            messages.filter { it.attachments.isNotEmpty() }.mapTo(mutableSetOf()) { it.id },
        )
    }
}

private data class HostedModel(val id: String, val name: String, val service: String)
private fun hostedModels(device: HostDevice, profiles: List<ProviderProfile>): List<HostedModel> = profiles.flatMap { profile ->
    device.models(listOf(profile)).map { HostedModel(it.id, it.effectiveDisplayName(), profile.effectiveName()) }
}.groupBy { it.id }.values.mapNotNull { it.singleOrNull() }

private enum class HostedDialog { MODEL, EDIT, DELETE, RELEASE }
private enum class HostedCommand(val wire: String) {
    SEND("send"), APPROVE("approve"), STOP("stop"), UPDATE("update"), DELETE("delete")
}

private data class HostedPersona(val name: String, val identity: String, val soul: String)
private fun HostAssistant.persona() = HostedPersona(name, identity, soul)
private data class HostedPending(val command: HostedCommand, val req: HostRequest, val stopping: Boolean = false, val releasable: Boolean = false)

/** Chat writes are user actions. Polling reads state; device refresh delegates authorized sync to HostFleet. */
private class HostedSession(private val fleet: HostFleet, val key: HostedKey, private val scope: CoroutineScope) {
    private val serial = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var rosterNeeded = true
    private var dialogBeforeRelease: HostedDialog? = null
    val positions = ChatReadingPositions()
    var transcript by mutableStateOf<HostedTranscript?>(null)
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
    val manageable get() = actionable && transcript?.assistant?.let { it.active == null } == true

    suspend fun observe() {
        var backoff = 3_000L
        try {
            while (!deleted) {
                readSnapshot()
                val interval = if (!verified) backoff.also { backoff = (backoff * 2).coerceAtMost(30_000L) }
                else {
                    backoff = 3_000L
                    if (pending != null || transcript?.assistant?.active != null) 2_500L else 15_000L
                }
                if (!deleted) withTimeoutOrNull(interval) { wake.receive() }
            }
        } finally {
            verified = false // Returning to this page requires a new snapshot before a write.
        }
    }

    fun refresh() { rosterNeeded = true; wake.trySend(Unit) }
    private fun rpc(action: String) = HostRequest(action, serverId = key.serverId, assistantId = key.assistantId)
    private suspend fun HostRequest.exchange() = fleet.request(key.sshId, this)

    private data class Lookup(val run: HostRun? = null, val missing: Boolean = false)
    private suspend fun lookup(id: String): Lookup = try {
        Lookup(rpc("run").copy(runId = id).exchange().run?.takeIf { it.id == id })
    } catch (e: CancellationException) { throw e }
    catch (e: HostFailure) { Lookup(missing = e.code == "NOT_FOUND") }
    catch (_: Exception) { Lookup() }

    private suspend fun readSnapshot() = serial.withLock {
        if (deleted) return@withLock
        try {
            val waiting = pending
            val outcome = waiting?.req?.runId?.takeIf(String::isNotEmpty)?.let { lookup(it) }
            val reply = rpc("chat").exchange()
            val assistant = reply.assistants.single { it.id == key.assistantId }
            val previousRun = transcript?.assistant?.active
            val active = assistant.active
            if (previousRun?.id != active?.id || previousRun?.status != active?.status || connectionIssue != null) {
                rosterNeeded = true
            }
            transcript = HostedTranscript.from(assistant, reply.messages)
            connectionIssue = null
            verified = true
            if (waiting != null && pending === waiting) reconcile(waiting, outcome, assistant)
            if (rosterNeeded) refreshRoster()
        } catch (e: CancellationException) { throw e }
        catch (e: HostFailure) {
            if (e.code == "NOT_FOUND") { refreshRoster(); markDeleted() }
            else disconnected(readIssue(e.code))
        } catch (_: Exception) { disconnected(R.string.hosted_chat_offline) }
    }

    private fun reconcile(item: HostedPending, outcome: Lookup?, assistant: HostAssistant) {
        val exactRun = outcome?.run
        val current = assistant.active?.takeIf { it.id == item.req.runId }
        val resolved = when (item.command) {
            HostedCommand.SEND -> exactRun != null || current != null
            HostedCommand.APPROVE -> current == null || (current.status != APPROVAL || current.approvalId != item.req.approvalId)
            HostedCommand.STOP -> current == null || exactRun?.let { it.status in finishedStatuses } == true
            HostedCommand.UPDATE -> matches(assistant, item.req)
            HostedCommand.DELETE -> false // Absence is confirmed by NOT_FOUND on chat, not by a cached roster.
        }
        if (resolved) accept(item)
        else {
            val checked = when (item.command) {
                HostedCommand.SEND -> outcome?.missing == true
                HostedCommand.APPROVE, HostedCommand.STOP -> exactRun != null || outcome?.missing == true
                HostedCommand.UPDATE, HostedCommand.DELETE -> true
            }
            pending = item.copy(releasable = checked && !item.stopping)
        }
    }

    private suspend fun refreshRoster() {
        rosterNeeded = false
        try { fleet.refresh(key.sshId) }
        catch (e: CancellationException) { rosterNeeded = true; throw e }
        catch (e: Exception) {
            connectionIssue = if (e is HostFailure && e.code == "AUTH") R.string.hosted_chat_auth else R.string.hosted_chat_list_stale
        }
    }

    fun updateDraft(text: String) { if (!working && pending?.command != HostedCommand.SEND) draft = text }
    fun updateEdit(value: HostedPersona) { if (!working && pending == null) edit = value }
    fun show(which: HostedDialog) {
        when (which) {
            HostedDialog.MODEL -> if (deleted) return
            HostedDialog.EDIT -> {
                if (!manageable) return
                val base = transcript?.assistant?.persona() ?: return
                editBase = base
                edit = base
            }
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
        wake.trySend(Unit)
    }

    fun send() {
        val assistant = transcript?.assistant ?: return
        if (!manageable || draft.isBlank() || !modelAvailable(assistant.modelId)) return
        val req = rpc(HostedCommand.SEND.wire).copy(runId = UUID.randomUUID().toString(), text = draft)
        submit(HostedCommand.SEND, req) {
            it.active == null && it.modelId == assistant.modelId && modelAvailable(it.modelId)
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
        val assistant = transcript?.assistant ?: return
        if (!manageable || !modelAvailable(modelId)) return
        if (assistant.modelId == modelId) { close(); return }
        update(assistant, assistant.persona(), modelId)
    }

    fun saveEdits() {
        val assistant = transcript?.assistant ?: return
        val value = edit ?: return
        if (!manageable || !ResidentProfile.validName(value.name)) return
        if (assistant.persona() != editBase) { actionIssue = R.string.hosted_chat_edit_changed; return }
        update(assistant, value, assistant.modelId)
    }

    private fun update(assistant: HostAssistant, persona: HostedPersona, modelId: String) {
        submit(HostedCommand.UPDATE, rpc(HostedCommand.UPDATE.wire).copy(
            name = persona.name.trim(), identity = persona.identity, soul = persona.soul, modelId = modelId, mode = assistant.mode,
        )) { it == assistant && it.active == null && (it.modelId == modelId || modelAvailable(modelId)) }
    }

    fun delete() = submit(HostedCommand.DELETE, rpc(HostedCommand.DELETE.wire)) { it.active == null }

    private fun modelAvailable(id: String): Boolean {
        val device = fleet.devices.value[key.sshId]?.takeIf { it.paired && it.serverId == key.serverId } ?: return false
        return hostedModels(device, fleet.profiles.value).any { it.id == id }
    }

    private fun submit(command: HostedCommand, req: HostRequest, applies: (HostAssistant) -> Boolean) {
        if (!actionable || transcript?.assistant?.let(applies) != true) return
        working = true
        actionIssue = null
        scope.launch {
            try {
                serial.withLock {
                    // A newer read may have arrived after the original button press.
                    if (!verified || deleted || transcript?.assistant?.let(applies) != true) {
                        if (!deleted) actionIssue = R.string.hosted_chat_changed
                        return@withLock
                    }
                    verified = false
                    val item = HostedPending(command, req)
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
                                refreshRoster()
                            }
                            HostedCommand.DELETE -> { refreshRoster(); markDeleted() }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: HostFailure) {
                        val known = actionFailure(e.code)
                        if (known == null) pending = item // INTERNAL/UNAVAILABLE may follow a committed write.
                        else {
                            actionIssue = known
                            if (e.code == "MODEL_UNAVAILABLE") rosterNeeded = true
                        }
                    } catch (_: Exception) { pending = item }
                    if (command == HostedCommand.DELETE && !deleted) dialog = null
                }
            } finally {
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
            HostedCommand.UPDATE -> { closeAfterUpdate(); rosterNeeded = true }
            else -> Unit
        }
    }

    private fun closeAfterUpdate() {
        if (dialog == HostedDialog.EDIT) { edit = null; editBase = null }
        if (dialog == HostedDialog.EDIT || dialog == HostedDialog.MODEL) dialog = null
    }

    private fun disconnected(issue: Int) {
        verified = false
        pending = pending?.copy(releasable = false)
        connectionIssue = issue
    }

    private fun markDeleted() {
        transcript = null
        draft = ""
        edit = null
        editBase = null
        pending = null
        dialog = null
        deleted = true
    }
}

private fun matches(assistant: HostAssistant, req: HostRequest) = assistant.name == req.name &&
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
private fun HostedContent(session: HostedSession, device: HostDevice, models: List<HostedModel>, onDrawer: () -> Unit, onProviders: () -> Unit) {
    val snap = session.transcript
    val assistant = snap?.assistant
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
    run?.issuer?.takeIf(String::isNotBlank)?.let {
        subtitle = stringResource(R.string.hosted_chat_status, subtitle, stringResource(R.string.hosted_chat_issuer, it))
    }
    run?.takeIf { it.total > 0 }?.let {
        subtitle = stringResource(R.string.hosted_chat_status, subtitle, stringResource(R.string.hosted_chat_progress, it.done, it.total))
    }
    var menu by remember { mutableStateOf(false) }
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
                    DropdownMenuItem(text = { Text(stringResource(R.string.hosted_chat_delete)) }, enabled = session.manageable, onClick = {
                        menu = false; session.show(HostedDialog.DELETE)
                    })
                }
            }
        }
        Box(Modifier.dalappPageWidth().weight(1f)) {
            if (snap == null || snap.rows.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(DalappSpacing.Page), contentAlignment = Alignment.Center) {
                    if (session.connectionIssue == null && !session.deleted) {
                        if (snap == null) GeneratingIndicator(stringResource(R.string.hosted_chat_loading))
                        else Text(stringResource(R.string.hosted_chat_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else HostedMessages(session, snap, run, session.verified)
        }
        Column(Modifier.dalappPageWidth().padding(horizontal = DalappSpacing.Page, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val issue = session.connectionIssue ?: session.actionIssue
            if (issue != null) ChatNotice(stringResource(issue), true)
            HostedPendingNotice(session)
            if (run?.status == APPROVAL && run.approvalId.isNotBlank()) {
                val title = run.preview.substringBefore('\n').takeIf { it.isNotBlank() }?.let { toolAction(it) }
                    ?: stringResource(R.string.hosted_chat_approval_fallback)
                if (session.actionable) ToolApprovalCard(
                    title = stringResource(R.string.hosted_chat_approval, device.name, title),
                    detail = run.preview.substringAfter('\n', run.preview),
                    onApprove = { session.approve(run, true) }, onDecline = { session.approve(run, false) }, modifier = Modifier,
                ) else if (session.pending == null && !session.working) {
                    ChatNotice(stringResource(R.string.hosted_chat_approval_stale), false)
                }
            }
            if (assistant != null && model == null && run == null && session.verified && issue != R.string.hosted_chat_model_missing) {
                ChatNotice(stringResource(R.string.hosted_chat_model_missing), false)
            }
            HostedComposer(session, model, run)
        }
    }
    HostedDialogs(session, device, models, onProviders)
}

@Composable
private fun BoxScope.HostedMessages(session: HostedSession, snap: HostedTranscript, run: HostRun?, verified: Boolean) {
    val timeline = remember(snap.rows) { ToolTimeline(snap.rows) }
    val navigation = rememberMessageNavigation(session.key.assistantId, timeline.rows, timeline, session.positions,
        autoScroll = true, searchMessageId = null, onSearchLanded = {})
    LazyColumn(Modifier.fillMaxSize().then(navigation.gestureModifier), state = navigation.listState,
        contentPadding = PaddingValues(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(timeline.rows, key = { it.id }) { row ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (row.role) {
                    MessageRole.USER -> if (row.content.isNotBlank()) {
                        HostedUserMessage(row.content)
                    }
                    MessageRole.ASSISTANT, MessageRole.TOOL -> {
                        val active = verified && run != null
                        if (row.thoughts.isNotEmpty() && !row.isToolOnly) ThoughtCard(
                            row.thoughts.joinToString("\n\n") { it.text }, active && row.isStreaming, row.id,
                        )
                        val activity = timeline.activity(row, active, runningId = null, waitingId = null)
                        if (activity != null) ToolHistory(activity)
                        val delivered = timeline.deliveredBody(row)
                        if (row.role == MessageRole.ASSISTANT && row.content.isNotBlank()) MarkdownText(row.content,
                            color = if (delivered != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                        if (delivered != null) MarkdownText(delivered)
                        if (active && row.isStreaming && row.content.isBlank() && row.thoughts.isEmpty() && activity == null) {
                            GeneratingIndicator(stringResource(R.string.hosted_chat_running))
                        }
                        if (row.id in snap.attachments || activity?.steps?.any { step ->
                            step.receipt?.id?.let { it in snap.attachments } == true
                        } == true) {
                            HostedAttachmentNotice()
                        }
                    }
                    MessageRole.NOTICE -> ChatNotice(row.content, row.isError)
                    MessageRole.CHECKPOINT -> CheckpointDividerCard(row)
                }
                if (row.role == MessageRole.USER && row.id in snap.attachments) HostedAttachmentNotice()
            }
        }
    }
    MessageNavigation(navigation, Modifier.align(Alignment.BottomEnd).padding(end = DalappSpacing.Page))
}

@Composable
private fun HostedUserMessage(text: String) {
    var actions by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        UserMessageBubble(text, onClick = { actions = !actions })
        if (actions) TextButton(onClick = {
            clipboard.setText(AnnotatedString(text))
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
        FilledIconButton(
            onClick = {
                if (run != null) session.stop(run)
                else { focus.clearFocus(); keyboard?.hide(); session.send() }
            },
            enabled = if (run != null) session.actionable else canSend,
        ) {
            Icon(if (run != null) Icons.Rounded.Stop else Icons.Rounded.ArrowUpward,
                stringResource(if (run != null) R.string.context_stop_generating else R.string.composer_send))
        }
    }
    TextButton(onClick = { session.show(HostedDialog.MODEL) }) {
        Text(model?.name ?: stringResource(R.string.hosted_chat_model), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun HostedDialogs(session: HostedSession, device: HostDevice, models: List<HostedModel>, onProviders: () -> Unit) {
    val assistant = session.transcript?.assistant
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
                }
            }, confirmButton = { TextButton(onClick = session::saveEdits,
                enabled = session.manageable && ResidentProfile.validName(edit.name)) { Text(stringResource(R.string.hosted_chat_save)) } },
                dismissButton = cancel)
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
