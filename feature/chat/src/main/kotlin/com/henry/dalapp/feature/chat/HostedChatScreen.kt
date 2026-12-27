package com.henry.dalapp.feature.chat

import com.henry.dalapp.designsystem.R as DesignR

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import kotlinx.coroutines.flow.first
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.henry.dalapp.agent.ConversationUsage
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.storage.HostedClearReceipt
import com.henry.dalapp.storage.HostedDraftStore
import com.henry.dalapp.storage.uploadAttachments
import kotlinx.coroutines.ensureActive
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.storage.HostedModel
import com.henry.dalapp.storage.summaryModel
import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.host.HostHistoryRequest
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.host.HostCompaction
import com.henry.dalapp.host.HostContext
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.host.HOST_CONTEXT_ACTION
import com.henry.dalapp.host.HOST_COMPACT_ACTION
import com.henry.dalapp.host.HOST_SELECT_MODEL
import com.henry.dalapp.host.effectiveReasoning
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostHandoffRef
import com.henry.dalapp.host.isHandoffImage
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostedChatPages
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.HostedMessage
import com.henry.dalapp.host.HostedResolution
import com.henry.dalapp.host.isTerminalHostedRun
import com.henry.dalapp.host.reconcileHostedAction
import com.henry.dalapp.host.selectModelRequest
import com.henry.dalapp.storage.Delegation
import com.henry.dalapp.storage.DelegationReceipt
import com.henry.dalapp.storage.DelegationStatus
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.ui.chat.ChatNotice
import com.henry.dalapp.ui.chat.GeneratingIndicator
import com.henry.dalapp.ui.components.DalappDialogBody
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.components.DalappSpacing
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

private const val APPROVAL = "APPROVAL"

@Composable
fun HostedChatScreen(
    fleet: HostFleet,
    sshId: String,
    target: HostedId,
    onBack: () -> Unit,
    onOpenProviders: () -> Unit,
    compactionSettings: AppSettings,
    onOpenCompactionSettings: () -> Unit,
    onSearch: () -> Unit,
    onWorkspace: () -> Unit, onSkills: () -> Unit, onSpeech: () -> Unit,
    onDeleted: () -> Unit,
    onOpenRecipient: (String) -> Unit,
    speech: ChatSpeech,
    systemDraft: SystemDraft? = null,
    onSystemDraftConsumed: (String) -> Unit = {},
    unreadElsewhere: Int = 0,
    onReadThrough: (String) -> Unit = {},
    onProfile: (() -> Unit)? = null,
    initialMessageId: String? = null,
    onInitialMessageConsumed: () -> Unit = {},
    taskReceipt: (@Composable (onOpenRun: ((com.henry.dalapp.host.HostTaskReceipt) -> Unit)?) -> Unit)? = null,
) {
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val profiles by fleet.profiles.collectAsStateWithLifecycle()
    val storageFailed by fleet.storageFailed.collectAsStateWithLifecycle()
    val device = devices[sshId]?.takeIf { it.serverId == target.server }
    val assistantId = target.assistant
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val owner: HostedSessions = viewModel { HostedSessions(app) }
    val session = remember(owner, fleet, device?.serverId, device?.paired, sshId, assistantId) {
        device?.takeIf { it.paired }?.let { owner.session(fleet, it, assistantId, onDeleted) }
    }
    if (device == null || session == null) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            ChatBackButton(onBack, unreadElsewhere)
            Box(Modifier.fillMaxSize().padding(DalappSpacing.Page), contentAlignment = Alignment.Center) {
                ChatNotice(stringResource(if (storageFailed) R.string.hosted_chat_storage else R.string.hosted_chat_pair), true)
            }
        }
        return
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val initialConsumed by rememberUpdatedState(onInitialMessageConsumed)
    val confirmed = device.confirmsAssistant(assistantId)
    LaunchedEffect(session, initialMessageId, confirmed) {
        val id = initialMessageId ?: return@LaunchedEffect
        if (!confirmed) return@LaunchedEffect
        snapshotFlow { session.actionable }.first { it }
        session.locate(id)
        initialConsumed()
    }
    LaunchedEffect(session, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { session.observe() } }
    val models = remember(device, profiles) { device.models(profiles) }
    val expectedCompaction = remember(device, profiles, compactionSettings.compactionPresetId, compactionSettings.autoCompactPercent) {
        device.compactionPolicy(compactionSettings, profiles)
    }
    val settingsSummary = compactionSettingsSummary(compactionSettings, profiles)
    val media: ChatMediaLoader = remember(session) { session::mediaFile }
    val commandTail: CommandTailLoader = remember(session) { session::commandTail }
    CompositionLocalProvider(LocalHostedMedia provides media, LocalCommandTail provides commandTail) {
        FriendPhotoHost(target.key, listOfNotNull(device.friendPhotoTarget(target)), fleet = fleet) {
            HostedContent(session, device, models, onBack, onOpenProviders, onSearch, onOpenRecipient, speech, onWorkspace,
                onSkills, onSpeech, systemDraft, onSystemDraftConsumed, unreadElsewhere, onReadThrough, onProfile,
                initialMessageId != null, taskReceipt, expectedCompaction, settingsSummary, onOpenCompactionSettings)
        }
    }
}

private data class HostedKey(val sshId: String, val serverId: String, val assistantId: String)

/** Sessions survive navigation; the outbox separately persists the draft and send ID across process death. */
private class HostedSessions(private val app: android.content.Context) : ViewModel() {
    private val sessions = mutableMapOf<HostedKey, HostedSession>()
    fun session(fleet: HostFleet, device: HostDevice, assistantId: String, onDeleted: () -> Unit): HostedSession {
        val key = HostedKey(device.sshId, device.serverId, assistantId)
        return sessions.getOrPut(key) {
            HostedSession(fleet, key, viewModelScope, HostedDraftStore(app, HostedId(key.serverId, key.assistantId))) { retired ->
                // A confirmed delete may finish after Back or while a child page owns the foreground.
                if (sessions.remove(key, retired)) onDeleted()
            }
        }
    }
}

private data class HostedTranscript(val rows: List<AgentMessage>, val attachments: Set<String>)

private enum class HostedDialog { MODEL, TASKS, DELETE, RELEASE }
private enum class HostedCommand(val wire: String) {
    CONTINUE(HostHistoryActions.CONTINUE), SELECT_MODEL(HOST_SELECT_MODEL),
    COMPACT(HOST_COMPACT_ACTION), RESUBMIT(HostHistoryActions.RESUBMIT), REGENERATE(HostHistoryActions.REGENERATE), REMOVE(HostHistoryActions.DELETE),
    CLEAR(HostHistoryActions.CLEAR), CANCEL("cancelContinuations"), SEND("send"), APPROVE("approve"), STOP("stop"), UPDATE("update"), DELETE("delete");

    val hasHistoryReceipt get() = this == REMOVE || this == CLEAR
}

private data class HostedPending(
    val command: HostedCommand, val req: HostRequest, val stopping: Boolean = false, val releasable: Boolean = false,
    val onAccepted: (() -> Unit)? = null,
)

/** Chat writes are user actions. The subscription reads state; device refresh delegates authorized sync to HostFleet. */
internal fun isStaleApprovalSnapshot(expected: Pair<String, String>?, active: HostRun?): Boolean =
    expected?.let { (runId, approvalId) -> active?.let { it.id == runId && it.status == APPROVAL && it.approvalId == approvalId } } == true

private class HostedSession(
    val fleet: HostFleet, val key: HostedKey, private val scope: CoroutineScope, store: HostedDraftStore,
    private val onRetired: (HostedSession) -> Unit,
) {
    private var readJob: Job? = null
    private var trackedRun by mutableStateOf<HostedPending?>(null)
    private var finishedOperation by mutableStateOf<Pair<HostedPending, HostRun>?>(null)
    val operationResult: HostRun? get() {
        val (operation, result) = finishedOperation ?: return null
        if (operation.command == HostedCommand.COMPACT) return result
        return result.takeIf { verified && pages.retainsFailedRegeneration(operation.req, result) }
    }
    private var readGeneration = 0L
    private var needsLatest = true
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var rosterNeeded = true
    private var dialogBeforeRelease: HostedDialog? = null
    val positions = ChatReadingPositions()
    val issueDismissals = ChatIssueDismissals()
    private var hiddenConnectionIssue by mutableStateOf<Int?>(null)
    private val visibleConnectionIssue get() = connectionIssue?.takeUnless { it == hiddenConnectionIssue }
    val visibleIssue get() = visibleConnectionIssue ?: actionIssue ?: R.string.hosted_chat_earlier_failed.takeIf { earlierFailed }

    fun dismissIssue() {
        when {
            visibleConnectionIssue != null -> hiddenConnectionIssue = connectionIssue
            actionIssue != null -> actionIssue = null
            earlierFailed -> earlierFailed = false
            else -> finishedOperation = null
        }
    }
    var pages by mutableStateOf(HostedChatPages())
        private set
    val assistant get() = pages.head?.assistant
    var loadingEarlier by mutableStateOf(false)
        private set
    var earlierFailed by mutableStateOf(false)
        private set
    private val outbox = HostedOutbox(scope, store) { actionIssue = it }
    val draft get() = outbox.value.text
    val attachments get() = outbox.value.files
    val importing get() = outbox.importing
    val editable get() = outbox.ready && !outbox.committing && !deleted && !working && pending?.command != HostedCommand.SEND && outbox.value.sending == null
    var uploadProgress by mutableStateOf<Pair<Long, Long>?>(null)
        private set
    private var uploading: Job? = null
    private var retryUpload: Pair<List<String>, String>? = null
    fun cancelUpload() { if (uploadProgress != null) uploading?.cancel() }
    fun removeAttachment(file: MessageAttachment) { if (editable) outbox.remove(file) }
    var dialog by mutableStateOf<HostedDialog?>(null)
        private set
    var working by mutableStateOf(false)
        private set
    private fun currentOwner() = fleet.devices.value[key.sshId]?.let { device ->
        device.serverId == key.serverId && device.confirmsAssistant(key.assistantId)
    } == true
    private var snapshotVerified by mutableStateOf(false)
    var verified: Boolean
        get() = snapshotVerified && currentOwner()
        private set(value) { snapshotVerified = value }
    var deleted by mutableStateOf(false)
        private set
    var connectionIssue by mutableStateOf<Int?>(null)
        private set
    var actionIssue by mutableStateOf<Int?>(null)
        private set
    var approvalInFlight by mutableStateOf(false)
        private set
    private var approvedSnapshot: Pair<String, String>? = null
    var pending by mutableStateOf<HostedPending?>(null)
        private set

    val actionable get() = outbox.ready && verified && !working && !approvalInFlight && !deleted && pending == null
    val manageable get() = actionable && assistant?.let { it.active == null } == true
    /** Why management is disabled while the chat is still usable; null when nothing is disabled or the chat is gone. */
    val unavailable: Int? get() = when {
        deleted || manageable -> null
        !verified -> R.string.assistant_menu_offline
        else -> R.string.assistant_menu_busy
    }

    suspend fun observe() = coroutineScope {
        wake.tryReceive()
        try {
            while (!outbox.ready && !deleted) {
                try {
                    val clear = outbox.load()
                    if (actionIssue == R.string.host_draft_save_error) actionIssue = null
                    pending = if (clear != null) {
                        // Restored operations only look up the exact receipt; they never resend a clear.
                        HostedPending(HostedCommand.CLEAR, rpc(HostHistoryActions.DELETE_RECEIPT).copy(runId = clear.operation,
                            history = HostHistoryRequest(epoch = clear.epoch, expectedTail = clear.tail)))
                    } else outbox.value.sending?.let { run ->
                        HostedPending(HostedCommand.SEND, rpc("send").copy(runId = run, text = draft))
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    actionIssue = R.string.host_draft_save_error
                    wake.receive() // Refresh must retry reading the outbox before resolving any server operation.
                }
            }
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
    suspend fun handoff(ref: HostHandoffRef) = rpc("handoff").copy(runId = ref.runId, handoff = ref).exchange().also {
        check(!deleted && it.run?.id == ref.runId && it.handoffImages.all { image -> image.isHandoffImage() })
    }

    suspend fun handoffImage(ref: HostHandoffRef, image: MessageAttachment): java.io.File {
        check(!deleted)
        return fleet.mediaFile(key.sshId, key.serverId, key.assistantId, image, ref).also { check(!deleted) }
    }
    val tasks = HostedTaskState(scope) { it.copy(serverId = key.serverId, assistantId = key.assistantId).exchange() }

    suspend fun mediaFile(attachment: com.henry.dalapp.agent.MessageAttachment): java.io.File {
        check(!deleted)
        return fleet.mediaFile(key.sshId, key.serverId, key.assistantId, attachment).also { check(!deleted) }
    }

    /** Live output of the active turn's command behind [callId]. Null once the turn has ended or the host is unreachable. */
    suspend fun commandTail(callId: String): com.henry.dalapp.env.CommandTail? {
        val run = assistant?.active?.takeIf { !deleted && it.groupId.isEmpty() } ?: return null
        return try {
            rpc(com.henry.dalapp.host.HOST_COMMAND_TAIL).copy(runId = run.id, itemId = callId).exchange().commandTail
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    suspend fun download(file: com.henry.dalapp.host.HostFileRequest) = try {
        checkNotNull(rpc("download").copy(download = file).exchange().file)
    } catch (e: HostFailure) {
        if (e.code == "FILE_LIMIT") throw com.henry.dalapp.ui.components.FileDeliveryLimit()
        throw e
    }

    private data class Lookup(val run: HostRun? = null, val missing: Boolean = false, val removed: Boolean = false)
    private suspend fun deleteReceipt(req: HostRequest): Lookup = try {
        Lookup(removed = req.copy(action = HostHistoryActions.DELETE_RECEIPT).exchange().history != null)
    } catch (e: CancellationException) { throw e }
    catch (e: HostFailure) { Lookup(missing = e.code == "NOT_FOUND") }
    catch (_: Exception) { Lookup() }
    private suspend fun lookup(id: String): Lookup = try {
        Lookup(rpc("run").copy(runId = id).exchange().run?.takeIf { it.id == id })
    } catch (e: CancellationException) { throw e }
    catch (e: HostFailure) { Lookup(missing = e.code == "NOT_FOUND") }
    catch (_: Exception) { Lookup() }

    private suspend fun readLoop(generation: Long) {
        var subscribe = false
        var backoff = 3_000L
        while (currentRead(generation)) {
            if (!currentOwner()) {
                verified = false
                subscribe = false
                val device = try { fleet.ensureAvailable(key.sshId) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (!currentRead(generation)) return
                    disconnected(e.hostedConnectionIssue())
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30_000L)
                    continue
                }
                if (!currentRead(generation)) return
                if (device.serverId == key.serverId && device.hasCurrentRoster && device.assistants.none { it.id == key.assistantId }) {
                    markDeleted()
                    return
                }
                if (!currentOwner()) {
                    disconnected(R.string.hosted_chat_list_stale)
                    delay(backoff)
                    continue
                }
            }
            if (loadingEarlier && !needsLatest && !pages.hasLater) {
                readEarlier(generation)
                if (!currentRead(generation)) return
            }
            val latest = needsLatest
            try {
                // The snapshot used to enable controls must not predate a pending operation lookup.
                val waiting = pending
                val outcome = if (waiting != null && waiting.command.hasHistoryReceipt) deleteReceipt(waiting.req)
                    else waiting?.req?.runId?.takeIf(String::isNotEmpty)?.let { lookup(it) }
                if (!currentRead(generation)) return
                val reply = pages.tailRequest(rpc("chat"), latest, subscribe).exchange()
                if (!currentRead(generation)) return
                val next = pages.acceptTail(reply, key.assistantId, latest)
                val confirmingApproval = approvedSnapshot != null
                if (!next.hasLater && isStaleApprovalSnapshot(approvedSnapshot, next.head?.assistant?.active)) {
                    // Retry at the same cursor; do not discard history the user already paged in.
                    subscribe = false
                    continue
                }
                if (next.hasLater) {
                    pages = next
                    needsLatest = false
                    verified = false
                    subscribe = false
                    continue
                }
                approvedSnapshot = null
                val previous = assistant
                val confirmed = checkNotNull(next.head).assistant
                if (!verified || previous?.active?.id != confirmed.active?.id || previous?.active?.status != confirmed.active?.status ||
                    previous?.revision != confirmed.revision) {
                    rosterNeeded = true
                }
                pages = next
                needsLatest = false
                connectionIssue = null
                hiddenConnectionIssue = null
                verified = true
                if (waiting != null && pending === waiting) reconcile(waiting, outcome, confirmed)
                if (confirmed.active != null && finishedOperation?.first?.command != HostedCommand.COMPACT) {
                    finishedOperation = null
                }
                val tracked = trackedRun
                if (tracked != null && confirmed.active?.id != tracked.req.runId) {
                    val terminal = lookup(tracked.req.runId)
                    if (!currentRead(generation)) return
                    if (terminal.run?.isTerminalHostedRun == true || terminal.missing) {
                        trackedRun = null
                        finishedOperation = terminal.run?.takeIf {
                            tracked.command == HostedCommand.COMPACT || next.retainsFailedRegeneration(tracked.req, it)
                        }?.let { tracked to it }
                    }
                }
                if (rosterNeeded && confirmed.active == null) refreshRoster(generation)
                backoff = 3_000L
                subscribe = true
                // Re-arm immediately around approvals so a fast command receipt cannot sit behind draft throttling.
                if (!loadingEarlier && !confirmingApproval && previous?.active?.status != APPROVAL &&
                    confirmed.active?.status != APPROVAL) delay(350L)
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
                disconnected(e.hostedConnectionIssue())
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    private suspend fun readEarlier(generation: Long) {
        if (!pages.hasEarlier) { loadingEarlier = false; return }
        try {
            val reply = pages.readEarlierRequest(rpc("chat")).exchange()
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

    private suspend fun reconcile(item: HostedPending, outcome: Lookup?, assistant: HostAssistant) {
        val resolution = if (outcome?.removed == true) HostedResolution.ACCEPTED
            else reconcileHostedAction(item.req, assistant, outcome?.run, missing = outcome?.missing == true)
        when (resolution) {
            HostedResolution.ACCEPTED -> accept(item)
            HostedResolution.CHECKED_MISSING -> pending = item.copy(releasable = !item.stopping)
            HostedResolution.UNKNOWN -> pending = item.copy(releasable = false)
        }
    }

    private suspend fun refreshRoster(generation: Long) {
        try { fleet.ensureAvailable(key.sshId, refreshRoster = true) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (currentRead(generation)) connectionIssue =
                if (e is LanIdentityChanged || e is HostFailure && e.code == "AUTH") R.string.hosted_chat_auth
                else R.string.hosted_chat_list_stale
        }
        if (currentRead(generation)) rosterNeeded = false
    }

    fun updateDraft(text: String) { if (editable) outbox.text(text) }
    suspend fun append(item: SystemDraft): DraftImportResult {
        if (deleted || item.target != HostedId(key.serverId, key.assistantId).key) return DraftImportResult.Obsolete
        if (!editable || !currentOwner()) return DraftImportResult.Wait
        return outbox.appendShare(item)
    }
    fun show(which: HostedDialog) {
        when (which) {
            HostedDialog.MODEL -> if (deleted) return
            HostedDialog.TASKS -> if (!actionable) return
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
        dialog = null
    }

    fun release() {
        val item = pending?.takeIf { it.releasable } ?: return
        if (!verified || working) return
        if (item.command == HostedCommand.CLEAR) {
            working = true
            verified = false
            cancelRead()
            scope.launch {
                try {
                    outbox.resolveClear(item.req.runId)
                    pending = null
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { actionIssue = R.string.host_clear_receipt_save_error }
                finally { working = false; close(); wake.trySend(Unit) }
            }
            return
        }
        if (item.command == HostedCommand.SEND) outbox.resolve(item.req.runId, false)
        pending = null
        close()
        verified = false
        restartRead()
    }

    fun send(model: HostedModel) {
        val assistant = this.assistant ?: return
        val epoch = pages.epoch
        if (!manageable || !editable || importing || epoch.isEmpty() || (draft.isBlank() && attachments.isEmpty()) || model.id != assistant.modelId) return
        val ids = attachments.map { it.id }
        val run = retryUpload?.takeIf { it.first == ids }?.second ?: UUID.randomUUID().toString()
        val req = rpc(HostedCommand.SEND.wire).copy(runId = run, text = draft,
            modelId = assistant.modelId, mode = assistant.mode, modelGrant = model.grant, revision = assistant.revision,
            history = HostHistoryRequest(epoch = epoch))
        submit(HostedCommand.SEND, req) {
            it.active == null && it.modelId == assistant.modelId && it.mode == assistant.mode &&
                currentModel(it.modelId) == model
        }
    }

    fun approve(run: HostRun, allowed: Boolean, note: String = "") {
        if (run.groupId.isNotEmpty() || run.status != APPROVAL || run.approvalId.isBlank()) return
        submit(HostedCommand.APPROVE, rpc(HostedCommand.APPROVE.wire).copy(
            runId = run.id, approvalId = run.approvalId, approved = allowed, text = note,
        )) { it.active?.let { next -> next.groupId.isEmpty() && next.id == run.id && next.status == APPROVAL &&
            next.approvalId == run.approvalId } == true }
    }

    fun stop(run: HostRun) = submit(HostedCommand.STOP, rpc(HostedCommand.STOP.wire).copy(runId = run.id)) {
        it.active?.let { current -> current.id == run.id && current.groupId.isEmpty() } == true
    }

    fun choose(expected: HostAssistant, model: HostedModel) {
        if (!manageable) return
        if (assistant != expected || currentModel(model.id) != model) {
            actionIssue = R.string.hosted_chat_changed
            refresh()
            return
        }
        if (expected.modelId == model.id) { close(); return }
        val request = expected.selectModelRequest(model.id, model.grant).copy(serverId = key.serverId)
        submit(HostedCommand.SELECT_MODEL, request) { it == expected && it.active == null }
    }

    /** The chat header permission button: ask before writes and commands, or run them directly. Same switch as a phone chat. */
    fun setMode(mode: ApprovalMode) {
        val assistant = this.assistant ?: return
        if (!manageable || assistant.mode == mode) return
        update(assistant, mode = mode)
    }

    fun setReasoning(level: ReasoningLevel) {
        val a = assistant ?: return
        if (manageable && currentModel(a.modelId)?.supportsReasoning == true) update(a, reasoning = level)
    }

    private fun update(assistant: HostAssistant, mode: ApprovalMode = assistant.mode,
        reasoning: ReasoningLevel? = assistant.reasoningLevel) {
        submit(HostedCommand.UPDATE, rpc(HostedCommand.UPDATE.wire).copy(
            name = assistant.name, identity = assistant.identity, soul = assistant.soul, modelId = assistant.modelId,
            mode = mode, revision = assistant.revision + 1, reasoningLevel = reasoning,
        )) { it == assistant && it.active == null }
    }

    var translating by mutableStateOf<String?>(null)
        private set
    fun translate(id: String) {
        if (!manageable || translating != null) return
        val model = assistant?.modelId?.let(::currentModel) ?: run { actionIssue = R.string.hosted_chat_model_missing; return }
        translating = id
        scope.launch {
            try {
                val result = translateHostedMessage(id, model.id, model.grant, ::exchangeHistory)
                pages = pages.copy(history = pages.history.map {
                    if (it.row.id == id) it.copy(row = it.row.copy(translation = result.translation)) else it
                })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { actionIssue = (e as? HostFailure)?.code?.let(::actionFailure) ?: R.string.host_translation_failed }
            finally { translating = null }
        }
    }

    var searchTarget by mutableStateOf<String?>(null)
    suspend fun exchangeHistory(request: HostRequest) = request.copy(serverId = key.serverId, assistantId = key.assistantId).exchange()

    fun locate(messageId: String) {
        if (working || deleted) return
        cancelRead()
        working = true
        loadingEarlier = false
        scope.launch {
            try {
                val reply = rpc(HostHistoryActions.LOCATE).copy(history = HostHistoryRequest(messageId = messageId)).exchange()
                pages = pages.acceptLocated(reply, key.assistantId, messageId)
                needsLatest = false
                searchTarget = messageId
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { actionIssue = R.string.hosted_chat_changed }
            finally { verified = false; working = false; wake.trySend(Unit) }
        }
    }

    fun repeatReply(id: String, tail: String, editedText: String?, resume: Boolean, accepted: () -> Unit) {
        val a = assistant ?: return
        if (!manageable || pages.epoch.isEmpty() || pages.hasLater || pages.tail != tail || pages.replaceableQuestion != id ||
            resume && (pages.continuableQuestion != id || editedText != null)) return
        val command = when {
            resume -> HostedCommand.CONTINUE
            editedText != null -> HostedCommand.RESUBMIT
            else -> HostedCommand.REGENERATE
        }
        val model = currentModel(a.modelId) ?: run { actionIssue = R.string.hosted_chat_model_missing; return }
        val request = rpc(command.wire).copy(runId = UUID.randomUUID().toString(), text = editedText.orEmpty(),
            history = HostHistoryRequest(messageId = id, epoch = pages.epoch, expectedTail = tail,
                versionId = if (resume) pages.continuationVersion.orEmpty() else ""),
            modelId = a.modelId, mode = a.mode, modelGrant = model.grant)
        submit(command, request, onAccepted = accepted) { it == a }
    }

    fun removeMessage(id: String) {
        val a = assistant ?: return
        if (!manageable || pages.epoch.isEmpty()) return
        val request = rpc(HostedCommand.REMOVE.wire).copy(runId = UUID.randomUUID().toString(),
            history = HostHistoryRequest(messageId = id, epoch = pages.epoch))
        submit(HostedCommand.REMOVE, request) { it == a }
    }

    fun clearHistory(epoch: String, expectedTail: String) {
        if (!manageable || epoch.isEmpty() || expectedTail.isEmpty() || pages.epoch != epoch || pages.tail != expectedTail) return
        val request = rpc(HostedCommand.CLEAR.wire).copy(runId = UUID.randomUUID().toString(),
            history = HostHistoryRequest(epoch = epoch, expectedTail = expectedTail))
        submit(HostedCommand.CLEAR, request) { it.active == null }
    }

    suspend fun context(model: HostedModel, revision: Long) = checkNotNull(
        rpc(HOST_CONTEXT_ACTION).copy(modelId = model.id, modelGrant = model.grant, revision = revision).exchange().context,
    )

    fun compact(model: HostedModel, compaction: HostCompaction) {
        val a = assistant ?: return
        val epoch = pages.epoch.takeIf(String::isNotEmpty) ?: return
        submit(HostedCommand.COMPACT, rpc(HOST_COMPACT_ACTION).copy(runId = UUID.randomUUID().toString(),
            modelId = model.id, modelGrant = model.grant, revision = a.revision, history = HostHistoryRequest(epoch = epoch),
            compaction = compaction)) {
            it == a && it.active == null && it.modelId == model.id && currentModel(it.modelId) == model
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

    private fun submit(command: HostedCommand, req: HostRequest, onAccepted: (() -> Unit)? = null, applies: (HostAssistant) -> Boolean) {
        if (!actionable || assistant?.let(applies) != true) return
        if (command == HostedCommand.SEND) positions.openLatest = key.assistantId
        val approval = command == HostedCommand.APPROVE
        val approvalRun = if (approval) checkNotNull(assistant?.active) else null
        if (approval) approvalInFlight = true else {
            working = true
            verified = false
            cancelRead()
        }
        actionIssue = null
        finishedOperation = null
        var item = HostedPending(command, req, onAccepted = onAccepted)
        scope.launch {
            if (command == HostedCommand.SEND) {
                try {
                    if (attachments.isNotEmpty()) {
                        retryUpload = attachments.map { it.id } to req.runId
                        uploading = currentCoroutineContext()[Job]
                        uploadProgress = 0L to attachments.sumOf { it.sizeBytes }
                        val refs = fleet.uploadAttachments(key.sshId, key.serverId, key.assistantId, req.runId, attachments) { done, total ->
                            uploadProgress = done to total
                        }
                        item = item.copy(req = req.copy(attachments = refs))
                    }
                    outbox.markSending(req.runId)
                    currentCoroutineContext().ensureActive()
                    retryUpload = null
                } catch (e: Exception) {
                    outbox.resolve(req.runId, false)
                    working = false
                    if (e !is CancellationException) actionIssue = if (e is HostFailure) actionFailure(e.code) ?: R.string.host_upload_failed else R.string.host_upload_failed
                    wake.trySend(Unit)
                    if (e is CancellationException) throw e
                    return@launch
                } finally { uploadProgress = null; uploading = null }
            }
            try {
                if (command == HostedCommand.CLEAR) {
                    val address = checkNotNull(req.history)
                    try {
                        outbox.markClear(HostedClearReceipt(req.runId, address.epoch, address.expectedTail))
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        actionIssue = R.string.host_clear_receipt_save_error
                        throw e // No mutation can be sent without its durable receipt address.
                    }
                }
                val reply = if (approvalRun != null) fleet.approve(key.sshId, item.req, approvalRun) else item.req.exchange()
                when (command) {
                    HostedCommand.COMPACT, HostedCommand.CONTINUE, HostedCommand.REGENERATE, HostedCommand.RESUBMIT, HostedCommand.SEND -> {
                        check(reply.run?.id == req.runId)
                        accept(item)
                    }
                    HostedCommand.APPROVE -> {
                        val run = checkNotNull(reply.run?.takeIf { it.id == req.runId })
                        applyApprovalResponse(item.req, run)
                        accept(item)
                    }
                    HostedCommand.STOP -> {
                        val run = checkNotNull(reply.run?.takeIf { it.id == req.runId })
                        if (!run.isTerminalHostedRun) pending = item.copy(stopping = true)
                    }
                    HostedCommand.SELECT_MODEL, HostedCommand.UPDATE -> {
                        val updated = reply.assistants.single { it.id == key.assistantId }
                        check(reconcileHostedAction(req, updated, exact = null, missing = false) == HostedResolution.ACCEPTED)
                        accept(item)
                    }
                    HostedCommand.REMOVE, HostedCommand.CLEAR -> {
                        if (command == HostedCommand.CLEAR) {
                            val history = checkNotNull(reply.history)
                            check(history.epoch != req.history?.epoch)
                        }
                        needsLatest = true
                        accept(item)
                    }
                    HostedCommand.CANCEL -> accept(item)
                    HostedCommand.DELETE -> markDeleted()
                }
            } catch (e: CancellationException) { pending = item; throw e }
            catch (e: HostFailure) {
                val known = if (command == HostedCommand.COMPACT && e.code == "COMPACTION_STALE")
                    R.string.context_confirm_changed else actionFailure(e.code)
                if (known == null) pending = item
                else {
                    if (command == HostedCommand.SEND) outbox.resolve(req.runId, false)
                    if (command == HostedCommand.CLEAR) {
                        // The server explicitly rejected the write. If local cleanup fails, retain the address.
                        try { outbox.resolveClear(req.runId) }
                        catch (failure: CancellationException) { pending = item; throw failure }
                        catch (_: Exception) { pending = item }
                    }
                    actionIssue = known
                    if (e.code == "MODEL_UNAVAILABLE") rosterNeeded = true
                }
            } catch (_: Exception) { pending = item }
            finally {
                if (command == HostedCommand.DELETE && !deleted) dialog = null
                if (approval) {
                    approvalInFlight = false
                    if (pending === item || actionIssue != null) refresh()
                } else {
                    working = false
                    wake.trySend(Unit)
                }
            }
        }
    }

    private fun applyApprovalResponse(req: HostRequest, run: HostRun) {
        val head = pages.head ?: return
        val active = head.assistant.active ?: return
        if (active.id != req.runId || active.approvalId != req.approvalId || run.status == APPROVAL) return
        approvedSnapshot = req.runId to req.approvalId
        pages = pages.copy(head = head.copy(assistant = head.assistant.copy(active = run), toolActivity = null))
    }

    private suspend fun accept(item: HostedPending) {
        if (item.command == HostedCommand.CLEAR) {
            // Keep the durable address until the server receipt and local eviction both succeeded.
            try {
                fleet.evictHostedMedia(HostedId(key.serverId, key.assistantId))
                outbox.resolveClear(item.req.runId)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                pending = item.copy(releasable = false)
                actionIssue = R.string.host_clear_cache_cleanup_error
                return
            }
            if (actionIssue == R.string.host_clear_cache_cleanup_error) actionIssue = null
        }
        pending = null
        if (dialog == HostedDialog.RELEASE) {
            dialog = dialogBeforeRelease
            dialogBeforeRelease = null
        }
        when (item.command) {
            HostedCommand.CLEAR -> {
                searchTarget = null
                positions.forget(key.assistantId)
                positions.openLatest = key.assistantId
                trackedRun = null
                finishedOperation = null
                retryUpload = null
            }
            HostedCommand.COMPACT -> trackedRun = item
            HostedCommand.RESUBMIT, HostedCommand.REGENERATE, HostedCommand.CONTINUE -> {
                if (item.command == HostedCommand.CONTINUE && item.req.history?.versionId.isNullOrEmpty()) needsLatest = true
                else trackedRun = item.copy(onAccepted = null)
                positions.openLatest = key.assistantId
                item.onAccepted?.invoke()
            }
            HostedCommand.SEND -> outbox.resolve(item.req.runId, true)
            HostedCommand.SELECT_MODEL, HostedCommand.UPDATE -> { closeAfterUpdate(); rosterNeeded = true }
            else -> Unit
        }
    }

    private fun closeAfterUpdate() {
        if (dialog == HostedDialog.MODEL) dialog = null
    }

    private fun disconnected(issue: Int) {
        verified = false
        pending = pending?.copy(releasable = false)
        connectionIssue = issue
    }

    private fun markDeleted() {
        pages = HostedChatPages()
        outbox.retire()
        pending = null
        dialog = null
        deleted = true
        onRetired(this)
        wake.trySend(Unit)
        scope.launch { refreshRoster(readGeneration) }
    }
}

private fun Exception.hostedConnectionIssue() = when (this) {
    is LanIdentityChanged -> R.string.hosted_chat_auth
    is HostFailure -> readIssue(code)
    else -> R.string.hosted_chat_offline
}

private fun readIssue(code: String) = when (code) {
    "AUTH" -> R.string.hosted_chat_auth
    "UNSUPPORTED", "OUTDATED" -> R.string.hosted_chat_unsupported
    else -> R.string.hosted_chat_offline
}

private fun actionFailure(code: String) = when (code) {
    "AUTH", "UNSUPPORTED", "OUTDATED" -> readIssue(code)
    "FILE_UNAVAILABLE", "FILE_LIMIT" -> R.string.host_upload_failed
    "BUSY" -> DesignR.string.status_busy
    "DELEGATION_PENDING" -> R.string.context_clear_handoff
    "NO_COMPACTION" -> R.string.host_no_compaction
    "COMPACTION_UNAVAILABLE" -> R.string.context_model_unavailable
    "COMPACTION_STALE" -> R.string.context_policy_pending
    "INVALID" -> R.string.hosted_chat_invalid
    "MODEL_UNAVAILABLE" -> R.string.hosted_chat_model_missing
    "STALE", "NOT_FOUND" -> R.string.hosted_chat_changed
    else -> null
}

@Composable
private fun HostedContent(session: HostedSession, device: HostDevice, models: List<HostedModel>, onBack: () -> Unit,
    onProviders: () -> Unit, onSearch: () -> Unit, onOpenRecipient: (String) -> Unit, speech: ChatSpeech,
    onWorkspace: () -> Unit, onSkills: () -> Unit, onSpeech: () -> Unit,
    systemDraft: SystemDraft?, onSystemDraftConsumed: (String) -> Unit,
    unreadElsewhere: Int, onReadThrough: (String) -> Unit, onProfile: (() -> Unit)?,
    locating: Boolean, taskReceipt: (@Composable (((com.henry.dalapp.host.HostTaskReceipt) -> Unit)?) -> Unit)?,
    expectedCompaction: HostCompaction, settingsSummary: CompactionSettingsSummary, onOpenCompactionSettings: () -> Unit,
) {
    val pages = session.pages
    val assistant = session.assistant
    val recording = speech.inputInProgress()
    val visibleDraft = pages.visibleDraft(verified = session.verified && session.pending?.stopping != true)
    val snap = remember(pages.history, pages.draftQuestion, pages.replaceableQuestion, pages.hasLater) {
        val questionId = pages.replaceableQuestion?.takeIf { pages.draftQuestion != null }
        val index = pages.history.indexOfLast { it.row.id == questionId }
        val history = when {
            questionId == null || pages.hasLater -> pages.history
            index < 0 -> emptyList() // The visible tail is entirely part of the answer being replaced.
            else -> pages.history.take(index + 1)
        }
        val rows = history.map { (row, _) ->
            val text = pages.draftQuestion
            if (row.id == questionId && text != null) row.copy(content = text, translation = null) else row
        }
        HostedTranscript(rows, history.filter { it.hasAttachments }.mapTo(mutableSetOf()) { it.row.id })
    }
    val canChange = session.manageable && pages.epoch.isNotEmpty() && !pages.hasLater
    val actions = rememberMessageActions(session, snap.rows, pages.replaceableQuestion, canChange,
        recovery = pages.latestFeedback?.recovery?.takeIf { pages.continuationFeedbackId != null },
        expectedTail = pages.tail, onRepeat = session::repeatReply, onDelete = session::removeMessage,
        hasToolActivity = pages.hasToolActivity)
    val draftCommitted = rememberDraftCommitted(snap.rows, visibleDraft?.row?.id)
    val draft = visibleDraft.takeUnless { draftCommitted }
    val run = assistant?.active
    val model = models.singleOrNull { it.id == assistant?.modelId }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val approvalId = run?.takeIf { it.groupId.isEmpty() && it.status == APPROVAL && session.verified }?.approvalId?.takeIf(String::isNotBlank)
    LaunchedEffect(approvalId) {
        if (approvalId != null) {
            focus.clearFocus()
            keyboard?.hide()
        }
    }
    val cachedAssistant = device.assistants.firstOrNull { it.id == session.key.assistantId }
    val cachedName = cachedAssistant?.name
    val presence = when {
        session.connectionIssue == R.string.hosted_chat_offline -> AssistantPresence.OFFLINE
        device.outdated -> AssistantPresence.UPGRADE
        session.working || session.approvalInFlight -> AssistantPresence.BUSY
        !session.verified -> AssistantPresence.CONNECTING
        else -> AssistantPresence.hosted(run)
    }
    val revision = assistant?.revision
    var sample by remember(session, model, revision, pages.epoch, pages.tail, run?.id, run?.status, session.verified,
        device.compaction, expectedCompaction, models) {
        mutableStateOf<HostContext?>(null)
    }
    var receipts by remember(session, pages.epoch, pages.tail) { mutableStateOf(ConversationUsage()) }
    var contextOpen by remember(session) { mutableStateOf(false) }
    LaunchedEffect(session, model, revision, pages.epoch, pages.tail, run?.id, run?.status, session.verified,
        device.compaction, expectedCompaction, models) {
        if (model != null && revision != null && session.verified) {
            try {
                val value = session.context(model, revision)
                sample = value
                receipts = ConversationUsage(value.lastInput, value.cache)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { sample = null }
        }
    }
    val reasoning = if (assistant != null && model != null)
        assistant.effectiveReasoning(model.reasoningLevel, model.supportsReasoning) else ReasoningLevel.OFF
    val inputPreset = model?.draftPreset?.copy(reasoningLevel = reasoning)
    val draftCost = remember(inputPreset, session.draft, session.attachments) {
        draftInputCost(inputPreset, session.draft, session.attachments, hosted = true)
    }
    val emptyHistory = session.verified && pages.epoch.isNotEmpty() && pages.tail.isEmpty() && run == null
    val hasDraft = session.draft.isNotBlank() || session.attachments.isNotEmpty()
    val usage = sample.toContextUsage().withDraft(draftCost, emptyHistory && !hasDraft)
    var showLogs by remember(session) { mutableStateOf(false) }
    if (showLogs) key(session) { CommunicationsDialog(session.assistant?.name.orEmpty(), session::received, session::communication) { showLogs = false } }
    val leaveEditing: () -> Unit = { focus.clearFocus(force = true); keyboard?.hide() }
    val onOpenTasks: (() -> Unit)? = if (session.actionable) ({ leaveEditing(); session.show(HostedDialog.TASKS) }) else null
    val openReceipt: ((com.henry.dalapp.host.HostTaskReceipt) -> Unit)? = if (session.actionable) ({ receipt ->
        leaveEditing()
        session.tasks.selectReceipt(receipt)
        session.show(HostedDialog.TASKS)
    }) else null
    val openModel: (() -> Unit)? = if (session.manageable) ({ leaveEditing(); session.show(HostedDialog.MODEL) }) else null
    if (contextOpen) {
        val clear = assistant?.let {
            val epoch = pages.epoch
            val tail = pages.tail
            ClearHistoryAction(it.id, it.name, tail, epoch, enabled = session.manageable && epoch.isNotEmpty()) {
                contextOpen = false
                session.clearHistory(epoch, tail)
            }
        }
        val control = ChatModelControl(
            label = model?.let { modelLabel(it.name, it.service) },
            reasoning = reasoning.takeIf { model?.supportsReasoning == true },
            onChoose = openModel?.let { open -> { contextOpen = false; open() } },
            onReasoning = if (session.manageable) session::setReasoning else null,
        )
        val context = sample
        val policy = context?.compaction
        val compactModel = expectedCompaction.summaryModel(model, models)
        val compactionProblem = when {
            !session.actionable || context == null -> null
            expectedCompaction.modelId != null && expectedCompaction.grant == null -> stringResource(R.string.context_model_unavailable)
            policy != expectedCompaction || !context.compactionAvailable && device.compaction?.pending != false ->
                stringResource(R.string.context_policy_pending)
            compactModel == null || !context.compactionAvailable -> stringResource(R.string.context_model_unavailable)
            else -> null
        }
        val admittedModel = compactModel.takeIf { policy == expectedCompaction && context?.compactionAvailable == true }
        HostedContextSheet(context, usage, receipts, control, run?.takeIf { session.verified }, clear,
            compactModel = admittedModel?.let { modelLabel(it.name, it.service) },
            compactModelKey = policy to admittedModel,
            compactionProblem = compactionProblem,
            settingsSummary = settingsSummary,
            onCompactionSettings = { leaveEditing(); contextOpen = false; onOpenCompactionSettings() },
            manageable = session.manageable, actionable = session.actionable,
            onCompact = {
                if (session.manageable && model != null && context?.canCompact == true && policy != null && admittedModel != null) {
                    session.compact(model, policy)
                    contextOpen = false
                }
            },
            onStop = { if (session.actionable && run != null) { session.stop(run); contextOpen = false } },
            onDismiss = { contextOpen = false })
    }
    val approvalMode = assistant?.mode ?: cachedAssistant?.mode ?: ApprovalMode.ASK
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(), contentAlignment = Alignment.TopCenter) {
        val compact = maxHeight < 440.dp
        val composerHeight = chatComposerHeight(maxHeight, approvalId != null)
        Column(Modifier.fillMaxHeight().padding(horizontal = DalappSpacing.Page).widthIn(max = DalappSpacing.ContentMaxWidth).fillMaxWidth()) {
            FloatingTopBar(
                onCommunications = if (session.verified) ({ showLogs = true }) else null, title = assistant?.name ?: cachedName ?: stringResource(R.string.hosted_chat_title),
                assistant = true, activity = null, compact = compact, onBack = { leaveEditing(); onBack() },
                unreadElsewhere = unreadElsewhere,
                presence = presence,
                onWorkspaceClick = onWorkspace, assistantKey = HostedId(session.key.serverId, session.key.assistantId).key,
                assistantActions = AssistantTopBarActions(
                    onProfile = onProfile?.let { action -> { leaveEditing(); action() } },
                    settings = ChatQuickSettings(
                        model = model?.name,
                        onModel = openModel,
                        approvalMode = approvalMode,
                        onApproval = if (session.manageable) session::setMode else null,
                        leaveEditing = leaveEditing,
                        automaticDescription = R.string.hosted_permission_confirm_text,
                        automaticWarning = R.string.hosted_schedule_grant_change,
                    ),
                    unavailable = session.unavailable, onTasks = onOpenTasks,
                    onSearch = if (session.actionable) ({ leaveEditing(); onSearch() }) else null, onRefresh = session::refresh,
                    onDelete = if (session.manageable) ({ session.show(HostedDialog.DELETE) }) else null,
                ),
            )
            ContinuationBar(assistant?.pendingContinuations ?: 0, session.actionable, session::cancelContinuations)
            if (pages.hasEarlier) {
                TextButton(onClick = session::loadEarlier, enabled = !session.loadingEarlier && !session.working,
                    modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text(stringResource(if (session.loadingEarlier) R.string.hosted_chat_loading_earlier else R.string.hosted_chat_earlier))
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (snap.rows.isEmpty() && draft == null && taskReceipt == null) {
                    Box(Modifier.fillMaxSize().padding(DalappSpacing.Page), contentAlignment = Alignment.Center) {
                        if (session.connectionIssue == null && !session.deleted) {
                            if (assistant == null) GeneratingIndicator(stringResource(R.string.hosted_chat_loading))
                            else Text(stringResource(if (model == null) R.string.chat_welcome_model_cost
                                else R.string.hosted_chat_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else {
                    val conversationRun = run?.takeIf { it.taskId.isEmpty() && it.groupId.isEmpty() && it.issuer.isEmpty() }
                    HostedMessages(session, snap, actions, draft, conversationRun, session.verified, onOpenRecipient, speech,
                        assistant?.name ?: cachedName.orEmpty(), onProfile,
                        !locating && !contextOpen && !showLogs && session.dialog == null, onReadThrough,
                        taskReceipt?.let { receipt -> @Composable { receipt(openReceipt) } })
                }
            }
            ChatDock(notices = {
                val issue = session.visibleIssue
                if (device.needsUpgrade && session.dialog == null && run == null) {
                    HostedModelActions(session.fleet, device, !session.working, showServices = false, onUpdated = session::refresh)
                } else if (!device.outdated && session.dialog == null) {
                    val terminal = session.operationResult
                    val feedback = pages.latestFeedback.takeIf { session.verified && !session.working && session.pending == null }
                    val details = issue?.let { stringResource(it) } ?: pages.terminalIssueFallback(terminal)
                    ChatIssue(actions, latest = feedback, error = details, onDismissError = session::dismissIssue,
                        continuationIssueId = pages.continuationFeedbackId,
                        dismissals = session.issueDismissals,
                        fresh = pages.freshIssue || terminal?.compacting == false && pages.candidateNotice != null)
                }
                HostedPendingNotice(session)
                if (run?.status == APPROVAL && run.groupId.isEmpty() && run.approvalId.isNotBlank() && session.dialog == null) {
                    val call = run.approvalCall
                    if (session.actionable && call != null && assistant != null) {
                        val owner = stringResource(R.string.hosted_chat_status, device.name, assistant.name)
                        val target = listOfNotNull(owner,
                            if (run.taskId.isNotBlank()) stringResource(R.string.hosted_chat_task_running, run.taskTitle) else null,
                        ).joinToString("\n")
                        ToolApprovalInlineCard(approvalKey = run.approvalId, call = call, preview = run.preview.toolJson(),
                            hostedTarget = target, compact = true, onOpenDetails = { focus.clearFocus(); keyboard?.hide() },
                            onApprove = { session.approve(run, true) }, onDecline = { session.approve(run, false) },
                            onDeclineNote = { note: String -> session.approve(run, false, note) }
                                .takeIf { call.name != com.henry.dalapp.agent.SEND_EXPRESSION })
                    } else if (session.pending == null && !session.working && !session.approvalInFlight) {
                        ChatNotice(stringResource(R.string.hosted_chat_approval_stale), false)
                    }
                }
                if (openModel != null && assistant != null) {
                    if (model == null && assistant.modelId.isNotEmpty() && issue != R.string.hosted_chat_model_missing) {
                        ChatNotice(stringResource(R.string.hosted_chat_model_missing), false)
                    }
                    ChatModelButton(model?.let { modelLabel(it.name, it.service) }, openModel)
                }
                if (approvalId == null && session.pending?.stopping != true) {
                    pages.visibleTaskPlan(run, session.verified)?.let { TaskPlanBar(it) }
                }
                ChatAudioBar(speech)
                if (session.attachments.isNotEmpty()) Text(stringResource(R.string.host_upload_destination, device.name, assistant?.name.orEmpty()), style = MaterialTheme.typography.labelSmall)
                DraftImportNotice(session, systemDraft, { device.confirmsAssistant(session.key.assistantId) &&
                    !recording && session.editable && !session.importing },
                    onSystemDraftConsumed, session::append)
            }) {
                HostedComposer(session, model, run?.takeIf { it.groupId.isEmpty() }, composerHeight,
                    speech, onSpeech, onSkills, changingMessage = actions.modal,
                    context = ComposerContext(usage, sample?.limit ?: 0, sample?.trigger) { contextOpen = true },
                    captureAction = systemDraft?.action, captureRequestId = systemDraft?.takeIf { it.action != "compose" }?.id,
                    onCaptureConsumed = { systemDraft?.let { onSystemDraftConsumed(it.id) } },
                )
            }
        }
    }
    HostedDialogs(session, device, models, onProviders)
}

@Composable
private fun BoxScope.HostedMessages(session: HostedSession, snap: HostedTranscript, actions: MessageActions, draft: HostedMessage?,
    run: HostRun?, verified: Boolean, onOpenRecipient: (String) -> Unit, speech: ChatSpeech,
    personName: String, onProfile: (() -> Unit)?, visible: Boolean,
    onReadThrough: (String) -> Unit, taskReceipt: (@Composable () -> Unit)?,
) {
    val toolPreview = draft?.row?.takeUnless { it.isStreaming }
    val timeline = rememberTranscript(snap.rows, draft?.row,
        isolateDraft = toolPreview != null || draft?.hasAttachments == true)
    val rows = timeline.rows
    val canChange = actions.canChange
    val questionIndex = remember(snap.rows, actions.questionId) { snap.rows.indexOfLast { it.id == actions.questionId } }
    MessageChangeDialogs(actions, timeline::deliveredBody)
    val audio = LocalVoiceMessages.current?.output
    val speakingId by speech.speakingId.collectAsStateWithLifecycle(initialValue = null)
    val pages = session.pages
    val active = verified && run != null && session.pending?.stopping != true
    val running = pages.runningTools(run, verified = active)
    val waitingId = run?.takeIf { active && it.status == APPROVAL }?.approvalCall?.wireId()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val personKey = HostedId(session.key.serverId, session.key.assistantId).key
    var spokenThrough by remember(session, pages.epoch, audio) { mutableStateOf<Long?>(null) }
    LaunchedEffect(session, verified, pages.epoch, pages.last, pages.hasLater, run, audio, visible) {
        if (!verified || !visible || audio == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            spokenThrough = null
            return@LaunchedEffect
        }
        if (pages.hasLater) return@LaunchedEffect
        val previous = spokenThrough
        if (previous == null || run == null) spokenThrough = pages.last
        if (previous != null && run == null) {
            val line = hostedAutoRead(pages, previous, personKey, timeline::deliveredBody)
            speech.autoRead(personKey, line, audio) { session.assistant?.expression }
        }
    }
    val committedTail = remember(snap) { timeline.formalTail(snap.rows, snap.attachments) }
    val navigation = key(pages.epoch) {
        rememberMessageNavigation(session.key.assistantId, timeline, session.positions,
            turnFinished = verified && run == null, searchMessageId = session.searchTarget, onSearchLanded = { session.searchTarget = null },
            committedTail = committedTail, historyReady = pages.epoch.isNotEmpty(), actualTail = !pages.hasLater,
            transcriptVisible = visible && verified && !session.working && !actions.modal,
            hasFooter = taskReceipt != null && !pages.hasLater, onReadThrough = onReadThrough)
    }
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
        contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        items(rows, key = { it.id }, contentType = { row -> committedTail?.takeIf { it.rowId == row.id } }) { row ->
            ConversationIdentity(own = row.role == MessageRole.USER && row.delegationSource == null,
                personKey = personKey.takeIf { row.role == MessageRole.ASSISTANT && row.id != toolPreview?.id && timeline.prelude(row) == null },
                personName = personName, body = timeline.deliveredBody(row) ?: row.content,
                spaciousBody = row.attachments.isNotEmpty() || row.toolCalls.isNotEmpty(), onProfile = onProfile) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (row.role) {
                    MessageRole.USER -> {
                        UserBubble(row, actions, canDelete = canChange && row.delegationSource == null,
                            canTranslate = canChange && session.translating == null, isTranslating = session.translating == row.id,
                            onTranslate = { session.translate(row.id) })
                        if (row.id in pages.versionQuestions) LazyHostedVersionsButton(row.id, session::exchangeHistory, onOpenRecipient)
                    }
                    MessageRole.ASSISTANT, MessageRole.TOOL -> {
                        val activity = timeline.rememberActivity(row, active, running, waitingId)
                        val delivered = timeline.deliveredBody(row)

                        val delegation = remember(activity) { DelegationActivity(activity) }
                        val tools: @Composable ((@Composable () -> Unit)?) -> Unit = { historyActions ->
                            if (activity != null) {
                                for (card in delegation.cards) key(card.id) { HostedHandoff(session, card, verified, onOpenRecipient) }
                                delegation.otherTools?.let { ToolHistory(it, timeline.pendingThought(row.id), historyActions) }
                                HostedFileDeliveries(activity.steps, session.manageable, onReference = if (session.editable) {
                                    { reference -> session.updateDraft(listOf(session.draft, reference).filter(String::isNotBlank).joinToString("\n")) }
                                } else null, fetch = session::download)
                                ChatAttachments(activity.hostedMedia)
                            }
                        }
                        if (row.role == MessageRole.ASSISTANT && row.id != toolPreview?.id) {
                            val belongs = actions.questionId != null && snap.rows.indexOf(row) > questionIndex
                            AssistantBlock(row, delivered, null, delegation.otherTools != null, tools, actions, canBranch = belongs,
                                canDelete = canChange && !row.isStreaming, canTranslate = canChange && session.translating == null,
                                isTranslating = session.translating == row.id, isSpeaking = speakingId == row.id,
                                onSpeak = { if (audio != null) speech.toggleVisible(audio, personKey, row.writtenForSpeech(personKey, delivered)) {
                                    session.assistant?.expression
                                } }, onTranslate = { session.translate(row.id) })
                            if (row.expression == null) ChatAttachments(row.attachments)
                        } else {
                            tools(null)
                            if (delivered != null) MarkdownText(delivered)
                        }
                        if (row.id in snap.attachments || (draft?.hasAttachments == true && row.id == draft.row.id) || activity?.steps?.any { step ->
                            step.receipt?.id?.let { it in snap.attachments } == true
                        } == true) {
                            HostedAttachmentNotice()
                        }
                    }
                    MessageRole.NOTICE -> Unit // Private operation feedback belongs to the dock.
                    MessageRole.CHECKPOINT -> CheckpointDividerCard(row)
                }
                if (row.role == MessageRole.USER && row.id in snap.attachments) {
                    HostedAttachmentNotice()
                }
            }
            }
        }
        if (!pages.hasLater && taskReceipt != null) item(key = ChatTaskReceiptKey) { taskReceipt() }
    }
    MessageNavigation(navigation, Modifier.align(Alignment.BottomEnd))
}

@Composable
private fun HostedHandoff(session: HostedSession, receipt: DelegationReceipt, verified: Boolean, onOpen: (String) -> Unit) {
    val key = session.key
    val target = HostedId.parse("host:${key.serverId}:${receipt.assistantId}") ?: return
    val ref = remember(key, receipt) { HostHandoffRef(receipt.id, receipt.messageId, target.assistant) }
    val media: ChatMediaLoader = remember(session, ref) { { image -> session.handoffImage(ref, image) } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var record by remember(key, receipt) { mutableStateOf<Delegation?>(null) }
    var failed by remember(key, receipt) { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(key, receipt, verified, refresh, lifecycle) {
        if (!verified) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                do {
                    val reply = session.handoff(ref)
                    val run = checkNotNull(reply.run)
                    val status = DelegationStatus.valueOf(run.status)
                    record = Delegation(receipt.id, key.assistantId, target.assistant, receipt.assistant, receipt.title,
                        status, run.detail, receiptId = receipt.messageId, images = reply.handoffImages)
                    failed = false
                    if (!status.active) break
                    delay(5_000L)
                } while (isActive)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
    }
    DelegationCard(receipt, record?.takeUnless { it.status.active && (!verified || failed) }, null,
        onOpen = { onOpen(target.key) }, media = media)
    if (failed && verified) TextButton(onClick = { refresh++ }) { Text(stringResource(R.string.hosted_chat_refresh)) }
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
            if (session.actionIssue != R.string.host_clear_cache_cleanup_error) {
                ChatNotice(stringResource(R.string.hosted_chat_unknown), false)
            }
            if (pending.releasable && session.verified) TextButton(onClick = { session.show(HostedDialog.RELEASE) }) {
                Text(stringResource(R.string.hosted_chat_release))
            }
        }
    }
}

@Composable
private fun HostedComposer(
    session: HostedSession,
    model: HostedModel?,
    run: HostRun?,
    textHeightBudget: androidx.compose.ui.unit.Dp,
    speech: ChatSpeech,
    onOpenSpeech: () -> Unit,
    onOpenSkills: () -> Unit,
    changingMessage: Boolean,
    context: ComposerContext? = null,
    captureAction: String? = null,
    captureRequestId: String? = null,
    onCaptureConsumed: () -> Unit = {},
) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val androidContext = androidx.compose.ui.platform.LocalContext.current
    val leaveEditing: () -> Unit = { focus.clearFocus(force = true); keyboard?.hide() }
    val saving = !session.editable
    val media = rememberComposerMedia(
        owner = session, ownerId = HostedId(session.key.serverId, session.key.assistantId).key, speech = speech,
        canEdit = { session.editable && !session.importing },
        leaveEditing = leaveEditing,
        onSpeech = { snippet ->
            session.updateDraft(listOf(session.draft, snippet).filter(String::isNotBlank).joinToString("\n"))
        },
        onError = { android.widget.Toast.makeText(androidContext, it, android.widget.Toast.LENGTH_LONG).show() },
    )
    LaunchedEffect(session, captureRequestId, captureAction, saving, session.importing, speech.ready) {
        if (captureRequestId == null || saving || session.importing || (captureAction == "voice" && !speech.ready)) return@LaunchedEffect
        when (media.runAction(captureAction)) {
            CaptureActionResult.STARTED, CaptureActionResult.REJECTED -> onCaptureConsumed()
            CaptureActionResult.NOT_CAPTURE -> Unit
        }
    }
    ChatComposer(
        text = session.draft, textHeightBudget = textHeightBudget, onTextChange = session::updateDraft,
        attachments = session.attachments, isImportingAttachment = session.importing, saving = saving,
        blocked = changingMessage || !session.manageable || speech.inputInProgress(), media = media,
        onRemoveAttachment = { id -> session.attachments.firstOrNull { it.id == id }?.let(session::removeAttachment) },
        onOpenSpeech = { leaveEditing(); onOpenSpeech() }, onOpenSkills = { leaveEditing(); onOpenSkills() },
        hasModel = model != null, context = context, isGenerating = run != null, isCompacting = run?.compacting == true,
        onSend = { leaveEditing(); model?.let(session::send) }, onStop = { leaveEditing(); run?.let(session::stop) },
        canStop = session.actionable,
        uploadProgress = session.uploadProgress, onCancelUpload = session::cancelUpload,
    )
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
                    HostedModelActions(session.fleet, device, !session.working, onUpdated = session::refresh)
                    if (issue != null && !device.outdated) ChatNotice(stringResource(issue), true)
                    if (session.pending != null || session.working) HostedPendingNotice(session)
                    if (models.isEmpty()) Text(stringResource(R.string.hosted_chat_models_empty))
                    else if (assistant?.active != null && session.verified) Text(stringResource(DesignR.string.status_busy_named, assistant.name))
                    else {
                        Text(stringResource(R.string.chat_welcome_model_cost))
                        if (!assistant?.modelId.isNullOrEmpty() && models.any { it.id != assistant?.modelId }) {
                            Text(stringResource(R.string.hosted_schedule_grant_change))
                        }
                    }
                    for (model in models) {
                        val selected = model.id == assistant?.modelId
                        ListItem(headlineContent = { Text(model.name) }, supportingContent = { Text(model.service) },
                            leadingContent = { RadioButton(selected = selected, onClick = null, enabled = session.manageable) },
                            modifier = Modifier.selectable(selected, enabled = session.manageable, role = Role.RadioButton,
                                onClick = { assistant?.let { session.choose(it, model) } }))
                    }
                }
            },
            confirmButton = { TextButton(onClick = onProviders, enabled = !session.working) { Text(stringResource(R.string.hosted_chat_providers)) } },
            dismissButton = { TextButton(onClick = session::close, enabled = !session.working) { Text(stringResource(R.string.hosted_chat_close)) } },
        )
        HostedDialog.TASKS -> if (assistant != null) {
            val model = models.singleOrNull { it.id == assistant.modelId }
            HostedTasksDialog(assistant, device.name, model, session.actionable,
                session.tasks, session::download, session::close)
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
