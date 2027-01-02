package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.R
import com.henry.dalapp.feature.chat.TaskPlanBar
import com.henry.dalapp.feature.chat.TranslationState
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.activity.compose.BackHandler

internal suspend fun Vps.receipt(remote: Boolean, address: WirePeerAddress, member: String? = null): WirePeerDispatch {
    val result = if (member != null) guest(WireGuestOperation.Receipt(member))
        else peer(WirePeerOperation.Receipt(remote, address))
    return WirePeerDispatch.read(result)
}

internal suspend fun Vps.sendAt(remote: Boolean, request: WirePeerDraft) {
    peer(WirePeerOperation.Submit(remote, request))
}

@Composable
internal fun Vps.Checked(receipt: WirePeerDispatch, remote: Boolean, input: WirePeerAddress,
    member: String? = null, content: @Composable () -> Unit) {
    val request = (receipt as? WirePeerDispatch.Pending)?.request
    if (request == null) {
        content()
        return
    }
    SectionCard(stringResource(R.string.peer_pending), stringResource(R.string.peer_pending_tip)) {
        Action(R.string.vps_recheck) { refresh() }
        Action(R.string.peer_dismiss) {
            confirm(R.string.peer_dismiss, R.string.peer_dismiss_tip, request.takeLast(8)) {
                change {
                    if (member != null) guest(WireGuestOperation.Dismiss(member, request))
                    else peer(WirePeerOperation.Dismiss(remote, input, request))
                }
            }
        }
    }
}

private data class DialogScreen(val chat: WireDialogPage, val receipt: WirePeerDispatch, val canSend: Boolean)

@Composable
internal fun DialogPlan(turn: WireDialogTurn) {
    if (turn.phase != WirePhase.AwaitingApproval) {
        turn.notes?.plan?.let { TaskPlanBar(turn.run, it) }
    }
}

internal fun Vps.dialog(remote: Boolean, contact: Peer, member: String? = null, after: WireChatCursor? = null, focus: WireJournalHit? = null) {
    val target = contact.target
    val latest = after == null && focus == null
    if (remote && latest && member == null && !windows) {
        val recipient = target
        open(R.string.peer_dialog, { Unit }, fullScreen = true) {
            val mail = LocalFriendMail.current
            var loading by remember { mutableStateOf(true) }
            var error by remember { mutableIntStateOf(0) }
            val exit = { backToParent() }
            BackHandler(onBack = exit)
            val address = mail.rows.find { it.target == recipient }?.key
            LaunchedEffect(recipient) {
                try {
                    if (address == null) mail.reload()
                    if (mail.rows.none { it.target == recipient }) {
                        peer(WirePeerOperation.Friends)
                        mail.reload()
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (failure: Exception) {
                    error = if (failure.bindingCode() == "storage") R.string.hosted_chat_storage
                        else connectionIssue(failure.bindingCode())
                }
                finally { loading = false }
            }
            when {
                address != null -> HostedConversation(mail, address, exit)
                loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                else -> TextButton(exit, modifier = Modifier.statusBarsPadding()) {
                    Text(stringResource(if (error != 0) error else R.string.inbox_search_missing))
                }
            }
        }
        return
    }
    val key = WirePeerAddress.Send(target)
    open(R.string.peer_dialog, {
        val seen = if (latest) receipt(remote, key, member) else WirePeerDispatch.None
        val page = if (member != null) guest(WireGuestOperation.Read(member, after))
            else readAt(remote, Command.PeerDialog(
                key.target, after, focus?.let { it.seq to it.revision },
                owner_notes = true
            ))
        val access = if (member == null) null else WireMemberAccess.read(page)
        if (access != null && access.target != key.target) throw HomeFailure("MEMBER_REVOKED")
        DialogScreen(WireDialogPage.read(page), seen, access?.send ?: true)
    }) { result ->
        val chat = result.chat
        val name = contact.name
        if (latest) Reconnect()
        Text(contact.summary(), style = MaterialTheme.typography.titleMedium)
        if (member == null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (remote) Action(R.string.remote_search) { searchPeer(contact) }
                if (!latest) Action(R.string.remote_search_latest) { dialog(remote, contact) }
                Action(R.string.peer_work) { work(remote, contact) }
                Action(R.string.peer_delegate) { composeAt(remote, contact, "", true) }
                if (remote && windows && latest) {
                    val assistant = target.assistant
                    Action(R.string.pc_approvals) { computerApprovals(assistant) }
                    chat.records.firstOrNull()?.actions?.stop?.let { run -> ComputerStop(assistant, name, run) }
                }
            }
        }

        chat.next?.let { older ->
            Action(R.string.peer_older) { dialog(remote, contact, member, older) }
        }
        chat.records.asReversed().forEach { record ->
            SectionCard(stringResource(R.string.peer_you)) {
                SelectionContainer { Text(record.question) }
                if (member == null) PeerTranslation(remote, target, record.notes?.question, record.actions?.question)
                record.additions.forEach { line ->
                    line.fragment?.takeIf { it.isNotBlank() }?.let { Text(it) }
                    Text(line.text)
                }
            }
            val answer = record.answer.orEmpty()
            SectionCard(name) {
                if (answer.isNotBlank()) {
                    SelectionContainer { Text(answer) }
                    if (member == null) PeerTranslation(remote, target, record.notes?.answer, record.actions?.answer)
                }
                else Text(stringResource(when (record.phase) {
                    WirePhase.AwaitingApproval -> R.string.peer_approval
                    WirePhase.Failed, WirePhase.Stopped, WirePhase.Rejected, WirePhase.Interrupted, WirePhase.Suspended, WirePhase.Changed -> R.string.peer_stopped
                    WirePhase.Unconfirmed -> R.string.peer_receipt_issue
                    else -> if (record.answered) R.string.peer_parts else R.string.peer_wait
                }))
                if (member == null && record.answered) {
                    Handoff(remote, name, answer)
                    if (record.files == true) record.run?.let { run ->
                        Action(R.string.peer_output) { delivery(remote, target, run, WireAudience.Private) }
                    }
                }
            }
        }
        if (latest && result.canSend) {
            if (member == null) chat.records.firstOrNull()?.let { DialogPlan(it) }
            Checked(result.receipt, remote, key, member) {
                ComposeAt(remote, key.target, chat, "", member)
            }
        }
    }
}

@Composable
internal fun Vps.PeerTranslation(
    remote: Boolean, target: WireTarget, saved: WireTranslation?, input: WireTranslate?,
    onUpdate: ((WireTranslate, WireTranslationUpdate) -> Unit)? = null,
) {
    TranslationState(saved, false)
    if (input != null) Action(R.string.message_translate) {
        change {
            val update = WireTranslationUpdate.read(peer(WirePeerOperation.Translate(remote, Command.TranslateMessage(target, input))))
            onUpdate?.invoke(input, update)
        }
    }
}

@Composable
internal fun Vps.Handoff(remote: Boolean, name: String, text: String) {
    if (text.isBlank()) return
    Action(R.string.peer_forward) {
        open(R.string.peer_forward, { people(!remote) }) { list ->
            Text(stringResource(if (remote) R.string.peer_phone else remoteLabel))
            if (list.isEmpty()) Text(stringResource(R.string.vps_empty))
            list.forEach { other ->
                SectionCard(other.summary()) {
                    val excerpt = stringResource(R.string.peer_excerpt, name, text)
                    Action(R.string.peer_send) { composeAt(!remote, other.peer(), excerpt, false) }
                    Action(R.string.peer_delegate) { composeAt(!remote, other.peer(), excerpt, true) }
                }
            }
        }
    }
}

internal fun Vps.composeAt(remote: Boolean, contact: Peer, text: String, task: Boolean) {
    val target = contact.target
    val key = if (task) WirePeerAddress.Commission(target) else WirePeerAddress.Send(target)
    open(if (task) R.string.peer_delegate else R.string.peer_send, {
        val seen = receipt(remote, key)
        val chat = WireDialogPage.read(readAt(remote, Command.PeerDialog(target)))
        DialogScreen(chat, seen, canSend = true)
    }) { result ->
        SectionCard(contact.summary(), stringResource(if (remote) remoteLabel else R.string.peer_phone)) {
            val chat = result.chat
            Checked(result.receipt, remote, key) {
                ComposeAt(remote, target, chat, text, null, task, separate = true)
            }
            if (task) Action(R.string.peer_work) { work(remote, contact) }
        }
    }
}

@Composable
private fun Vps.ComposeAt(remote: Boolean, target: WireTarget, page: WireDialogPage, initial: String,
    member: String?, task: Boolean = false, separate: Boolean = false) {
    var title by remember { mutableStateOf("") }
    var text by remember { mutableStateOf(initial) }
    if (!page.ready) Text(stringResource(R.string.peer_model))
    if (task) PlainField(stringResource(R.string.peer_subject), title) { title = it }
    MultilineField(stringResource(R.string.peer_message), text) { text = it }
    Action(if (task) R.string.peer_delegate else R.string.peer_send,
        page.ready && text.isNotBlank() && (!task || title.isNotBlank())) {
        val selection = page.selection
        val policy = page.policy
        val body = text
        val subject = title.trim()
        change(up = separate) {
            if (task) {
                sendAt(remote, WirePeerDraft.Commission(target, subject, body, selection, policy))
            } else {
                val message = WirePeerMessage(target, body, selection, policy, page.history)
                if (member == null) sendAt(remote, WirePeerDraft.Send(message))
                else guest(WireGuestOperation.Send(member, message))
            }
            text = ""
        }
    }
}

internal fun Vps.work(remote: Boolean, contact: Peer, before: Long? = null) {
    val key = WirePeerAddress.Commission(contact.target)
    open(R.string.peer_work, {
        val seen = receipt(remote, key)
        val list = WireWorkListing.read(readAt(remote, Command.WorkList(key.target, before, 20)))
        list to seen
    }) { (tasks, seen) ->
        Text(contact.summary(), style = MaterialTheme.typography.titleMedium)
        Checked(seen, remote, key) {
            Action(R.string.peer_delegate) { composeAt(remote, contact, "", true) }
        }
        if (tasks.items.isEmpty()) Text(stringResource(R.string.vps_empty))
        tasks.items.forEach { row ->
            SectionCard(row.title, stringResource(when {
                row.approval -> R.string.peer_approval
                row.active -> R.string.peer_active
                else -> R.string.peer_record
            })) {
                Action(R.string.vps_open) { thread(remote, contact, row.id) }
            }
        }
        tasks.more?.let { cursor -> Action(R.string.vps_next) { work(remote, contact, cursor) } }
    }
}

private fun Vps.thread(remote: Boolean, contact: Peer, id: Long, before: Long? = null) {
    val target = contact.target
    val key = WirePeerAddress.ContinueWork(target, id)
    open(R.string.peer_work, {
        val seen = receipt(remote, key)
        val page = WireWorkPage.read(readAt(remote, Command.WorkPage(key.target, id, before, 6)))
        page to seen
    }) { (data, seen) ->
        val head = data.work
        if (before == null) Reconnect()
        Text(head.title, style = MaterialTheme.typography.titleMedium)
        if (windows && remote && before == null && head.active) {
            val assistant = target.assistant
            if (head.approval) Action(R.string.pc_approvals) { computerApprovals(assistant) }
            ComputerStop(assistant, contact.name, head.run, id)
        }
        data.next?.let { next ->
            Action(R.string.peer_older) { thread(remote, contact, id, next) }
        }
        data.turns.asReversed().forEach { turn ->
            turn.lines.forEach { line ->
                when (val message = line.message) {
                    is WireMessage.User -> Text(message.value, color = MaterialTheme.colorScheme.primary)
                    is WireMessage.Assistant -> if (message.text.isNotBlank()) {
                        SelectionContainer { Text(message.text) }
                        Handoff(remote, contact.name, message.text)
                    }
                    else -> Unit
                }
            }
            val run = turn.version
            val audience = turn.audience
            if (run != null && audience != null) {
                Action(R.string.peer_output) { delivery(remote, target, run, audience) }
            }
        }
        if (head.active) Text(stringResource(if (head.approval) R.string.peer_approval else R.string.peer_active))
        else if (before == null) Checked(seen, remote, key) {
            var note by remember { mutableStateOf("") }
            MultilineField(stringResource(R.string.peer_followup), note) { note = it }
            Action(R.string.peer_continue, note.isNotBlank()) {
                val request = WirePeerDraft.ContinueWork(
                    key.target, id, note, data.latest, data.selection, data.policy
                )
                change { sendAt(remote, request); note = "" }
            }
        }
    }
}
