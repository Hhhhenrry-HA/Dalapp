package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.contract.resident.WirePeerOperation
import com.henry.dalapp.contract.resident.WireTarget
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

import androidx.compose.foundation.text.selection.SelectionContainer

@Composable
internal fun Vps.Invitations(entries: List<WireInvitation>) {
    SectionCard(stringResource(R.string.peer_invited), stringResource(R.string.peer_join_tip)) {
        var token by remember { mutableStateOf("") }
        MultilineField(stringResource(R.string.peer_letter), token) { token = it }
        Action(R.string.peer_preview, token.isNotBlank()) { join(token.trim()) }
    }
    entries.forEach { invitation ->
        val token = invitation.token
        SectionCard(invitation.name, invitation.server) {
            Text(stringResource(if (invitation.send) R.string.peer_send_allowed else R.string.peer_read))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Action(R.string.peer_dialog) { dialog(true, Peer(invitation.target, invitation.name), token) }
                Action(R.string.peer_reply) { showReply(invitation) }
                Action(R.string.peer_forget) {
                    confirm(R.string.peer_forget, R.string.peer_forget_tip, invitation.name) {
                        change { guest(WireGuestOperation.Forget(token)) }
                    }
                }
            }
        }
    }
}

private fun Vps.invite() {
    open(R.string.peer_invite, { people(true) }) { result ->
        var who by remember { mutableStateOf<WireContactRow?>(null) }
        var send by remember { mutableStateOf(false) }
        var letter by remember { mutableStateOf("") }
        var reply by remember { mutableStateOf("") }
        var check by remember { mutableStateOf<WireReplyCheck?>(null) }
        SectionCard(stringResource(R.string.peer_pick), stringResource(R.string.peer_access_tip)) {
            result.forEach { row ->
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
                    letter = peer(WirePeerOperation.Invite(
                        contact.target, contact.name, send
                    )).jsonPrimitive.content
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
                        val verified = WireReplyCheck.read(peer(WirePeerOperation.InspectReply(input)))
                        if (input == reply.trim()) check = verified
                    }
                }
            }
            check?.let { verified ->
                SectionCard(verified.name, stringResource(R.string.peer_match, verified.code)) {
                    Action(R.string.peer_confirm) {
                        confirm(R.string.peer_confirm, R.string.peer_confirm_tip, verified.code) {
                            change(up = true) {
                                peer(WirePeerOperation.Accept(reply.trim(), verified.hash))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun Vps.join(token: String) {
    open(R.string.peer_preview, { guest(WireGuestOperation.Preview(token)) }) { result ->
        val invitation = WireInvitationPreview.read(result)
        var name by remember { mutableStateOf("") }
        var response by remember { mutableStateOf<WireInvitation?>(null) }
        SectionCard(invitation.name, invitation.server) {
            Text(invitation.pin)
            Text(stringResource(if (invitation.send) R.string.peer_send_allowed else R.string.peer_read))
            if (response == null) {
                PlainField(stringResource(R.string.peer_my_name), name) { name = it }
                Action(R.string.peer_join, name.isNotBlank() && name.length <= 80) {
                    launch {
                        response = WireInvitation.read(guest(WireGuestOperation.Join(token, name.trim())))
                    }
                }
            }
        }
        response?.let { Reply(it) }
    }
}

private fun Vps.showReply(entry: WireInvitation) {
    open(R.string.peer_reply, { entry }) { Reply(it) }
}

@Composable
private fun Reply(entry: WireInvitation) {
    SectionCard(stringResource(R.string.peer_match, entry.code), stringResource(R.string.peer_match_tip)) {
        SelectionContainer { Text(entry.reply) }
    }
}

internal fun Vps.members() {
    open(R.string.peer_family, {
        peer(WirePeerOperation.Members).jsonArray.map { WireFamilyMember.read(it) }
    }) { result ->
        if (isolatedAccount) Text(stringResource(R.string.peer_login_required))
        else Menu(R.string.peer_invite) { invite() }
        if (result.isEmpty()) Text(stringResource(R.string.peer_no_members))
        result.forEach { member ->
            val name = member.name.orEmpty()
            SectionCard(name, member.target?.assistant.orEmpty()) {
                Text(stringResource(when (member.access) {
                    WireFamilyAccess.Cleanup -> R.string.peer_cleanup
                    WireFamilyAccess.Assignment -> R.string.pc_job_only
                    WireFamilyAccess.Send -> R.string.peer_send_allowed
                    WireFamilyAccess.Read -> R.string.peer_read
                }))
                Action(R.string.peer_withdraw) {
                    confirm(R.string.peer_withdraw, R.string.peer_withdraw_tip, name) {
                        change { peer(WirePeerOperation.Remove(member.id)) }
                    }
                }
            }
        }
    }
}
