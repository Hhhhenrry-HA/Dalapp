package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ToolTimeline
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.host.isToolOnly
import com.henry.dalapp.storage.ReplyVersion
import com.henry.dalapp.ui.chat.ThoughtCard
import com.henry.dalapp.ui.markdown.MarkdownText

@Composable
internal fun ReplyVersionsButton(
    versions: List<ReplyVersion>,
    delegations: DelegationSnapshot,
    onOpenRecipient: (String) -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
) {
    if (versions.isEmpty()) return
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { open = true }) {
        Text(pluralStringResource(R.plurals.reply_versions_open, versions.size, versions.size))
    }
    if (open) ReplyVersionsSheet(versions, delegations, onOpenRecipient = { id ->
        open = false
        onOpenRecipient(id)
    }, onSaveImage = onSaveImage, onDismiss = { open = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReplyVersionsSheet(
    versions: List<ReplyVersion>,
    delegations: DelegationSnapshot,
    onOpenRecipient: (String) -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    val index = versions.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val selected = versions[index]
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.reply_versions_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, stringResource(R.string.tool_close)) }
            }
            if (versions.size > 1) {
                androidx.compose.foundation.layout.Box {
                    TextButton(onClick = { menuOpen = true }) {
                        Text(archiveVersionLabel(selected, versions.size - index))
                        Icon(Icons.Rounded.ExpandMore, contentDescription = null)
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        versions.forEachIndexed { i, version ->
                            DropdownMenuItem(text = { Text(archiveVersionLabel(version, versions.size - i)) }, onClick = {
                                selectedId = version.id
                                menuOpen = false
                            })
                        }
                    }
                }
            } else if (selected.interrupted) {
                Text(stringResource(R.string.reply_versions_interrupted), Modifier.padding(vertical = 8.dp),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
            }
            key(selected.id) { ArchivedReply(selected.messages, delegations, onOpenRecipient, onSaveImage) }
        }
    }
}

@Composable
private fun archiveVersionLabel(version: ReplyVersion, number: Int): String = stringResource(
    if (version.interrupted) R.string.reply_versions_number_interrupted else R.string.reply_versions_number,
    number,
)

@Composable
private fun ArchivedQuestion(message: AgentMessage) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ChatAttachments(message.attachments, alignEnd = true, received = false)
        if (message.content.isNotBlank()) {
            Surface(
                modifier = Modifier.widthIn(max = 520.dp),
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 6.dp, bottomStart = 20.dp, bottomEnd = 20.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                SelectionContainer {
                    Text(message.content, Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
internal fun ArchivedReply(
    messages: List<AgentMessage>,
    delegations: DelegationSnapshot,
    onOpenRecipient: (String) -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
) {
    val timeline = remember(messages) { ToolTimeline(messages, privateChat = true) }
    if (timeline.rows.isEmpty()) {
        Text(stringResource(R.string.reply_versions_empty_body))
        return
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(vertical = 12.dp)) {
        items(timeline.rows, key = { it.id }) { message ->
            if (message.role == MessageRole.USER) {
                ArchivedQuestion(message)
                return@items
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val prelude = timeline.prelude(message)
                val delivered = timeline.deliveredBody(message)
                if (prelude != null) {
                    DeliveryPreludeBar(prelude)
                } else if (message.role == MessageRole.CHECKPOINT) {
                    CheckpointDividerCard(message)
                } else if (message.role != MessageRole.TOOL) {
                    if ((!message.isToolOnly || delivered != null) && message.thoughts.isNotEmpty()) {
                        ThoughtCard(message.thoughts.joinToString("\n\n") { it.text }, false, message.id)
                    }
                    val activity = timeline.activity(message, generating = false)
                    val projected = remember(activity) { DelegationActivity(activity) }
                    projected.otherTools?.let { ToolHistory(it) }
                    DelegationCards(projected.cards, delegations, onOpenRecipient, onSaveImage)
                    for (step in activity?.steps.orEmpty()) {
                        ChatAttachments(step.receipt?.attachments.orEmpty(), alignEnd = false)
                    }
                    val layout = message.expression
                    if (layout != null) OrderedReply(layout, message.content, message.attachments)
                    else {
                        if (message.content.isNotBlank()) MarkdownText(message.content)
                        if (!delivered.isNullOrBlank()) MarkdownText(delivered)
                        ChatAttachments(message.attachments, alignEnd = false)
                    }
                    message.translation?.takeIf { it.isNotBlank() }?.let { MarkdownText(it) }
                } else {
                    val activity = timeline.activity(message, generating = false)
                    val projected = remember(activity) { DelegationActivity(activity) }
                    projected.otherTools?.let { ToolHistory(it) }
                    DelegationCards(projected.cards, delegations, onOpenRecipient, onSaveImage)
                    for (step in activity?.steps.orEmpty()) {
                        ChatAttachments(step.receipt?.attachments.orEmpty(), alignEnd = false)
                    }
                }
            }
        }
    }
}
