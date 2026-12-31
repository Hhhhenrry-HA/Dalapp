package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.storage.ShellTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal class ChangeLine(val inserted: Boolean, val number: Int, val text: String)
private const val SHOW = 128
private const val WIDTH = 380

// Presentation only. Trim matching ends first, then align bounded regions
// with LCS. Large replacements use a bounded look-ahead instead of a matrix.
internal fun lineChanges(before: String, after: String): List<ChangeLine> {
    if (before == after) return emptyList()
    fun rows(value: String): List<String> {
        if (value.isEmpty()) return emptyList()
        val result = ArrayList<String>()
        var pos = 0
        while (pos < value.length && result.size <= 65536) {
            val end = value.indexOf('\n', pos).let { if (it == -1) value.length else it + 1 }
            result.add(value.substring(pos, end))
            pos = end
        }
        if (pos < value.length) result.add(value.substring(pos))
        return result
    }
    val a = rows(before)
    val b = rows(after)
    var i = 0
    while (i < minOf(a.size, b.size) && a[i] == b[i]) i++
    var j = i
    val start = i
    var endA = a.size
    var endB = b.size
    while (endA > i && endB > j && a[endA - 1] == b[endB - 1]) { endA--; endB-- }
    val w = endB - j + 1
    val size = (endA - i + 1L) * w
    val table = if (size <= 200_000 && before.length + after.length < 400_000) IntArray(size.toInt()) else null
    fun cell(x: Int, y: Int) = (x - start) * w + y - start
    if (table != null) for (x in endA - 1 downTo i) for (y in endB - 1 downTo j) {
        val index = cell(x, y)
        table[index] = if (a[x] == b[y]) 1 + table[index + w + 1]
            else maxOf(table[index + w], table[index + 1])
    }
    val changes = mutableListOf<ChangeLine>()
    while ((i < endA || j < endB) && changes.size <= SHOW) {
        if (i < endA && j < endB && a[i] == b[j]) { i++; j++; continue }
        val insert = when {
            j == endB -> false
            i == endA -> true
            table != null -> table[cell(i + 1, j)] < table[cell(i, j + 1)]
            else -> (j + 1 until minOf(j + 24, endB)).any { b[it] == a[i] }
        }
        val line = if (insert) ChangeLine(true, j + 1, b[j++]) else ChangeLine(false, i + 1, a[i++])
        changes.add(line)
    }
    return changes
}

internal fun MutableList<Material>.changes(before: String, after: String) {
    val diff = lineChanges(before, after)
    if (diff.isNotEmpty()) add(Material.Comparison(diff))
}

@Composable
internal fun DiffView(rows: List<ChangeLine>) {
    if (rows.isEmpty()) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.diff_title), style = MaterialTheme.typography.titleSmall)
        val palette = MaterialTheme.colorScheme
        for (row in rows.take(SHOW)) {
            val sign = if (row.inserted) "+" else "−"
            val value = row.text.removeSuffix("\n").replace("\r", "␍")
            val suffix = if (row.text.endsWith('\n')) " ↵" else ""
            Surface(Modifier.fillMaxWidth(),
                color = if (row.inserted) palette.primaryContainer else palette.errorContainer) {
                SelectionContainer {
                    Text("$sign ${row.number}  ${value.take(WIDTH)}$suffix", Modifier.padding(4.dp),
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
        if (rows.size > SHOW) Text(stringResource(R.string.diff_gap_rows_capped, SHOW))
        if (rows.any { it.text.length > WIDTH }) Text(stringResource(R.string.diff_gap_row_clipped))
    }
}

private fun JsonObject.valueOf(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.numberOf(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
private fun JsonObject.countOf(key: String) = (get(key) as? JsonArray)?.size
private fun objectData(text: String) = try {
    Json.parseToJsonElement(text) as? JsonObject
} catch (_: IllegalArgumentException) {
    // Some tools return plain text. It belongs in the explicit original view.
    null
}

// Only project known receipt fields. Queries, URL parameters, form values,
// command output and third-party payloads may all contain private text.
private class Summary(val label: Int, vararg val values: Any)

private fun overview(name: String, args: JsonObject?, data: JsonObject?): Summary? {
    if (data == null) return null
    if ("shortened_at_ms" in data) return Summary(R.string.review_shortened)
    if (data["ok"] == JsonPrimitive(false)) return Summary(
        if (data["sent"] == JsonPrimitive(false)) R.string.review_not_sent else R.string.review_failed)
    return when (name) {
        "file_list", "file_find" -> data.numberOf("total")?.let { Summary(R.string.review_files_count, it) }
        "file_search" -> data.numberOf("total")?.let {
            Summary(R.string.review_matches, it, data.countOf("skipped") ?: 0)
        }
        "history_search", "skill_search", "memory_search", "browser_read" ->
            data.countOf("items")?.let { Summary(R.string.review_items, it) }
        "history_read" -> data.numberOf("seq")?.let { Summary(R.string.review_record, it) }
        "web_fetch", "web_read_more" -> data.countOf("results")?.let {
            val failed = data.countOf("failures") ?: 0
            if (failed > 0) Summary(R.string.tool_web_fetch_partial, it, failed)
            else Summary(R.string.review_pages, it)
        }
        "web_search", "retrieve" -> data.countOf("results")?.let { Summary(R.string.review_items, it) }
        "read_turn_attachment" -> data.countOf("files")?.let { Summary(R.string.review_files_count, it) }
            ?: if (data["eof"] == JsonPrimitive(false)) Summary(R.string.tool_file_read_partial) else null
        "release_reply" -> data.numberOf("parts")?.let { Summary(R.string.review_parts, it) }
        "generate_image" -> data.countOf("versions")?.let { Summary(R.string.review_files_count, it) }
        "command", ShellTool.RUN.wire, ShellTool.READ.wire, ShellTool.STOP.wire ->
            (data.numberOf("exitCode") ?: data.numberOf("code"))?.let { Summary(R.string.review_exit, it) }
        "file_edit" -> args?.countOf("edits")?.let { Summary(R.string.review_edits, it) }
        else -> null
    }
}

private const val MAX_EDITS = 12

private fun editChanges(edits: JsonArray?): List<List<ChangeLine>> {
    val changes = mutableListOf<List<ChangeLine>>()
    for (pair in edits.orEmpty().take(MAX_EDITS)) {
        val entry = pair as? JsonObject ?: continue
        val before = entry.valueOf("old") ?: continue
        val after = entry.valueOf("new") ?: continue
        changes.add(lineChanges(before, after))
    }
    return changes
}

@Composable
private fun FileDetails(args: JsonObject, edit: Boolean) {
    val edits = args["edits"] as? JsonArray
    val text = args.valueOf("text")
    if ((edit && edits.isNullOrEmpty()) || (!edit && text == null)) return
    val overwrite = !edit && (args["destination"] as? JsonObject)?.valueOf("base") != null
    if (overwrite) Text(stringResource(R.string.review_previous_missing))
    var expanded by remember(args) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(stringResource(when {
            expanded -> R.string.diff_collapse
            overwrite -> R.string.review_view_write
            else -> R.string.review_view_diff
        }))
    }
    if (!expanded) return
    if (overwrite) {
        if (text.isNullOrEmpty()) Text(stringResource(R.string.tool_file_empty_text))
        else ReceiptText(text)
        return
    }
    val pairs by produceState<List<List<ChangeLine>>?>(null, args) {
        value = withContext(Dispatchers.Default) {
            if (edit) editChanges(edits) else listOf(lineChanges("", text.orEmpty()))
        }
    }
    if (pairs == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    pairs?.forEachIndexed { index, rows ->
        if (edit) Text(stringResource(R.string.tool_file_edit_number, index + 1))
        if (rows.isEmpty()) Text(stringResource(
            if (edit) R.string.tool_file_patch_unchanged else R.string.tool_file_empty_text))
        else DiffView(rows)
    }
    if (edits != null && edits.size > MAX_EDITS)
        Text(stringResource(R.string.review_more_changes, edits.size - MAX_EDITS))
}

@Composable
internal fun ToolDetails(call: ToolCall, result: AgentMessage, shell: ShellTool?) {
    key(result.id, call) { ToolDetailsContent(call, result, shell) }
}

@Composable
private fun ToolDetailsContent(call: ToolCall, result: AgentMessage, shell: ShellTool?) {
    val parsed by produceState<Pair<JsonObject?, JsonObject?>?>(null, result) {
        value = withContext(Dispatchers.Default) { objectData(call.argumentsJson) to objectData(result.content) }
    }
    val details = parsed
    if (details == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val (args, data) = details
    val plan = call.name == TASK_PLAN && result.toolStatus == ToolOutcomeStatus.SUCCEEDED
    if (plan) PlanDetails(result)
    else {
        val path = when (call.name) {
            "file_read", "file_write", "file_edit", "file_delete", "import_attachment", "render_office",
            "generate_image", "generate_speech", "generate_audio", "generate_video", "browser_capture", "browser_files" ->
                (data?.get("version") as? JsonObject)?.valueOf("path")?.takeIf { it.destinationLabel() }
            else -> null
        }
        if (path != null) SelectionContainer { Text(stringResource(R.string.tool_file_path, path)) }
        val summary = overview(call.name, args, data)
        if (summary != null) Text(stringResource(summary.label, *summary.values))
        else if (path == null) Text(stringResource(R.string.review_private_details))
        if (args != null && (call.name == "file_edit" || call.name == "file_write"))
            FileDetails(args, call.name == "file_edit")
    }
    val shortened = data != null && "shortened_at_ms" in data
    val formatted = shell != null && args != null && data != null && !shortened
    var original by remember(result.id) { mutableStateOf(false) }
    TextButton(onClick = { original = !original }) {
        Text(stringResource(when {
            original -> R.string.diff_collapse
            formatted -> R.string.review_shell_details
            shortened -> R.string.review_view_excerpt
            else -> R.string.review_tool_original
        }))
    }
    if (original) {
        if (formatted && shell != null) ShellDetails(shell, call, result)
        else RawToolData(call, result)
    }
}
