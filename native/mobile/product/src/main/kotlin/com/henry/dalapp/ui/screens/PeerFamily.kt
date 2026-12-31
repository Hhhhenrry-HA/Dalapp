package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

import androidx.compose.foundation.text.selection.SelectionContainer

@Composable
internal fun Vps.Invitations(entries: List<JsonObject>) {
    SectionCard(stringResource(R.string.peer_invited), stringResource(R.string.peer_join_tip)) {
        var token by remember { mutableStateOf("") }
        MultilineField(stringResource(R.string.peer_letter), token) { token = it }
        Action(R.string.peer_preview, token.isNotBlank()) { join(token.trim()) }
    }
    entries.forEach { entry ->
        val invitation = entry.obj("invite")
        val token = invitation.string("id")
        SectionCard(invitation.string("name"), invitation.obj("account").string("id")) {
            Text(stringResource(if (invitation.on("send")) R.string.peer_send_allowed else R.string.peer_read))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Action(R.string.peer_dialog) { dialog(true, invitation, token) }
                Action(R.string.peer_reply) { showReply(entry) }
                Action(R.string.peer_forget) {
                    confirm(R.string.peer_forget, R.string.peer_forget_tip, invitation.string("name")) {
                        change { guest("forget", token) }
                    }
                }
            }
        }
    }
}

private fun Vps.invite() {
    open(R.string.peer_invite, { people(true) }) { result ->
        var who by remember { mutableStateOf<JsonObject?>(null) }
        var send by remember { mutableStateOf(false) }
        var letter by remember { mutableStateOf("") }
        var reply by remember { mutableStateOf("") }
        var check by remember { mutableStateOf<JsonObject?>(null) }
        SectionCard(stringResource(R.string.peer_pick), stringResource(R.string.peer_access_tip)) {
            result.jsonArray.map { it.jsonObject }.forEach { row ->
                PeerChoice(row.summary(), row == who, ready && letter.isEmpty()) { who = row }
            }
            Row {
                Checkbox(send, { send = it }, enabled = ready && letter.isEmpty())
                Text(stringResource(R.string.peer_send_tip))
            }
            val contact = who
            if (contact != null) Action(R.string.peer_letter) {
                launch {
                    check = null
                    reply = ""
                    letter = peer("invite") {
                        put("target", contact.obj("target"))
                        put("name", contact.string("name"))
                        put("send", send)
                    }.jsonPrimitive.content
                }
            }
        }
        if (letter.isNotEmpty()) {
            SectionCard(stringResource(R.string.peer_letter), stringResource(R.string.peer_letter_tip)) {
                SelectionContainer { Text(letter) }
                MultilineField(stringResource(R.string.peer_reply), reply) { check = null; reply = it }
                Action(R.string.peer_verify, reply.isNotBlank()) {
                    val input = reply.trim()
                    launch {
                        val verified = peer("inspect_reply") { put("reply", input) }.jsonObject
                        if (input == reply.trim()) check = verified
                    }
                }
            }
            check?.let { verified ->
                SectionCard(verified.string("name"), stringResource(R.string.peer_match, verified.string("code"))) {
                    Action(R.string.peer_confirm) {
                        confirm(R.string.peer_confirm, R.string.peer_confirm_tip, verified.string("code")) {
                            change(up = true) {
                                peer("accept") { put("reply", reply.trim()); put("hash", verified.string("hash")) }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun Vps.join(token: String) {
    open(R.string.peer_preview, { guest("preview") { put("token", token) } }) { result ->
        val invitation = result.jsonObject
        val account = invitation.obj("account")
        var name by remember { mutableStateOf("") }
        var response by remember { mutableStateOf<JsonObject?>(null) }
        SectionCard(invitation.string("name"), account.string("id")) {
            Text(account.string("pin"))
            Text(stringResource(if (invitation.on("send")) R.string.peer_send_allowed else R.string.peer_read))
            if (response == null) {
                PlainField(stringResource(R.string.peer_my_name), name) { name = it }
                Action(R.string.peer_join, name.isNotBlank() && name.length <= 80) {
                    launch {
                        response = guest("join") { put("token", token); put("name", name.trim()) }.jsonObject
                    }
                }
            }
        }
        response?.let { Reply(it) }
    }
}

private fun Vps.showReply(entry: JsonObject) {
    open(R.string.peer_reply, { entry }) { Reply(it.jsonObject) }
}

@Composable
private fun Reply(entry: JsonObject) {
    SectionCard(stringResource(R.string.peer_match, entry.string("code")), stringResource(R.string.peer_match_tip)) {
        SelectionContainer { Text(entry.string("reply")) }
    }
}

internal fun Vps.members() {
    open(R.string.peer_family, { peer("members") }) { result ->
        Menu(R.string.peer_invite) { invite() }
        if (result.jsonArray.isEmpty()) Text(stringResource(R.string.peer_no_members))
        result.jsonArray.forEach { row ->
            val member = row.jsonObject
            SectionCard(member.string("name"), member.obj("target").string("assistant")) {
                Text(stringResource(when {
                    !member.on("active") -> R.string.peer_cleanup
                    member.on("assignment") -> R.string.pc_job_only
                    member.on("send") -> R.string.peer_send_allowed
                    else -> R.string.peer_read
                }))
                Action(R.string.peer_withdraw) {
                    confirm(R.string.peer_withdraw, R.string.peer_withdraw_tip, member.string("name")) {
                        change { peer("remove") { put("id", member.string("id")) } }
                    }
                }
            }
        }
    }
}
