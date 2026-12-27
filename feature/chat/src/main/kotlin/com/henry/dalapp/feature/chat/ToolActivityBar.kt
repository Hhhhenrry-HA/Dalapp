package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ToolTimeline
import com.henry.dalapp.host.ActiveToolCalls
import com.henry.dalapp.host.ToolActivity
import com.henry.dalapp.host.ToolStep
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliveryPrelude
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.host.isToolOnly
import com.henry.dalapp.ui.chat.ThoughtCard
import com.henry.dalapp.ui.components.DalappSpacing

// Only the live row depends on running calls and approval changes. Historical groups keep their steps.
@Composable
internal fun ToolTimeline.rememberActivity(
    row: AgentMessage,
    generating: Boolean,
    running: ActiveToolCalls?,
    waitingId: String?,
): ToolActivity? {
    val live = generating && row.id == liveRowId
    return remember(activityKey(row.id), row.id, live, running.takeIf { live }, waitingId.takeIf { live }) {
        activity(row, live, running, waitingId)
    }
}

@Composable
internal fun ToolActivityBar(
    activity: ToolActivity,
    onSaveImage: (MessageAttachment) -> Unit,
    workspaceRoot: String?,
    onReference: ((String) -> Unit)? = null,
    pendingThought: AgentMessage? = null,
    historyActions: (@Composable () -> Unit)? = null,
) {
    ToolHistory(activity, pendingThought, historyActions)
    if (workspaceRoot != null) WorkspaceFileDeliveries(activity.steps, workspaceRoot, onReference)
    for (step in activity.steps) {
        val files = step.receipt?.attachments.orEmpty()
        if (files.isNotEmpty()) ChatAttachments(files, alignEnd = false, onSaveImage = onSaveImage)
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
internal fun ToolHistory(
    activity: ToolActivity,
    pendingThought: AgentMessage? = null,
    historyActions: (@Composable () -> Unit)? = null,
) {
    val steps = activity.steps
    val anchor = steps.first().batch.id
    var expanded by rememberSaveable(anchor) { mutableStateOf(false) }
    var selected by remember(anchor) { mutableStateOf<ToolStep?>(null) }
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerLow,
    ) {
        Column {
            ToolHistoryHeader(activity.rounds, expanded) { expanded = !expanded }
            AnimatedVisibility(expanded) {
                Column {
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = colors.outlineVariant)
                    activity.durationLabel()?.let {
                        Text(it, Modifier.padding(start = 14.dp, top = 8.dp), style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant)
                    }
                    for ((index, step) in steps.withIndex()) {
                        if (step.batch.isToolOnly && step.batch.thoughts.isNotEmpty() &&
                            step.batch.id != steps.getOrNull(index - 1)?.batch?.id) {
                            ToolThought(step.batch)
                        }
                        StepRow(step, index > 0, index < steps.lastIndex) { selected = step }
                    }
                    if (pendingThought != null) ToolThought(pendingThought)
                    historyActions?.invoke()
                }
            }
        }
    }
    selected?.let { original ->
        val step = steps.find { it.batch.id == original.batch.id && it.call?.id == original.call?.id }
        if (step != null) ToolStepDetails(step, onDismiss = { selected = null })
    }
}

@Composable
private fun ToolThought(batch: AgentMessage) {
    ThoughtCard(batch.thoughts.joinToString("\n\n") { it.text }, batch.isStreaming, batch.id)
}

@Composable
internal fun DeliveryPreludeBar(prelude: DeliveryPrelude) {
    val anchor = prelude.readAssistant.id
    var expanded by rememberSaveable(anchor) { mutableStateOf(false) }
    var selected by remember(anchor) { mutableStateOf<ToolStep?>(null) }
    val steps = remember(prelude) {
        listOf(
            ToolStep(
                batch = prelude.readAssistant,
                call = prelude.readAssistant.toolCalls.firstOrNull(),
                receipt = prelude.readReceipt,
                status = prelude.readReceipt.toolStatus ?: ToolOutcomeStatus.SUCCEEDED,
            ),
            ToolStep(
                batch = prelude.approvalAssistant,
                call = prelude.approvalAssistant.toolCalls.firstOrNull(),
                receipt = prelude.approvalReceipt,
                status = prelude.approvalReceipt.toolStatus ?: ToolOutcomeStatus.SUCCEEDED,
            ),
        )
    }
    val colors = MaterialTheme.colorScheme
    val angle by animateFloatAsState(if (expanded) 180f else 0f, label = "preludeDisclosure")
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerLow,
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(if (expanded) R.string.deliver_prelude_collapse else R.string.deliver_prelude_expand),
                ) {
                    expanded = !expanded
                }.heightIn(min = DalappSpacing.TouchTarget).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = colors.primary)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.deliver_prelude_summary),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Rounded.ExpandMore, null, Modifier.size(20.dp).rotate(angle), tint = colors.onSurfaceVariant)
            }
            AnimatedVisibility(expanded) {
                Column {
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = colors.outlineVariant)
                    for ((index, step) in steps.withIndex()) {
                        StepRow(step, index > 0, index < steps.lastIndex) { selected = step }
                    }
                }
            }
        }
    }
    selected?.let { step ->
        ToolStepDetails(step, onDismiss = { selected = null })
    }
}

@Composable
private fun StepRow(step: ToolStep, above: Boolean, below: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val line = colors.outlineVariant
    val target = remember(step.call) { step.target() }
    val place = rememberToolPlace(step)
    val partial = rememberPartialWebFetch(step)
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = stringResource(R.string.tool_details), onClick = onClick)
            .heightIn(min = DalappSpacing.TouchTarget).drawBehind {
                val x = 24.dp.toPx()
                val gap = 12.dp.toPx()
                if (above) drawLine(line, Offset(x, 0f), Offset(x, center.y - gap), 1.dp.toPx())
                if (below) drawLine(line, Offset(x, center.y + gap), Offset(x, size.height), 1.dp.toPx())
            }.padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (partial == null) {
            StepIcon(step.status)
        } else {
            // The visible status text supplies the accessible outcome and counts, not the icon.
            Icon(Icons.Rounded.Warning, null, Modifier.size(20.dp), tint = colors.tertiary)
        }
        Spacer(Modifier.width(10.dp))
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Text(toolAction(step.name, place.memory), style = MaterialTheme.typography.bodyMedium)
            place.workspace?.let {
                Text(it.label(), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            if (target != null && place.memory == null) Text(target, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (partial != null) {
                Text(partial.label(), style = MaterialTheme.typography.labelMedium, color = colors.tertiary)
            } else if (step.status != ToolOutcomeStatus.SUCCEEDED) {
                Text(step.status.label(), style = MaterialTheme.typography.labelMedium, color = step.status.tint())
            }
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
    }
}

@Composable
private fun ToolOutcomeStatus.tint(): Color = when (this) {
    ToolOutcomeStatus.FAILED, ToolOutcomeStatus.SKIPPED, ToolOutcomeStatus.STOPPED,
    ToolOutcomeStatus.UNCONFIRMED -> MaterialTheme.colorScheme.error
    ToolOutcomeStatus.AWAITING_APPROVAL -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.primary
}

@Composable
private fun StepIcon(status: ToolOutcomeStatus) {
    val icon = when (status) {
        ToolOutcomeStatus.PENDING, ToolOutcomeStatus.RUNNING -> null
        ToolOutcomeStatus.AWAITING_APPROVAL -> Icons.Rounded.Shield
        ToolOutcomeStatus.SUCCEEDED -> Icons.Rounded.Check
        ToolOutcomeStatus.FAILED -> Icons.Rounded.ErrorOutline
        ToolOutcomeStatus.SKIPPED -> Icons.Rounded.Block
        ToolOutcomeStatus.STOPPED -> Icons.Rounded.StopCircle
        ToolOutcomeStatus.UNCONFIRMED -> Icons.AutoMirrored.Rounded.HelpOutline
    }
    if (icon == null) {
        CircularProgressIndicator(Modifier.size(20.dp).padding(2.dp), strokeWidth = 2.dp)
    } else {
        val description = if (status == ToolOutcomeStatus.SUCCEEDED) status.label() else null
        Icon(icon, description, Modifier.size(20.dp), tint = status.tint())
    }
}
