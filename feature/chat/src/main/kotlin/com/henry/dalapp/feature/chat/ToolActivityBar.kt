package com.henry.dalapp.feature.chat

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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.StopCircle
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.ui.chat.ThoughtCard
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.MessageAttachmentsView

@Composable
internal fun ToolActivityBar(
    activity: ToolActivity,
    onInspect: () -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
) {
    val steps = activity.steps
    val anchor = steps.first().batch.id
    var expanded by rememberSaveable(anchor, activity.succeeded) { mutableStateOf(false) }
    var selected by remember(anchor) { mutableStateOf<ToolStep?>(null) }
    val status = activity.current?.status ?: activity.issues.firstOrNull()?.status ?: ToolOutcomeStatus.SUCCEEDED
    val colors = MaterialTheme.colorScheme
    val accent = status.tint()
    val angle by animateFloatAsState(if (expanded) 180f else 0f, label = "toolDisclosure")
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = if (activity.issues.isNotEmpty()) colors.errorContainer.copy(alpha = 0.42f) else colors.surfaceContainer,
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(if (expanded) R.string.tool_collapse else R.string.tool_expand),
                ) {
                    if (!expanded) onInspect()
                    expanded = !expanded
                }.heightIn(min = DalappSpacing.TouchTarget).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepIcon(status, summary = true)
                Spacer(Modifier.width(10.dp))
                FlowRow(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(activity.headline(), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                        color = if (activity.succeeded) colors.onSurface else accent)
                    activity.supportingText()?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = if (activity.issues.isEmpty()) colors.onSurfaceVariant else colors.error)
                    }
                }
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Rounded.ExpandMore, null, Modifier.size(20.dp).rotate(angle), tint = colors.onSurfaceVariant)
            }
            AnimatedVisibility(expanded) {
                Column {
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = colors.outlineVariant)
                    for ((index, step) in steps.withIndex()) {
                        if (step.batch.isToolOnly && step.batch.thoughts.isNotEmpty() &&
                            step.batch.id != steps.getOrNull(index - 1)?.batch?.id) {
                            ThoughtCard(step.batch.thoughts.joinToString("\n\n") { it.text }, step.batch.isStreaming, step.batch.id)
                        }
                        StepRow(step, index > 0, index < steps.lastIndex) { selected = step }
                    }
                }
            }
        }
    }
    WorkspaceFileDeliveries(steps)
    for (step in steps) {
        val files = step.receipt?.attachments.orEmpty()
        if (files.isNotEmpty()) MessageAttachmentsView(files, alignEnd = false, onSaveImage = onSaveImage)
    }
    selected?.let { original ->
        val step = steps.find { it.batch.id == original.batch.id && it.call?.id == original.call?.id }
        if (step != null) ToolStepDetails(step, onDismiss = { selected = null })
    }
}

@Composable
private fun StepRow(step: ToolStep, above: Boolean, below: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val line = colors.outlineVariant
    val target = remember(step.call) { step.target() }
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
        StepIcon(step.status, summary = false)
        Spacer(Modifier.width(10.dp))
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Text(toolAction(step.name), style = MaterialTheme.typography.bodyMedium)
            if (target != null) Text(target, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (step.status != ToolOutcomeStatus.SUCCEEDED) {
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
private fun StepIcon(status: ToolOutcomeStatus, summary: Boolean) {
    val icon = when (status) {
        ToolOutcomeStatus.PENDING, ToolOutcomeStatus.RUNNING -> null
        ToolOutcomeStatus.AWAITING_APPROVAL -> Icons.Rounded.Shield
        ToolOutcomeStatus.SUCCEEDED -> if (summary) Icons.Rounded.CheckCircle else Icons.Rounded.Check
        ToolOutcomeStatus.FAILED -> Icons.Rounded.ErrorOutline
        ToolOutcomeStatus.SKIPPED -> Icons.Rounded.Block
        ToolOutcomeStatus.STOPPED -> Icons.Rounded.StopCircle
        ToolOutcomeStatus.UNCONFIRMED -> Icons.AutoMirrored.Rounded.HelpOutline
    }
    if (icon == null) {
        CircularProgressIndicator(Modifier.size(20.dp).padding(2.dp), strokeWidth = 2.dp)
    } else {
        val description = if (!summary && status == ToolOutcomeStatus.SUCCEEDED) status.label() else null
        Icon(icon, description, Modifier.size(20.dp), tint = status.tint())
    }
}
