package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ToolStep
import com.henry.dalapp.env.FileChange
import com.henry.dalapp.env.FileEffect
import com.henry.dalapp.env.fileApprovalPreview
import com.henry.dalapp.env.patchChanges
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.henry.dalapp.env.CommandTail
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.ToolNames
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val webFields = mapOf(
    "url" to R.string.tool_web_urls,
    "urls" to R.string.tool_web_urls,
    "snippet" to R.string.tool_web_snippet,
    "results" to R.string.tool_web_results,
    "failures" to R.string.tool_web_failures,
    "reference" to R.string.tool_web_reference,
    "offset" to R.string.tool_web_offset,
    "nextOffset" to R.string.tool_web_next_offset,
    "totalChars" to R.string.tool_web_total,
    "max_chars" to R.string.tool_web_budget,
    "max_results" to R.string.tool_web_count,
    "refresh" to R.string.tool_web_refresh,
    "sourceTruncated" to R.string.tool_web_partial,
)

private val commandFields = mapOf(
    "terminationConfirmed" to R.string.command_termination_confirmed, "outputRead" to R.string.command_output_read,
    "command_id" to R.string.command_id, "state" to R.string.command_state,
    "stdoutInfo" to R.string.command_stdout_info, "stderrInfo" to R.string.command_stderr_info,
    "totalBytes" to R.string.command_total, "storedBytes" to R.string.command_stored,
    "omittedBytes" to R.string.command_omitted, "skippedBytes" to R.string.command_skipped,
    "offset" to R.string.command_offset, "nextOffset" to R.string.command_next_offset,
    "stream" to R.string.command_stream, "limit_bytes" to R.string.command_limit,
    "wait_ms" to R.string.command_wait_label, "text" to R.string.tool_detail_output,
)

private val fieldLabels = mapOf(
    "path" to R.string.tool_detail_path,
    "content" to R.string.tool_detail_content,
    "title" to R.string.tool_detail_title,
    "files" to R.string.tool_detail_files,
    "entries" to R.string.tool_detail_files,
    "error" to R.string.tool_detail_error,
    "message" to R.string.tool_detail_message,
    "query" to R.string.tool_detail_query,
    "command" to R.string.tool_detail_command,
    "exitCode" to R.string.tool_shell_exit_code,
    "stdout" to R.string.tool_detail_output,
    "stderr" to R.string.tool_detail_error,
    "matches" to R.string.tool_detail_matches,
    "userNote" to R.string.tool_detail_user_note,
)

private fun JsonElement.readable(): String = when {
    this is JsonPrimitive -> content
    this is JsonArray && all { it is JsonPrimitive } -> joinToString("\n") { (it as JsonPrimitive).content }
    else -> toString()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolStepDetails(step: ToolStep, onDismiss: () -> Unit) {
    val web = step.name == com.henry.dalapp.agent.WEB_FETCH_TOOL || step.name == com.henry.dalapp.agent.WEB_SEARCH_TOOL ||
        step.name == com.henry.dalapp.agent.WEB_READ_MORE_TOOL
    val partial = rememberPartialWebFetch(step)
    val place = rememberToolPlace(step)
    val action = toolAction(step.name, place.memory)
    val recordedPlan = remember(step.receipt) { step.receipt?.let(com.henry.dalapp.agent.TaskPlanTool::fromReceipt) }
    var raw by remember(step.call?.id, step.receipt?.id) { mutableStateOf(false) }
    // A successful receipt carries the recorded old excerpts; otherwise only the request is compared.
    val diffs = remember(step.name, step.call, step.receipt) {
        if (step.name != ToolNames.WRITE && step.name != ToolNames.APPLY_PATCH) emptyList()
        else com.henry.dalapp.env.fileDiffs(step.name, step.call?.argumentsJson.toolJson(),
            step.receipt?.content.toolJson()?.takeIf { "changes" in it || "created" in it })
    }
    val sheet = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    val live = rememberCommandTail(step)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!raw && recordedPlan != null) {
                    Text(action, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    PlanStatusIcon(recordedPlan.status)
                } else if (partial == null) {
                    Text(stringResource(R.string.tool_action_status, action, step.status.label()),
                        Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                } else {
                    Column(Modifier.weight(1f)) {
                        Text(action, style = MaterialTheme.typography.titleMedium)
                        Text(partial.label(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary)
                    }
                }
                IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, stringResource(R.string.tool_close)) }
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                place.workspace?.let { target ->
                    item {
                        SelectionContainer {
                            Text(target.label(), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (raw || (recordedPlan == null && !isFileTool(step.name) && !isProductTool(step.name) && !com.henry.dalapp.agent.isMcpTool(step.name))) {
                            SelectionContainer(Modifier.weight(1f)) {
                                Text(step.name, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                        TextButton(onClick = { raw = !raw }) {
                            Text(stringResource(if (raw) R.string.tool_formatted else R.string.tool_raw))
                        }
                    }
                }
                if (recordedPlan != null && !raw) {
                    item { SelectionContainer { TaskPlanDetails(recordedPlan, Modifier.fillMaxWidth()) } }
                } else {
                    step.call?.let {
                        item {
                            DetailSection(stringResource(R.string.tool_arguments), it.argumentsJson, raw, web, step.name, result = false,
                                textShownAsDiff = !raw && diffs.isNotEmpty())
                        }
                    }
                    if (!raw && diffs.isNotEmpty()) item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(stringResource(R.string.diff_title), style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary)
                            for (diff in diffs) FileDiffSection(diff)
                        }
                    }
                    step.receipt?.let {
                        if (!raw && step.name in setOf(ToolNames.READ_IMAGE, ToolNames.READ_OFFICE) && it.attachments.isNotEmpty()) {
                            item { ChatAttachments(it.attachments) }
                        }
                        item { DetailSection(stringResource(R.string.tool_result), it.content, raw, web, step.name, result = true) }
                    }
                    if (!raw && live != null) item { LiveCommandOutput(live) }
                }
            }
        }
    }
}

/** Reads the running turn's latest output for one call wire ID. Provided only by a hosted chat on its owner phone. */
internal typealias CommandTailLoader = suspend (callId: String) -> CommandTail?
internal val LocalCommandTail = staticCompositionLocalOf<CommandTailLoader?> { null }

/** Polls while the sheet is open and the step's command may still run. A failed poll keeps the last output;
 * the receipt stays the record, this view is never stored. */
@Composable
private fun rememberCommandTail(step: ToolStep): CommandTail? {
    val loader = LocalCommandTail.current
    val call = step.call?.wireId()?.takeIf { loader != null && step.followsCommand() }
    var tail by remember(call) { mutableStateOf<CommandTail?>(null) }
    LaunchedEffect(loader, call) {
        if (loader == null || call == null) return@LaunchedEffect
        while (true) {
            loader(call)?.let { tail = it }
            if (tail?.finished == true) break
            delay(1_000)
        }
    }
    return tail
}

@Composable
private fun LiveCommandOutput(tail: CommandTail) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (tail.finished) stringResource(R.string.command_live_finished) else stringResource(R.string.command_live, CommandTail.BYTES / 1024),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        tail.exitCode?.let { Text("${stringResource(R.string.tool_shell_exit_code)} $it", style = MaterialTheme.typography.bodySmall) }
        Text(stringResource(R.string.command_live_bytes, stringResource(R.string.tool_detail_output), tail.stdoutBytes),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer { Text(tail.stdout.ifEmpty { stringResource(R.string.tool_none) },
            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
        if (tail.stderrBytes > 0) {
            Text(stringResource(R.string.command_live_bytes, stringResource(R.string.tool_detail_error), tail.stderrBytes),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SelectionContainer { Text(tail.stderr, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
        }
    }
}

@Composable
private fun readableFields(fields: JsonObject, web: Boolean, shell: Boolean = false, nested: Boolean = false): String {
    val rows = mutableListOf<String>()
    if (shell && fields["timedOut"] == JsonPrimitive(true)) rows += stringResource(R.string.tool_shell_timed_out)
    for ((key, value) in fields) {
        if (key == "ok" && fields.size > 1 && value is JsonPrimitive && !value.isString) continue
        if (shell && (key == "workspace" || key == "workspaceName" || key == "timedOut")) continue
        val label = fieldLabels[key] ?: when { shell -> commandFields[key]; web -> webFields[key]; else -> null }
        val title = label?.let { stringResource(it) } ?: key
        val body = when {
            shell && key == "state" -> when (value.readable()) {
                "running" -> stringResource(R.string.command_running)
                "exited" -> stringResource(R.string.command_exited)
                "stopped" -> ToolOutcomeStatus.STOPPED.label()
                "unconfirmed" -> ToolOutcomeStatus.UNCONFIRMED.label()
                "timed_out" -> stringResource(R.string.tool_shell_timed_out)
                "failed_to_start" -> stringResource(R.string.command_start_failed)
                else -> value.readable()
            }
            shell && (key == "outputRead" || key == "terminationConfirmed") ->
                stringResource(if (value == JsonPrimitive(true)) R.string.tool_web_yes else R.string.tool_web_no)
            shell && !nested && value is JsonObject && key in setOf("stdoutInfo", "stderrInfo") ->
                readableFields(value, web = false, shell = true, nested = true)
            web && !nested && (key == "results" || key == "failures") && value is JsonArray && value.all { it is JsonObject } -> {
                val items = mutableListOf<String>()
                for (item in value) items += readableFields(item as JsonObject, web = true, nested = true)
                items.joinToString("\n\n")
            }
            web && key == "nextOffset" && value is JsonNull -> stringResource(R.string.tool_web_end)
            web && (key == "refresh" || key == "sourceTruncated") && value == JsonPrimitive(true) -> stringResource(R.string.tool_web_yes)
            web && (key == "refresh" || key == "sourceTruncated") && value == JsonPrimitive(false) -> stringResource(R.string.tool_web_no)
            shell && key == "error" -> workspaceFailureLabel(fields.text(key))?.let { stringResource(it) } ?: value.readable()
            else -> value.readable()
        }
        rows += "$title\n${body.ifEmpty { stringResource(R.string.tool_none) }}"
    }
    return rows.joinToString("\n\n")
}

@Composable
internal fun shellRequestText(args: JsonObject, preview: JsonObject? = null): String {
    val rows = mutableListOf<String>()
    val command = preview?.text("command") ?: args.text("command")
    val directory = preview?.text("working_dir") ?: args.text("working_dir")
    val timeout = preview?.count("timeout_ms") ?: args.count("timeout_ms")
    if (command != null) rows += stringResource(R.string.tool_shell_command, command)
    if (!directory.isNullOrBlank()) rows += stringResource(R.string.tool_shell_working_dir, directory)
    if (timeout != null) rows += stringResource(R.string.tool_shell_timeout, timeout)
    (preview?.count("wait_ms") ?: args.count("wait_ms"))?.let { rows += stringResource(R.string.command_wait, it) }
    return rows.joinToString("\n\n")
}

/** [includeText] false: written text and edits are drawn as a [FileDiffSection] instead. */
@Composable
internal fun fileRequestText(name: String, args: JsonObject, includePaths: Boolean = true, includeText: Boolean = true): String? {
    if (!isFileTool(name) && !isProductTool(name)) return null
    val rows = mutableListOf<String>()
    if (name == ToolNames.EDIT_OFFICE) {
        if (includePaths) rows += stringResource(R.string.tool_edit_detail, args.text("path").orEmpty(), args.text("output").orEmpty())
        rows += officeEditReview(args)
        return rows.joinToString("\n\n")
    }
    if (name == ToolNames.READ_OFFICE) rows += stringResource(R.string.tool_office_page, args.number("page") ?: 1)
    val preview = fileApprovalPreview(name, args)
    if (includePaths) {
        if (preview != null) {
            for (change in preview.changes) rows += change.label()
        } else {
            args.text("path")?.let { rows += stringResource(R.string.tool_file_path, it) }
        }
    }
    args.text("pattern")?.let { rows += stringResource(R.string.tool_file_query, it) }
    args.text("include")?.takeIf(String::isNotBlank)?.let { rows += stringResource(R.string.tool_file_include, it) }
    if (!includeText) return rows.joinToString("\n\n")
    args.text("content")?.let { content ->
        rows += stringResource(R.string.tool_file_new_text, content.ifEmpty { stringResource(R.string.tool_file_empty_text) })
    }
    for (file in args.objects("files")) {
        val path = file.text("path") ?: continue
        val edits = file.objects("edits")
        val content = file.text("content")
        if (edits.isEmpty() && content == null) continue
        val section = mutableListOf(path)
        if (content != null) section += stringResource(R.string.tool_file_new_text, content.ifEmpty { stringResource(R.string.tool_file_empty_text) })
        for (edit in edits) {
            val insert = edit.number("insertAtLine")
            val start = edit.number("startLine")
            val end = edit.number("endLine")
            if (insert != null) section += stringResource(R.string.tool_file_insert_at, insert)
            if (start != null && end != null) section += stringResource(R.string.tool_file_line_range, start, end)
            edit.text("oldString")?.let { section += stringResource(R.string.tool_file_original_text, it) }
            edit.text("newString")?.let { new ->
                section += if (new.isEmpty()) stringResource(R.string.tool_file_remove_text)
                else stringResource(R.string.tool_file_new_text, new)
            }
        }
        rows += section.joinToString("\n")
    }
    return rows.joinToString("\n\n")
}

internal enum class FileReceiptNotice {
    MORE_RESULTS, SEARCH_INCOMPLETE, FILES_SKIPPED, READ_PARTIAL, PATCH_UNCHANGED, MOVE_UNCHANGED, ROLLBACK_UNCONFIRMED,
}

internal fun fileReceiptNotices(name: String, receipt: JsonObject): List<FileReceiptNotice> = buildList {
    if (receipt.text("error") == "rollback_unconfirmed") add(FileReceiptNotice.ROLLBACK_UNCONFIRMED)
    if (receipt["ok"] == JsonPrimitive(false)) return@buildList
    if (name == ToolNames.GLOB || name == ToolNames.GREP) {
        if (receipt.flag("truncated")) add(FileReceiptNotice.MORE_RESULTS)
        if (receipt["searchComplete"] == JsonPrimitive(false)) add(FileReceiptNotice.SEARCH_INCOMPLETE)
        if ((receipt.number("skippedFiles") ?: 0) > 0) add(FileReceiptNotice.FILES_SKIPPED)
    }
    if (name == ToolNames.READ && receipt.text("type") == "file" && receipt.flag("truncated")) add(FileReceiptNotice.READ_PARTIAL)
    if (name == ToolNames.APPLY_PATCH && receipt.text("phase") == "unchanged") add(FileReceiptNotice.PATCH_UNCHANGED)
    if (name == ToolNames.MOVE && receipt.flag("noOp")) add(FileReceiptNotice.MOVE_UNCHANGED)
}

private fun workspaceFailureLabel(code: String?): Int? = when (code) {
    "invalid_workspace" -> R.string.tool_workspace_invalid
    "no_default_workspace" -> R.string.tool_workspace_no_default
    "command_running" -> R.string.command_busy
    "command_outcome_unconfirmed" -> R.string.tool_shell_unconfirmed
    "ssh_host_changed" -> R.string.tool_ssh_host_changed
    "workspace_unavailable" -> R.string.tool_workspace_unavailable
    "workspace_operation_failed" -> R.string.tool_workspace_operation_failed
    "memory_has_no_workspace" -> R.string.tool_memory_has_no_workspace
    "invalid_scope" -> R.string.tool_workspace_invalid_scope
    else -> null
}

@Composable
private fun fileResultText(name: String, fields: JsonObject): String {
    val rows = mutableListOf<String>()
    if (fields["approved"] == JsonPrimitive(false)) return stringResource(R.string.tool_rejected)
    val notices = fileReceiptNotices(name, fields)
    for (notice in notices) rows += when (notice) {
        FileReceiptNotice.MORE_RESULTS -> stringResource(R.string.tool_file_more_results)
        FileReceiptNotice.SEARCH_INCOMPLETE -> stringResource(R.string.tool_file_search_incomplete)
        FileReceiptNotice.FILES_SKIPPED -> stringResource(R.string.tool_file_skipped, fields.number("skippedFiles") ?: 0)
        FileReceiptNotice.READ_PARTIAL -> stringResource(R.string.tool_file_read_partial)
        FileReceiptNotice.PATCH_UNCHANGED -> stringResource(R.string.tool_file_patch_unchanged)
        FileReceiptNotice.MOVE_UNCHANGED -> stringResource(R.string.tool_file_move_unchanged)
        FileReceiptNotice.ROLLBACK_UNCONFIRMED -> stringResource(R.string.tool_file_rollback_unconfirmed)
    }
    if (fields["ok"] == JsonPrimitive(false)) {
        val code = fields.text("error")
        val failureLabel = when (code) {
            "workspace_conflict" -> R.string.tool_file_conflict
            "ambiguous_block_match" -> R.string.tool_file_ambiguous
            "missing_block_match" -> R.string.tool_file_missing_block
            "conflicting_patch_edits", "overlapping_line_ranges", "insert_inside_line_range" -> R.string.tool_file_overlapping_edits
            "file_not_found", "path_not_found", "directory_not_found" -> R.string.tool_file_not_found
            "destination_exists" -> R.string.tool_file_destination_exists
            "invalid_path" -> R.string.tool_file_invalid_path
            "invalid_regex", "invalid_glob" -> R.string.tool_file_invalid_query
            "file_unavailable" -> R.string.tool_file_not_found
            "empty_file" -> R.string.product_empty_file
            "file_size_limit" -> R.string.product_size_limit
            "format_mismatch" -> R.string.product_format_mismatch
            "missing_chart", "missing_chart_data" -> R.string.product_chart_missing
            "missing_part", "missing_slide" -> R.string.product_part_missing
            "invalid_zip", "unsupported_zip", "invalid_document", "unsupported_document", "invalid_xml", "unsafe_xml",
            "unsafe_part", "unsafe_relation", "unsupported_sheet" -> R.string.tool_office_unsupported
            "read_only_shape", "read_only_item" -> R.string.tool_office_read_only
            "invalid_page", "missing_shape", "missing_item", "expected_mismatch" -> R.string.tool_office_stale
            "size_limit" -> R.string.tool_office_too_large
            "verification_failed" -> R.string.tool_office_not_verified
            "line_structure" -> R.string.tool_office_lines
            "invalid_number", "invalid_cell_text", "invalid_changes", "empty_text_style", "missing_geometry", "duplicate_target" -> R.string.tool_office_invalid_change
            else -> workspaceFailureLabel(code) ?: when {
                !isProductTool(name) -> null
                code == "invalid_input" || name !in setOf(ToolNames.READ_OFFICE, ToolNames.EDIT_OFFICE) -> R.string.tool_file_failed
                else -> R.string.tool_office_unsupported
            }
        }
        if (FileReceiptNotice.ROLLBACK_UNCONFIRMED !in notices) {
            rows += stringResource(failureLabel ?: if (fields.text("phase") == "failed") R.string.tool_file_patch_failed else R.string.tool_file_failed)
            if (failureLabel == null || code == "workspace_operation_failed") {
                fields.text("message")?.takeIf(String::isNotBlank)?.let { rows += it }
            }
        }
        val issue = fields["issue"] as? JsonObject
        val path = issue?.text("path") ?: fields.text("path")
        if (path != null) rows += stringResource(R.string.tool_file_path, path)
        issue?.number("editIndex")?.let { rows += stringResource(R.string.tool_file_edit_number, it + 1) }
        issue?.text("expected")?.let { rows += stringResource(R.string.tool_file_expected_text, it) }
        val candidates = issue?.objects("candidates").orEmpty().mapNotNull { it.text("content") }
        if (candidates.isNotEmpty()) rows += stringResource(R.string.tool_file_candidates, candidates.joinToString("\n\n"))
        if (issue?.flag("moreMatches") == true) rows += stringResource(R.string.tool_file_other_candidates)
        val conflicts = fields.strings("conflictPaths")
        if (conflicts.isNotEmpty()) rows += stringResource(R.string.tool_file_affected_paths, conflicts.joinToString("\n"))
        val suggestions = fields.strings("suggestions")
        if (suggestions.isNotEmpty()) rows += stringResource(R.string.tool_file_path_suggestions, suggestions.joinToString("\n"))
        fields.text("recoveryPath")?.let { rows += stringResource(R.string.tool_file_recovery_path, it) }
        return rows.joinToString("\n\n")
    }

    val directory = fields.text("type") == "directory"
    when {
        name == ToolNames.LS || directory || name == ToolNames.GLOB || name == ToolNames.GREP -> {
            (fields.text("directoryPath") ?: fields.text("searchPath"))?.let { rows += stringResource(R.string.tool_file_path, it) }
            val items = fields.objects("items").ifEmpty { fields.objects("matches") }
            val lines = mutableListOf<String>()
            for (item in items) {
                val path = item.text("path") ?: continue
                val line = item.number("line")
                val count = item.count("matchCount")
                lines += when {
                    line != null -> stringResource(R.string.tool_file_match_line, path, line, item.text("context") ?: item.text("text").orEmpty())
                    count != null -> stringResource(R.string.tool_file_match_count, path, count)
                    item.text("type") == "directory" -> "$path/"
                    else -> path
                }
            }
            lines += fields.strings("matches") // Older Glob stored an array of paths.
            rows += if (lines.isNotEmpty()) lines.joinToString(if (name == ToolNames.GREP) "\n\n" else "\n")
            else stringResource(if (directory || name == ToolNames.LS) R.string.tool_file_no_entries
                else if (notices.isNotEmpty()) R.string.tool_file_no_page_matches else R.string.tool_file_no_matches)
            if (directory && fields.flag("hasMoreAfter")) rows += stringResource(R.string.tool_file_more_entries)
            val skipped = fields.strings("skippedPaths")
            if (skipped.isNotEmpty()) rows += stringResource(R.string.tool_file_skipped_paths, skipped.joinToString("\n"))
        }
        isProductTool(name) -> {
            fields.text("path")?.let { rows += stringResource(R.string.tool_file_path, it) }
            fields.count("sizeBytes")?.let { rows += stringResource(R.string.tool_product_size, it) }
            if (name == ToolNames.EDIT_OFFICE) rows += stringResource(R.string.tool_office_verified)
            if (name == ToolNames.READ_OFFICE) {
                val page = fields.number("page")
                val count = fields.number("pageCount")
                if (page != null && count != null) rows += stringResource(R.string.product_page, page, count)
                rows += fields.officePageText(androidx.compose.ui.platform.LocalContext.current.resources)
                    .ifBlank { stringResource(R.string.product_empty_page) }
            }
        }
        name == ToolNames.READ || name == ToolNames.READ_IMAGE -> {
            fields.text("path")?.let { rows += stringResource(R.string.tool_file_path, it) }
            val start = fields.number("startLine")
            val end = fields.number("endLine")
            val total = fields.number("totalLines")
            if (start != null && end != null && total != null && total > 0) {
                rows += stringResource(R.string.tool_file_read_range, start, end, total)
            }
            fields.number("nextOffset")?.let { next ->
                val column = fields.number("nextColumn")
                rows += if (column == null || column == 1) stringResource(R.string.tool_file_read_next, next)
                else stringResource(R.string.tool_file_read_next_column, next, column)
            }
            fields.text("content")?.let { rows += it.ifEmpty { stringResource(R.string.tool_file_empty_text) } }
        }
        name == ToolNames.APPLY_PATCH -> {
            for (change in fields.patchChanges()) rows += change.label()
        }
        name == ToolNames.WRITE -> fields.text("path")?.let { path ->
            rows += if (fields.flag("overwritten")) stringResource(R.string.tool_file_overwritten_path, path)
            else FileChange(if (fields.flag("created")) FileEffect.CREATE else FileEffect.WRITE, path).label()
            if (fields.flag("descriptionPreserved")) rows += stringResource(R.string.tool_memory_description_kept)
        }
        name == ToolNames.MOVE -> {
            val from = fields.text("fromPath")
            val to = fields.text("toPath")
            if (fields.flag("noOp")) {
                from?.let { rows += stringResource(R.string.tool_file_path, it) }
            } else if (from != null) {
                rows += FileChange(FileEffect.MOVE, from, to).label()
                if (fields.flag("overwritten") && to != null) rows += stringResource(R.string.tool_file_overwritten_path, to)
                if (fields.text("mode") == "directory") fields.number("movedCount")?.let { rows += stringResource(R.string.tool_file_moved_count, it) }
            }
        }
        name == ToolNames.DELETE -> fields.text("path")?.let { path ->
            val count = fields.number("removedCount")
            rows += if (fields.text("mode") == "directory" && count != null) stringResource(R.string.tool_file_directory_deleted, path, count)
            else FileChange(FileEffect.DELETE, path).label()
        }
    }
    if (fields.text("warning") != null) rows += stringResource(R.string.tool_file_cleanup_warning)
    return rows.joinToString("\n\n").ifEmpty {
        // Earlier SSH write receipts returned a human-readable message, without a path.
        fields.text("message").orEmpty()
    }
}

@Composable
private fun DetailSection(label: String, text: String, raw: Boolean, web: Boolean, name: String, result: Boolean,
                          textShownAsDiff: Boolean = false) {
    val file = isFileTool(name) || isProductTool(name)
    val shell = isCommandTool(name)
    val fields = remember(text, raw, file, shell) {
        if (raw || (!file && !shell && text.length > 65_536)) null else text.toolJson()
    }
    val display = when {
        fields == null -> text
        !result && name == com.henry.dalapp.agent.UpdateProfileTool.TOOL_NAME -> profileChangesText(fields).ifEmpty { text }
        result && fields.text("error") == "tool_work_pending" -> stringResource(R.string.command_delivery_pending)
        file && result -> fileResultText(name, fields)
        file -> fileRequestText(name, fields, includeText = !textShownAsDiff).orEmpty()
        name == ToolNames.SHELL && !result -> shellRequestText(fields).ifEmpty { text }
        shell && fields["approved"] == JsonPrimitive(false) -> stringResource(R.string.tool_rejected)
        else -> readableFields(fields, web, shell = shell)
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
