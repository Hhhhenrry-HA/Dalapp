package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.MessageTranslation
import com.henry.dalapp.feature.chat.TaskPlanBar
import com.henry.dalapp.feature.chat.TranslationState
import com.henry.dalapp.storage.PrivateChat
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.activity.compose.BackHandler

internal fun submission(action: String, target: JsonObject? = null, id: Long? = null) = buildJsonObject {
    put("action", action)
    target?.let { put("target", it) }
    if (action == "send_group") put("room", id)
    if (action == "continue_work") putJsonObject("input") { put("id", id) }
}

internal suspend fun Vps.receipt(remote: Boolean, input: JsonObject, member: String? = null): JsonElement =
    if (member != null) guest("receipt", member)
    else peer("receipt") { put("remote", remote); put("input", input) }

internal suspend fun Vps.sendAt(remote: Boolean, request: JsonObject, member: String? = null) {
    val result = if (member == null) peer("submit") { put("remote", remote); put("input", request) }
        else guest("send", member) { put("input", request) }
    if ((result as? JsonObject)?.let { "pending" in it || "found" in it } == true) throw HomeFailure("RECEIPT")
}

@Composable
internal fun Vps.Checked(receipt: JsonElement, remote: Boolean, input: JsonObject,
    member: String? = null, content: @Composable () -> Unit) {
    val request = (receipt as? JsonObject)?.text("pending").orEmpty()
    if (request.isEmpty()) {
        content()
        return
    }
    SectionCard(stringResource(R.string.peer_pending), stringResource(R.string.peer_pending_tip)) {
        Action(R.string.vps_recheck) { refresh() }
        Action(R.string.peer_dismiss) {
            confirm(R.string.peer_dismiss, R.string.peer_dismiss_tip, request.takeLast(8)) {
                change {
                    if (member != null) guest("dismiss", member) { put("request", request) }
                    else peer("dismiss") {
                        put("remote", remote); put("input", input); put("request", request)
                    }
                }
            }
        }
    }
}

internal fun Vps.dialog(remote: Boolean, contact: JsonObject, member: String? = null, after: JsonObject? = null, focus: JsonObject? = null) {
    val target = contact.obj("target")
    val latest = after == null && focus == null
    if (remote && latest && member == null && !windows) {
        open(R.string.peer_dialog, { peer("friends") }, fullScreen = true) {
            val mail = LocalFriendMail.current
            var loading by remember { mutableStateOf(true) }
            var error by remember { mutableIntStateOf(0) }
            val exit = { backToParent() }
            BackHandler(onBack = exit)
            LaunchedEffect(target) {
                try { mail.reload() }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (failure: Exception) { error = R.string.hosted_chat_storage }
                finally { loading = false }
            }
            val address = mail.rows.find { it.target == target }?.key
            when {
                loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                error != 0 || address == null -> TextButton(exit, modifier = Modifier.statusBarsPadding()) {
                    Text(stringResource(if (error != 0) error else R.string.inbox_search_missing))
                }
                else -> HostedConversation(mail, address, exit)
            }
        }
        return
    }
    val key = submission("send", target)
    open(R.string.peer_dialog, {
        val extended = member == null && (!remote || hasPhoneActions())
        if (focus != null && !extended) throw HomeFailure("PHONE_ACTIONS")
        val seen = if (latest) receipt(remote, key, member) else JsonNull
        val page = if (member != null) guest("read", member) {
            putJsonObject("input") { after?.let { put("after", it) } }
        } else readAt(remote, "peer_dialog") {
            if (extended) put("owner_notes", true)
            put("target", target); after?.let { put("after", it) }
            if (focus != null) putJsonArray("focus") {
                add(focus.number("seq")); add(focus.number("revision"))
            }
        }
        buildJsonObject { put("chat", page); put("receipt", seen); put("extended", extended) }
    }) { result ->
        val chat = result.jsonObject.obj("chat")
        val name = contact.string("name")
        if (latest) Reconnect()
        Text(contact.summary(), style = MaterialTheme.typography.titleMedium)
        if (member == null) {
            val extended = result.jsonObject.on("extended")
            if (!extended) Text(stringResource(connectionIssue("PHONE_ACTIONS")))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (remote && extended) Action(R.string.remote_search) { searchPeer(contact) }
                if (!latest) Action(R.string.remote_search_latest) { dialog(remote, contact) }
                Action(R.string.peer_work) { work(remote, contact) }
                Action(R.string.peer_delegate) { composeAt(remote, contact, "", true) }
                if (remote && windows && latest) {
                    val assistant = target.string("assistant")
                    val last = chat.rows("records").firstOrNull()
                    Action(R.string.pc_approvals) { computerApprovals(assistant) }
                    if (last != null && last.text("phase") in setOf("Accepted", "Requesting", "Writing", "AwaitingApproval")) {
                        ComputerStop(assistant, name, last.getValue("run"))
                    }
                }
            }
        }

        (chat["next"] as? JsonObject)?.let { older ->
            Action(R.string.peer_older) { dialog(remote, contact, member, older) }
        }
        chat.rows("records").asReversed().forEach { record ->
            SectionCard(stringResource(R.string.peer_you)) {
                SelectionContainer { Text(record.string("question")) }
                if (member == null) PeerTranslation(remote, target, chat, record, "question")
                record.rows("additions").forEach { line ->
                    if (line.text("fragment").isNotBlank()) Text(line.text("fragment"))
                    Text(line.string("text"))
                }
            }
            val answer = record.text("answer")
            SectionCard(name) {
                if (answer.isNotBlank()) {
                    SelectionContainer { Text(answer) }
                    if (member == null) PeerTranslation(remote, target, chat, record, "answer")
                }
                else Text(stringResource(when (record.text("phase")) {
                    "AwaitingApproval" -> R.string.peer_approval
                    "Failed", "Stopped", "Rejected", "Interrupted", "Suspended", "Changed" -> R.string.peer_stopped
                    "Unconfirmed" -> R.string.peer_receipt_issue
                    else -> if (record.on("answered")) R.string.peer_parts else R.string.peer_wait
                }))
                if (member == null && record.on("answered")) {
                    Handoff(remote, name, answer)
                    if (record.on("files")) record.text("run").toLongOrNull()?.let { run ->
                        Action(R.string.peer_output) { delivery(remote, target, run, JsonPrimitive("private")) }
                    }
                }
            }
        }
        if (latest && (member == null || chat.on("send"))) {
            if (member == null) chat.rows("records").firstOrNull()?.let { last ->
                val notes = last["notes"] as? JsonObject
                val plan = notes?.get("plan") as? JsonObject
                if (last.text("phase") != "AwaitingApproval" && plan != null) {
                    TaskPlanBar(last.number("run"), plan.toString())
                }
            }
            Checked(result.jsonObject.getValue("receipt"), remote, key, member) {
                ComposeAt(remote, key, chat, "", member)
            }
        }
    }
}

@Composable
internal fun Vps.PeerTranslation(remote: Boolean, target: JsonObject, chat: JsonObject, record: JsonObject, key: String) {
    val notes = record["notes"] as? JsonObject ?: return
    val saved = notes[key]?.let { Json.decodeFromJsonElement<MessageTranslation>(it) }
    TranslationState(saved, false)
    if (record.text(key).isBlank() || !chat.on("ready") || (saved != null && saved.outcome != "failed")) return
    Action(R.string.message_translate) {
        change {
            peer("translate") {
                put("remote", remote)
                putJsonObject("input") {
                    put("action", PrivateChat.TRANSLATE)
                    put("target", target)
                    putJsonObject("input") {
                        put("seq", record.number("seq")); put("version", record.getValue("run"))
                        put("selection", chat.number("selection")); put("line", key)
                    }
                }
            }
        }
    }
}

@Composable
internal fun Vps.Handoff(remote: Boolean, name: String, text: String) {
    if (text.isBlank()) return
    Action(R.string.peer_forward) {
        open(R.string.peer_forward, { people(!remote) }) { list ->
            Text(stringResource(if (remote) R.string.peer_phone else remoteLabel))
            if (list.jsonArray.isEmpty()) Text(stringResource(R.string.vps_empty))
            list.jsonArray.map { it.jsonObject }.forEach { other ->
                SectionCard(other.summary()) {
                    val excerpt = stringResource(R.string.peer_excerpt, name, text)
                    Action(R.string.peer_send) { composeAt(!remote, other, excerpt, false) }
                    Action(R.string.peer_delegate) { composeAt(!remote, other, excerpt, true) }
                }
            }
        }
    }
}

internal fun Vps.composeAt(remote: Boolean, contact: JsonObject, text: String, task: Boolean) {
    val target = contact.obj("target")
    val key = submission(if (task) "commission" else "send", target)
    open(if (task) R.string.peer_delegate else R.string.peer_send, {
        val seen = receipt(remote, key)
        val chat = readAt(remote, "peer_dialog") { put("target", target) }
        buildJsonObject { put("chat", chat); put("receipt", seen) }
    }) { result ->
        SectionCard(contact.summary(), stringResource(if (remote) remoteLabel else R.string.peer_phone)) {
            val chat = result.jsonObject.obj("chat")
            Checked(result.jsonObject.getValue("receipt"), remote, key) {
                ComposeAt(remote, key, chat, text, null, true)
            }
            if (task) Action(R.string.peer_work) { work(remote, contact) }
        }
    }
}

@Composable
private fun Vps.ComposeAt(remote: Boolean, key: JsonObject, page: JsonObject, initial: String,
    member: String?, separate: Boolean = false) {
    val task = key.string("action") == "commission"
    var title by remember { mutableStateOf("") }
    var text by remember { mutableStateOf(initial) }
    if (!page.on("ready")) Text(stringResource(R.string.peer_model))
    if (task) PlainField(stringResource(R.string.peer_subject), title) { title = it }
    MultilineField(stringResource(R.string.peer_message), text) { text = it }
    Action(if (task) R.string.peer_delegate else R.string.peer_send,
        page.on("ready") && text.isNotBlank() && (!task || title.isNotBlank())) {
        val request = buildJsonObject {
            key.forEach { (k, v) -> put(k, v) }
            put("selection", page.number("selection")); put("policy", page.number("policy"))
            if (task) put("title", title.trim()) else put("history", page.number("history"))
            put("text", text)
        }
        change(up = separate) {
            sendAt(remote, request, member)
            text = ""
        }
    }
}

internal fun Vps.work(remote: Boolean, contact: JsonObject, before: Long? = null) {
    val target = contact.obj("target")
    val key = submission("commission", target)
    open(R.string.peer_work, {
        val seen = receipt(remote, key)
        val list = readAt(remote, "work_list") {
            put("target", target); put("before", before); put("limit", 20)
        }
        buildJsonObject { put("entries", list); put("receipt", seen) }
    }) { result ->
        Text(contact.summary(), style = MaterialTheme.typography.titleMedium)
        Checked(result.jsonObject.getValue("receipt"), remote, key) {
            Action(R.string.peer_delegate) { composeAt(remote, contact, "", true) }
        }
        val tasks = result.jsonObject.rows("entries")
        if (tasks.isEmpty()) Text(stringResource(R.string.vps_empty))
        tasks.forEach { row ->
            SectionCard(row.string("title"), stringResource(when {
                row.on("approval") -> R.string.peer_approval
                row.on("active") -> R.string.peer_active
                else -> R.string.peer_record
            })) {
                Action(R.string.vps_open) { thread(remote, contact, row.number("id")) }
            }
        }
        if (tasks.size == 20) Action(R.string.vps_next) { work(remote, contact, tasks.last().number("run")) }
    }
}

private fun Vps.thread(remote: Boolean, contact: JsonObject, id: Long, before: Long? = null) {
    val target = contact.obj("target")
    val key = submission("continue_work", target, id)
    open(R.string.peer_work, {
        val seen = receipt(remote, key)
        val page = readAt(remote, "work_page") {
            put("target", target); put("id", id); put("before", before); put("limit", 6)
        }
        buildJsonObject { put("page", page); put("receipt", seen) }
    }) { result ->
        val data = result.jsonObject.obj("page")
        val head = data.obj("work")
        if (before == null) Reconnect()
        Text(head.string("title"), style = MaterialTheme.typography.titleMedium)
        if (windows && remote && before == null && head.on("active")) {
            val assistant = target.string("assistant")
            if (head.on("approval")) Action(R.string.pc_approvals) { computerApprovals(assistant) }
            ComputerStop(assistant, contact.string("name"), head.getValue("run"), JsonPrimitive(id))
        }
        data.text("next").toLongOrNull()?.let { next ->
            Action(R.string.peer_older) { thread(remote, contact, id, next) }
        }
        data.rows("turns").asReversed().forEach { turn ->
            turn.rows("lines").forEach { line ->
                val message = line.obj("message")
                val text = (message["Assistant"] as? JsonObject)?.text("text")
                if ("User" in message) Text(message.string("User"), color = MaterialTheme.colorScheme.primary)
                if (!text.isNullOrBlank()) {
                    SelectionContainer { Text(text) }
                    Handoff(remote, contact.string("name"), text)
                }
            }
            turn.text("version").toLongOrNull()?.let { run ->
                turn["audience"]?.takeIf { it is JsonObject }?.let { audience ->
                    Action(R.string.peer_output) { delivery(remote, target, run, audience) }
                }
            }
        }
        if (head.on("active")) Text(stringResource(if (head.on("approval")) R.string.peer_approval else R.string.peer_active))
        else if (before == null) Checked(result.jsonObject.getValue("receipt"), remote, key) {
            var note by remember { mutableStateOf("") }
            MultilineField(stringResource(R.string.peer_followup), note) { note = it }
            Action(R.string.peer_continue, note.isNotBlank()) {
                val request = buildJsonObject {
                    put("action", "continue_work"); put("target", target)
                    putJsonObject("input") {
                        put("id", id); put("text", note); put("expected", data.number("latest"))
                        put("selection", data.number("selection")); put("policy", data.number("policy"))
                    }
                }
                change { sendAt(remote, request); note = "" }
            }
        }
    }
}
