package com.henry.dalapp.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.ui.components.ComposerAttachmentStrip
import com.henry.dalapp.ui.components.DalappSpacing
import kotlinx.coroutines.flow.drop
import kotlin.math.roundToInt

internal data class ComposerContext(
    val usage: ContextUsage,
    val limit: Int,
    val trigger: Int?,
    val onOpen: () -> Unit,
)

internal data class ComposerModel(
    val name: String,
    val provider: ProviderType?,
    val supportsReasoning: Boolean,
    val reasoning: ReasoningLevel,
)

internal fun canSendComposer(
    editable: Boolean, blocked: Boolean, importing: Boolean, hasModel: Boolean, text: String, hasAttachments: Boolean,
): Boolean = editable && !blocked && !importing && hasModel && (text.isNotBlank() || hasAttachments)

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
    media: ComposerMedia,
    onRemoveAttachment: (String) -> Unit,
    onOpenSpeech: () -> Unit,
    onOpenSkills: () -> Unit,
    model: ComposerModel?,
    approvalMode: ApprovalMode,
    context: ComposerContext?,
    isGenerating: Boolean,
    isCompacting: Boolean,
    onOpenModelPicker: () -> Unit,
    onSetReasoning: ((ReasoningLevel) -> Unit)?,
    onOpenApproval: () -> Unit,
    onToggleApproval: () -> Unit,
    automaticApprovalDescription: Int = R.string.composer_permission_confirm_text,
    automaticApprovalWarning: (@Composable () -> Unit)? = null,
    onSend: () -> Unit,
    onStop: () -> Unit,
    canStop: Boolean = true,
    canChangeApproval: Boolean = true,
    uploadProgress: Pair<Long, Long>? = null,
    onCancelUpload: (() -> Unit)? = null,
) = key(media.owner) {
    val running = isGenerating || isCompacting
    val canSend = canSendComposer(!saving, blocked, isImportingAttachment || uploadProgress != null,
        model != null, text, attachments.isNotEmpty())
    val colors = MaterialTheme.colorScheme
    var confirmAutomatic by remember(media.owner, approvalMode) { mutableStateOf(false) }
    if (confirmAutomatic && approvalMode == ApprovalMode.ASK) {
        AlertDialog(
            onDismissRequest = { confirmAutomatic = false },
            title = { Text(stringResource(R.string.composer_permission_confirm_title, ApprovalMode.AUTO.labelZh)) },
            text = {
                Column {
                    Text(stringResource(automaticApprovalDescription))
                    automaticApprovalWarning?.invoke()
                }
            },
            confirmButton = {
                TextButton(enabled = canChangeApproval, onClick = { confirmAutomatic = false; onToggleApproval() }) {
                    Text(stringResource(R.string.composer_permission_confirm))
                }
            },
            dismissButton = { TextButton(onClick = { confirmAutomatic = false }) { Text(stringResource(R.string.context_cancel)) } },
        )
    }
    ComposerFrame(text, compact, maxEditorLines, onTextChange, saving, attachments = {
        if (attachments.isNotEmpty() || isImportingAttachment) {
            Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (isImportingAttachment && uploadProgress == null) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                ComposerAttachmentStrip(attachments) { if (!saving) onRemoveAttachment(it) }
            }
        }
        if (uploadProgress != null) {
            val (sent, total) = uploadProgress
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.composer_uploading), style = MaterialTheme.typography.labelSmall)
                    if (total > 0) LinearProgressIndicator(
                        progress = { (sent.toDouble() / total).coerceIn(0.0, 1.0).toFloat() },
                        modifier = Modifier.fillMaxWidth(),
                    ) else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (onCancelUpload != null) TextButton(onClick = onCancelUpload) {
                    Text(stringResource(R.string.composer_upload_cancel))
                }
            }
        }
    }) { target, availableWidth ->
        val controlCount = if (context == null) 5 else 6
        val showVoice = media.hasVoiceConfiguration && !running && availableWidth >= target * controlCount
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                ComposerMoreMenu(
                    target = target,
                    enabled = !saving,
                    showVoice = !showVoice,
                    onPickImages = media.pickImages,
                    onPickFiles = media.pickFiles,
                    onTakePhoto = media.takePhoto,
                    onOpenSkills = onOpenSkills,
                    onVoiceInput = media.voiceInput,
                    onOpenSpeech = onOpenSpeech,
                )
                ComposerPermission(approvalMode, target, enabled = canChangeApproval, onClick = {
                    onOpenApproval()
                    if (approvalMode == ApprovalMode.ASK) confirmAutomatic = true else onToggleApproval()
                })
            }
            if (context != null) ContextUsageButton(context.usage, context.limit, context.trigger, isCompacting, context.onOpen,
                modifier = Modifier.size(target, DalappSpacing.TouchTarget))
            if (showVoice) {
                IconButton(onClick = media.voiceInput, enabled = !saving,
                    modifier = Modifier.size(target, DalappSpacing.TouchTarget)) {
                    Icon(Icons.Rounded.Mic, stringResource(R.string.composer_voice_input), tint = colors.onSurfaceVariant)
                }
            }
            ComposerModelControl(
                modelName = model?.name, provider = model?.provider,
                supportsReasoning = model?.supportsReasoning == true && onSetReasoning != null,
                reasoningLevel = model?.reasoning ?: ReasoningLevel.AUTO,
                target = target,
                onOpenModelPicker = onOpenModelPicker,
                onSetReasoning = onSetReasoning,
            )
            ComposerSendButton(
                running = running,
                enabled = if (running) canStop else canSend,
                onClick = if (running) onStop else onSend,
                compacting = isCompacting,
                target = target,
            )
        }
    }
}

@Composable
internal fun ComposerFrame(
    text: String,
    compact: Boolean,
    maxEditorLines: Int,
    onTextChange: (String) -> Unit,
    saving: Boolean,
    attachments: @Composable () -> Unit = {},
    controls: @Composable (Dp, Dp) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val editorLabel = stringResource(R.string.composer_editor)

    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = if (compact) 0.dp else 6.dp),
        shape = RoundedCornerShape(26.dp),
        color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.65f)),
    ) {
        Column(Modifier.padding(horizontal = 6.dp, vertical = if (compact) 4.dp else 6.dp)) {
            attachments()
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
                controls(target, maxWidth)
            }
        }
    }
}

// The tappable area is independent of the painted circle, including when switching to Stop.
@Composable
private fun ComposerCircleButton(
    target: Dp,
    onClick: () -> Unit,
    color: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: @Composable (Modifier) -> Unit,
) {
    IconButton(onClick = onClick, enabled = enabled, modifier = modifier.size(target, DalappSpacing.TouchTarget)) {
        Surface(shape = CircleShape, color = color, contentColor = contentColor) {
            Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) { icon(Modifier.size(20.dp)) }
        }
    }
}

@Composable
internal fun ComposerSendButton(
    running: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    compacting: Boolean = false,
    target: Dp = DalappSpacing.TouchTarget,
) {
    val colors = MaterialTheme.colorScheme
    ComposerCircleButton(
        target = target,
        onClick = onClick,
        enabled = enabled,
        color = when {
            !enabled -> colors.surfaceContainerHigh
            running -> colors.error
            else -> colors.primary
        },
        contentColor = when {
            !enabled -> colors.onSurfaceVariant
            running -> colors.onError
            else -> colors.onPrimary
        },
    ) { size ->
        Icon(
            if (running) Icons.Rounded.Stop else Icons.Rounded.ArrowUpward,
            contentDescription = stringResource(when {
                compacting -> R.string.context_stop_compacting
                running -> R.string.context_stop_generating
                else -> R.string.composer_send
            }),
            modifier = size,
        )
    }
}

@Composable
internal fun ComposerModelControl(
    modelName: String?,
    provider: ProviderType?,
    supportsReasoning: Boolean = false,
    reasoningLevel: ReasoningLevel,
    target: Dp,
    onOpenModelPicker: () -> Unit,
    onSetReasoning: ((ReasoningLevel) -> Unit)? = null,
) {
    var expanded by remember(modelName, provider) { mutableStateOf(false) }
    val chooseModel = stringResource(R.string.composer_choose_model)
    val reasoning = stringResource(R.string.composer_reasoning_level, reasoningLevel.labelZh)
    val modelLabel = modelName ?: chooseModel
    val description = if (supportsReasoning) stringResource(R.string.composer_model_and_reasoning, modelLabel, reasoning)
        else modelLabel
    Box {
        // The full model name lives in the menu and the accessibility label; the bar shows only its protocol.
        ComposerCircleButton(
            target = target,
            onClick = { if (supportsReasoning) expanded = true else onOpenModelPicker() },
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { contentDescription = description },
        ) { size -> ProtocolIcon(provider, size) }
        if (supportsReasoning && onSetReasoning != null) {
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

/** Brand marks keep their own colours; the monochrome OpenAI mark follows the theme. */
@Composable
private fun ProtocolIcon(provider: ProviderType?, modifier: Modifier) {
    when (provider) {
        null -> Icon(Icons.Rounded.Psychology, null, modifier, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        ProviderType.OPENAI_COMPATIBLE, ProviderType.OPENAI_RESPONSES ->
            Icon(painterResource(R.drawable.ic_protocol_openai), null, modifier, tint = MaterialTheme.colorScheme.onSurface)
        ProviderType.ANTHROPIC -> Image(painterResource(R.drawable.ic_protocol_claude), null, modifier)
        ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX -> Image(painterResource(R.drawable.ic_protocol_gemini), null, modifier)
    }
}

@Composable
internal fun ComposerPermission(mode: ApprovalMode, target: Dp, onClick: () -> Unit, enabled: Boolean = true) {
    val automatic = mode == ApprovalMode.AUTO
    val label = stringResource(R.string.composer_permission)
    val colors = MaterialTheme.colorScheme
    ComposerCircleButton(
        target = target,
        onClick = onClick,
        enabled = enabled,
        color = if (automatic) colors.tertiaryContainer else colors.surfaceContainerHigh,
        contentColor = if (automatic) colors.onTertiaryContainer else colors.onSurfaceVariant,
        modifier = Modifier.semantics { stateDescription = mode.labelZh },
    ) { size -> Icon(if (automatic) Icons.Rounded.Bolt else Icons.Rounded.Shield, label, size) }
}

@Composable
private fun ComposerMoreMenu(
    target: Dp,
    enabled: Boolean,
    showVoice: Boolean,
    onPickImages: () -> Unit,
    onPickFiles: () -> Unit,
    onTakePhoto: () -> Unit,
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
                text = { Text(stringResource(R.string.composer_take_photo)) },
                leadingIcon = { Icon(Icons.Rounded.PhotoCamera, contentDescription = null) },
                enabled = enabled,
                onClick = { expanded = false; onTakePhoto() },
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
