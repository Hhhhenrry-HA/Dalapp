package com.henry.dalapp.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireAudience
import com.henry.dalapp.contract.resident.WireDialogTurn
import com.henry.dalapp.contract.resident.WireMailItem
import com.henry.dalapp.contract.resident.WireMailRecovery
import com.henry.dalapp.contract.resident.WirePhase
import com.henry.dalapp.contract.resident.WireTranslate
import com.henry.dalapp.contract.resident.WireTranslationUpdate
import com.henry.dalapp.feature.chat.ConversationIdentity
import com.henry.dalapp.feature.chat.CopyMessageAction
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.chat.UserMessageBubble
import com.henry.dalapp.ui.markdown.MarkdownText
import kotlinx.serialization.json.*

@Composable
private fun Question(body: String, actions: @Composable () -> Unit = {}) {
    var show by remember { mutableStateOf(false) }
    ConversationIdentity(true, null, "", body, false) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            UserMessageBubble(body, { show = !show })
            if (show) Row(verticalAlignment = Alignment.CenterVertically) {
                CopyMessageAction(body)
                actions()
            }
        }
    }
}

@Composable
internal fun FriendTurn(
    ui: Vps, row: InboxRow, record: WireDialogTurn, online: Boolean,
    translated: (WireTranslate, WireTranslationUpdate) -> Unit,
) {
    val target = checkNotNull(row.target)
    val answer = record.answer.orEmpty()
    val question = record.question
    var show by remember(record.run) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Question(question) {
            if (online) ui.PeerTranslation(true, target, record.notes?.question, record.actions?.question, translated)
        }
        for (line in record.additions) {
            line.fragment?.takeIf { it.isNotBlank() }?.let { MarkdownText(it) }
            Question(line.text)
        }
        val body = if (record.partial == true) stringResource(R.string.friend_partial) else answer.ifBlank {
            stringResource(when (record.phase) {
                WirePhase.AwaitingApproval -> R.string.peer_approval
                WirePhase.Failed, WirePhase.Stopped, WirePhase.Rejected, WirePhase.Interrupted, WirePhase.Suspended, WirePhase.Changed -> R.string.peer_stopped
                WirePhase.Unconfirmed -> R.string.hosted_chat_unknown
                else -> if (record.answered) R.string.peer_parts else R.string.peer_wait
            })
        }
        ConversationIdentity(false, row.key, row.name, body, false) {
            Column {
                MarkdownText(body, Modifier.clickable { show = !show })
                if (online && record.files == true && record.run != null) ui.Action(R.string.peer_output) {
                    ui.delivery(true, target, record.run, WireAudience.Private)
                }
                if (show && answer.isNotBlank()) {
                    CopyMessageAction(answer)
                    if (online) {
                        ui.PeerTranslation(true, target, record.notes?.answer, record.actions?.answer, translated)
                        ui.Handoff(true, row.name, answer)
                    }
                }
            }
        }
    }
}

@Composable
internal fun PendingLetter(item: WireMailItem, saving: Boolean, online: Boolean,
    retry: () -> Unit, discard: () -> Unit) {
    val checking = item.recovery == WireMailRecovery.Release
    val problem = item.problem.orEmpty()
    var confirmDiscard by remember(item.recovery) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Question(item.text)
        Text(stringResource(when {
            checking -> R.string.hosted_chat_unknown
            problem == "stale" -> R.string.friend_changed
            problem.isNotEmpty() -> vpsIssue(problem)
            else -> R.string.friend_waiting
        }), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (item.recovery != WireMailRecovery.Wait) {
            Row {
                if (item.recovery != WireMailRecovery.Release) TextButton(retry, enabled = !saving && online && item.recovery == WireMailRecovery.RetryOrDiscard) {
                    Text(stringResource(R.string.peer_send))
                }
                TextButton({ confirmDiscard = true }, enabled = !saving) {
                    Text(stringResource(if (checking) R.string.hosted_chat_release else R.string.friend_discard))
                }
            }
        }
    }
    if (confirmDiscard) AlertDialog(onDismissRequest = { confirmDiscard = false },
        text = { Text(stringResource(if (checking) R.string.hosted_chat_release_detail else R.string.friend_discard_confirm)) },
        confirmButton = { TextButton({ confirmDiscard = false; discard() }) {
            Text(stringResource(android.R.string.ok))
        } },
        dismissButton = { TextButton({ confirmDiscard = false }) { Text(stringResource(android.R.string.cancel)) } })
}
