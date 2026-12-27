package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.host.HostHistoryRequest
import com.henry.dalapp.host.HostHistoryVersion
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostedMessage
import kotlinx.coroutines.CancellationException

@Composable
internal fun LazyHostedVersionsButton(questionId: String, exchange: suspend (HostRequest) -> HostReply,
    onOpenRecipient: (String) -> Unit) {
    var open by remember(questionId) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text(stringResource(R.string.reply_versions_title)) }
    if (open) key(questionId) {
        HostedVersionsSheet(questionId, exchange, onOpenRecipient = { id -> open = false; onOpenRecipient(id) },
            onClose = { open = false })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HostedVersionsSheet(questionId: String, exchange: suspend (HostRequest) -> HostReply,
    onOpenRecipient: (String) -> Unit, onClose: () -> Unit) {
    var listAttempt by remember { mutableStateOf(0) }
    var bodyAttempt by remember { mutableStateOf(0) }
    var versions by remember { mutableStateOf<Result<List<HostHistoryVersion>>?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    LaunchedEffect(listAttempt) {
        versions = null
        versions = historyResult {
            buildList {
                var before: Long? = null
                do {
                    val reply = exchange(HostRequest(HostHistoryActions.VERSIONS, before = before,
                        history = HostHistoryRequest(messageId = questionId)))
                    val batch = checkNotNull(reply.history.takeIf { reply.ok }).versions
                    check(batch.zipWithNext().all { (a, b) -> a.sequence > b.sequence } &&
                        batch.firstOrNull()?.let { before == null || it.sequence < checkNotNull(before) } != false)
                    addAll(batch)
                    before = batch.lastOrNull()?.sequence
                } while (batch.size == 32)
            }
        }
    }
    val entries = versions?.getOrNull().orEmpty()
    val selectedIndex = entries.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val selected = entries.getOrNull(selectedIndex)
    var messages by remember(selected?.id, bodyAttempt) { mutableStateOf<Result<List<AgentMessage>>?>(null) }
    LaunchedEffect(selected?.id, bodyAttempt) {
        if (selected == null) return@LaunchedEffect
        messages = historyResult {
            buildList {
                var after = 0L
                do {
                    val reply = exchange(HostRequest(HostHistoryActions.VERSION, after = after,
                        history = HostHistoryRequest(messageId = questionId, versionId = selected.id)))
                    check(reply.ok && (!reply.hasLater || reply.lastSequence > after))
                    addAll(reply.messages.map { HostedMessage.from(it).row })
                    after = reply.lastSequence
                } while (reply.hasLater)
            }
        }
    }
    val snapshot = remember { DelegationSnapshot("", emptyMap(), emptyMap()) }
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(onDismissRequest = onClose, sheetState = sheet) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.reply_versions_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, stringResource(R.string.tool_close)) }
            }
            when {
                versions == null -> Text(stringResource(R.string.reply_versions_loading))
                versions?.isFailure == true -> TextButton(onClick = { listAttempt++ }) { Text(stringResource(R.string.reply_versions_retry)) }
                selected == null -> Text(stringResource(R.string.reply_versions_empty))
                else -> {
                    if (entries.size > 1) androidx.compose.foundation.layout.Box {
                        TextButton(onClick = { menuOpen = true }) {
                            Text(hostedVersionLabel(selected, entries.size - selectedIndex))
                            Icon(Icons.Rounded.ExpandMore, contentDescription = null)
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            entries.forEachIndexed { index, entry ->
                                DropdownMenuItem(text = { Text(hostedVersionLabel(entry, entries.size - index)) }, onClick = {
                                    selectedId = entry.id
                                    menuOpen = false
                                })
                            }
                        }
                    } else if (selected.interrupted) Text(stringResource(R.string.reply_versions_interrupted))
                    val body = messages?.getOrNull()
                    when {
                        messages == null -> Text(stringResource(R.string.reply_versions_loading))
                        body == null -> TextButton(onClick = { bodyAttempt++ }) { Text(stringResource(R.string.reply_versions_retry)) }
                        body.isEmpty() -> Text(stringResource(R.string.reply_versions_empty_body))
                        else -> key(selected.id) { ArchivedReply(body, snapshot, onOpenRecipient, onSaveImage = {}) }
                    }
                }
            }
        }
    }
}

@Composable
private fun hostedVersionLabel(version: HostHistoryVersion, number: Int) = stringResource(
    if (version.interrupted) R.string.reply_versions_number_interrupted else R.string.reply_versions_number, number,
)

private suspend fun <T> historyResult(block: suspend () -> T): Result<T> = try { Result.success(block()) }
catch (e: CancellationException) { throw e }
catch (e: Exception) { Result.failure(e) }
