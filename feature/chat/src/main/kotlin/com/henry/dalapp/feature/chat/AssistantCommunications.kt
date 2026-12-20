package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.*
import kotlinx.coroutines.CancellationException

internal data class Communication(val id: String, val title: String)

@Composable
internal fun ContinuationBar(count: Int, enabled: Boolean, cancel: () -> Unit) {
    if (count == 0) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.continuation_pending, count), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        TextButton(enabled = enabled, onClick = cancel) { Text(stringResource(R.string.continuation_cancel)) }
    }
}

@Composable
internal fun DelegationDivider(message: AgentMessage) {
    val title = remember(message) {
        if (message.isDelegationResume) null else message.delegationResultTitle()
    }
    Text(if (message.isDelegationResume) stringResource(R.string.continuation_started)
        else stringResource(R.string.communication_returned, title.orEmpty()),
        Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun CommunicationsDialog(
    list: suspend () -> List<Communication>, load: suspend (String) -> List<AgentMessage>, close: () -> Unit,
) {
    var selected by remember { mutableStateOf<Communication?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var entries by remember { mutableStateOf(emptyList<Communication>()) }
    var rows by remember { mutableStateOf(emptyList<AgentMessage>()) }
    var loading by remember(selected, refresh) { mutableStateOf(true) }
    var failed by remember(selected, refresh) { mutableStateOf(false) }
    val entry = selected
    LaunchedEffect(entry, refresh) {
        try {
            if (entry == null) entries = list() else {
                val history = load(entry.id)
                val receipts = ToolReceipts(history)
                rows = history.mapNotNull { row -> when (row.role) {
                    MessageRole.USER -> row.takeIf { it.delegationSource != null }
                    MessageRole.ASSISTANT -> {
                        val text = DeliverResponseProtocol.readableText(row, receipts)
                        row.copy(content = text).takeIf { text.isNotBlank() || it.toolCalls.isNotEmpty() }
                    }
                    MessageRole.NOTICE -> row
                    else -> null
                } }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    AlertDialog(onDismissRequest = close, title = { Text(entry?.title ?: stringResource(R.string.communication_title)) },
        text = {
            when {
                loading -> CircularProgressIndicator()
                failed -> Text(stringResource(R.string.communication_error))
                entry == null && entries.isEmpty() -> Text(stringResource(R.string.communication_empty))
                else -> key(entry) {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (entry == null) items(entries, key = { it.id }) { item ->
                            TextButton(onClick = { selected = item }) { Text(item.title) }
                        } else items(rows, key = { it.id }) { row ->
                            Column {
                                Text(row.delegationSource?.assistantName ?: stringResource(R.string.communication_receiver),
                                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                SelectionContainer { Text(row.content.ifBlank { row.toolCalls.joinToString { it.name } }) }
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { if (entry == null) close() else selected = null }) {
            Text(stringResource(if (entry == null) android.R.string.ok else R.string.communication_back))
        } }, dismissButton = { TextButton(enabled = !loading, onClick = { refresh++ }) {
            Text(stringResource(R.string.hosted_chat_refresh))
        } })
}
