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
import com.henry.dalapp.contract.resident.WireToolHistoryName
import com.henry.dalapp.contract.resident.WireToolHistoryStatus
import com.henry.dalapp.contract.resident.WireToolHistoryView
import com.henry.dalapp.designsystem.R as DesignR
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

internal fun toolTitle(name: WireToolHistoryName): Int = when (name) {
    WireToolHistoryName.UpdateTaskPlan -> R.string.plan_update
    WireToolHistoryName.HistorySearch -> R.string.history_tool_search
    WireToolHistoryName.HistoryRead -> R.string.history_tool_read
    WireToolHistoryName.FileList -> R.string.tool_list_dir
    WireToolHistoryName.FileFind -> R.string.tool_glob
    WireToolHistoryName.FileSearch -> R.string.tool_grep
    WireToolHistoryName.FileRead -> R.string.tool_read
    WireToolHistoryName.FileWrite -> R.string.tool_write
    WireToolHistoryName.FileEdit -> R.string.review_file_edit
    WireToolHistoryName.FileDelete -> R.string.review_file_remove
    WireToolHistoryName.FileInspect -> R.string.review_file_inspect
    WireToolHistoryName.ReadTurnAttachment -> R.string.tool_read_attachment
    WireToolHistoryName.ImportAttachment -> R.string.tool_import_attachment
    WireToolHistoryName.RenderOffice -> R.string.review_render_office
    WireToolHistoryName.MemorySearch -> R.string.memory_search
    WireToolHistoryName.MemoryCreate -> R.string.memory_new
    WireToolHistoryName.MemorySave -> R.string.review_memory_save
    WireToolHistoryName.MemoryDelete -> R.string.review_memory_delete
    WireToolHistoryName.SkillSearch -> R.string.review_skill_search
    WireToolHistoryName.SkillRead -> R.string.tool_skill_read
    WireToolHistoryName.SkillSave -> R.string.tool_skill_save
    WireToolHistoryName.SkillDelete -> R.string.review_skill_remove
    WireToolHistoryName.UpdateProfile -> R.string.tool_update_profile
    WireToolHistoryName.WebSearch -> R.string.tool_web_search
    WireToolHistoryName.WebFetch -> R.string.tool_web_fetch
    WireToolHistoryName.WebReadMore -> R.string.tool_web_read_more
    WireToolHistoryName.Retrieve -> R.string.review_retrieve
    WireToolHistoryName.BrowserOpen -> R.string.tool_browser_open
    WireToolHistoryName.BrowserRead -> R.string.tool_browser_read
    WireToolHistoryName.BrowserAct -> R.string.tool_browser_act
    WireToolHistoryName.BrowserCapture -> R.string.tool_browser_capture
    WireToolHistoryName.BrowserEvaluate -> R.string.tool_browser_evaluate
    WireToolHistoryName.BrowserFiles -> R.string.tool_browser_files
    WireToolHistoryName.BrowserClose -> R.string.tool_browser_close
    WireToolHistoryName.GenerateImage -> R.string.tool_image_generate
    WireToolHistoryName.GenerateSpeech -> R.string.tool_generate_speech
    WireToolHistoryName.GenerateAudio -> R.string.review_generate_audio
    WireToolHistoryName.GenerateVideo -> R.string.review_generate_video
    WireToolHistoryName.Command, WireToolHistoryName.Shell -> R.string.tool_shell
    WireToolHistoryName.ShellOutput -> R.string.command_read
    WireToolHistoryName.ShellStop -> R.string.command_stop
    WireToolHistoryName.ReadWorkRequirements -> R.string.tool_deliver_read_requirements
    WireToolHistoryName.RequestApproval -> R.string.tool_deliver_request_approval
    WireToolHistoryName.DeliverResponse -> R.string.tool_deliver_response
    WireToolHistoryName.ReleaseReply -> R.string.tool_present
    WireToolHistoryName.ReportTaskResult -> R.string.review_task_report
    WireToolHistoryName.AddressGroupReply -> R.string.review_group_reply
    WireToolHistoryName.DelegateTask -> R.string.assistant_delegate_action
    WireToolHistoryName.DelegateRemote -> R.string.review_delegate_remote
    WireToolHistoryName.RemoteResult, WireToolHistoryName.DelegationStatus -> R.string.assistant_delegate_status_action
    WireToolHistoryName.CancelDelegationFollowups -> R.string.review_delegate_cancel
    WireToolHistoryName.Mcp -> R.string.tool_mcp
    WireToolHistoryName.Other -> R.string.tool_other
}

@Composable
internal fun ToolHistory(row: Bubble, menu: (@Composable () -> Unit)?, history: Map<String, WireToolHistoryView>) {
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
                            val view = history.getValue(result.id)
                            val (status, icon, alert) = when (view.status) {
                                WireToolHistoryStatus.Skipped -> Triple(R.string.tool_rejected, Icons.Rounded.Block, true)
                                WireToolHistoryStatus.Failed -> Triple(R.string.tool_failed, Icons.Rounded.Error, true)
                                WireToolHistoryStatus.Unconfirmed -> Triple(R.string.tool_unconfirmed, Icons.Rounded.Warning, true)
                                WireToolHistoryStatus.Running -> Triple(R.string.command_running, Icons.Rounded.Schedule, false)
                                WireToolHistoryStatus.Stopped -> Triple(R.string.tool_stopped, Icons.Rounded.Stop, false)
                                WireToolHistoryStatus.Succeeded -> Triple(R.string.tool_complete, Icons.Rounded.Check, false)
                            }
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
                                    stringResource(toolTitle(view.name)), stringResource(status)),
                                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Icon(if (details) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                            }
                            if (details) {
                                ToolDetails(call, result, view)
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
