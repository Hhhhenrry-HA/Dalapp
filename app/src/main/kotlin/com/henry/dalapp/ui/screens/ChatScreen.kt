package com.henry.dalapp.ui.screens

import com.henry.dalapp.ui.components.MessageAttachmentsView
import com.henry.dalapp.ui.components.ComposerAttachmentStrip
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.drop
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.IconButton
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.ui.ChatUiState
import com.henry.dalapp.ui.DalappDestination
import com.henry.dalapp.ui.GallerySaver
import com.henry.dalapp.ui.PendingApproval
import kotlinx.coroutines.launch
import java.util.Calendar
import kotlin.math.roundToInt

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
    onNavigate: (DalappDestination) -> Unit,
    onAddAttachment: (Uri) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onToggleSpeak: (AgentMessage) -> Unit,
    onConsumeJumpTarget: () -> Unit,
    onShowMessage: (String) -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
) {
    var inputText by remember { mutableStateOf("") }
    var expandedActionMessageId by remember { mutableStateOf<String?>(null) }
    var showModelPicker by remember { mutableStateOf(false) }
    var showContextSheet by remember { mutableStateOf(false) }
    var editingMessage by remember { mutableStateOf<AgentMessage?>(null) }
    var editDraft by remember { mutableStateOf("") }
    var highlightedMessageId by remember { mutableStateOf<String?>(null) }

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

    val surfaceBg = MaterialTheme.colorScheme.background
    val glowTint = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.24f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(glowTint, surfaceBg, surfaceBg),
                ),
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // 1. 轻盈悬浮胶囊顶栏
            FloatingTopBar(
                title = state.currentConversation?.title ?: state.settings.assistantName,
                workspaceLabel = state.workspaceStatus.name,
                onOpenDrawer = onOpenDrawer,
                onWorkspaceClick = { onNavigate(DalappDestination.WORKSPACE) },
                onNewChat = onNewChat,
            )

            // 错误提示条
            AnimatedVisibility(visible = state.errorBanner != null) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = state.errorBanner.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = onDismissError, modifier = Modifier.size(28.dp)) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "关闭",
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            // 2. 主内容区（空对话首屏 vs 消息时间线）
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (displayMessages.isEmpty()) {
                    EmptyGreetingCanvas(
                        assistantName = state.settings.assistantName,
                        hasPreset = state.activePreset != null,
                        onOpenPresets = { onNavigate(DalappDestination.PRESETS) },
                        onQuickPrompt = { prompt ->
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
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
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
                                        expandedActionMessageId = if (expandedActionMessageId == msg.id) null else msg.id
                                    },
                                    onEdit = {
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

                    // 长对话消息快速定位浮钮：仅在对话足够长且可上下滚动时显示，避免遮挡短对话气泡
                    if (displayMessages.size >= 8 && (listState.canScrollForward || listState.canScrollBackward)) {
                        MessageLocatorRail(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .padding(end = 8.dp),
                            onJumpTop = { scope.launch { listState.animateScrollToItem(0) } },
                            onJumpPrevUser = {
                                val current = listState.firstVisibleItemIndex
                                val target = (current - 1 downTo 0).firstOrNull { displayMessages[it].role == MessageRole.USER } ?: 0
                                scope.launch { listState.animateScrollToItem(target) }
                            },
                            onJumpNextUser = {
                                val current = listState.firstVisibleItemIndex
                                val target = ((current + 1) until displayMessages.size).firstOrNull { displayMessages[it].role == MessageRole.USER }
                                    ?: displayMessages.lastIndex
                                scope.launch { listState.animateScrollToItem(target) }
                            },
                            onJumpBottom = { scope.launch { listState.animateScrollToItem(displayMessages.lastIndex) } },
                        )
                    }
                }
            }

            // 3. 非阻断工具审批条（挂起时贴在输入坞上方）
            AnimatedVisibility(visible = state.pendingApproval != null) {
                state.pendingApproval?.let { approval ->
                    ToolApprovalInlineCard(
                        approval = approval,
                        onApprove = { onResolveApproval(true) },
                        onDecline = { onResolveApproval(false) },
                    )
                }
            }

            // 4. 现代 Harness 底部输入坞
            ComposerDock(
                text = inputText,
                onTextChange = { inputText = it },
                attachments = state.media.composerAttachments,
                isImportingAttachment = state.media.isImportingAttachment,
                onPickAttachment = { pickAttachments.launch(arrayOf("*/*")) },
                onRemoveAttachment = onRemoveAttachment,
                onVoiceInput = startVoiceInput,
                activePreset = state.activePreset,
                reasoningLevel = state.activeReasoningLevel,
                approvalMode = state.activeApprovalMode,
                estimatedTokens = state.estimatedContextTokens,
                contextLimit = state.activePreset?.contextLength ?: DEFAULT_MODEL_CONTEXT_LENGTH,
                isGenerating = state.isGenerating,
                isCompacting = state.isCompacting,
                onOpenModelPicker = { showModelPicker = true },
                onSetReasoning = onSetReasoningLevel,
                onToggleApproval = onToggleApprovalMode,
                onOpenContextRing = { showContextSheet = true },
                onSend = {
                    val toSend = inputText
                    inputText = ""
                    onSend(toSend)
                },
                onStop = onStop,
            )
        }
    }

    // 模型列表（按供应商分组 + 搜索 + 能力徽标）；思考强度在输入栏胶囊的弹层里调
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
                    onNavigate(DalappDestination.PRESETS)
                },
            )
        }
    }

    // 常驻上下文圆环详情与一键压缩弹卡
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
    onOpenDrawer: () -> Unit,
    onWorkspaceClick: () -> Unit,
    onNewChat: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = onOpenDrawer,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.92f),
            tonalElevation = 1.dp,
            shadowElevation = 2.dp,
        ) {
            Box(modifier = Modifier.size(42.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Menu, contentDescription = "打开菜单", modifier = Modifier.size(21.dp))
            }
        }

        Spacer(Modifier.width(12.dp))

        Column(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onWorkspaceClick)
                .padding(horizontal = 8.dp, vertical = 4.dp),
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
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }

        Spacer(Modifier.width(12.dp))

        Surface(
            onClick = onNewChat,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.92f),
            tonalElevation = 1.dp,
            shadowElevation = 2.dp,
        ) {
            Box(modifier = Modifier.size(42.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Add, contentDescription = "新对话", modifier = Modifier.size(22.dp))
            }
        }
    }
}

@Composable
private fun EmptyGreetingCanvas(
    assistantName: String,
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
            .padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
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

        if (!hasPreset) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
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
                    Button(onClick = onOpenPresets) {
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
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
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
        if (message.content.isNotBlank()) Surface(
            onClick = onToggleActions,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 6.dp, bottomStart = 20.dp, bottomEnd = 20.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.widthIn(max = 310.dp),
        ) {
            Text(
                text = message.content,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            )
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
            Spacer(Modifier.height(6.dp))
            TranslationCard(text = message.translation!!)
        }

        AnimatedVisibility(visible = actionsExpanded) {
            Row(
                modifier = Modifier.padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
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
    var thoughtsExpanded by remember(message.id) { mutableStateOf(false) }
    var copied by remember(message.id, actionsExpanded) { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        // 思考折叠卡
        if (message.thoughts.isNotEmpty()) {
            val combinedThought = message.thoughts.joinToString("\n\n") { it.text }
            Surface(
                onClick = { thoughtsExpanded = !thoughtsExpanded },
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.Psychology,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (message.isStreaming) "思考中…" else "思考过程（${combinedThought.length} 字）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            if (thoughtsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    AnimatedVisibility(visible = thoughtsExpanded) {
                        SelectionContainer {
                            Text(
                                text = combinedThought,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                    }
                }
            }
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("正在生成…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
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
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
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

@Composable
private fun MessageActionPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ToolReceiptChip(
    call: ToolCall,
    receipt: AgentMessage?,
    isRunning: Boolean,
) {
    var expanded by remember(call.id) { mutableStateOf(false) }
    val receiptStatus = receipt?.toolStatus
    val status: ToolOutcomeStatus = when {
        isRunning -> ToolOutcomeStatus.RUNNING
        receiptStatus != null -> receiptStatus
        else -> ToolOutcomeStatus.UNCONFIRMED
    }
    val statusText = when (status) {
        ToolOutcomeStatus.RUNNING -> "执行中…"
        ToolOutcomeStatus.SUCCEEDED -> "已完成"
        ToolOutcomeStatus.FAILED -> "失败"
        ToolOutcomeStatus.SKIPPED -> "已拒绝"
        ToolOutcomeStatus.STOPPED -> "已停止"
        ToolOutcomeStatus.UNCONFIRMED -> "未确认"
        ToolOutcomeStatus.PENDING, ToolOutcomeStatus.AWAITING_APPROVAL -> "等待确认"
    }
    val statusColor = when (status) {
        ToolOutcomeStatus.SUCCEEDED -> MaterialTheme.colorScheme.primary
        ToolOutcomeStatus.FAILED -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        onClick = { expanded = !expanded },
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isRunning) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        if (status == ToolOutcomeStatus.SUCCEEDED) Icons.Rounded.CheckCircle else Icons.Rounded.Terminal,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(15.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = call.name,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "参数：${call.argumentsJson}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (receipt != null) {
                        HorizontalDivider()
                        Text(
                            text = receipt.content.take(1_200),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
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
        modifier = Modifier.fillMaxWidth(),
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
private fun NoticeBanner(message: AgentMessage) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (message.isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = message.content,
            style = MaterialTheme.typography.bodySmall,
            color = if (message.isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun MessageLocatorRail(
    modifier: Modifier = Modifier,
    onJumpTop: () -> Unit,
    onJumpPrevUser: () -> Unit,
    onJumpNextUser: () -> Unit,
    onJumpBottom: () -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.88f),
        tonalElevation = 2.dp,
        shadowElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.padding(vertical = 4.dp, horizontal = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            IconButton(onClick = onJumpPrevUser, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = "上一条提问", modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onJumpNextUser, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "下一条提问", modifier = Modifier.size(18.dp))
            }
            HorizontalDivider(modifier = Modifier.width(18.dp))
            TextButton(
                onClick = onJumpTop,
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.size(30.dp),
            ) {
                Text("顶", style = MaterialTheme.typography.labelSmall)
            }
            TextButton(
                onClick = onJumpBottom,
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.size(30.dp),
            ) {
                Text("底", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun ToolApprovalInlineCard(
    approval: PendingApproval,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        tonalElevation = 3.dp,
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Shield, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "请求执行工具：${approval.call.name}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = approval.call.argumentsJson.take(400),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onDecline, modifier = Modifier.weight(1f)) {
                    Text("拒绝")
                }
                Button(onClick = onApprove, modifier = Modifier.weight(1f)) {
                    Text("允许执行")
                }
            }
        }
    }
}

@Composable
private fun ComposerDock(
    text: String,
    onTextChange: (String) -> Unit,
    attachments: List<MessageAttachment>,
    isImportingAttachment: Boolean,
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
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        shape = RoundedCornerShape(26.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        tonalElevation = 2.dp,
        shadowElevation = 3.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            if (attachments.isNotEmpty() || isImportingAttachment) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ComposerAttachmentStrip(attachments, onRemoveAttachment)
                    if (isImportingAttachment) {
                        Spacer(Modifier.width(8.dp))
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                if (text.isEmpty()) {
                    Text(
                        text = if (activePreset == null) "先配置一个模型预设…" else "和 Dalapp 说点什么…",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = text,
                    onValueChange = onTextChange,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // 左侧：模型与强度合成一颗胶囊，模型名过长时省略，不横滑、不被裁掉
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ModelReasoningControl(
                        activePreset = activePreset,
                        reasoningLevel = reasoningLevel,
                        onSetReasoning = onSetReasoning,
                        onOpenModelPicker = onOpenModelPicker,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    ApprovalModeButton(
                        mode = approvalMode,
                        onSelect = { if (it != approvalMode) onToggleApproval() },
                    )
                }

                // 右侧固定独立按钮组：固定宽度，不被左侧挤变形
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    IconButton(onClick = onPickAttachment, modifier = Modifier.requiredSize(34.dp)) {
                        Icon(Icons.Rounded.AttachFile, contentDescription = "添加附件", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onVoiceInput, modifier = Modifier.requiredSize(34.dp)) {
                        Icon(Icons.Rounded.Mic, contentDescription = "语音输入", modifier = Modifier.size(18.dp))
                    }
                    ContextUsageRingButton(
                        usedTokens = estimatedTokens,
                        maxTokens = contextLimit,
                        isCompacting = isCompacting,
                        onClick = onOpenContextRing,
                    )
                    Spacer(Modifier.width(4.dp))
                    // 发送 / 停止：严格正圆 requiredSize(38.dp)
                    if (isGenerating) {
                        Surface(
                            onClick = onStop,
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.requiredSize(38.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Rounded.Stop,
                                    contentDescription = "停止生成",
                                    tint = MaterialTheme.colorScheme.onError,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    } else {
                        val enabled = (text.isNotBlank() || attachments.isNotEmpty()) && !isImportingAttachment && activePreset != null
                        Surface(
                            onClick = { if (enabled) onSend() },
                            shape = CircleShape,
                            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.requiredSize(38.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Rounded.ArrowUpward,
                                    contentDescription = "发送",
                                    tint = if (enabled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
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

@Composable
private fun ContextUsageRingButton(
    usedTokens: Int,
    maxTokens: Int,
    isCompacting: Boolean,
    onClick: () -> Unit,
) {
    val ratio = if (maxTokens > 0) (usedTokens.toFloat() / maxTokens.toFloat()).coerceIn(0f, 1f) else 0f
    val ringColor = when {
        ratio >= 0.85f -> MaterialTheme.colorScheme.error
        ratio >= 0.65f -> Color(0xFFD97706)
        else -> MaterialTheme.colorScheme.primary
    }
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = Color.Transparent,
        modifier = Modifier.requiredSize(34.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (isCompacting) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.2.dp)
            } else {
                Canvas(modifier = Modifier.size(24.dp)) {
                    val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                    drawArc(color = trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, style = stroke)
                    val sweep = (ratio * 360f).coerceAtLeast(if (usedTokens > 0) 12f else 0f)
                    if (sweep > 0f) {
                        drawArc(color = ringColor, startAngle = -90f, sweepAngle = sweep, useCenter = false, style = stroke)
                    }
                }
            }
        }
    }
}

/**
 * 输入栏左侧唯一的模型入口：显示「模型名 · 强度」。
 * 支持思考的模型：点开弹层，上面滑条调强度（松手即生效，弹层不关），下面一行点了去换模型。
 * 不支持思考的模型：直接打开模型列表。
 */
@Composable
private fun ModelReasoningControl(
    activePreset: ModelPreset?,
    reasoningLevel: ReasoningLevel,
    onSetReasoning: (ReasoningLevel) -> Unit,
    onOpenModelPicker: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val supportsReasoning = activePreset?.supportsReasoning == true
    var expanded by remember { mutableStateOf(false) }
    val levels = ReasoningLevel.entries

    Box(modifier = modifier) {
        Surface(
            onClick = { if (supportsReasoning) expanded = true else onOpenModelPicker() },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Row(
                modifier = Modifier.padding(start = 10.dp, end = 12.dp, top = 7.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Rounded.Psychology,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = if (supportsReasoning && reasoningLevel.isEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Text(
                    text = activePreset?.name ?: "选择模型",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (supportsReasoning) {
                    Text(
                        text = reasoningLevel.labelZh,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                    )
                }
            }
        }

        if (activePreset != null && supportsReasoning) {
            val sliderState = remember(expanded, reasoningLevel) {
                SliderState(
                    value = levels.indexOf(reasoningLevel).toFloat(),
                    steps = (levels.size - 2).coerceAtLeast(0),
                    trackRange = 0f..levels.lastIndex.toFloat(),
                )
            }
            val preview = levels[sliderState.value.roundToInt().coerceIn(0, levels.lastIndex)]
            // 每跨过一档轻震一下，像 iOS 滚轮的刻度感
            val haptic = LocalHapticFeedback.current
            LaunchedEffect(sliderState) {
                snapshotFlow { sliderState.value.roundToInt() }
                    .drop(1)
                    .collect { haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick) }
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                shape = RoundedCornerShape(20.dp),
            ) {
                Column(
                    modifier = Modifier
                        .width(272.dp)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "思考强度",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = preview.labelZh,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (preview.isEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Slider(
                        state = sliderState,
                        onValueChange = { sliderState.value = it },
                        onValueChangeFinished = {
                            val idx = sliderState.value.roundToInt().coerceIn(0, levels.lastIndex)
                            sliderState.value = idx.toFloat()
                            if (levels[idx] != reasoningLevel) onSetReasoning(levels[idx])
                        },
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        levels.forEach { lv ->
                            Text(
                                text = lv.labelZh,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (lv == preview) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    HorizontalDivider()
                    Surface(
                        onClick = {
                            expanded = false
                            onOpenModelPicker()
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = Color.Transparent,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "切换模型",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = activePreset.name,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 140.dp),
                            )
                            Icon(
                                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 权限模式：点开菜单二选一，每项写明后果，当前项打勾。 */
@Composable
private fun ApprovalModeButton(
    mode: ApprovalMode,
    onSelect: (ApprovalMode) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Surface(
            onClick = { expanded = true },
            shape = CircleShape,
            color = if (mode == ApprovalMode.AUTO) MaterialTheme.colorScheme.tertiaryContainer else Color.Transparent,
            modifier = Modifier.requiredSize(36.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (mode == ApprovalMode.ASK) Icons.Rounded.Shield else Icons.Rounded.Bolt,
                    contentDescription = mode.labelZh,
                    tint = if (mode == ApprovalMode.AUTO) {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(19.dp),
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ApprovalMode.entries.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(option.labelZh, style = MaterialTheme.typography.titleSmall)
                            Text(
                                option.descZh,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    leadingIcon = {
                        Icon(
                            if (option == ApprovalMode.ASK) Icons.Rounded.Shield else Icons.Rounded.Bolt,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    trailingIcon = if (option == mode) {
                        { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                    } else {
                        null
                    },
                    onClick = {
                        expanded = false
                        onSelect(option)
                    },
                )
            }
        }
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
            TextButton(onClick = onManagePresets) { Text("管理供应商") }
        }

        if (profiles.sumOf { it.models.size } >= 5) {
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("搜索模型或供应商…") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(Modifier.height(10.dp))

        if (filteredGroups.isEmpty()) {
            Text(
                text = if (profiles.isEmpty()) {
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
                                onClick = { onSelectPreset(preset) },
                                shape = RoundedCornerShape(16.dp),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                                modifier = Modifier.fillMaxWidth(),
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
