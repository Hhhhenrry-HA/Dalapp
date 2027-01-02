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
import com.henry.dalapp.contract.resident.WireFileHistoryDetails
import com.henry.dalapp.contract.resident.WireToolHistorySummary
import com.henry.dalapp.contract.resident.WireToolHistoryView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

private class Summary(val label: Int, vararg val values: Any)

private fun WireToolHistorySummary.display(): Summary = when (this) {
    WireToolHistorySummary.Shortened -> Summary(R.string.review_shortened)
    WireToolHistorySummary.NotSent -> Summary(R.string.review_not_sent)
    WireToolHistorySummary.Failed -> Summary(R.string.review_failed)
    is WireToolHistorySummary.Files -> Summary(R.string.review_files_count, count)
    is WireToolHistorySummary.Matches -> Summary(R.string.review_matches, count, skipped)
    is WireToolHistorySummary.Items -> Summary(R.string.review_items, count)
    is WireToolHistorySummary.Record -> Summary(R.string.review_record, seq)
    is WireToolHistorySummary.Pages -> Summary(R.string.review_pages, count)
    is WireToolHistorySummary.PartialPages -> Summary(R.string.tool_web_fetch_partial, count, failed)
    WireToolHistorySummary.PartialFile -> Summary(R.string.tool_file_read_partial)
    is WireToolHistorySummary.Parts -> Summary(R.string.review_parts, count)
    is WireToolHistorySummary.Exit -> Summary(R.string.review_exit, code)
    is WireToolHistorySummary.Edits -> Summary(R.string.review_edits, count)
}

@Composable
private fun FileDetails(details: WireFileHistoryDetails) {
    val write = details as? WireFileHistoryDetails.Write
    val edit = details as? WireFileHistoryDetails.Edit
    val overwrite = write?.overwrite == true
    if (overwrite) Text(stringResource(R.string.review_previous_missing))
    var expanded by remember(details) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(stringResource(when {
            expanded -> R.string.diff_collapse
            overwrite -> R.string.review_view_write
            else -> R.string.review_view_diff
        }))
    }
    if (!expanded) return
    if (overwrite) {
        val text = checkNotNull(write).text
        if (text.isEmpty()) Text(stringResource(R.string.tool_file_empty_text))
        else ReceiptText(text)
        return
    }
    val pairs by produceState<List<List<ChangeLine>>?>(null, details) {
        value = withContext(Dispatchers.Default) {
            when (details) {
                is WireFileHistoryDetails.Edit -> details.pairs.map { lineChanges(it.before, it.after) }
                is WireFileHistoryDetails.Write -> listOf(lineChanges("", details.text))
            }
        }
    }
    if (pairs == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    pairs?.forEachIndexed { index, rows ->
        if (edit != null) Text(stringResource(R.string.tool_file_edit_number, index + 1))
        if (rows.isEmpty()) Text(stringResource(
            if (edit != null) R.string.tool_file_patch_unchanged else R.string.tool_file_empty_text))
        else DiffView(rows)
    }
    if (edit != null && edit.more > 0) Text(stringResource(R.string.review_more_changes, edit.more))
}

@Composable
internal fun ToolDetails(call: ToolCall, result: AgentMessage, view: WireToolHistoryView) {
    key(result.id, call) { ToolDetailsContent(call, result, view) }
}

@Composable
private fun ToolDetailsContent(call: ToolCall, result: AgentMessage, view: WireToolHistoryView) {
    val plan = view.plan
    if (plan != null) TaskPlanDetails(plan)
    else {
        val path = view.path
        if (path != null) SelectionContainer { Text(stringResource(R.string.tool_file_path, path)) }
        val summary = view.summary?.display()
        if (summary != null) Text(stringResource(summary.label, *summary.values))
        else if (path == null) Text(stringResource(R.string.review_private_details))
        view.files?.let { FileDetails(it) }
    }
    val shell = view.shell
    var original by remember(result.id) { mutableStateOf(false) }
    TextButton(onClick = { original = !original }) {
        Text(stringResource(when {
            original -> R.string.diff_collapse
            shell != null -> R.string.review_shell_details
            view.shortened -> R.string.review_view_excerpt
            else -> R.string.review_tool_original
        }))
    }
    if (original) {
        if (shell != null) ShellDetails(call, result, shell)
        else RawToolData(call, result)
    }
}
