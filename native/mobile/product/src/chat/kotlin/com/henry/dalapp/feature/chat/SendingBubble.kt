package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.contract.resident.WireLetter
import com.henry.dalapp.contract.resident.WirePendingState
import com.henry.dalapp.storage.attachment
import com.henry.dalapp.storage.SentLetter

internal fun LazyListScope.outgoingRows(
    tray: SendingTray,
    actions: MessageActions,
    retry: (SentLetter) -> Unit,
    discard: (SentLetter) -> Unit,
    alreadyVisible: Set<String> = emptySet(),
) {
    val entries = tray.items.filterNot { it.id in alreadyVisible }
    items(entries, key = { tray.key(it.id) }) { row ->
        SendingBubble(row.letter, row.state, actions, { retry(row) }, { discard(row) })
    }
    tray.preview?.takeIf { tray[it.message.id] == null && it.message.id !in alreadyVisible }?.let { letter ->
        item(tray.key(letter.message.id)) {
            SendingBubble(letter, WirePendingState.Checking, actions, {}, {})
        }
    }
}

@Composable
private fun SendingBubble(
    letter: WireLetter,
    delivery: WirePendingState,
    actions: MessageActions,
    retry: () -> Unit,
    discard: () -> Unit,
) {
    val msg = remember(letter.message) {
        with(letter.message) {
            AgentMessage(id = id, role = MessageRole.USER, content = content,
                attachments = attachments.map { it.attachment() }, createdAt = created_at)
        }
    }
    var menu by remember(msg.id) { mutableStateOf(false) }
    ConversationIdentity(
        own = true,
        personKey = null,
        personName = "",
        body = msg.content,
        spaciousBody = msg.attachments.isNotEmpty(),
        onProfile = null
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
            when (delivery) {
                WirePendingState.Failed -> IconButton(onClick = { menu = true }) {
                    Icon(Icons.Rounded.Error, stringResource(R.string.mail_failed), tint = MaterialTheme.colorScheme.error)
                }

                WirePendingState.Checking -> {
                    val status = stringResource(if (letter.later) R.string.input_queued else R.string.mail_sending)
                    if (letter.later) Text(status, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(end = 6.dp))
                    CircularProgressIndicator(Modifier.size(15.dp).semantics { contentDescription = status }, strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
            }
            Box(Modifier.weight(1f, fill = false)) {
                UserBubble(msg, actions, canDelete = false, canTranslate = false, isTranslating = false, onTranslate = {})
            }
        }
    }
    if (menu && delivery == WirePendingState.Failed) AlertDialog(
        onDismissRequest = { menu = false },
        title = { Text(stringResource(R.string.mail_failed)) },
        text = {
            Text(
                msg.content.ifBlank { msg.attachments.first().name },
                maxLines = 5,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
        },
        confirmButton = {
            TextButton(onClick = {
                menu = false
                retry()
            }) { Text(stringResource(R.string.mail_retry)) }
        },
        dismissButton = {
            TextButton(onClick = {
                menu = false
                discard()
            }) {
                Text(stringResource(R.string.mail_discard), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}
