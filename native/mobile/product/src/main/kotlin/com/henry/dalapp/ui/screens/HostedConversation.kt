package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireDialogPage
import com.henry.dalapp.contract.resident.WireMailView
import com.henry.dalapp.contract.resident.WirePhase
import com.henry.dalapp.contract.resident.WireMailChange
import com.henry.dalapp.contract.resident.WireMailRecovery
import com.henry.dalapp.contract.resident.WireSeen
import com.henry.dalapp.contract.resident.WireTarget
import com.henry.dalapp.contract.resident.WireTranslate
import com.henry.dalapp.contract.resident.WireTranslationUpdate
import com.henry.dalapp.R
import com.henry.dalapp.feature.chat.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.DalappSpacing
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

@Composable
internal fun HostedConversation(mail: FriendMail, address: String, back: () -> Unit) {
    val row = mail.rows.firstOrNull { it.key == address }
    if (row == null) {
        LaunchedEffect(address) { back() }
        return
    }
    val target = checkNotNull(row.target)
    val scope = rememberCoroutineScope()
    val ui = remember(row) { mail.client(row, scope) }
    val owner = LocalLifecycleOwner.current
    val wake = remember { Channel<Unit>(Channel.CONFLATED) }
    val scroll = rememberLazyListState()
    var editor by remember { mutableStateOf(TextFieldValue()) }
    var saving by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var view by remember { mutableStateOf<WireMailView?>(null) }
    var connected by remember { mutableStateOf<Boolean?>(null) }
    var error by remember { mutableIntStateOf(0) }
    var writeError by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    val page = view?.page
    val meter = page?.context
    val queue = view?.queue.orEmpty()
    val active = view?.active == true
    val history = page?.history
    var older by remember(target, history) { mutableStateOf(emptyList<WireDialogPage>()) }
    fun translated(input: WireTranslate, update: WireTranslationUpdate) {
        val nextAction = update.translate_key?.let { input.copy(line = it) }
        older = older.map { prior ->
            prior.copy(records = prior.records.map row@{ record ->
                val actions = record.actions ?: return@row record
                val notes = record.notes ?: return@row record
                when (input) {
                    actions.question -> record.copy(notes = notes.copy(question = update.translation),
                        actions = actions.copy(question = nextAction))
                    actions.answer -> record.copy(notes = notes.copy(answer = update.translation),
                        actions = actions.copy(answer = nextAction))
                    else -> record
                }
            })
        }
    }
    var loading by remember { mutableStateOf(false) }
    val records = remember(page, older) {
        (page?.records.orEmpty() + older.flatMap { it.records }).distinctBy { it.seq }
    }
    val last = records.firstOrNull()
    val next = (older.lastOrNull() ?: page)?.next
    val contact = Peer(target, row.name)
    val seen = page?.let { WireSeen(it.selection, it.policy, it.history) }
    fun change(input: WireMailChange) {
        if (saving) return
        saving = true
        writeError = 0
        revision++
        scope.launch {
            try {
                val saved = withContext(NonCancellable) {
                    mail.edit(address, input)
                }
                view = saved
                if (input is WireMailChange.Enqueue && editor.text == input.text) editor = TextFieldValue()
                wake.trySend(Unit)
                scroll.scrollToItem(0)
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                writeError = if (failure.bindingCode() == "budget") R.string.friend_full else R.string.friend_mail_save_failed
            } finally { saving = false }
        }
    }
    if (!ui.root) {
        VpsPages(ui) { ui.backToParent() }
        return
    }
    val paused = picking || ui.busy || loading
    LaunchedEffect(ui, owner, paused) {
        if (paused) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var inspected = false
            while (isActive) {
                val before = revision
                var wait = 6000L
                try {
                    if (view == null) {
                        val local = mail.open(address)
                        if (before == revision) view = local
                    }
                    if (!inspected) {
                        ui.inspectHost()
                        inspected = true
                    }
                    val result = ui.conversation(row, viewed = true)
                    if (before == revision && !saving) view = result
                    connected = true
                    error = 0
                    wait = if (result.active || result.queue.isNotEmpty()) 1800L else 30000L
                } catch (cancel: CancellationException) { throw cancel }
                catch (failure: Exception) {
                    val code = failure.bindingCode()
                    // The send and its final page read can fail separately.
                    // Read back only a pending mailbox, never resubmit its text.
                    val reread = inspected && before == revision && !saving && view?.queue?.isNotEmpty() == true
                    inspected = false
                    if (code !in setOf("busy", "BUSY")) {
                        connected = false
                        error = when (code) {
                            "AUTH", "denied" -> R.string.hosted_chat_auth
                            "connection", "io", "INACTIVE" -> R.string.friend_offline
                            "storage" -> R.string.hosted_chat_storage
                            else -> ui.connectionIssue(code)
                        }
                    } else wait = 750
                    if (reread) {
                        try {
                            val local = mail.open(address)
                            if (before == revision && !saving) view = local
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (failure: Exception) { writeError = R.string.hosted_chat_storage }
                    }
                }
                withTimeoutOrNull(wait) { wake.receive() }
            }
        }
    }
    if (picking) FriendModels(ui, row) { picking = false }
    val online = connected == true && !ui.busy
    val presence = when {
        connected == false -> AssistantPresence.OFFLINE
        connected == null -> AssistantPresence.CONNECTING
        last?.phase == WirePhase.AwaitingApproval -> AssistantPresence.APPROVAL
        active -> AssistantPresence.BUSY
        else -> AssistantPresence.IDLE
    }
    val profile: (() -> Unit)? = if (online && page != null) ({ ui.profile(target, row.name, page.history) }) else null
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
        contentAlignment = Alignment.TopCenter) {
        val height = chatComposerHeight(maxHeight, false)
        val headerPadding = chatHeaderPadding(maxHeight < 440.dp)
        Column(Modifier.fillMaxHeight().padding(horizontal = DalappSpacing.Page)
            .widthIn(max = DalappSpacing.ContentMaxWidth).fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(vertical = headerPadding),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                ChatBackButton(back, 0)
                AssistantChatHeading(row.name, presence, Modifier.weight(1f), profile)
                AssistantTopBarRight(DalappSpacing.TouchTarget,
                    if (online) ({ ui.spaces(target) }) else null,
                    if (online) ({ ui.work(true, contact) }) else null,
                    AssistantTopBarActions(onProfile = profile, onRefresh = { wake.trySend(Unit) },
                        onTasks = if (online) ({ ui.tasks() }) else null,
                        onSearch = if (online) ({ ui.searchPeer(contact) }) else null))
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, reverseLayout = true,
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(vertical = 12.dp)) {
                items(queue.asReversed(), key = { it.request }) { item ->
                    PendingLetter(item, saving, online,
                        retry = { if (seen != null) change(WireMailChange.Retry(item.request, seen)) },
                        discard = { change(WireMailChange.Discard(item.request, item.recovery == WireMailRecovery.Release)) })
                }
                if (page != null) items(records, key = { it.seq }) { record ->
                    FriendTurn(ui, row, record, online, ::translated)
                }
                if (next != null) item("earlier") {
                    TextButton(enabled = !loading, onClick = {
                        loading = true
                        scope.launch {
                            try {
                                ui.inspectHost()
                                val more = WireDialogPage.read(ui.readAt(true, Command.PeerDialog(
                                    target, next, owner_notes = true
                                )))
                                if (more.history == history) older = older + more
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (failure: Exception) { writeError = R.string.hosted_chat_earlier_failed }
                            finally { loading = false }
                        }
                    }) { Text(stringResource(if (loading) R.string.hosted_chat_loading_earlier else R.string.hosted_chat_earlier)) }
                }
                if (records.isEmpty() && queue.isEmpty() && error == 0) item("empty") {
                    Text(stringResource(if (page == null || page.partial == true) R.string.hosted_chat_loading else R.string.hosted_chat_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            ChatDock(notices = {
                val notice = listOf(writeError, ui.issue, error).firstOrNull { it != 0 }
                if (notice != null) TextButton({
                    writeError = 0
                    if (ui.issue != 0) ui.refresh() else wake.trySend(Unit)
                }) { Text(stringResource(notice)) }
                if (online && page?.ready == false) TextButton({ picking = true }) {
                    Text(stringResource(R.string.composer_choose_model))
                }
                last?.let { DialogPlan(it) }
            }) {
                ComposerFrame(height, editor, { editor = it }, saving,
                    leading = { width ->
                        Box {
                            var more by remember { mutableStateOf(false) }
                            IconButton({ more = true }, enabled = online, modifier = Modifier.width(width)) {
                                Icon(Icons.Rounded.Add, stringResource(R.string.assistant_menu_title))
                            }
                            DropdownMenu(more, { more = false }) {
                                DropdownMenuItem({ Text(stringResource(R.string.peer_delegate)) }, {
                                    more = false; ui.composeAt(true, contact, editor.text, true)
                                })
                                DropdownMenuItem({ Text(stringResource(R.string.vps_spaces)) }, {
                                    more = false; ui.spaces(target)
                                })
                            }
                        }
                    },
                    trailing = { width ->
                        val usage = meter?.let { ContextUsage.Ready(it.units.toInt(), reported = true) }
                        ContextUsageButton(usage ?: ContextUsage.Unavailable, meter?.limit ?: 0,
                            meter?.trigger, false, { picking = true },
                            Modifier.size(width, DalappSpacing.TouchTarget),
                            description = if (usage == null) stringResource(R.string.vps_choose_model) else null)
                        ComposerSendButton(false, !saving && editor.text.isNotBlank(), {
                            if (online && page?.ready == false) picking = true
                            else change(WireMailChange.Enqueue(editor.text, seen))
                        }, target = width)
                    })
            }
        }
    }
}
