package com.henry.dalapp.feature.chat

import com.henry.dalapp.designsystem.R as DesignR
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.CacheHits
import com.henry.dalapp.agent.ContextBudget
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.CompactionSync
import com.henry.dalapp.storage.HostDevice
import com.henry.dalapp.storage.compactionSync
import com.henry.dalapp.storage.selectedCompactionPreset
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import java.text.NumberFormat
import kotlinx.coroutines.flow.drop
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

/** The chat model this conversation answers with. [reasoning] is null when the model has no reasoning control. */
internal class ChatModelControl(
    val label: String?,
    val reasoning: ReasoningLevel?,
    val onChoose: (() -> Unit)?,
    val onReasoning: ((ReasoningLevel) -> Unit)?,
)

@Composable
internal fun modelLabel(name: String, provider: String): String =
    if (provider.isBlank()) name else stringResource(R.string.context_model_with_provider, name, provider)

/** One private chat: the model that answers, how full its context is, and the history actions. */
@Composable
internal fun ContextSheetContent(
    model: ChatModelControl,
    contextUsage: ContextUsage,
    inputLimit: Int,
    trigger: Int?,
    cache: CacheHits?,
    canCompact: Boolean,
    compactModel: String?,
    compactModelKey: Any?,
    compactionProblem: String?,
    isCompacting: Boolean,
    isGenerating: Boolean,
    onCompact: () -> Unit,
    onStop: (() -> Unit)?,
    compactionSettingsSummary: CompactionSettingsSummary,
    onCompactionSettings: () -> Unit,
    clear: ClearHistoryAction? = null,
    notice: String? = null,
) {
    val busy = isCompacting || isGenerating
    var confirm by remember(compactModel, compactModelKey, canCompact, busy) { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        ModelSection(model, enabled = !busy)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ContextReadout(
                usage = contextUsage, limit = inputLimit, trigger = trigger, cache = cache,
                status = when {
                    isCompacting -> stringResource(DesignR.string.status_compacting)
                    isGenerating -> stringResource(DesignR.string.status_replying_placeholder)
                    else -> null
                },
            ) {
                if (busy) {
                    if (onStop != null) TextButton(onClick = onStop) {
                        Text(stringResource(if (isCompacting) R.string.context_stop_compacting else DesignR.string.status_stop_replying))
                    }
                } else {
                    TextButton(onClick = { confirm = true }, enabled = canCompact && compactModel != null) {
                        Text(stringResource(R.string.context_compact))
                    }
                }
            }
            if (notice != null) Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!busy && compactionProblem != null) Text(compactionProblem, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column {
            CompactionSettingsLink(compactionSettingsSummary, onCompactionSettings, enabled = !busy)
            if (clear != null) ClearHistoryButton(clear, !busy)
        }
    }
    if (confirm && compactModel != null) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.context_confirm_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.context_confirm_model, compactModel))
                    Text(stringResource(R.string.context_confirm_history))
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.context_cancel)) } },
            confirmButton = {
                Button(enabled = canCompact && !busy, onClick = { confirm = false; onCompact() }) {
                    Text(stringResource(R.string.context_confirm_action))
                }
            },
        )
    }
}

@Composable
private fun ModelSection(model: ChatModelControl, enabled: Boolean) {
    Column {
        val choose = model.onChoose
        val switchLabel = stringResource(R.string.composer_switch_model)
        Row(
            Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget).clip(MaterialTheme.shapes.small)
                .then(if (choose != null) Modifier.clickable(enabled = enabled, onClickLabel = switchLabel, role = Role.Button, onClick = choose) else Modifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(model.label ?: stringResource(R.string.composer_choose_model), style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (choose != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        model.reasoning?.let { level ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.context_reasoning), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                ReasoningSlider(level, model.onReasoning, enabled, Modifier.weight(1f))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReasoningSlider(level: ReasoningLevel, onSetLevel: ((ReasoningLevel) -> Unit)?, enabled: Boolean, modifier: Modifier) {
    val levels = ReasoningLevel.entries
    val sliderState = remember(level) {
        SliderState(value = level.ordinal.toFloat(), steps = levels.size - 2, trackRange = 0f..levels.lastIndex.toFloat())
    }
    val preview = levels[sliderState.value.roundToInt().coerceIn(0, levels.lastIndex)]
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(sliderState) {
        snapshotFlow { sliderState.value.roundToInt() }.drop(1).collect {
            haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        }
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Slider(
            state = sliderState,
            onValueChange = { sliderState.value = it },
            onValueChangeFinished = {
                val selected = levels[sliderState.value.roundToInt().coerceIn(0, levels.lastIndex)]
                sliderState.value = selected.ordinal.toFloat()
                if (selected != level) onSetLevel?.invoke(selected)
            },
            enabled = enabled && onSetLevel != null,
            modifier = Modifier.weight(1f).semantics { stateDescription = preview.labelZh },
        )
        Text(preview.labelZh, style = MaterialTheme.typography.labelLarge, modifier = Modifier.widthIn(min = 32.dp))
    }
}

/** Header with percent and an optional action, the bar with the auto-compaction mark, then amount and cache hit rate. */
@Composable
internal fun ContextReadout(
    usage: ContextUsage,
    limit: Int,
    trigger: Int?,
    cache: CacheHits?,
    status: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    val ready = usage as? ContextUsage.Ready
    val known = ready != null && limit > 0
    val tokens = ready?.estimate ?: 0
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f)) {
                Text(stringResource(R.string.context_title), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.alignByBaseline())
                if (known) Text(stringResource(R.string.context_percent, (contextFraction(tokens, limit) * 100).roundToInt()),
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 10.dp).alignByBaseline())
            }
            action?.invoke()
        }
        if (known) ContextBar(tokens, limit, trigger)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val left = status ?: if (known) stringResource(R.string.context_amount, tokenAmount(tokens), tokenAmount(limit))
                else contextUsageLabel(usage, limit, processing = false)
            Text(left, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).then(if (status != null) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier))
            cache?.let {
                Text(stringResource(R.string.context_cache_hit, (it.fraction * 100).roundToInt()),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ContextBar(used: Int, limit: Int, trigger: Int?) {
    val fill = contextColor(used, limit, trigger)
    val track = contextTrackColor()
    val marker = MaterialTheme.colorScheme.onSurfaceVariant
    val fraction = contextFraction(used, limit)
    val mark = trigger?.takeIf { it in 1 until limit }?.let { it.toFloat() / limit }
    Canvas(Modifier.fillMaxWidth().height(16.dp).clearAndSetSemantics {}) {
        val bar = 8.dp.toPx()
        val top = (size.height - bar) / 2
        val radius = CornerRadius(bar / 2)
        drawRoundRect(track, Offset(0f, top), Size(size.width, bar), radius)
        if (fraction > 0f) drawRoundRect(fill, Offset(0f, top), Size(maxOf(bar, size.width * fraction), bar), radius)
        if (mark != null) {
            val x = size.width * mark
            drawLine(marker, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

/** Token counts read in 万 from ten thousand up, with at most one decimal. */
@Composable
private fun tokenAmount(value: Int): String {
    val locale = LocalConfiguration.current.locales[0]
    val tenThousands = remember(value, locale) {
        NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }.format(value / 10_000.0)
    }
    return if (value < 10_000) number(value) else stringResource(R.string.context_tokens_wan, tenThousands)
}

@Composable
private fun SheetLinkRow(title: String, onClick: () -> Unit, enabled: Boolean, value: String? = null) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget).clip(MaterialTheme.shapes.small)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        if (value != null) Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun List<ProviderProfile>.compactionChoices(): List<ProviderProfile> {
    val counts = asSequence().flatMap { it.models.asSequence() }.groupingBy { it.id }.eachCount()
    return mapNotNull { profile ->
        val models = profile.models.filter { it.modelId.isNotBlank() && counts[it.id] == 1 }
        if (models.isEmpty()) null else profile.copy(models = models)
    }
}

@Composable
private fun compactionModelLabel(id: String?, preset: ModelPreset?): String = when {
    id == null -> stringResource(R.string.context_follow_chat)
    preset == null -> stringResource(R.string.context_model_missing)
    else -> modelLabel(preset.name, preset.providerName)
}

data class CompactionSettingsSummary(val model: String, val threshold: String)

@Composable
private fun compactionThresholdLabel(threshold: Int): String = when (threshold) {
    ContextBudget.DEFAULT_THRESHOLD -> stringResource(R.string.context_auto_default)
    ContextBudget.OFF -> stringResource(R.string.context_auto_off)
    else -> stringResource(R.string.context_percent, threshold)
}

@Composable
fun compactionSettingsSummary(settings: AppSettings, profiles: List<ProviderProfile>): CompactionSettingsSummary {
    val id = settings.compactionPresetId
    val preset = remember(profiles, id) { settings.selectedCompactionPreset(profiles) }
    return CompactionSettingsSummary(compactionModelLabel(id, preset), compactionThresholdLabel(settings.autoCompactPercent))
}

@Composable
fun CompactionSettingsLink(
    summary: CompactionSettingsSummary, onClick: () -> Unit, enabled: Boolean = true, icon: ImageVector? = null,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 320.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.25f
        val inset = if (icon == null) 0.dp else 16.dp
        Row(
            Modifier.fillMaxWidth().heightIn(min = DalappSpacing.TouchTarget).clip(MaterialTheme.shapes.small)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = inset, vertical = DalappSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Small),
        ) {
            if (icon != null) Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            val title = stringResource(R.string.context_settings_title)
            if (stacked) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge)
                    CompactionSettingsValue(summary)
                }
            } else {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                CompactionSettingsValue(summary, Modifier.weight(1f), Arrangement.End)
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun CompactionSettingsValue(
    summary: CompactionSettingsSummary, modifier: Modifier = Modifier, arrangement: Arrangement.Horizontal = Arrangement.Start,
) {
    val style = MaterialTheme.typography.bodyMedium
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(modifier, horizontalArrangement = arrangement, verticalAlignment = Alignment.CenterVertically) {
        Text(summary.model, Modifier.weight(1f, fill = false), style = style, color = color,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(stringResource(R.string.context_settings_summary_threshold, summary.threshold), style = style, color = color)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompactionSettingsScreen(
    settings: AppSettings,
    profiles: List<ProviderProfile>,
    devices: Collection<HostDevice>,
    onManageDevices: () -> Unit,
    onChooseThreshold: (Int) -> Unit,
    onChooseModel: (String?) -> Unit,
    onManageModels: () -> Unit,
    onBack: () -> Unit,
) {
    var choosingModel by rememberSaveable { mutableStateOf(false) }
    val selected = settings.compactionPresetId
    val preset = remember(profiles, selected) { settings.selectedCompactionPreset(profiles) }
    SubPageScaffold(stringResource(R.string.context_settings_title), onBack) { padding ->
        Column(
            modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Section),
        ) {
            Text(stringResource(R.string.context_settings_scope), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            SheetLinkRow(stringResource(R.string.context_model_title), { choosingModel = true }, true,
                compactionModelLabel(selected, preset))
            Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                Text(stringResource(R.string.context_auto_title), style = MaterialTheme.typography.bodyLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                    (ContextBudget.thresholds + ContextBudget.OFF).forEach { threshold ->
                        FilterChip(selected = settings.autoCompactPercent == threshold, onClick = { onChooseThreshold(threshold) },
                            label = { Text(compactionThresholdLabel(threshold)) })
                    }
                }
            }
            val issues = remember(devices, profiles, selected, settings.autoCompactPercent) {
                devices.filter { it.paired }.mapNotNull { device ->
                    val issue = when (device.compactionSync(settings, profiles)) {
                        CompactionSync.READY -> return@mapNotNull null
                        CompactionSync.PENDING -> R.string.context_device_waiting
                        CompactionSync.UNAVAILABLE -> R.string.context_device_missing
                        CompactionSync.UPGRADE -> R.string.context_device_upgrade
                    }
                    device.name to issue
                }
            }
            if (issues.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                issues.forEach { (name, issue) ->
                    Text(stringResource(issue, name), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = onManageDevices) { Text(stringResource(R.string.context_manage_devices)) }
            }
        }
    }
    if (choosingModel) {
        val choices = remember(profiles) { profiles.compactionChoices() }
        ModalBottomSheet(onDismissRequest = { choosingModel = false }) {
            ModelPickerSheet(choices, preset,
                onSelectPreset = { onChooseModel(it.id); choosingModel = false },
                onManagePresets = { choosingModel = false; onManageModels() },
                onFollowChat = { onChooseModel(null); choosingModel = false },
                followsChatModel = selected == null,
                onBack = { choosingModel = false },
            )
        }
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
