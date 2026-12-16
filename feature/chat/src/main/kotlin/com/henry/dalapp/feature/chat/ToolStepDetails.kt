package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val fieldLabels = mapOf(
    "path" to R.string.tool_detail_path,
    "content" to R.string.tool_detail_content,
    "title" to R.string.tool_detail_title,
    "files" to R.string.tool_detail_files,
    "entries" to R.string.tool_detail_files,
    "error" to R.string.tool_detail_error,
    "query" to R.string.tool_detail_query,
    "command" to R.string.tool_detail_command,
    "stdout" to R.string.tool_detail_output,
    "stderr" to R.string.tool_detail_error,
    "matches" to R.string.tool_detail_matches,
)

private fun JsonElement.readable(): String = when {
    this is JsonPrimitive -> content
    this is JsonArray && all { it is JsonPrimitive } -> joinToString("\n") { (it as JsonPrimitive).content }
    else -> toString()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolStepDetails(step: ToolStep, onDismiss: () -> Unit) {
    var raw by remember { mutableStateOf(false) }
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.tool_action_status, toolAction(step.name), step.status.label()),
                    Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, stringResource(R.string.tool_close)) }
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SelectionContainer(Modifier.weight(1f)) {
                            Text(step.name, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                        TextButton(onClick = { raw = !raw }) {
                            Text(stringResource(if (raw) R.string.tool_formatted else R.string.tool_raw))
                        }
                    }
                }
                step.call?.let { item { DetailSection(stringResource(R.string.tool_arguments), it.argumentsJson, raw) } }
                step.receipt?.let { item { DetailSection(stringResource(R.string.tool_result), it.content, raw) } }
            }
        }
    }
}

@Composable
private fun DetailSection(label: String, text: String, raw: Boolean) {
    val fields = remember(text, raw) {
        if (raw || text.length > 65_536) null else try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
    }
    val display = if (fields == null) text else {
        val rows = mutableListOf<String>()
        for ((key, value) in fields) {
            if (key == "ok" && fields.size > 1 && value is JsonPrimitive && !value.isString) continue
            val title = fieldLabels[key]?.let { stringResource(it) } ?: key
            val body = value.readable().ifEmpty { stringResource(R.string.tool_none) }
            rows += "$title\n$body"
        }
        rows.joinToString("\n\n")
    }
    var limit by remember(text, raw) { mutableStateOf(4096) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            SelectionContainer {
                Text(display.take(limit).ifEmpty { stringResource(R.string.tool_none) }, Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }
        if (limit < display.length) TextButton(onClick = { limit += 4096 }) { Text(stringResource(R.string.tool_more)) }
    }
}
