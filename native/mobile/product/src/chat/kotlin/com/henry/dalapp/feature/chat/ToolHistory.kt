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
                                    if (shell == null) stringResource(status) else null,
                                    Modifier.size(18.dp),
                                    tint = if (alert) colors.error else colors.primary
                                )
                                Text(if (shell != null) stringResource(
                                    R.string.tool_action_status, stringResource(shell.title), stringResource(status)
                                ) else when (call.name) {
                                    "history_search" -> stringResource(R.string.history_tool_search)
                                    "history_read" -> stringResource(R.string.history_tool_read)
                                    else -> call.name
                                }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Icon(if (details) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                            }
                            if (details) {
                                if (shell != null) ShellDetails(shell, call, result) else RawToolData(call, result)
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
    Text(stringResource(R.string.tool_arguments), style = MaterialTheme.typography.labelMedium)
    SelectionContainer { Text(call.argumentsJson, style = MaterialTheme.typography.bodySmall) }
    Text(stringResource(R.string.tool_result), style = MaterialTheme.typography.labelMedium)
    SelectionContainer { Text(result.content, style = MaterialTheme.typography.bodySmall) }
}
