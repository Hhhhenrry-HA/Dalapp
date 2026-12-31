package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.markdown.CopyFeedback
import com.henry.dalapp.ui.markdown.MarkdownText

internal class ToolBatch(val message: AgentMessage, val outputs: List<AgentMessage>)
internal class Bubble(val message: AgentMessage, val batches: MutableList<ToolBatch> = mutableListOf())

// A call id is only local to one provider response. Pair adjacent receipts, never
// index the whole conversation by call id (some providers restart at zero).
internal fun groupReceipts(lines: List<AgentMessage>): List<Bubble> = buildList {
    var offset = 0
    while (offset < lines.size) {
        val message = lines[offset++]
        if (message.toolCalls.isEmpty()) {
            add(Bubble(message))
            continue
        }
        val end = offset + message.toolCalls.size
        val batch = ToolBatch(message, lines.subList(offset, end))
        offset = end
        val previous = lastOrNull()
        if (previous == null || previous.batches.isEmpty() ||
            previous.message.content.isNotBlank() || message.content.isNotBlank()
        ) add(Bubble(message))
        last().batches += batch
    }
}

// Running calls, receipts and streaming arguments don't affect the collapsed header.
@Composable
private fun ToolHistoryHeader(rounds: Int, expanded: Boolean, onToggle: () -> Unit) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    val angle by animateFloatAsState(if (expanded) 180f else 0f, label = "toolDisclosure")
    Row(
        Modifier.fillMaxWidth().clickable(
            role = Role.Button,
            onClickLabel = stringResource(if (expanded) R.string.tool_collapse else R.string.tool_expand),
            onClick = onToggle,
        ).heightIn(min = DalappSpacing.TouchTarget).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.History, null, Modifier.size(18.dp), tint = tint)
        Spacer(Modifier.width(8.dp))
        Text(
            if (rounds > 0) stringResource(R.string.tool_rounds, rounds) else stringResource(R.string.tool_receipt),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(6.dp))
        Icon(Icons.Rounded.ExpandMore, null, Modifier.size(20.dp).rotate(angle), tint = tint)
    }
}

internal fun toolTitle(name: String) = when (name) {
    TASK_PLAN -> R.string.plan_update
    "history_search" -> R.string.history_tool_search
    "history_read" -> R.string.history_tool_read
    "file_list" -> R.string.tool_list_dir
    "file_find" -> R.string.tool_glob
    "file_search" -> R.string.tool_grep
    "file_read" -> R.string.tool_read
    "file_write" -> R.string.tool_write
    "file_edit" -> R.string.review_file_edit
    "file_delete" -> R.string.review_file_remove
    "file_inspect" -> R.string.review_file_inspect
    "read_turn_attachment" -> R.string.tool_read_attachment
    "import_attachment" -> R.string.tool_import_attachment
    "render_office" -> R.string.review_render_office
    "memory_search" -> R.string.memory_search
    "memory_create" -> R.string.memory_new
    "memory_save" -> R.string.review_memory_save
    "memory_delete" -> R.string.review_memory_delete
    "skill_search" -> R.string.review_skill_search
    "skill_read" -> R.string.tool_skill_read
    "skill_save" -> R.string.tool_skill_save
    "skill_delete" -> R.string.review_skill_remove
    "update_profile" -> R.string.tool_update_profile
    "web_search" -> R.string.tool_web_search
    "web_fetch" -> R.string.tool_web_fetch
    "web_read_more" -> R.string.tool_web_read_more
    "retrieve" -> R.string.review_retrieve
    "browser_open" -> R.string.tool_browser_open
    "browser_read" -> R.string.tool_browser_read
    "browser_act" -> R.string.tool_browser_act
    "browser_capture" -> R.string.tool_browser_capture
    "browser_evaluate" -> R.string.tool_browser_evaluate
    "browser_files" -> R.string.tool_browser_files
    "browser_close" -> R.string.tool_browser_close
    "generate_image" -> R.string.tool_image_generate
    "generate_speech" -> R.string.tool_generate_speech
    "generate_audio" -> R.string.review_generate_audio
    "generate_video" -> R.string.review_generate_video
    "command" -> R.string.tool_shell
    "read_work_requirements" -> R.string.tool_deliver_read_requirements
    "request_approval" -> R.string.tool_deliver_request_approval
    "deliver_response" -> R.string.tool_deliver_response
    "release_reply" -> R.string.tool_present
    "report_task_result" -> R.string.review_task_report
    "address_group_reply" -> R.string.review_group_reply
    "delegate_task" -> R.string.assistant_delegate_action
    "delegate_remote" -> R.string.review_delegate_remote
    "remote_result", "delegation_status" -> R.string.assistant_delegate_status_action
    "cancel_delegation_followups" -> R.string.review_delegate_cancel
    else -> if (name.startsWith("mcp_")) R.string.tool_mcp else R.string.tool_other
}

@Composable
internal fun ToolHistory(row: Bubble, menu: (@Composable () -> Unit)?) {
    var expanded by rememberSaveable(row.message.id) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), RoundedCornerShape(16.dp), colors.surfaceContainerLow) {
        Column {
            ToolHistoryHeader(row.batches.size, expanded) { expanded = !expanded }
            AnimatedVisibility(expanded) {
                Column(Modifier.padding(horizontal = 14.dp)) {
                    HorizontalDivider(color = colors.outlineVariant)
                    for (batch in row.batches) {
                        val message = batch.message
                        if (message.thoughts.isNotEmpty() && message.content.isBlank())
                            ThoughtCard(message.thoughts.joinToString("\n\n") { it.text }, false, message.id)
                        for ((index, call) in message.toolCalls.withIndex()) {
                            val result = batch.outputs[index]
                            var details by remember(result.id) { mutableStateOf(false) }
                            val shell = ShellTool.named(call.name)
                            val (status, icon) = when (result.toolStatus) {
                                ToolOutcomeStatus.SKIPPED -> R.string.tool_rejected to Icons.Rounded.Block
                                ToolOutcomeStatus.FAILED -> R.string.tool_failed to Icons.Rounded.Error
                                ToolOutcomeStatus.UNCONFIRMED -> R.string.tool_unconfirmed to Icons.Rounded.Warning
                                ToolOutcomeStatus.RUNNING -> R.string.command_running to Icons.Rounded.Schedule
                                ToolOutcomeStatus.STOPPED -> R.string.tool_stopped to Icons.Rounded.Stop
                                ToolOutcomeStatus.SUCCEEDED -> R.string.tool_complete to Icons.Rounded.Check
                                else -> R.string.tool_pending to Icons.Rounded.Schedule
                            }
                            val alert = result.toolStatus == ToolOutcomeStatus.SKIPPED ||
                                result.toolStatus == ToolOutcomeStatus.FAILED || result.toolStatus == ToolOutcomeStatus.UNCONFIRMED
                            Row(
                                Modifier.fillMaxWidth().clickable(
                                    role = Role.Button,
                                    onClickLabel = stringResource(R.string.tool_details)
                                ) { details = !details }
                                    .heightIn(min = DalappSpacing.TouchTarget),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    icon,
                                    null,
                                    Modifier.size(18.dp),
                                    tint = if (alert) colors.error else colors.primary
                                )
                                Text(stringResource(R.string.tool_action_status,
                                    stringResource(shell?.title ?: toolTitle(call.name)), stringResource(status)),
                                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Icon(if (details) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                            }
                            if (details) {
                                ToolDetails(call, result, shell)
                                Spacer(Modifier.height(8.dp))
                            }
                        }
                    }
                    menu?.invoke()
                }
            }
        }
    }
}

@Composable
internal fun RawToolData(call: ToolCall, result: AgentMessage) {
    Text(call.name, style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.tool_arguments), style = MaterialTheme.typography.labelMedium)
    ReceiptText(call.argumentsJson)
    Text(stringResource(R.string.tool_result), style = MaterialTheme.typography.labelMedium)
    ReceiptText(result.content)
}

// Keep a large file or raw receipt readable without laying out the entire
// document as a single Android paragraph inside the conversation row.
@Composable
internal fun ReceiptText(text: String) {
    @Composable fun Part(value: String) {
        SelectionContainer { Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
    }
    if (text.length <= 2048) return Part(text)
    val pages = remember(text) {
        buildList {
            var start = 0
            while (start < text.length) {
                var end = minOf(start + 2048, text.length)
                if (end < text.length && text[end - 1].isHighSurrogate()) end--
                add(start until end)
                start = end
            }
        }
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
        items(pages) { range -> Part(text.substring(range)) }
    }
}
