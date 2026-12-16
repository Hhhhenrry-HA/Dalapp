package com.henry.dalapp.feature.chat

import com.henry.dalapp.ui.chat.ChatNotice
import com.henry.dalapp.ui.chat.GeneratingIndicator
import com.henry.dalapp.ui.chat.MessageActionPill
import com.henry.dalapp.ui.chat.ThoughtCard
import com.henry.dalapp.ui.chat.ToolApprovalCard
import com.henry.dalapp.ui.chat.ToolCallChip
import com.henry.dalapp.ui.chat.ToolChipStatus
import com.henry.dalapp.ui.chat.UserMessageBubble

import com.henry.dalapp.ui.components.ModelCapabilityBadgesRow
import com.henry.dalapp.ui.components.MessageAttachmentsView
import com.henry.dalapp.ui.components.ComposerAttachmentStrip
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.drop
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Timelapse
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DEFAULT_MODEL_CONTEXT_LENGTH
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.ui.markdown.MarkdownText
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.VolumeUp
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.media.GallerySaver
import kotlinx.coroutines.launch
import java.util.Calendar
import kotlin.math.roundToInt

private val ChatContentMaxWidth = 760.dp
private val ChatPageGutter = 16.dp
private val ChatTouchTarget = 48.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: ChatUiState,
    onOpenDrawer: () -> Unit,
    onNewChat: () -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onSelectPreset: (ModelPreset) -> Unit,
    onSetReasoningLevel: (ReasoningLevel) -> Unit,
    onToggleApprovalMode: () -> Unit,
    onResolveApproval: (Boolean) -> Unit,
    onCompactContext: () -> Unit,
    onEditMessage: (String, String) -> Unit,
    onRegenerateMessage: (String) -> Unit,
    onTranslateMessage: (AgentMessage) -> Unit,
    onDeleteMessage: (String) -> Unit,
    onDismissError: () -> Unit,
    onConsumeDraftInsertion: () -> String?,
    onOpenWorkspace: () -> Unit,
    onOpenPresets: () -> Unit,
    onAddAttachment: (Uri) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onToggleSpeak: (AgentMessage) -> Unit,
    onConsumeJumpTarget: () -> Unit,
    onShowMessage: (String) -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
) {
    var inputText by rememberSaveable { mutableStateOf("") }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Do not restore editor focus on return from tools, pickers or dialogs.
    val leaveEditing: () -> Unit = {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    var expandedActionMessageId by remember { mutableStateOf<String?>(null) }
    var showModelPicker by remember { mutableStateOf(false) }
    var showContextSheet by remember { mutableStateOf(false) }
    var editingMessage by remember { mutableStateOf<AgentMessage?>(null) }
    var editDraft by remember { mutableStateOf("") }
    var highlightedMessageId by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = expandedActionMessageId != null && !showModelPicker && !showContextSheet && editingMessage == null) {
        expandedActionMessageId = null
    }

    val pickAttachments = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach(onAddAttachment)
    }
    val voiceInput = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (result.resultCode == Activity.RESULT_OK && !spoken.isNullOrBlank()) {
            inputText = if (inputText.isBlank()) spoken else "$inputText $spoken"
        }
    }
    val startVoiceInput = {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说话")
        }
        try {
            voiceInput.launch(intent)
        } catch (e: ActivityNotFoundException) {
            onShowMessage("这台设备没有可用的语音识别服务")
        }
    }

    var pendingGallerySave by remember { mutableStateOf<MessageAttachment?>(null) }
    val galleryPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val target = pendingGallerySave
        pendingGallerySave = null
        if (target == null) return@rememberLauncherForActivityResult
        if (granted) onSaveImage(target) else onShowMessage("未获得存储权限，无法保存到相册")
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val saveImage: (MessageAttachment) -> Unit = { att ->
        val permission = GallerySaver.legacyPermission
        if (permission == null ||
            androidx.core.content.ContextCompat.checkSelfPermission(context, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            onSaveImage(att)
        } else {
            leaveEditing()
            pendingGallerySave = att
            galleryPermission.launch(permission)
        }
    }

    LaunchedEffect(state.draftInsertion) {
        if (!state.draftInsertion.isNullOrBlank()) {
            val snippet = onConsumeDraftInsertion()
            if (!snippet.isNullOrBlank()) {
                inputText = if (inputText.isBlank()) snippet else "$inputText\n$snippet"
            }
        }
    }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val displayMessages = remember(state.messages, state.streamingMessage) {
        if (state.streamingMessage != null) state.messages + state.streamingMessage else state.messages
    }

    LaunchedEffect(displayMessages.size, state.streamingMessage?.content?.length) {
        if (state.settings.autoScroll && displayMessages.isNotEmpty() && state.media.jumpToMessageId == null) {
            listState.animateScrollToItem(displayMessages.lastIndex)
        }
    }

    // 全文搜索跳转：等目标对话的消息加载出来后定位并短暂高亮
    LaunchedEffect(state.media.jumpToMessageId, displayMessages) {
        val target = state.media.jumpToMessageId ?: return@LaunchedEffect
        val idx = displayMessages.indexOfFirst { it.id == target }
        if (idx < 0) return@LaunchedEffect
        listState.scrollToItem(idx)
        onConsumeJumpTarget()
        highlightedMessageId = target
        kotlinx.coroutines.delay(1800)
        if (highlightedMessageId == target) highlightedMessageId = null
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.TopCenter,
        ) {
            val compactHeight = maxHeight < 440.dp
            val showHeader = maxHeight >= 200.dp
            val maxEditorLines = when {
                maxHeight < 260.dp -> 1
                compactHeight -> 2
                else -> 6
            }
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .padding(horizontal = ChatPageGutter)
                    .widthIn(max = ChatContentMaxWidth)
                    .fillMaxWidth(),
            ) {
                if (showHeader) {
                    FloatingTopBar(
                        title = state.currentConversation?.title ?: state.settings.assistantName,
                        workspaceLabel = state.workspaceStatus.name,
                        compact = compactHeight,
                        onOpenDrawer = { leaveEditing(); onOpenDrawer() },
                        onWorkspaceClick = { leaveEditing(); onOpenWorkspace() },
                        onNewChat = { leaveEditing(); onNewChat() },
                        onOpenMessageJumps = leaveEditing,
                        messageJumps = if (displayMessages.size >= 8) {
                            listOf(
                                "对话开头" to { scope.launch { listState.animateScrollToItem(0) }; Unit },
                                "上一条提问" to {
                                    val current = listState.firstVisibleItemIndex
                                    val target = (current - 1 downTo 0).firstOrNull { displayMessages[it].role == MessageRole.USER } ?: 0
                                    scope.launch { listState.animateScrollToItem(target) }
                                    Unit
                                },
                                "下一条提问" to {
                                    val current = listState.firstVisibleItemIndex
                                    val target = ((current + 1) until displayMessages.size).firstOrNull { displayMessages[it].role == MessageRole.USER }
                                        ?: displayMessages.lastIndex
                                    scope.launch { listState.animateScrollToItem(target) }
                                    Unit
                                },
                                "对话底部" to { scope.launch { listState.animateScrollToItem(displayMessages.lastIndex) }; Unit },
                            )
                        } else emptyList(),
                    )
                }

                // 正文区分配剩余高度，错误提示不会把输入坞挤出视窗。
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    AnimatedVisibility(visible = state.errorBanner != null) {
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 12.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = state.errorBanner.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f).heightIn(max = 64.dp).verticalScroll(rememberScrollState()),
                                )
                                IconButton(onClick = onDismissError, modifier = Modifier.size(ChatTouchTarget)) {
                                    Icon(Icons.Rounded.Close, contentDescription = "关闭", modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (displayMessages.isEmpty()) {
                            EmptyGreetingCanvas(
                                assistantName = state.settings.assistantName,
                                compact = compactHeight,
                                hasPreset = state.activePreset != null,
                                onOpenPresets = { leaveEditing(); onOpenPresets() },
                                onQuickPrompt = { prompt ->
                                    leaveEditing()
                                    if (state.activePreset != null) onSend(prompt) else inputText = prompt
                                },
                            )
                        } else {
                            val toolReceiptMap = remember(displayMessages) {
                                displayMessages.filter { it.role == MessageRole.TOOL && it.toolCallId != null }
                                    .associateBy { it.toolCallId!! }
                            }
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                itemsIndexed(displayMessages, key = { idx, m -> "${m.id}_$idx" }) { _, msg ->
                                  val highlightColor by animateColorAsState(
                                      if (highlightedMessageId == msg.id) MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f) else Color.Transparent,
                                      label = "jumpHighlight",
                                  )
                                  Box(
                                      modifier = Modifier
                                          .clip(RoundedCornerShape(16.dp))
                                          .background(highlightColor),
                                  ) {
                                    when (msg.role) {
                                        MessageRole.USER -> UserBubble(
                                            message = msg,
                                            actionsExpanded = expandedActionMessageId == msg.id,
                                            isTranslating = state.translatingMessageId == msg.id,
                                            onToggleActions = {
                                                leaveEditing()
                                                expandedActionMessageId = if (expandedActionMessageId == msg.id) null else msg.id
                                            },
                                            onEdit = {
                                                leaveEditing()
                                                expandedActionMessageId = null
                                                editingMessage = msg
                                                editDraft = msg.content
                                            },
                                            onTranslate = {
                                                expandedActionMessageId = null
                                                onTranslateMessage(msg)
                                            },
                                            onDelete = {
                                                expandedActionMessageId = null
                                                onDeleteMessage(msg.id)
                                            },
                                        )

                                        MessageRole.ASSISTANT -> AssistantBlock(
                                            message = msg,
                                            toolReceiptMap = toolReceiptMap,
                                            runningToolCall = state.runningToolCall,
                                            actionsExpanded = expandedActionMessageId == msg.id && !msg.isStreaming,
                                            isTranslating = state.translatingMessageId == msg.id,
                                            isSpeaking = state.media.speakingMessageId == msg.id,
                                            onToggleActions = {
                                                if (!msg.isStreaming) {
                                                    leaveEditing()
                                                    expandedActionMessageId = if (expandedActionMessageId == msg.id) null else msg.id
                                                }
                                            },
                                            onSpeak = { onToggleSpeak(msg) },
                                            onSaveImage = saveImage,
                                            onRegenerate = {
                                                expandedActionMessageId = null
                                                onRegenerateMessage(msg.id)
                                            },
                                            onTranslate = {
                                                expandedActionMessageId = null
                                                onTranslateMessage(msg)
                                            },
                                            onDelete = {
                                                expandedActionMessageId = null
                                                onDeleteMessage(msg.id)
                                            },
                                        )

                                        MessageRole.CHECKPOINT -> CheckpointDividerCard(message = msg)

                                        MessageRole.NOTICE -> NoticeBanner(message = msg)

                                        MessageRole.TOOL -> {
                                            // 已关联在对应 AssistantBlock 下方折叠展示；仅当孤立存在时独立显示
                                            val hasParent = displayMessages.any { parent ->
                                                parent.role == MessageRole.ASSISTANT && parent.toolCalls.any {
                                                    it.id == msg.toolCallId || it.providerId == msg.toolCallId
                                                }
                                            }
                                            if (!hasParent) {
                                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    ToolReceiptChip(
                                                        call = ToolCall(msg.toolCallId.orEmpty(), msg.toolName ?: "tool", "{}"),
                                                        receipt = msg,
                                                        isRunning = false,
                                                    )
                                                    MessageAttachmentsView(msg.attachments, alignEnd = false, onSaveImage = saveImage)
                                                }
                                            }
                                        }
                                    }
                                  }
                                }
                            }
                        }
                    }
                }

                // 3. 非阻断工具审批条（挂起时贴在输入坞上方）
                AnimatedVisibility(visible = state.pendingApproval != null) {
                    state.pendingApproval?.let { approval ->
                        ToolApprovalInlineCard(
                            approval = approval,
                            compact = compactHeight,
                            onOpenDetails = leaveEditing,
                            onApprove = { leaveEditing(); onResolveApproval(true) },
                            onDecline = { leaveEditing(); onResolveApproval(false) },
                        )
                    }
                }

                // 4. 现代 Harness 底部输入坞
                ComposerDock(
                    text = inputText,
                    compact = compactHeight,
                    maxEditorLines = maxEditorLines,
                    onTextChange = { inputText = it },
                    attachments = state.media.composerAttachments,
                    isImportingAttachment = state.media.isImportingAttachment,
                    onOpenTools = leaveEditing,
                    onPickAttachment = { leaveEditing(); pickAttachments.launch(arrayOf("*/*")) },
                    onRemoveAttachment = { leaveEditing(); onRemoveAttachment(it) },
                    onVoiceInput = { leaveEditing(); startVoiceInput() },
                    activePreset = state.activePreset,
                    reasoningLevel = state.activeReasoningLevel,
                    approvalMode = state.activeApprovalMode,
                    estimatedTokens = state.estimatedContextTokens,
                    contextLimit = state.activePreset?.contextLength ?: DEFAULT_MODEL_CONTEXT_LENGTH,
                    isGenerating = state.isGenerating,
                    isCompacting = state.isCompacting,
                    onOpenModelPicker = { leaveEditing(); showModelPicker = true },
                    onSetReasoning = onSetReasoningLevel,
                    onToggleApproval = onToggleApprovalMode,
                    onOpenContextRing = { leaveEditing(); showContextSheet = true },
                    onSend = {
                        leaveEditing()
                        val toSend = inputText
                        inputText = ""
                        onSend(toSend)
                    },
                    onStop = { leaveEditing(); onStop() },
                )
            }
        }
    }

    // 模型列表（按供应商分组、搜索和能力徽标）
    if (showModelPicker) {
        ModalBottomSheet(onDismissRequest = { showModelPicker = false }) {
            ModelPickerSheet(
                profiles = state.providerProfiles,
                activePreset = state.activePreset,
                onSelectPreset = {
                    onSelectPreset(it)
                    showModelPicker = false
                },
                onManagePresets = {
                    showModelPicker = false
                    onOpenPresets()
                },
            )
        }
    }

    // 上下文占用详情与一键压缩
    if (showContextSheet) {
        ModalBottomSheet(onDismissRequest = { showContextSheet = false }) {
            ContextUsageSheet(
                estimatedTokens = state.estimatedContextTokens,
                contextLimit = state.activePreset?.contextLength ?: DEFAULT_MODEL_CONTEXT_LENGTH,
                messageCount = state.messages.size,
                isCompacting = state.isCompacting,
                onCompact = {
                    showContextSheet = false
                    onCompactContext()
                },
            )
        }
    }

    // 编辑消息弹窗
    if (editingMessage != null) {
        AlertDialog(
            onDismissRequest = { editingMessage = null },
            title = { Text("编辑并重发") },
            text = {
                OutlinedTextField(
                    value = editDraft,
                    onValueChange = { editDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 8,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val target = editingMessage
                        editingMessage = null
                        if (target != null && editDraft.isNotBlank()) {
                            onEditMessage(target.id, editDraft)
                        }
                    },
                ) { Text("重发") }
            },
            dismissButton = {
                TextButton(onClick = { editingMessage = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun FloatingTopBar(
    title: String,
    workspaceLabel: String,
    compact: Boolean,
    onOpenDrawer: () -> Unit,
    onWorkspaceClick: () -> Unit,
    onNewChat: () -> Unit,
    onOpenMessageJumps: () -> Unit,
    messageJumps: List<Pair<String, () -> Unit>>,
) {
    var showMessageJumps by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = if (compact) 0.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onOpenDrawer, modifier = Modifier.size(ChatTouchTarget)) {
            Icon(Icons.Rounded.Menu, contentDescription = "打开菜单")
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onWorkspaceClick)
                .heightIn(min = ChatTouchTarget)
                .padding(horizontal = 4.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Rounded.FolderOpen,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = workspaceLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (messageJumps.isNotEmpty()) {
            Box {
                IconButton(onClick = { onOpenMessageJumps(); showMessageJumps = true }, modifier = Modifier.size(ChatTouchTarget)) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "定位消息")
                }
                DropdownMenu(expanded = showMessageJumps, onDismissRequest = { showMessageJumps = false }) {
                    messageJumps.forEach { (label, jump) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            onClick = {
                                showMessageJumps = false
                                jump()
                            },
                        )
                    }
                }
            }
        }
        IconButton(onClick = onNewChat, modifier = Modifier.size(ChatTouchTarget)) {
            Icon(Icons.Rounded.Add, contentDescription = "新对话")
        }
    }
}

@Composable
private fun EmptyGreetingCanvas(
    assistantName: String,
    compact: Boolean,
    hasPreset: Boolean,
    onOpenPresets: () -> Unit,
    onQuickPrompt: (String) -> Unit,
) {
    val hour = remember { Calendar.getInstance().get(Calendar.HOUR_OF_DAY) }
    val greeting = when (hour) {
        in 5..11 -> "早安"
        in 12..17 -> "下午好"
        in 18..22 -> "晚上好"
        else -> "夜深了"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (!compact) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                modifier = Modifier.size(58.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
            Spacer(Modifier.height(18.dp))
            Text(
                text = "$greeting，随时开始",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "$assistantName 已就绪：可自由对话、读写本机工作区文件，并记住你的长期偏好。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(24.dp))
        }

        if (!hasPreset) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(if (compact) 8.dp else 18.dp)) {
                    if (!compact) {
                        Text(
                            "先添加一个直连模型预设",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "支持 OpenAI 兼容、OpenAI Responses、Anthropic Claude、Google Gemini 与 Vertex 中转。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    Button(onClick = onOpenPresets, modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = ChatTouchTarget)) {
                        Text("去配置模型")
                    }
                }
            }
        } else {
            val suggestions = listOf(
                "查看一下当前工作区里有哪些文件",
                "记住我偏好简洁直接、先说结论的回复风格",
                "帮我拆解今天最重要的 3 件事",
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                suggestions.forEach { s ->
                    Surface(
                        onClick = { onQuickPrompt(s) },
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = s,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.heightIn(min = ChatTouchTarget).padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UserBubble(
    message: AgentMessage,
    actionsExpanded: Boolean,
    isTranslating: Boolean,
    onToggleActions: () -> Unit,
    onEdit: () -> Unit,
    onTranslate: () -> Unit,
    onDelete: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(message.id, actionsExpanded) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
    ) {
        if (message.attachments.isNotEmpty()) {
            MessageAttachmentsView(message.attachments, alignEnd = true)
            if (message.content.isNotBlank()) Spacer(Modifier.height(6.dp))
        }
        if (message.content.isNotBlank()) UserMessageBubble(text = message.content, onClick = onToggleActions)

        if (isTranslating) {
            Row(
                modifier = Modifier.padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.8.dp)
                Spacer(Modifier.width(6.dp))
                Text("正在翻译…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (!message.translation.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            TranslationCard(text = message.translation!!)
        }

        AnimatedVisibility(visible = actionsExpanded) {
            FlowRow(
                modifier = Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MessageActionPill(
                    icon = Icons.Rounded.ContentCopy,
                    label = if (copied) "已复制" else "复制",
                    onClick = {
                        clipboard.setText(AnnotatedString(message.content))
                        copied = true
                    },
                )
                MessageActionPill(Icons.Rounded.Edit, "编辑", onEdit)
                MessageActionPill(Icons.Rounded.Translate, "翻译", onTranslate)
                MessageActionPill(Icons.Rounded.DeleteOutline, "删除", onDelete)
            }
        }
    }
}

@Composable
private fun AssistantBlock(
    message: AgentMessage,
    toolReceiptMap: Map<String, AgentMessage>,
    runningToolCall: ToolCall?,
    actionsExpanded: Boolean,
    isTranslating: Boolean,
    isSpeaking: Boolean,
    onToggleActions: () -> Unit,
    onSpeak: () -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
    onRegenerate: () -> Unit,
    onTranslate: () -> Unit,
    onDelete: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(message.id, actionsExpanded) { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        // 思考折叠卡
        if (message.thoughts.isNotEmpty()) {
            ThoughtCard(
                text = message.thoughts.joinToString("\n\n") { it.text },
                streaming = message.isStreaming,
                key = message.id,
            )
            Spacer(Modifier.height(8.dp))
        }

        // 工具调用折叠过程条（严格对照真实回执状态）
        if (message.toolCalls.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                message.toolCalls.forEach { call ->
                    val receipt = toolReceiptMap[call.providerId ?: call.id] ?: toolReceiptMap[call.id]
                    val isRunning = runningToolCall != null && (runningToolCall.id == call.id || runningToolCall.providerId == call.providerId)
                    ToolReceiptChip(call = call, receipt = receipt, isRunning = isRunning)
                    receipt?.let { MessageAttachmentsView(it.attachments, alignEnd = false, onSaveImage = onSaveImage) }
                }
            }
            if (message.content.isNotBlank()) Spacer(Modifier.height(8.dp))
        }

        // 正文直接自然铺开，轻点正文展开/收起操作栏（小白助手风格，平时零操作噪声）
        if (message.content.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !message.isStreaming, onClick = onToggleActions)
                    .padding(vertical = 2.dp),
            ) {
                MarkdownText(
                    markdown = message.content,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        } else if (message.isStreaming && message.thoughts.isEmpty() && message.toolCalls.isEmpty()) {
            GeneratingIndicator()
        }

        if (isTranslating) {
            Row(
                modifier = Modifier.padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.8.dp)
                Spacer(Modifier.width(6.dp))
                Text("正在翻译…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (!message.translation.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            TranslationCard(text = message.translation!!)
        }

        AnimatedVisibility(visible = actionsExpanded) {
            Column(modifier = Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (message.content.isNotBlank()) {
                        MessageActionPill(
                            icon = Icons.Rounded.ContentCopy,
                            label = if (copied) "已复制" else "复制",
                            onClick = {
                                clipboard.setText(AnnotatedString(message.content))
                                copied = true
                            },
                        )
                        MessageActionPill(Icons.Rounded.Translate, "翻译", onTranslate)
                        MessageActionPill(
                            if (isSpeaking) Icons.Rounded.StopCircle else Icons.Rounded.VolumeUp,
                            if (isSpeaking) "停止" else "朗读",
                            onSpeak,
                        )
                    }
                    MessageActionPill(Icons.Rounded.Refresh, "重答", onRegenerate)
                    MessageActionPill(Icons.Rounded.DeleteOutline, "删除", onDelete)
                }
                val usageMeta = buildString {
                    message.modelName?.takeIf { it.isNotBlank() }?.let { append(it) }
                    message.usage?.let { u ->
                        if (isNotEmpty()) append(" · ")
                        append("${u.totalTokens} tok")
                        if (u.cachedPromptTokens > 0) append(" (缓存 ${u.cachedPromptTokens})")
                    }
                }
                if (usageMeta.isNotEmpty()) {
                    Text(
                        text = usageMeta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 本机工具回执 → 共用工具条。 */
@Composable
private fun ToolReceiptChip(
    call: ToolCall,
    receipt: AgentMessage?,
    isRunning: Boolean,
) {
    val status = when {
        isRunning -> ToolChipStatus.RUNNING
        else -> when (receipt?.toolStatus) {
            ToolOutcomeStatus.RUNNING -> ToolChipStatus.RUNNING
            ToolOutcomeStatus.SUCCEEDED -> ToolChipStatus.SUCCEEDED
            ToolOutcomeStatus.FAILED -> ToolChipStatus.FAILED
            ToolOutcomeStatus.SKIPPED -> ToolChipStatus.REJECTED
            ToolOutcomeStatus.STOPPED -> ToolChipStatus.STOPPED
            ToolOutcomeStatus.PENDING, ToolOutcomeStatus.AWAITING_APPROVAL -> ToolChipStatus.AWAITING_APPROVAL
            ToolOutcomeStatus.UNCONFIRMED, null -> ToolChipStatus.UNCONFIRMED
        }
    }
    ToolCallChip(key = call.id, name = call.name, arguments = call.argumentsJson, status = status, result = receipt?.content)
}

@Composable
private fun TranslationCard(text: String) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text = "译文",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(2.dp))
            SelectionContainer {
                Text(text = text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun CheckpointDividerCard(message: AgentMessage) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    Surface(
        onClick = { expanded = !expanded },
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth().heightIn(min = ChatTouchTarget),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Compress, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "上下文已压缩 · 之后对话从此摘要衔接",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun NoticeBanner(message: AgentMessage) = ChatNotice(text = message.content, isError = message.isError)

/** 本机工具审批 → 共用审批卡。 */
@Composable
private fun ToolApprovalInlineCard(
    approval: PendingApproval,
    compact: Boolean,
    onOpenDetails: () -> Unit,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    val title = "请求执行工具：${approval.call.name}"
    var showDetails by remember(approval.call.id) { mutableStateOf(false) }
    if (compact) {
        FilledTonalButton(onClick = { onOpenDetails(); showDetails = true }, modifier = Modifier.heightIn(min = ChatTouchTarget)) {
            Text("工具等待确认", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        ToolApprovalCard(title, approval.call.argumentsJson, onApprove, onDecline, modifier = Modifier)
    }
    if (showDetails) {
        AlertDialog(
            onDismissRequest = { showDetails = false },
            title = { Text(title) },
            text = {
                Text(
                    approval.call.argumentsJson,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = { Button(onClick = { showDetails = false; onApprove() }) { Text("允许执行") } },
            dismissButton = { TextButton(onClick = { showDetails = false; onDecline() }) { Text("拒绝") } },
        )
    }
}

@Composable
private fun ComposerDock(
    text: String,
    compact: Boolean,
    maxEditorLines: Int,
    onTextChange: (String) -> Unit,
    attachments: List<MessageAttachment>,
    isImportingAttachment: Boolean,
    onOpenTools: () -> Unit,
    onPickAttachment: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onVoiceInput: () -> Unit,
    activePreset: ModelPreset?,
    reasoningLevel: ReasoningLevel,
    approvalMode: ApprovalMode,
    estimatedTokens: Int,
    contextLimit: Int,
    isGenerating: Boolean,
    isCompacting: Boolean,
    onOpenModelPicker: () -> Unit,
    onSetReasoning: (ReasoningLevel) -> Unit,
    onToggleApproval: () -> Unit,
    onOpenContextRing: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val hasAttachments = attachments.isNotEmpty() || isImportingAttachment
    val canSend = (text.isNotBlank() || attachments.isNotEmpty()) && !isImportingAttachment && activePreset != null
    Column(Modifier.fillMaxWidth().padding(bottom = if (compact) 0.dp else 4.dp)) {
        if (hasAttachments) {
            ComposerAttachments(attachments, isImportingAttachment, onRemoveAttachment)
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Row(
                modifier = Modifier.padding(4.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ComposerActions(
                    activePreset = activePreset,
                    reasoningLevel = reasoningLevel,
                    approvalMode = approvalMode,
                    estimatedTokens = estimatedTokens,
                    contextLimit = contextLimit,
                    isCompacting = isCompacting,
                    onOpenTools = onOpenTools,
                    onPickAttachment = onPickAttachment,
                    onVoiceInput = onVoiceInput,
                    onOpenModelPicker = onOpenModelPicker,
                    onSetReasoning = onSetReasoning,
                    onToggleApproval = onToggleApproval,
                    onOpenContextRing = onOpenContextRing,
                )
                val hint = if (activePreset == null) "先选择模型" else "输入消息"
                BasicTextField(
                    value = text,
                    onValueChange = onTextChange,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = maxEditorLines,
                    modifier = Modifier.weight(1f).semantics { contentDescription = hint },
                    decorationBox = { innerTextField ->
                        Box(
                            Modifier.fillMaxWidth().heightIn(min = ChatTouchTarget).padding(vertical = 4.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (text.isEmpty()) {
                                Text(
                                    text = hint,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
                val colors = MaterialTheme.colorScheme
                Surface(
                    onClick = if (isGenerating) onStop else onSend,
                    enabled = isGenerating || canSend,
                    shape = CircleShape,
                    color = when {
                        isGenerating -> colors.error
                        canSend -> colors.primary
                        else -> colors.surfaceContainerHigh
                    },
                    contentColor = when {
                        isGenerating -> colors.onError
                        canSend -> colors.onPrimary
                        else -> colors.onSurfaceVariant
                    },
                    modifier = Modifier.size(ChatTouchTarget),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (isGenerating) Icons.Rounded.Stop else Icons.Rounded.ArrowUpward,
                            contentDescription = if (isGenerating) "停止生成" else "发送",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerAttachments(
    attachments: List<MessageAttachment>,
    isImporting: Boolean,
    onRemove: (String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (isImporting) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
        }
        ComposerAttachmentStrip(attachments, onRemove)
    }
}

private enum class ComposerMenuPage { Actions, Reasoning, Permission }

@Composable
private fun ComposerActions(
    activePreset: ModelPreset?,
    reasoningLevel: ReasoningLevel,
    approvalMode: ApprovalMode,
    estimatedTokens: Int,
    contextLimit: Int,
    isCompacting: Boolean,
    onOpenTools: () -> Unit,
    onPickAttachment: () -> Unit,
    onVoiceInput: () -> Unit,
    onOpenModelPicker: () -> Unit,
    onSetReasoning: (ReasoningLevel) -> Unit,
    onToggleApproval: () -> Unit,
    onOpenContextRing: () -> Unit,
) {
    var page by remember { mutableStateOf<ComposerMenuPage?>(null) }
    val supportsReasoning = activePreset?.supportsReasoning == true
    val contextPercent = if (contextLimit > 0) {
        (100.0 * estimatedTokens / contextLimit).roundToInt().coerceIn(0, 100)
    } else 0
    Box {
        IconButton(
            onClick = { onOpenTools(); page = ComposerMenuPage.Actions },
            modifier = Modifier.size(ChatTouchTarget).semantics { stateDescription = approvalMode.labelZh },
        ) {
            Icon(
                Icons.Rounded.Add,
                contentDescription = "聊天工具",
                tint = if (approvalMode == ApprovalMode.AUTO) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(
            expanded = page != null,
            onDismissRequest = { page = null },
            modifier = Modifier.widthIn(max = 300.dp),
            shape = RoundedCornerShape(20.dp),
        ) {
            val currentPage = page
            if (currentPage != null && currentPage != ComposerMenuPage.Actions) {
                DropdownMenuItem(
                    text = { Text("返回聊天工具") },
                    leadingIcon = { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null) },
                    onClick = { page = ComposerMenuPage.Actions },
                )
                HorizontalDivider()
            }
            when (currentPage) {
                ComposerMenuPage.Actions -> {
                    DropdownMenuItem(
                        text = { Text("添加附件") },
                        leadingIcon = { Icon(Icons.Rounded.AttachFile, contentDescription = null) },
                        onClick = { page = null; onPickAttachment() },
                    )
                    DropdownMenuItem(
                        text = { Text("语音输入") },
                        leadingIcon = { Icon(Icons.Rounded.Mic, contentDescription = null) },
                        onClick = { page = null; onVoiceInput() },
                    )
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text("选择模型")
                                activePreset?.let {
                                    Text(it.name, style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        },
                        leadingIcon = { Icon(Icons.Rounded.Psychology, contentDescription = null) },
                        onClick = { page = null; onOpenModelPicker() },
                    )
                    if (supportsReasoning) {
                        DropdownMenuItem(
                            text = { Text("思考强度 · ${reasoningLevel.labelZh}") },
                            leadingIcon = { Icon(Icons.Rounded.AutoAwesome, contentDescription = null) },
                            onClick = { page = ComposerMenuPage.Reasoning },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("权限 · ${approvalMode.labelZh}") },
                        leadingIcon = { Icon(Icons.Rounded.Shield, contentDescription = null) },
                        onClick = { page = ComposerMenuPage.Permission },
                    )
                    DropdownMenuItem(
                        text = { Text(if (isCompacting) "正在压缩上下文" else "上下文占用 $contextPercent%") },
                        leadingIcon = { Icon(Icons.Rounded.Timelapse, contentDescription = null) },
                        onClick = { page = null; onOpenContextRing() },
                    )
                }
                ComposerMenuPage.Reasoning -> ComposerReasoningSlider(reasoningLevel, onSetReasoning)
                ComposerMenuPage.Permission -> ApprovalMode.entries.forEach { option ->
                    DropdownMenuItem(
                        modifier = Modifier.semantics { selected = option == approvalMode },
                        text = {
                            Column {
                                Text(option.labelZh, style = MaterialTheme.typography.titleSmall)
                                Text(option.descZh, style = MaterialTheme.typography.bodySmall)
                            }
                        },
                        leadingIcon = {
                            Icon(if (option == ApprovalMode.ASK) Icons.Rounded.Shield else Icons.Rounded.Bolt,
                                contentDescription = null)
                        },
                        trailingIcon = if (option == approvalMode) {
                            { Icon(Icons.Rounded.Check, contentDescription = null) }
                        } else null,
                        onClick = {
                            page = null
                            if (option != approvalMode) onToggleApproval()
                        },
                    )
                }
                null -> Unit
            }
        }
    }
}

@Composable
private fun ComposerReasoningSlider(level: ReasoningLevel, onSetLevel: (ReasoningLevel) -> Unit) {
    val levels = ReasoningLevel.entries
    val sliderState = remember(level) {
        SliderState(
            value = level.ordinal.toFloat(),
            steps = (levels.size - 2).coerceAtLeast(0),
            trackRange = 0f..levels.lastIndex.toFloat(),
        )
    }
    val preview = levels[sliderState.value.roundToInt().coerceIn(0, levels.lastIndex)]
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(sliderState) {
        snapshotFlow { sliderState.value.roundToInt() }
            .drop(1)
            .collect { haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick) }
    }
    Column(Modifier.width(272.dp).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("思考强度 · ${preview.labelZh}", style = MaterialTheme.typography.titleSmall)
        Slider(
            state = sliderState,
            onValueChange = { sliderState.value = it },
            onValueChangeFinished = {
                val selectedLevel = levels[sliderState.value.roundToInt().coerceIn(0, levels.lastIndex)]
                sliderState.value = selectedLevel.ordinal.toFloat()
                if (selectedLevel != level) onSetLevel(selectedLevel)
            },
        )
        Text("${levels.first().labelZh} – ${levels.last().labelZh}", style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ModelPickerSheet(
    profiles: List<ProviderProfile>,
    activePreset: ModelPreset?,
    onSelectPreset: (ModelPreset) -> Unit,
    onManagePresets: () -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    val searchFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val finishSearch: () -> Unit = {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    if (searching) {
        LaunchedEffect(Unit) {
            searchFocus.requestFocus()
            keyboard?.show()
        }
    }

    val filteredGroups = remember(profiles, searchQuery) {
        val q = searchQuery.trim()
        profiles.mapNotNull { profile ->
            val matchedModels = if (q.isEmpty()) {
                profile.models
            } else {
                profile.models.filter { m ->
                    m.effectiveDisplayName().contains(q, ignoreCase = true) ||
                        m.modelId.contains(q, ignoreCase = true) ||
                        profile.effectiveName().contains(q, ignoreCase = true)
                }
            }
            if (matchedModels.isEmpty()) null else profile to matchedModels
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "选择模型",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (profiles.any { it.models.isNotEmpty() }) {
                IconButton(
                    onClick = {
                        if (searching) {
                            finishSearch()
                            searchQuery = ""
                        }
                        searching = !searching
                    },
                    modifier = Modifier.size(ChatTouchTarget),
                ) {
                    Icon(
                        if (searching) Icons.Rounded.Close else Icons.Rounded.Search,
                        contentDescription = if (searching) "关闭模型搜索" else "搜索模型",
                    )
                }
            }
            TextButton(onClick = { finishSearch(); onManagePresets() },
                modifier = Modifier.heightIn(min = ChatTouchTarget)) { Text("管理供应商") }
        }

        if (searching) {
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("搜索模型或供应商…") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { finishSearch() }),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().focusRequester(searchFocus),
            )
        }

        Spacer(Modifier.height(10.dp))

        if (filteredGroups.isEmpty()) {
            Text(
                text = if (profiles.none { it.models.isNotEmpty() }) {
                    "还没有配置模型，点击右上角「管理供应商」添加。"
                } else {
                    "没有匹配的模型。"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                filteredGroups.forEach { (profile, models) ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = profile.effectiveName(),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = profile.provider.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        models.forEach { model ->
                            val preset = profile.toPreset(model)
                            val selected = preset.id == activePreset?.id
                            Surface(
                                onClick = { finishSearch(); onSelectPreset(preset) },
                                shape = RoundedCornerShape(16.dp),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                                modifier = Modifier.fillMaxWidth().heightIn(min = ChatTouchTarget).semantics { this.selected = selected },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = model.effectiveDisplayName(),
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (model.displayName.isNotBlank() && model.displayName != model.modelId) {
                                            Text(
                                                text = model.modelId,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontFamily = FontFamily.Monospace,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Spacer(Modifier.height(4.dp))
                                        ModelCapabilityBadgesRow(model)
                                    }
                                    if (selected) {
                                        Icon(
                                            Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextUsageSheet(
    estimatedTokens: Int,
    contextLimit: Int,
    messageCount: Int,
    isCompacting: Boolean,
    onCompact: () -> Unit,
) {
    val pct = if (contextLimit > 0) ((estimatedTokens.toFloat() / contextLimit.toFloat()) * 100f).roundToInt().coerceIn(0, 100) else 0
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
    ) {
        Text(
            text = "上下文状态",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "当前估算占用：$estimatedTokens / $contextLimit tokens（约 $pct%）",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = "当前会话共 $messageCount 条消息记录。压缩后会生成检查点摘要，不删除历史显示。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
        Spacer(Modifier.height(18.dp))
        FilledTonalButton(
            onClick = onCompact,
            enabled = !isCompacting && messageCount >= 2,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.filledTonalButtonColors(),
        ) {
            Icon(Icons.Rounded.Compress, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (isCompacting) "正在压缩…" else "立即压缩上下文")
        }
    }
}
