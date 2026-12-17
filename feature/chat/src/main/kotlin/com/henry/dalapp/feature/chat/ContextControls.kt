package com.henry.dalapp.feature.chat

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ContextBudget
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.ui.components.DalappSpacing
import java.text.NumberFormat
import kotlin.math.roundToInt

private fun contextFraction(used: Int, limit: Int): Float =
    if (limit > 0) (used.toFloat() / limit).coerceIn(0f, 1f) else 0f

@Composable
private fun number(value: Int): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(value, locale) { NumberFormat.getIntegerInstance(locale).format(value) }
}

@Composable
private fun contextUsageLabel(used: Int, limit: Int, processing: Boolean): String = when {
    processing -> stringResource(R.string.context_usage_processing)
    limit <= 0 -> stringResource(R.string.context_usage_unavailable)
    else -> stringResource(R.string.context_usage_percent, (contextFraction(used, limit) * 100).roundToInt())
}

@Composable
internal fun ContextUsageButton(
    used: Int,
    limit: Int,
    trigger: Int?,
    processing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.size(DalappSpacing.TouchTarget),
) {
    val fraction = contextFraction(used, limit)
    val label = contextUsageLabel(used, limit, processing)
    val color = when {
        limit > 0 && used >= limit -> MaterialTheme.colorScheme.error
        trigger != null && used >= trigger -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    IconButton(onClick = onClick, modifier = modifier.semantics { contentDescription = label }) {
        val ring = Modifier.size(21.dp).clearAndSetSemantics {}
        if (processing) CircularProgressIndicator(ring, strokeWidth = 2.dp)
        else CircularProgressIndicator(progress = { fraction }, modifier = ring, color = color,
            strokeWidth = 2.dp, trackColor = MaterialTheme.colorScheme.outline, gapSize = 0.dp)
    }
}

@Composable
internal fun ContextUsageSheet(
    estimatedTokens: Int,
    inputLimit: Int,
    trigger: Int?,
    activePreset: ModelPreset?,
    separatePreset: ModelPreset?,
    followsChatModel: Boolean,
    summaryActive: Boolean,
    canCompact: Boolean,
    autoPercent: Int,
    onChooseThreshold: (Int) -> Unit,
    isCompacting: Boolean,
    isGenerating: Boolean,
    onChooseModel: () -> Unit,
    onCompact: () -> Unit,
    onStop: () -> Unit,
) {
    val model = if (followsChatModel) activePreset else separatePreset
    val modelLabel = model?.let {
        if (it.providerName.isBlank()) it.name else stringResource(R.string.context_model_with_provider, it.name, it.providerName)
    }
    var confirm by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.context_title), style = MaterialTheme.typography.titleLarge)
        if (activePreset != null) {
            val used = contextFraction(estimatedTokens, inputLimit)
            Text(stringResource(R.string.context_usage, number(estimatedTokens), number(inputLimit), (used * 100).roundToInt()),
                style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(progress = { used }, modifier = Modifier.fillMaxWidth())
            ContextHint(stringResource(R.string.context_remaining, number((inputLimit - estimatedTokens).coerceAtLeast(0)),
                number((activePreset.contextLength - inputLimit).coerceAtLeast(0))))
        }
        if (summaryActive) ContextHint(stringResource(R.string.context_summary_active))
        if (isCompacting || isGenerating) {
            val label = stringResource(if (isCompacting) R.string.context_compacting else R.string.context_generating)
            Text(label, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
            FilledTonalButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (isCompacting) R.string.context_stop_compacting else R.string.context_stop_generating))
            }
        } else {
            FilledTonalButton(onClick = { confirm = true }, enabled = canCompact && model != null, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Compress, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.context_compact_now))
            }
            if (!canCompact && model != null) ContextHint(stringResource(R.string.context_compact_unavailable))
        }
        Surface(
            onClick = onChooseModel,
            enabled = !isCompacting && !isGenerating,
            modifier = Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.context_model_title), style = MaterialTheme.typography.titleSmall)
                    ContextHint(when {
                        modelLabel == null -> stringResource(if (followsChatModel) R.string.context_no_chat_model else R.string.context_model_missing)
                        followsChatModel -> stringResource(R.string.context_follow_chat)
                        else -> modelLabel
                    })
                }
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, stringResource(R.string.context_choose_model))
            }
        }
        if (!followsChatModel && modelLabel != null) ContextHint(stringResource(R.string.context_model_privacy))
        HorizontalDivider()
        Text(stringResource(R.string.context_auto_title), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            (ContextBudget.thresholds + ContextBudget.OFF).forEach { threshold ->
                val label = when (threshold) {
                    ContextBudget.DEFAULT_THRESHOLD -> stringResource(R.string.context_auto_default)
                    ContextBudget.OFF -> stringResource(R.string.context_auto_off)
                    else -> stringResource(R.string.context_percent, threshold)
                }
                FilterChip(selected = autoPercent == threshold, onClick = { onChooseThreshold(threshold) },
                    enabled = !isCompacting && !isGenerating, label = { Text(label) })
            }
        }
        if (trigger != null) ContextHint(stringResource(R.string.context_trigger, number(trigger)))
    }
    if (confirm && modelLabel != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.context_confirm_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.context_confirm_model, modelLabel))
                    Text(stringResource(R.string.context_confirm_history))
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.context_cancel)) } },
            confirmButton = {
                Button(enabled = canCompact && !isCompacting && !isGenerating, onClick = { confirm = false; onCompact() }) {
                    Text(stringResource(R.string.context_confirm_action))
                }
            },
        )
    }
}

@Composable
private fun ContextHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun CheckpointDividerCard(message: AgentMessage) {
    val record = message.compaction
    val failed = record?.error != null
    val skipped = record?.skipped == true
    val label = when {
        failed -> stringResource(R.string.context_row_failed)
        skipped -> stringResource(R.string.context_row_skipped)
        else -> stringResource(R.string.context_row_completed)
    }
    val showMeasuredUsage = record != null && !record.restored && !failed && !skipped
    val canExpand = !failed && !skipped && message.content.isNotBlank()
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    val stateLabel = if (canExpand) stringResource(if (expanded) R.string.context_row_expanded else R.string.context_row_collapsed) else null
    val body: @Composable () -> Unit = {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if (failed) Icons.Rounded.ErrorOutline else Icons.Rounded.Compress, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                if (canExpand) Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null, modifier = Modifier.size(18.dp))
            }
            record?.error?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            if (record != null && showMeasuredUsage) {
                ContextHint(stringResource(R.string.context_row_usage, number(record.before), number(record.after)))
            }
            AnimatedVisibility(visible = canExpand && expanded) {
                SelectionContainer {
                    Text(message.content, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
    val modifier = Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget)
    val color = when {
        failed -> MaterialTheme.colorScheme.errorContainer
        skipped -> MaterialTheme.colorScheme.surfaceContainer
        else -> MaterialTheme.colorScheme.tertiaryContainer
    }
    val contentColor = when {
        failed -> MaterialTheme.colorScheme.onErrorContainer
        skipped -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onTertiaryContainer
    }
    val shape = RoundedCornerShape(14.dp)
    if (canExpand) {
        Surface(onClick = { expanded = !expanded }, shape = shape, color = color, contentColor = contentColor,
            modifier = modifier.semantics { stateDescription = requireNotNull(stateLabel) }, content = body)
    } else {
        Surface(shape = shape, color = color, contentColor = contentColor, modifier = modifier, content = body)
    }
}
