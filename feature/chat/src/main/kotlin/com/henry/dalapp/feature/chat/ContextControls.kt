package com.henry.dalapp.feature.chat

import com.henry.dalapp.designsystem.R as DesignR
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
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
import com.henry.dalapp.agent.CacheHits
import com.henry.dalapp.agent.ConversationCache
import com.henry.dalapp.agent.ConversationUsage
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

/** Fill color shared by the composer ring and the sheet bar so both always read the same. */
@Composable
private fun contextColor(used: Int, limit: Int, trigger: Int?): Color = when {
    limit > 0 && used >= limit -> MaterialTheme.colorScheme.error
    trigger != null && used >= trigger -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.primary
}

/** A faint track keeps the unused share visibly distinct from the filled share in light and dark themes. */
@Composable
private fun contextTrackColor(): Color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.16f)

@Composable
private fun contextUsageLabel(usage: ContextUsage, limit: Int, processing: Boolean): String = when {
    processing -> stringResource(R.string.context_usage_processing)
    usage is ContextUsage.Ready && usage.estimate == 0 -> stringResource(R.string.context_measured_percent, 0)
    limit <= 0 || usage == ContextUsage.Unavailable -> stringResource(R.string.context_usage_unavailable)
    usage !is ContextUsage.Ready -> stringResource(R.string.context_usage_pending)
    usage.reported -> stringResource(
        R.string.context_measured_percent, (contextFraction(usage.estimate, limit) * 100).roundToInt(),
    )
    else -> stringResource(R.string.context_usage_percent, (contextFraction(usage.estimate, limit) * 100).roundToInt())
}

@Composable
internal fun ContextUsageButton(
    contextUsage: ContextUsage,
    limit: Int,
    trigger: Int?,
    processing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.size(DalappSpacing.TouchTarget),
    description: String? = null,
    showUnavailable: Boolean = false,
) {
    val label = description ?: contextUsageLabel(contextUsage, limit, processing)
    IconButton(onClick = onClick, modifier = modifier.semantics { contentDescription = label }) {
        val ring = Modifier.size(22.dp).clearAndSetSemantics {}
        if (processing || (contextUsage == ContextUsage.Pending && limit > 0)) {
            CircularProgressIndicator(ring, strokeWidth = 3.dp, trackColor = contextTrackColor())
        } else if (showUnavailable && (contextUsage !is ContextUsage.Ready || limit <= 0)) {
            Icon(Icons.AutoMirrored.Rounded.HelpOutline, null, ring, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            val ready = contextUsage as? ContextUsage.Ready
            val used = ready?.estimate ?: 0
            val fraction = contextFraction(used, limit)
            CircularProgressIndicator(progress = { fraction }, modifier = ring,
                color = contextColor(used, limit, trigger), strokeWidth = 3.dp,
                trackColor = contextTrackColor(), gapSize = 0.dp, strokeCap = StrokeCap.Round)
        }
    }
}

internal class ClearHistoryAction(
    val owner: String, val name: String, val tail: String, val epoch: String = "", val enabled: Boolean,
    val confirm: () -> Unit,
)

@Composable
internal fun ContextUsageSheet(
    contextUsage: ContextUsage,
    inputLimit: Int,
    trigger: Int?,
    activePreset: ModelPreset?,
    separatePreset: ModelPreset?,
    followsChatModel: Boolean,
    receipts: ConversationUsage,
    canCompact: Boolean,
    autoPercent: Int,
    onChooseThreshold: (Int) -> Unit,
    isCompacting: Boolean,
    isGenerating: Boolean,
    onChooseModel: () -> Unit,
    onCompact: () -> Unit,
    onStop: () -> Unit,
    clear: ClearHistoryAction? = null,
) {
    val model = if (followsChatModel) activePreset else separatePreset
    val modelLabel = model?.let {
        if (it.providerName.isBlank()) it.name else stringResource(R.string.context_model_with_provider, it.name, it.providerName)
    }
    ContextSheetContent(contextUsage, inputLimit, trigger, activePreset != null, modelLabel, receipts, canCompact,
        autoPercent, onChooseThreshold, isCompacting, isGenerating, onChooseModel,
        when {
            modelLabel == null -> stringResource(if (followsChatModel) R.string.context_no_chat_model else R.string.context_model_missing)
            followsChatModel -> stringResource(R.string.context_follow_chat)
            else -> modelLabel
        }, onCompact, onStop, clear)
}

@Composable
internal fun ContextSheetContent(
    contextUsage: ContextUsage, inputLimit: Int, trigger: Int?, hasModel: Boolean, modelLabel: String?,
    receipts: ConversationUsage, canCompact: Boolean, autoPercent: Int, onChooseThreshold: ((Int) -> Unit)?,
    isCompacting: Boolean, isGenerating: Boolean, onChooseModel: (() -> Unit)?, modelSetting: String,
    onCompact: () -> Unit, onStop: (() -> Unit)?, clear: ClearHistoryAction? = null, readOnlyPolicy: String? = null,
) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.context_title), style = MaterialTheme.typography.titleLarge)
            if (isCompacting || isGenerating) {
                if (onStop != null) FilledTonalButton(onClick = onStop) {
                    Text(stringResource(if (isCompacting) R.string.context_stop_compacting else DesignR.string.status_stop_replying))
                }
            } else {
                FilledTonalButton(onClick = { confirm = true }, enabled = canCompact && modelLabel != null) {
                    Icon(Icons.Rounded.Compress, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.context_compact_now))
                }
            }
        }
        if (hasModel && inputLimit > 0 && contextUsage is ContextUsage.Ready) {
            val tokens = contextUsage.estimate
            val used = contextFraction(tokens, inputLimit)
            val label = if (contextUsage.reported || tokens == 0) R.string.context_measured_usage else R.string.context_usage
            Text(stringResource(label, number(tokens), number(inputLimit), (used * 100).roundToInt()),
                style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(progress = { used }, modifier = Modifier.fillMaxWidth().height(6.dp),
                color = contextColor(tokens, inputLimit, trigger), trackColor = contextTrackColor(), gapSize = 0.dp,
                drawStopIndicator = {})
            ContextHint(stringResource(R.string.context_remaining, number((inputLimit - tokens).coerceAtLeast(0))))
        } else {
            ContextHint(contextUsageLabel(contextUsage, inputLimit, processing = false))
        }
        receipts.lastInput?.let { ContextHint(stringResource(R.string.context_last_input, number(it))) }
        receipts.cache?.let { CacheUsageRows(it) }
        if (isCompacting || isGenerating) {
            val label = stringResource(if (isCompacting) DesignR.string.status_compacting else DesignR.string.status_replying_placeholder)
            Text(label, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
        } else if (!canCompact && modelLabel != null) {
            ContextHint(stringResource(R.string.context_compact_unavailable))
        }
        if (readOnlyPolicy != null) ContextHint(readOnlyPolicy)
        if (onChooseModel != null) Surface(
            onClick = onChooseModel,
            enabled = !isCompacting && !isGenerating,
            modifier = Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.context_model_title), style = MaterialTheme.typography.titleSmall)
                    ContextHint(modelSetting)
                }
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, stringResource(R.string.context_choose_model))
            }
        }
        if (onChooseThreshold != null) Column {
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
        }
        if (clear != null) ClearHistoryButton(clear, !isCompacting && !isGenerating)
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
private fun ClearHistoryButton(action: ClearHistoryAction, idle: Boolean) {
    // A newly received message or a different selection always requires fresh confirmation.
    val enabled = idle && action.enabled && action.tail.isNotEmpty()
    var asking by remember(action.owner, action.name, action.epoch, action.tail, enabled) { mutableStateOf(false) }
    TextButton(onClick = { asking = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.context_clear), color = if (enabled) MaterialTheme.colorScheme.error else Color.Unspecified)
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(stringResource(R.string.context_clear_title, action.name)) },
        text = { Text(stringResource(R.string.context_clear_body), modifier = Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = { TextButton(onClick = { asking = false }) { Text(stringResource(R.string.context_cancel)) } },
        confirmButton = {
            TextButton(onClick = { asking = false; action.confirm() }, enabled = enabled) {
                Text(stringResource(R.string.context_clear_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@Composable
private fun CacheUsageRows(cache: ConversationCache) {
    val locale = LocalConfiguration.current.locales[0]
    val counts = remember(locale) { NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 } }
    val percent = remember(locale) { NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 } }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        cache.last?.let { CacheUsageRow(stringResource(R.string.context_cache_last), it, counts, percent) }
        CacheUsageRow(stringResource(R.string.context_cache_total), cache.total, counts, percent)
    }
}

@Composable
private fun CacheUsageRow(label: String, sample: CacheHits, counts: NumberFormat, percent: NumberFormat) {
    val amounts = stringResource(R.string.context_cache_counts, counts.compactTokens(sample.hits), counts.compactTokens(sample.input))
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        FlowRow(Modifier.weight(1f).padding(end = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(amounts, style = MaterialTheme.typography.bodyMedium)
        }
        Text(percent.format(sample.fraction), style = MaterialTheme.typography.labelLarge)
    }
}

private fun NumberFormat.compactTokens(tokens: Long): String = when {
    tokens < 1_000 -> format(tokens)
    tokens < 1_000_000 -> format(tokens / 1_000.0) + "k"
    tokens < 1_000_000_000 -> format(tokens / 1_000_000.0) + "M"
    else -> format(tokens / 1_000_000_000.0) + "B"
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
