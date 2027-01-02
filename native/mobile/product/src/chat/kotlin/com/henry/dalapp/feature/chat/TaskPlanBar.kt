package com.henry.dalapp.feature.chat

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WirePlan
import com.henry.dalapp.contract.resident.WireStatus
import com.henry.dalapp.contract.resident.WireStepStatus
import com.henry.dalapp.storage.PrivateTurn
import com.henry.dalapp.ui.components.DalappSpacing

@Composable
internal fun TaskPlanBar(turn: PrivateTurn) {
    val plan = remember(turn) {
        turn.lines.asReversed().firstNotNullOfOrNull { turn.toolHistory[it.id]?.plan }
    } ?: return
    TaskPlanBar(turn.version, plan)
}

@Composable
internal fun TaskPlanBar(run: Long?, plan: WirePlan) {
    var expanded by remember(run) { mutableStateOf(false) }
    val action = stringResource(if (expanded) R.string.plan_collapse else R.string.plan_expand)
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column {
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = action) { expanded = !expanded }
                .heightIn(min = DalappSpacing.TouchTarget).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PlanStatusIcon(plan.status, animate = true, showLabel = expanded)
                if (expanded) Spacer(Modifier.weight(1f)) else {
                    Text(plan.goal, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium)
                }
                Icon(Icons.Rounded.ExpandMore, null, Modifier.size(20.dp).rotate(if (expanded) 180f else 0f))
            }
            if (expanded) {
                key(run) {
                    TaskPlanDetails(plan, Modifier.fillMaxWidth().heightIn(max = 168.dp)
                        .verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 8.dp))
                }
            }
        }
    }
}

@Composable
private fun PlanStatusIcon(status: WireStatus, animate: Boolean = false, showLabel: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val (icon, label, tint) = when (status) {
        WireStatus.Completed -> Triple(Icons.Rounded.CheckCircle, R.string.plan_goal_completed, colors.primary)
        WireStatus.Waiting -> Triple(Icons.Rounded.HourglassEmpty, R.string.plan_goal_waiting, colors.tertiary)
        WireStatus.Blocked -> Triple(Icons.Rounded.ErrorOutline, R.string.plan_goal_blocked, colors.error)
        WireStatus.Active -> Triple(Icons.Rounded.Autorenew, R.string.plan_active, colors.primary)
    }
    val motion = if (animate && status == WireStatus.Active) {
        val transition = rememberInfiniteTransition(label = "activePlan")
        val angle = transition.animateFloat(initialValue = 0f, targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 3_200, easing = LinearEasing)),
            label = "planRotation")
        Modifier.graphicsLayer { rotationZ = angle.value }
    } else Modifier
    val description = stringResource(label)
    Icon(icon, description.takeUnless { showLabel }, Modifier.size(18.dp).then(motion), tint = tint)
    if (showLabel) Text(description, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun TaskPlanDetails(plan: WirePlan, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PlanHeading(R.string.plan_goal)
        Text(plan.goal, style = MaterialTheme.typography.bodyMedium)
        plan.reason?.takeIf { it.isNotBlank() }?.let { reason ->
            PlanHeading(R.string.plan_reason)
            Text(reason, style = MaterialTheme.typography.bodyMedium)
        }
        if (plan.criteria.isNotEmpty()) {
            PlanHeading(R.string.plan_criteria)
            plan.criteria.forEach { criterion ->
                PlanDetailRow(criterion.title, if (criterion.met) R.string.plan_criterion_met else R.string.plan_criterion_unmet)
            }
        }
        if (plan.steps.isNotEmpty()) {
            PlanHeading(R.string.plan_steps)
            plan.steps.forEach { step ->
                PlanDetailRow(step.title, when (step.status) {
                    WireStepStatus.Completed -> R.string.plan_done
                    WireStepStatus.InProgress -> R.string.plan_active
                    WireStepStatus.Pending -> R.string.plan_waiting
                })
            }
        }
    }
}

@Composable
private fun PlanHeading(label: Int) {
    Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
}

@Composable
private fun PlanDetailRow(title: String, status: Int) {
    val colors = MaterialTheme.colorScheme
    val (icon, tint) = when (status) {
        R.string.plan_done, R.string.plan_criterion_met -> Icons.Rounded.Check to colors.primary
        R.string.plan_active -> Icons.Rounded.Autorenew to colors.primary
        else -> Icons.Rounded.RadioButtonUnchecked to colors.onSurfaceVariant
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, stringResource(status), Modifier.size(16.dp), tint = tint)
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
    }
}
