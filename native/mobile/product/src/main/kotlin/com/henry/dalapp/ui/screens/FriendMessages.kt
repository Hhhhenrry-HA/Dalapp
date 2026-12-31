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
internal fun FriendTurn(ui: Vps, row: InboxRow, page: JsonObject, record: JsonObject, online: Boolean) {
    val target = checkNotNull(row.target)
    val answer = record.text("answer")
    val question = record.text("question")
    var show by remember(record["run"]) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Question(question) {
            if (online) ui.PeerTranslation(true, target, page, record, "question")
        }
        for (line in record.rows("additions")) {
            if (line.text("fragment").isNotBlank()) MarkdownText(line.text("fragment"))
            Question(line.string("text"))
        }
        val body = if (record.on("partial")) stringResource(R.string.friend_partial) else answer.ifBlank {
            stringResource(when (record.text("phase")) {
                "AwaitingApproval" -> R.string.peer_approval
                "Failed", "Stopped", "Rejected", "Interrupted", "Suspended", "Changed" -> R.string.peer_stopped
                "Unconfirmed" -> R.string.hosted_chat_unknown
                else -> if (record.on("answered")) R.string.peer_parts else R.string.peer_wait
            })
        }
        ConversationIdentity(false, row.key, row.name, body, false) {
            Column {
                MarkdownText(body, Modifier.clickable { show = !show })
                if (online && record.on("files")) ui.Action(R.string.peer_output) {
                    ui.delivery(true, target, record.number("run"), JsonPrimitive("private"))
                }
                if (show && answer.isNotBlank()) {
                    CopyMessageAction(answer)
                    if (online) {
                        ui.PeerTranslation(true, target, page, record, "answer")
                        ui.Handoff(true, row.name, answer)
                    }
                }
            }
        }
    }
}

@Composable
internal fun PendingLetter(item: JsonObject, first: Boolean, saving: Boolean, ready: Boolean, change: (String) -> Unit) {
    val checking = item.on("checking")
    val problem = item.text("problem")
    var discard by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Question(item.string("text"))
        Text(stringResource(when {
            checking -> R.string.hosted_chat_unknown
            problem == "stale" -> R.string.friend_changed
            problem.isNotEmpty() -> vpsIssue(problem)
            else -> R.string.friend_waiting
        }), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (first && (checking || problem.isNotEmpty())) {
            Row {
                if (!checking) TextButton({ change("retry") }, enabled = !saving && ready) {
                    Text(stringResource(R.string.peer_send))
                }
                TextButton({ discard = true }, enabled = !saving) {
                    Text(stringResource(if (checking) R.string.hosted_chat_release else R.string.friend_discard))
                }
            }
        }
    }
    if (discard) AlertDialog(onDismissRequest = { discard = false },
        text = { Text(stringResource(if (checking) R.string.hosted_chat_release_detail else R.string.friend_discard_confirm)) },
        confirmButton = { TextButton({ discard = false; change("discard") }) {
            Text(stringResource(android.R.string.ok))
        } },
        dismissButton = { TextButton({ discard = false }) { Text(stringResource(android.R.string.cancel)) } })
}
