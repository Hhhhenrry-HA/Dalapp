package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
    textHeightBudget: Dp,
    onTextChange: (String) -> Unit,
    attachments: List<MessageAttachment>,
    isImportingAttachment: Boolean,
    saving: Boolean,
    blocked: Boolean,
    media: ComposerMedia,
    onRemoveAttachment: (String) -> Unit,
    onOpenSpeech: () -> Unit,
    onOpenSkills: () -> Unit,
    hasModel: Boolean,
    context: ComposerContext?,
    isGenerating: Boolean,
    isCompacting: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    canStop: Boolean = true,
    uploadProgress: Pair<Long, Long>? = null,
    onCancelUpload: (() -> Unit)? = null,
) = key(media.owner) {
    val running = isGenerating || isCompacting
    val canSend = canSendComposer(!saving, blocked, isImportingAttachment || uploadProgress != null,
        hasModel, text, attachments.isNotEmpty())
    // The owner supplies the text. Only the selection/IME composition lives with this editor.
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    val value = if (field.text == text) field else TextFieldValue(text, TextRange(text.length))
    SideEffect { if (field.text != text) field = value }
    ComposerFrame(textHeightBudget, value, onValueChange = { next ->
        field = next
        if (next.text != text) onTextChange(next.text)
    }, readOnly = saving, attachments = {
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
    }, leading = { target ->
        ComposerMoreMenu(target, !saving && !isImportingAttachment, media.pickImages, media.pickFiles, media.takePhoto,
            onOpenSkills, media.voiceInput, onOpenSpeech)
    }, trailing = { target ->
        if (context != null) ContextUsageButton(context.usage, context.limit, context.trigger, isCompacting, context.onOpen,
            modifier = Modifier.size(target, DalappSpacing.TouchTarget))
        ComposerSendButton(running, if (running) canStop else canSend, if (running) onStop else onSend, isCompacting, target)
    })
}

/** Status rows share the remaining space above the editor. They never measure before the send row. */
@Composable
internal fun ChatDock(
    notices: @Composable ColumnScope.() -> Unit,
    editor: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Keep some transcript visible on a normal phone, then give priority to actionable notices.
        val transcript = (maxHeight - 160.dp).coerceIn(0.dp, 64.dp)
        val dock = maxHeight - transcript
        val composer = (dock - DalappSpacing.TouchTarget).coerceAtLeast(DalappSpacing.TouchTarget + 4.dp).coerceAtMost(dock)
        Column(Modifier.fillMaxWidth().heightIn(max = dock)) {
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 208.dp)
                .verticalScroll(rememberScrollState()), content = notices)
            Box(Modifier.fillMaxWidth().heightIn(max = composer)) { editor() }
        }
    }
}

/** Only normal mode has the ten-line cap. Neither mode consumes space reserved for the keyboard or approvals. */
internal fun editorLineLimit(available: Dp, line: Dp, expanded: Boolean): Int {
    val capacity = (available / line).toInt().coerceAtLeast(1)
    return if (expanded) capacity else capacity.coerceAtMost(10)
}

/** Widen in place instead of popping a second TextField: the input connection, composing text,
 * selection, scroll and the anchor of the group mention menu all stay with the same editor. */
@Composable
internal fun ComposerFrame(
    textHeightBudget: Dp,
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    readOnly: Boolean,
    attachments: @Composable () -> Unit = {},
    leadingCount: Int = 1,
    editorFocus: FocusRequester = remember { FocusRequester() },
    leading: @Composable (Dp) -> Unit,
    trailing: @Composable (Dp) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge
    val line = with(LocalDensity.current) { style.lineHeight.toDp() }
    val label = stringResource(R.string.composer_editor)
    var expanded by remember { mutableStateOf(false) }
    var longText by remember { mutableStateOf(false) }
    if (value.text.isEmpty()) LaunchedEffect(Unit) { expanded = false; longText = false }
    BackHandler(enabled = expanded) { expanded = false }
    // Measure the editor and its controls first. Only accessory rows (mentions, media, upload)
    // may scroll out of the way when the keyboard leaves little room.
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 128.dp)
            .verticalScroll(rememberScrollState())) { attachments() }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val touch = DalappSpacing.TouchTarget
            val toggle = (longText || expanded) && value.text.isNotEmpty()
            val compactRoom = (minOf(textHeightBudget, maxHeight) - 16.dp).coerceAtLeast(line)
            // Never make the layout mode depend on wrapping: widening a short editor can remove a
            // line, which would otherwise switch it back to the narrow mode on the very next frame.
            val stack = (expanded || maxWidth < touch * (leadingCount + 2) + 92.dp) && maxHeight >= touch * 2
            val expandInline = !stack && toggle && (compactRoom < line * 3 || line * 3 + 16.dp < touch * 2 || maxHeight < touch * 2)
            val startSlots = leadingCount + if (expandInline) 1 else 0
            val target = minOf(touch, maxWidth / (leadingCount + 3))
            val room = (compactRoom - if (stack) touch else 0.dp).coerceAtLeast(line)
            val lines = editorLineLimit(room, line, expanded)
            Surface(
                modifier = Modifier.fillMaxWidth().padding(start = if (stack) 0.dp else target * startSlots,
                    end = if (stack) 0.dp else target * 2, bottom = if (stack) touch else 0.dp),
                shape = RoundedCornerShape(20.dp),
                color = colors.surfaceContainer,
                border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = .55f)),
            ) {
                BasicTextField(
                    value = value, onValueChange = onValueChange, readOnly = readOnly,
                    textStyle = style.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                    maxLines = lines, minLines = if (expanded) lines else 1,
                    onTextLayout = { longText = it.lineCount >= 3 || it.didOverflowHeight },
                    modifier = Modifier.fillMaxWidth().heightIn(min = touch).focusRequester(editorFocus)
                        .semantics { contentDescription = label },
                    decorationBox = { field ->
                        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            contentAlignment = Alignment.CenterStart) {
                            if (value.text.isEmpty()) Text(stringResource(R.string.composer_placeholder),
                                color = colors.onSurfaceVariant, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            field()
                        }
                    },
                )
            }
            Row(Modifier.align(Alignment.BottomStart), verticalAlignment = Alignment.CenterVertically) {
                leading(target)
                if ((stack || expandInline) && toggle) ExpandButton(expanded, target) { expanded = !expanded }
            }
            if (!stack && !expandInline && toggle) {
                Box(Modifier.align(Alignment.TopStart)) { ExpandButton(false, target) { expanded = true } }
            }
            Row(Modifier.align(Alignment.BottomEnd), verticalAlignment = Alignment.CenterVertically) { trailing(target) }
        }
    }
}

@Composable
private fun ExpandButton(expanded: Boolean, width: Dp, toggle: () -> Unit) {
    IconButton(onClick = toggle, modifier = Modifier.size(width, DalappSpacing.TouchTarget)) {
        Icon(if (expanded) Icons.Rounded.CloseFullscreen else Icons.Rounded.OpenInFull,
            stringResource(if (expanded) R.string.composer_collapse else R.string.composer_expand),
            modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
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
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(target, DalappSpacing.TouchTarget)) {
        Surface(shape = CircleShape,
            color = when { !enabled -> colors.surfaceContainerHigh; running -> colors.error; else -> colors.primary },
            contentColor = when { !enabled -> colors.onSurfaceVariant; running -> colors.onError; else -> colors.onPrimary },
        ) {
            Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                Icon(if (running) Icons.Rounded.Stop else Icons.Rounded.ArrowUpward,
                    contentDescription = stringResource(when {
                        compacting -> R.string.context_stop_compacting
                        running -> R.string.context_stop_generating
                        else -> R.string.composer_send
                    }), modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
internal fun ComposerMoreMenu(
    target: Dp,
    enabled: Boolean,
    onPickImages: () -> Unit,
    onPickFiles: () -> Unit,
    onTakePhoto: (() -> Unit)? = null,
    onOpenSkills: (() -> Unit)? = null,
    onVoiceInput: (() -> Unit)? = null,
    onOpenSpeech: (() -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.size(target, DalappSpacing.TouchTarget)) {
            Icon(Icons.Rounded.Add, stringResource(R.string.composer_more), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, shape = RoundedCornerShape(20.dp)) {
            @Composable fun choice(label: Int, icon: ImageVector, action: (() -> Unit)?, available: Boolean = enabled) {
                if (action != null) DropdownMenuItem(text = { Text(stringResource(label)) },
                    leadingIcon = { Icon(icon, null) }, enabled = available, onClick = { expanded = false; action() })
            }
            choice(R.string.composer_pick_images, Icons.Rounded.Image, onPickImages)
            choice(R.string.composer_take_photo, Icons.Rounded.PhotoCamera, onTakePhoto)
            choice(R.string.composer_pick_files, Icons.Rounded.AttachFile, onPickFiles)
            choice(R.string.composer_voice_input, Icons.Rounded.Mic, onVoiceInput)
            choice(R.string.composer_skills, Icons.Rounded.AutoAwesome, onOpenSkills, true)
            choice(R.string.composer_voice_settings, Icons.Rounded.Tune, onOpenSpeech, true)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerReasoningSlider(level: ReasoningLevel, onSetLevel: (ReasoningLevel) -> Unit) {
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
