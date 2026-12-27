package com.henry.dalapp.feature.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyKind
import com.henry.dalapp.agent.writtenText
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.hostAttachmentName
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.components.dalappPageWidth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** A usage grant never opens the management composer, even for a server already managed here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FamilyChatScreen(access: FamilyAccess, device: FamilyDevice, assistantId: String, visible: Boolean, back: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val room = device.conversation(assistantId)
    val friend = device.friends.singleOrNull { it.id == assistantId }
    val online = device.status == FamilyStatus.ONLINE
    LaunchedEffect(access, device.clientId, lifecycle, visible) {
        if (visible) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { access.watch(device.clientId) }
    }
    LaunchedEffect(room, online, lifecycle, visible) {
        if (visible && online && room != null) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { room.follow() }
    }
    Scaffold(topBar = {
        TopAppBar(title = {
            Column {
                Text(friend?.name ?: device.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (friend != null) Text(device.label, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
        }, navigationIcon = { DalappIconButton(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.family_chat_back), back) })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding().dalappPageWidth().padding(horizontal = 14.dp)) {
            if (room == null || friend == null) {
                val reason = when (device.status) {
                    FamilyStatus.SAVED, FamilyStatus.CONNECTING -> R.string.family_chat_connecting
                    FamilyStatus.OFFLINE -> R.string.family_chat_offline
                    FamilyStatus.IDENTITY_CHANGED -> R.string.family_chat_identity
                    FamilyStatus.WAITING, FamilyStatus.UNCONFIRMED, FamilyStatus.CHECK_ACCESS -> R.string.family_chat_access
                    FamilyStatus.ONLINE, FamilyStatus.DENIED -> R.string.family_chat_ended
                }
                Notice(reason)
                TextButton(onClick = back) { Text(stringResource(R.string.family_chat_back)) }
            } else key(access, device.clientId, assistantId, room) {
                FamilyThreadContent(access, room, device, friend.name, visible)
            }
        }
    }
}

@Composable
private fun ColumnScope.FamilyThreadContent(
    access: FamilyAccess, room: FamilyConversation, device: FamilyDevice, friend: String, visible: Boolean,
) {
    val thread by room.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val online = visible && device.status == FamilyStatus.ONLINE
    val current = online && thread.verified && !thread.pages.hasLater
    val run = thread.active.takeIf { current }
    val usable = online && thread.actionable
    val documents = if (visible && room.rights.files) rememberFamilyDocuments(access, device.clientId, room) else null
    val fileBusy = documents?.busy == true
    val epoch = thread.pages.epoch

    FamilyTranscript(thread, current, current && !fileBusy, room.rights.files, room::earlier) { file ->
        documents?.export?.invoke(file, epoch)
    }

    if (visible) when {
        device.status == FamilyStatus.OFFLINE || thread.issue == "OFFLINE" -> Notice(R.string.family_chat_offline)
        !online -> Notice(R.string.family_chat_connecting)
        thread.issue != null -> Notice(familyIssue(thread.issue))
        !current && !thread.pending && !thread.writing -> Notice(R.string.family_chat_loading)
    }
    documents?.notice?.let { Notice(it) }
    if (thread.writing) {
        Notice(R.string.family_chat_submitting)
    } else if (thread.pending) {
        Notice(when {
            !online || thread.issue == "OFFLINE" -> R.string.family_chat_unconfirmed_offline
            thread.stopping -> R.string.family_chat_stopping
            thread.retry && current -> R.string.family_chat_missing
            thread.issue != null -> R.string.family_chat_unconfirmed
            else -> R.string.family_chat_checking
        })
        if (thread.retry && current) TextButton(onClick = { scope.launch { room.retry() } }) {
            Text(stringResource(R.string.family_chat_retry))
        }
    } else if (run != null) {
        val call = run.approvalCall
        if (usable && run.status == "APPROVAL" && run.approvalId.isNotBlank() && room.rights.approve && call != null) {
            val target = stringResource(R.string.family_chat_approval_target, friend, device.label)
            key(run.id, run.approvalId, call, run.preview) {
                ToolApprovalInlineCard(run.approvalId, call, run.preview.toolJson(), hostedTarget = target,
                    compact = true, autoShow = false, onOpenDetails = { focus.clearFocus(); keyboard?.hide() },
                    onApprove = { scope.launch { room.decide(run, true) } },
                    onDecline = { scope.launch { room.decide(run, false) } })
            }
        } else Notice(when {
            run.status == "APPROVAL" -> R.string.family_chat_approval
            run.id.isBlank() -> R.string.family_chat_busy_elsewhere
            else -> R.string.family_chat_busy
        })
        if (room.rights.stop && run.id.isNotBlank()) TextButton(enabled = usable, onClick = { scope.launch { room.stop(run) } }) {
            Text(stringResource(R.string.family_chat_stop))
        }
    }
    if (room.rights.canSend) {
        val model = thread.model
        if (current && model == null && run == null && !thread.pending && !thread.writing && thread.issue != "MODEL_UNAVAILABLE") {
            Notice(R.string.family_chat_model)
        }
        thread.attachment?.let { file ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.family_chat_file, file.name, device.label), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                DalappIconButton(Icons.Rounded.Close, stringResource(R.string.family_chat_remove), { room.attach(null) },
                    enabled = visible && thread.editable && !fileBusy)
            }
        }
        if (room.rights.textOnly) Notice(R.string.family_chat_text_only)
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (documents != null && room.rights.canUpload) DalappIconButton(Icons.Rounded.AttachFile, stringResource(R.string.family_chat_pick), documents.pick,
                enabled = thread.editable && !fileBusy)
            OutlinedTextField(thread.draft, room::edit, Modifier.weight(1f), enabled = visible && thread.editable, maxLines = 5,
                placeholder = { Text(stringResource(R.string.family_chat_message)) },
                supportingText = if (thread.draft.length == HostWire.MAX_CHAT_CHARS) ({ Text(stringResource(R.string.family_chat_limit)) }) else null)
            DalappIconButton(Icons.AutoMirrored.Rounded.Send, stringResource(R.string.family_chat_send), {
                scope.launch { room.send() }
            }, enabled = usable && model != null && run == null && !fileBusy && (thread.draft.isNotBlank() || thread.attachment != null))
        }
    } else Notice(R.string.family_chat_read_only)
}

private sealed interface FamilyDocument {
    data object Picking : FamilyDocument
    data object Preparing : FamilyDocument
    data class Destination(val file: FamilyDelivery, val epoch: String) : FamilyDocument
    data object Saving : FamilyDocument
}

private data class FamilyDocumentActions(
    val busy: Boolean, val notice: Int?, val pick: () -> Unit, val export: (FamilyDelivery, String) -> Unit,
)

/** These are one-shot Android results, not conversation state. Neither the launcher keys nor their
 * pending destinations survive hiding, switching rooms or recreating the page. */
@Composable
private fun rememberFamilyDocuments(access: FamilyAccess, clientId: String, room: FamilyConversation): FamilyDocumentActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val instance = remember { UUID.randomUUID().toString() }
    var operation by remember { mutableStateOf<FamilyDocument?>(null) }
    var notice by remember { mutableStateOf<Int?>(null) }
    fun currentDevice() = access.state.value.devices.singleOrNull { it.clientId == clientId && it.conversation(room.assistantId) === room }
    fun canAttach() = currentDevice() != null && room.rights.canUpload && room.state.value.editable
    fun canExport() = currentDevice()?.status == FamilyStatus.ONLINE && room.state.value.verified

    return key(instance) {
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (operation == FamilyDocument.Picking) {
                operation = null
                if (uri != null && canAttach()) {
                    operation = FamilyDocument.Preparing
                    scope.launch {
                        try {
                            val attachment = FamilyAttachment.select(context, uri)
                            ensureActive()
                            if (canAttach()) room.attach(attachment)
                            else notice = R.string.family_chat_selection_expired
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { notice = R.string.family_chat_file_unreadable }
                        finally { operation = null }
                    }
                } else if (uri != null && currentDevice() != null) notice = R.string.family_chat_selection_expired
            }
        }
        val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            val destination = operation as? FamilyDocument.Destination
            if (destination != null) {
                operation = null
                if (uri != null && currentDevice() != null) {
                    operation = FamilyDocument.Saving
                    notice = R.string.family_chat_saving
                    scope.launch {
                        try {
                            // The picker can stop the Activity. Wait for this exact registration and
                            // chat to reconnect, without treating the cached history as a fresh grant.
                            val ready = withTimeoutOrNull(15_000L) {
                                combine(access.state, room.state) { directory, thread ->
                                    val original = directory.devices.singleOrNull {
                                        it.clientId == clientId && it.conversation(room.assistantId) === room
                                    }
                                    when {
                                        original == null -> false
                                        original.status == FamilyStatus.ONLINE && thread.verified -> thread.pages.epoch == destination.epoch
                                        else -> null
                                    }
                                }.first { it != null }
                            } == true
                            ensureActive()
                            if (ready && canExport() && room.state.value.pages.epoch == destination.epoch) {
                                destination.file.save(context, room, uri)
                                notice = R.string.family_chat_saved
                            } else notice = R.string.family_chat_save_failed
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { notice = R.string.family_chat_save_failed }
                        finally { operation = null }
                    }
                }
            }
        }
        FamilyDocumentActions(operation != null, notice, pick = {
            if (operation == null && canAttach()) {
                notice = null
                operation = FamilyDocument.Picking
                try { picker.launch(arrayOf("*/*")) }
                catch (_: RuntimeException) { operation = null; notice = R.string.family_chat_file_unreadable }
            }
        }, export = { file, epoch ->
            if (operation == null && canExport() && room.state.value.pages.epoch == epoch) {
                notice = null
                operation = FamilyDocument.Destination(file, epoch)
                try { save.launch(file.name) }
                catch (_: RuntimeException) { operation = null; notice = R.string.family_chat_save_failed }
            }
        })
    }
}

@Composable
private fun ColumnScope.FamilyTranscript(
    thread: FamilyThread, current: Boolean, canSave: Boolean, showFiles: Boolean,
    earlier: () -> Unit, save: (FamilyDelivery) -> Unit,
) {
    val pages = thread.pages
    val list = rememberLazyListState()
    val follow = remember(list) {
        TranscriptFollow().apply {
            if (list.firstVisibleItemIndex != 0 || list.firstVisibleItemScrollOffset != 0) search()
        }
    }
    val gestures = remember(list, follow) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (list.isScrollInProgress) follow.scrolled(source == NestedScrollSource.UserInput, consumed.y, !list.canScrollBackward)
                return Offset.Zero
            }
        }
    }
    val history = remember(pages.history, showFiles) {
        pages.history.asReversed().mapNotNull { message -> familyLine(message.row, showFiles) }
    }
    val draft = pages.visibleDraft(current)?.row?.takeIf { current && it.isStreaming && it.content.isNotBlank() }
    val alreadyCommitted = remember(pages.history, draft?.id) { draft != null && pages.history.any { it.row.id == draft.id } }
    val live = draft?.takeUnless { alreadyCommitted }?.let { familyLine(it, showFiles = false) }

    Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(modifier = Modifier.fillMaxSize().nestedScroll(gestures), state = list, reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
            if (live != null) item("message:${live.id}") { FamilyRow(live, false, save) }
            items(history, key = { "message:${it.id}" }) { line -> FamilyRow(line, canSave, save) }
            if (pages.hasEarlier) item("previous") {
                TextButton(onClick = earlier, enabled = current) { Text(stringResource(R.string.family_chat_earlier)) }
            }
            if (history.isEmpty() && current && !pages.hasEarlier && live == null) item("empty") {
                Text(stringResource(R.string.family_chat_new), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (!follow.active && list.canScrollBackward) FilledTonalButton(
            onClick = follow::latest, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
        ) { Text(stringResource(R.string.family_chat_latest)) }
    }
    LaunchedEffect(list, follow) {
        fun shouldFollow() = follow.active && list.canScrollBackward && !list.isScrollInProgress && list.layoutInfo.totalItemsCount > 0
        while (true) {
            snapshotFlow { shouldFollow() }.first { it }
            // A drag may interrupt the auto-scroll without cancelling the observer.
            coroutineScope { launch { if (shouldFollow()) list.scrollToItem(0) }.join() }
            if (shouldFollow()) withFrameNanos { }
        }
    }
}

private sealed interface FamilyPart {
    data class Words(val text: String) : FamilyPart
    data class AttachmentName(val name: String) : FamilyPart
    data class Product(val file: FamilyDelivery) : FamilyPart
    data class Label(val resource: Int) : FamilyPart
}

private data class FamilyLine(val id: String, val role: MessageRole, val parts: List<FamilyPart>)

private fun familyLine(row: AgentMessage, showFiles: Boolean): FamilyLine? {
    val parts = buildList<FamilyPart> {
        when (row.role) {
            MessageRole.USER -> {
                if (row.content.isNotBlank()) add(FamilyPart.Words(row.content))
                row.attachments.forEach { add(FamilyPart.AttachmentName(hostAttachmentName(it.name))) }
                if (isEmpty()) add(FamilyPart.Label(R.string.family_chat_user_content_unavailable))
            }
            MessageRole.ASSISTANT, MessageRole.TOOL -> {
                val files = if (showFiles && !row.isStreaming) FamilyDelivery.from(row) else emptyList()
                val layout = row.expression
                val ordered = layout?.slices(row.content, files.size)?.takeIf { files.size == row.attachments.size }
                if (ordered != null) {
                    for (part in ordered) when (part.kind) {
                        ReplyKind.TEXT -> add(FamilyPart.Words(part.text))
                        ReplyKind.IMAGE, ReplyKind.VOICE -> add(FamilyPart.Product(files[checkNotNull(part.fileIndex)]))
                        ReplyKind.IMAGE_FAILED -> add(FamilyPart.Label(R.string.expression_image_failed))
                        ReplyKind.VOICE_FAILED -> {
                            add(FamilyPart.Label(R.string.expression_voice_failed))
                            add(FamilyPart.Words(part.text))
                        }
                    }
                } else {
                    if (row.role == MessageRole.ASSISTANT) try {
                        val words = row.writtenText()
                        if (words.isNotBlank()) add(FamilyPart.Words(words))
                    } catch (_: IllegalStateException) {
                        add(FamilyPart.Label(R.string.expression_missing))
                    }
                    files.forEach { add(FamilyPart.Product(it)) }
                }
            }
            MessageRole.NOTICE -> if (row.content.isNotBlank()) add(FamilyPart.Words(row.content))
            else -> Unit
        }
    }
    return parts.takeIf { it.isNotEmpty() }?.let { FamilyLine(row.id, row.role, it) }
}

@Composable
private fun FamilyRow(line: FamilyLine, canSave: Boolean, save: (FamilyDelivery) -> Unit) {
    if (line.role == MessageRole.USER) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Surface(modifier = Modifier.widthIn(max = 520.dp), color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 6.dp, bottomStart = 20.dp, bottomEnd = 20.dp)) {
                SelectionContainer {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (part in line.parts) when (part) {
                            is FamilyPart.Words -> Text(part.text, style = MaterialTheme.typography.bodyLarge)
                            is FamilyPart.AttachmentName -> Text(stringResource(R.string.family_chat_attachment_name, part.name),
                                style = MaterialTheme.typography.bodyMedium)
                            is FamilyPart.Label -> Text(stringResource(part.resource), style = MaterialTheme.typography.bodyMedium)
                            is FamilyPart.Product -> Unit
                        }
                    }
                }
            }
        }
    } else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Plain selectable text: neither message Markdown nor a filename becomes a URI or a local path.
        for (part in line.parts) when (part) {
            is FamilyPart.Words -> SelectionContainer {
                Text(part.text, style = if (line.role == MessageRole.NOTICE) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge)
            }
            is FamilyPart.Product -> OutlinedButton(onClick = { save(part.file) }, enabled = canSave) {
                Text(stringResource(R.string.family_chat_save, part.file.name))
            }
            is FamilyPart.Label -> Notice(part.resource)
            is FamilyPart.AttachmentName -> Unit
        }
    }
}

@Composable
private fun Notice(id: Int) = Text(stringResource(id), Modifier.padding(vertical = 6.dp),
    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

private fun familyIssue(code: String?) = when (code) {
    "BUSY" -> R.string.family_chat_busy
    "STALE", "COMPACTION_STALE", "NOT_FOUND" -> R.string.family_chat_stale
    "MODEL_UNAVAILABLE" -> R.string.family_chat_model
    "UPLOAD" -> R.string.family_chat_file_failed
    "FORBIDDEN", "AUTH" -> R.string.family_chat_access
    else -> R.string.family_chat_unavailable
}
