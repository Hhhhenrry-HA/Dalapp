package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireHistoryContent
import com.henry.dalapp.contract.resident.WireHistoryDetails
import com.henry.dalapp.contract.resident.WireHistoryOutcome
import com.henry.dalapp.contract.resident.WireHistorySeverity
import java.text.DateFormat
import java.util.Date

// The display is deliberately independent of live batches. An incomplete
// historical receipt is never a prompt to resume or authorize an operation.
@Composable
internal fun HistoryDetails(seq: Long, details: WireHistoryDetails) {
    var expanded by rememberSaveable(seq) { mutableStateOf(false) }
    Surface(Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when (details.severity) {
                WireHistorySeverity.Review -> Text(stringResource(R.string.history_check), color = MaterialTheme.colorScheme.error)
                WireHistorySeverity.Failed -> Text(stringResource(R.string.history_error), color = MaterialTheme.colorScheme.error)
                WireHistorySeverity.Normal -> Unit
            }
            TextButton({ expanded = !expanded }) {
                Text(stringResource(if (expanded) R.string.history_less else R.string.history_more))
            }
            if (!expanded) return@Column
            details.entries.forEachIndexed { index, item ->
                key(index) {
                    HorizontalDivider()
                    val time = remember(item.at) { DateFormat.getDateTimeInstance().format(Date(item.at)) }
                    Text(time, style = MaterialTheme.typography.labelSmall)
                    when (val content = item.content) {
                        is WireHistoryContent.Tool -> HistoryTool(content)
                        is WireHistoryContent.Translated -> ReceiptText(content.original)
                        is WireHistoryContent.Notice -> {
                            val note = if (content.review) R.string.history_review else R.string.history_error
                            Text(stringResource(note), color = MaterialTheme.colorScheme.error)
                            if (content.text.isNotBlank()) ReceiptText(content.text)
                        }
                        WireHistoryContent.Other -> Unit
                    }
                    item.translation?.let {
                        Text(stringResource(R.string.message_translation), style = MaterialTheme.typography.labelMedium)
                        SelectionContainer { Text(it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryTool(item: WireHistoryContent.Tool) {
    val name = item.name.orEmpty()
    val outcome = when (item.outcome) {
        WireHistoryOutcome.Confirmed -> R.string.tool_complete
        WireHistoryOutcome.Failed -> R.string.tool_failed
        WireHistoryOutcome.Skipped -> R.string.tool_rejected
        WireHistoryOutcome.Stopped -> R.string.tool_stopped
        WireHistoryOutcome.Unconfirmed -> R.string.tool_unconfirmed
    }
    Text(stringResource(R.string.tool_action_status, stringResource(toolTitle(item.tool_kind)), stringResource(outcome)))
    item.workspace?.let { Text(stringResource(R.string.history_workspace, it)) }
    var original by remember(item) { mutableStateOf(false) }
    if (name.isNotBlank() || item.arguments != null || item.result != null) {
        TextButton({ original = !original }) {
            Text(stringResource(if (original) R.string.diff_collapse else R.string.review_tool_original))
        }
        if (original) {
            if (name.isNotBlank()) Text(name, style = MaterialTheme.typography.labelMedium)
            item.call_id?.let { Text(stringResource(R.string.history_call_id, it)) }
            item.arguments?.let {
                Text(stringResource(R.string.tool_arguments), style = MaterialTheme.typography.labelMedium)
                ReceiptText(it)
            }
            item.result?.let {
                item.finished?.let { time ->
                    Text(DateFormat.getDateTimeInstance().format(Date(time)), style = MaterialTheme.typography.labelSmall)
                }
                Text(stringResource(R.string.tool_result), style = MaterialTheme.typography.labelMedium)
                ReceiptText(it)
            }
        }
    }
}
