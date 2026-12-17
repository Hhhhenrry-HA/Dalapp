package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun TaskPlanBar(plan: TaskPlanUiState) {
    var expanded by remember(plan.conversationId) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val summary = plan.current?.title ?: plan.next?.let { stringResource(R.string.plan_next, it.title) }
        ?: stringResource(R.string.plan_all_steps)
    Surface(onClick = { expanded = !expanded }, shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainer, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Row(Modifier.heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.plan_count, plan.done, plan.steps.size),
                    style = MaterialTheme.typography.labelLarge, color = colors.primary)
                Text(summary, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium)
                Icon(Icons.Rounded.ExpandMore, stringResource(if (expanded) R.string.plan_collapse else R.string.plan_expand),
                    Modifier.rotate(if (expanded) 180f else 0f))
            }
            LinearProgressIndicator(progress = { plan.done.toFloat() / plan.steps.size },
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp).height(3.dp), drawStopIndicator = {})
            if (expanded) Column(Modifier.heightIn(max = 168.dp).verticalScroll(rememberScrollState())) {
                plan.steps.forEach { step ->
                    val status = when (step.status) {
                        "completed" -> R.string.plan_done
                        "in_progress" -> R.string.plan_active
                        else -> R.string.plan_waiting
                    }
                    Row(Modifier.padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(status), style = MaterialTheme.typography.labelMedium,
                            color = if (step == plan.current) colors.primary else colors.onSurfaceVariant)
                        Text(step.title, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
