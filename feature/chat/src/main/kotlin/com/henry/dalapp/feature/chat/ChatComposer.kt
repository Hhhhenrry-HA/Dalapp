package com.henry.dalapp.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.ui.components.ComposerAttachmentStrip
import com.henry.dalapp.ui.components.DalappSpacing
import kotlinx.coroutines.flow.drop
import kotlin.math.roundToInt

@Composable
internal fun ChatComposer(
    text: String,
    compact: Boolean,
    maxEditorLines: Int,
    onTextChange: (String) -> Unit,
    attachments: List<MessageAttachment>,
    isImportingAttachment: Boolean,
    saving: Boolean,
    blocked: Boolean,
    onPickImages: () -> Unit,
    onPickFiles: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onVoiceInput: () -> Unit,
    hasVoiceConfiguration: Boolean,
    onOpenSpeech: () -> Unit,
    onOpenSkills: () -> Unit,
    activePreset: ModelPreset?,
    reasoningLevel: ReasoningLevel,
    approvalMode: ApprovalMode,
    contextUsage: ContextUsage,
    contextLimit: Int,
    contextTrigger: Int?,
    isGenerating: Boolean,
    isCompacting: Boolean,
    onOpenModelPicker: () -> Unit,
    onSetReasoning: (ReasoningLevel) -> Unit,
    onToggleApproval: () -> Unit,
    onOpenContext: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val running = isGenerating || isCompacting
    val canSend = !blocked && !saving && !isImportingAttachment && activePreset != null &&
        (text.isNotBlank() || attachments.isNotEmpty())
    val colors = MaterialTheme.colorScheme
    val editorLabel = stringResource(R.string.composer_editor)

    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = if (compact) 0.dp else 6.dp),
        shape = RoundedCornerShape(26.dp),
        color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.65f)),
    ) {
        Column(Modifier.padding(horizontal = 6.dp, vertical = if (compact) 4.dp else 6.dp)) {
            if (attachments.isNotEmpty() || isImportingAttachment) {
                Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (isImportingAttachment) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    ComposerAttachmentStrip(attachments, onRemoveAttachment)
                }
            }
            BasicTextField(
                value = text,
                onValueChange = onTextChange,
                readOnly = saving,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                maxLines = maxEditorLines,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = editorLabel },
                decorationBox = { innerTextField ->
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = if (compact) 36.dp else 48.dp)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (text.isEmpty()) {
                            Text(
                                stringResource(R.string.composer_placeholder),
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                },
            )
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val target = minOf(DalappSpacing.TouchTarget, maxWidth / 5)
                val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f).coerceAtMost(2f)
                val modelLabelWidth = 80.dp * fontScale
                val showVoice = hasVoiceConfiguration && !running && maxWidth >= target * 5 + 104.dp * fontScale
                val modelWidth = maxWidth - target * (if (showVoice) 5 else 4)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f, fill = false)) {
                            ComposerModelControl(
                                preset = activePreset,
                                reasoningLevel = reasoningLevel,
                                showLabel = modelWidth >= modelLabelWidth,
                                target = target,
                                onOpenModelPicker = onOpenModelPicker,
                                onSetReasoning = onSetReasoning,
                            )
                        }
                        ComposerPermission(approvalMode, target, onToggleApproval)
                    }
                    ContextUsageButton(contextUsage, contextLimit, contextTrigger, isCompacting, onOpenContext,
                        modifier = Modifier.size(target, DalappSpacing.TouchTarget))
                    ComposerMoreMenu(
                        target = target,
                        enabled = !saving,
                        showVoice = !showVoice,
                        onPickImages = onPickImages,
                        onPickFiles = onPickFiles,
                        onOpenSkills = onOpenSkills,
                        onVoiceInput = onVoiceInput,
                        onOpenSpeech = onOpenSpeech,
                    )
                    if (showVoice) {
                        IconButton(onClick = onVoiceInput, enabled = !saving,
                            modifier = Modifier.size(target, DalappSpacing.TouchTarget)) {
                            Icon(Icons.Rounded.Mic, stringResource(R.string.composer_voice_input), tint = colors.onSurfaceVariant)
                        }
                    }
                    Surface(
                        onClick = if (running) onStop else onSend,
                        enabled = running || canSend,
                        shape = CircleShape,
                        color = when {
                            running -> colors.error
                            canSend -> colors.primary
                            else -> colors.surfaceContainerHigh
                        },
                        contentColor = when {
                            running -> colors.onError
                            canSend -> colors.onPrimary
                            else -> colors.onSurfaceVariant
                        },
                        modifier = Modifier.size(target, DalappSpacing.TouchTarget),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                if (running) Icons.Rounded.Stop else Icons.Rounded.ArrowUpward,
                                contentDescription = when {
                                    isCompacting -> stringResource(R.string.context_stop_compacting)
                                    isGenerating -> stringResource(R.string.context_stop_generating)
                                    else -> stringResource(R.string.composer_send)
                                },
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerModelControl(
    preset: ModelPreset?,
    reasoningLevel: ReasoningLevel,
    showLabel: Boolean,
    target: Dp,
    onOpenModelPicker: () -> Unit,
    onSetReasoning: (ReasoningLevel) -> Unit,
) {
    var expanded by remember(preset?.id) { mutableStateOf(false) }
    val chooseModel = stringResource(R.string.composer_choose_model)
    val reasoning = stringResource(R.string.composer_reasoning_level, reasoningLevel.labelZh)
    val supportsReasoning = preset?.supportsReasoning == true
    val modelLabel = preset?.name ?: chooseModel
    val description = if (supportsReasoning) stringResource(R.string.composer_model_and_reasoning, modelLabel, reasoning)
        else modelLabel
    Box {
        Surface(
            onClick = { if (supportsReasoning) expanded = true else onOpenModelPicker() },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.heightIn(min = DalappSpacing.TouchTarget)
                .widthIn(min = target, max = if (showLabel) 240.dp else target)
                .semantics { contentDescription = description },
        ) {
            Row(
                Modifier.padding(horizontal = if (showLabel) 10.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                if (showLabel) {
                    Text(modelLabel, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.width(4.dp))
                    Icon(if (supportsReasoning) Icons.Rounded.AutoAwesome else Icons.Rounded.ExpandMore,
                        contentDescription = null, Modifier.size(16.dp))
                } else {
                    Icon(if (supportsReasoning) Icons.Rounded.AutoAwesome else Icons.Rounded.Psychology,
                        contentDescription = null, Modifier.size(20.dp))
                }
            }
        }
        if (supportsReasoning) {
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, shape = RoundedCornerShape(20.dp)) {
                ComposerReasoningSlider(reasoningLevel, onSetReasoning)
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(stringResource(R.string.composer_switch_model))
                            Text(modelLabel, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    leadingIcon = { Icon(Icons.Rounded.Psychology, contentDescription = null) },
                    onClick = { expanded = false; onOpenModelPicker() },
                )
            }
        }
    }
}

@Composable
private fun ComposerPermission(mode: ApprovalMode, target: Dp, onClick: () -> Unit) {
    val automatic = mode == ApprovalMode.AUTO
    val label = stringResource(R.string.composer_permission)
    val colors = MaterialTheme.colorScheme
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(target, DalappSpacing.TouchTarget).semantics { stateDescription = mode.labelZh },
    ) {
        Surface(
            shape = CircleShape,
            color = if (automatic) colors.tertiaryContainer else colors.surfaceContainerHigh,
            contentColor = if (automatic) colors.onTertiaryContainer else colors.onSurfaceVariant,
        ) {
            Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                Icon(if (automatic) Icons.Rounded.Bolt else Icons.Rounded.Shield, label, Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun ComposerMoreMenu(
    target: Dp,
    enabled: Boolean,
    showVoice: Boolean,
    onPickImages: () -> Unit,
    onPickFiles: () -> Unit,
    onOpenSkills: () -> Unit,
    onVoiceInput: () -> Unit,
    onOpenSpeech: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.size(target, DalappSpacing.TouchTarget)) {
            Icon(Icons.Rounded.Add, stringResource(R.string.composer_more), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, shape = RoundedCornerShape(20.dp)) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.composer_pick_images)) },
                leadingIcon = { Icon(Icons.Rounded.Image, contentDescription = null) },
                enabled = enabled,
                onClick = { expanded = false; onPickImages() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.composer_pick_files)) },
                leadingIcon = { Icon(Icons.Rounded.AttachFile, contentDescription = null) },
                enabled = enabled,
                onClick = { expanded = false; onPickFiles() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.composer_skills)) },
                leadingIcon = { Icon(Icons.Rounded.AutoAwesome, contentDescription = null) },
                onClick = { expanded = false; onOpenSkills() },
            )
            if (showVoice) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.composer_voice_input)) },
                    leadingIcon = { Icon(Icons.Rounded.Mic, contentDescription = null) },
                    enabled = enabled,
                    onClick = { expanded = false; onVoiceInput() },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.composer_voice_settings)) },
                leadingIcon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                onClick = { expanded = false; onOpenSpeech() },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ComposerReasoningSlider(level: ReasoningLevel, onSetLevel: (ReasoningLevel) -> Unit) {
    val levels = ReasoningLevel.entries
    val sliderState = remember(level) {
        SliderState(
            value = level.ordinal.toFloat(),
            steps = levels.size - 2,
            trackRange = 0f..levels.lastIndex.toFloat(),
        )
    }
    val preview = levels[sliderState.value.roundToInt().coerceIn(0, levels.lastIndex)]
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(sliderState) {
        snapshotFlow { sliderState.value.roundToInt() }.drop(1).collect {
            haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        }
    }
    Column(Modifier.width(272.dp).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.composer_reasoning_level, preview.labelZh), style = MaterialTheme.typography.titleSmall)
        Slider(
            state = sliderState,
            onValueChange = { sliderState.value = it },
            onValueChangeFinished = {
                val selected = levels[sliderState.value.roundToInt().coerceIn(0, levels.lastIndex)]
                sliderState.value = selected.ordinal.toFloat()
                if (selected != level) onSetLevel(selected)
            },
        )
        Text(stringResource(R.string.composer_reasoning_range, levels.first().labelZh, levels.last().labelZh),
            style = MaterialTheme.typography.labelSmall)
    }
}
