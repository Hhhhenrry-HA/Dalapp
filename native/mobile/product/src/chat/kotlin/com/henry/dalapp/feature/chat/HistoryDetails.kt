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
import com.henry.dalapp.mobile.number
import com.henry.dalapp.mobile.string
import kotlinx.serialization.json.*
import java.text.DateFormat
import java.util.Date

// The display is deliberately independent of live batches. An incomplete
// historical receipt is never a prompt to resume or authorize an operation.
@Composable
internal fun HistoryDetails(seq: Long, entries: JsonArray) {
    val records = remember(entries) { entries.map { it.jsonObject } }
    val review = remember(records) {
        records.any { it["review"] == JsonPrimitive(true) || it.text("outcome") == "unknown" }
    }
    var expanded by rememberSaveable(seq) { mutableStateOf(false) }
    Surface(Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (review) Text(stringResource(R.string.history_check), color = MaterialTheme.colorScheme.error)
            else if (records.any { it.string("kind") == "notice" || it.text("outcome") == "failed" }) {
                Text(stringResource(R.string.history_error), color = MaterialTheme.colorScheme.error)
            }
            TextButton({ expanded = !expanded }) {
                Text(stringResource(if (expanded) R.string.history_less else R.string.history_more))
            }
            if (!expanded) return@Column
            records.forEachIndexed { index, item ->
                key(index) {
                    HorizontalDivider()
                    val at = item.number("at")
                    val time = remember(at) { DateFormat.getDateTimeInstance().format(Date(at)) }
                    Text(time, style = MaterialTheme.typography.labelSmall)
                    when (item.string("kind")) {
                        "tool" -> HistoryTool(item)
                        "translated" -> ReceiptText(item.string("original"))
                        "notice" -> {
                            val note = if (item["review"] == JsonPrimitive(true)) R.string.history_review else R.string.history_error
                            Text(stringResource(note), color = MaterialTheme.colorScheme.error)
                            if (item.string("text").isNotBlank()) ReceiptText(item.string("text"))
                        }
                    }
                    item.text("translation")?.let {
                        Text(stringResource(R.string.message_translation), style = MaterialTheme.typography.labelMedium)
                        SelectionContainer { Text(it) }
                    }
                }
            }
        }
    }
}

private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull

@Composable
private fun HistoryTool(item: JsonObject) {
    val name = item.text("name").orEmpty()
    val outcome = when (item.string("outcome")) {
        "confirmed" -> R.string.tool_complete
        "failed" -> R.string.tool_failed
        "skipped" -> R.string.tool_rejected
        "stopped" -> R.string.tool_stopped
        else -> R.string.tool_unconfirmed
    }
    Text(stringResource(R.string.tool_action_status, stringResource(toolTitle(name)), stringResource(outcome)))
    item.text("workspace")?.let { Text(stringResource(R.string.history_workspace, it)) }
    var original by remember(item) { mutableStateOf(false) }
    if (name.isNotBlank() || item.text("arguments") != null || item.text("result") != null) {
        TextButton({ original = !original }) {
            Text(stringResource(if (original) R.string.diff_collapse else R.string.review_tool_original))
        }
        if (original) {
            if (name.isNotBlank()) Text(name, style = MaterialTheme.typography.labelMedium)
            item.text("call_id")?.let { Text(stringResource(R.string.history_call_id, it)) }
            item.text("arguments")?.let {
                Text(stringResource(R.string.tool_arguments), style = MaterialTheme.typography.labelMedium)
                ReceiptText(it)
            }
            item.text("result")?.let {
                item["finished"]?.jsonPrimitive?.longOrNull?.let { time ->
                    Text(DateFormat.getDateTimeInstance().format(Date(time)), style = MaterialTheme.typography.labelSmall)
                }
                Text(stringResource(R.string.tool_result), style = MaterialTheme.typography.labelMedium)
                ReceiptText(it)
            }
        }
    }
}
