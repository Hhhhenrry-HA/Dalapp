package com.henry.dalapp.feature.chat

import com.henry.dalapp.ui.chat.ChatNotice
import com.henry.dalapp.ui.chat.GeneratingIndicator
import com.henry.dalapp.ui.chat.MessageActionPill
import com.henry.dalapp.ui.chat.ThoughtCard
import com.henry.dalapp.ui.chat.ToolApprovalCard
import com.henry.dalapp.ui.chat.UserMessageBubble

import com.henry.dalapp.ui.components.ModelCapabilityBadgesRow
import com.henry.dalapp.ui.components.MessageAttachmentsView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ContextBudget
import com.henry.dalapp.agent.ContextTokens
import com.henry.dalapp.agent.HistoryProjector
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.ui.markdown.MarkdownText
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.VolumeUp
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.media.GallerySaver
import com.henry.dalapp.speech.AsrProvider
import com.henry.dalapp.ui.components.DalappSpacing
import java.util.Calendar

private val ChatContentMaxWidth = DalappSpacing.ContentMaxWidth
private val ChatPageGutter = DalappSpacing.Page
private val ChatTouchTarget = DalappSpacing.TouchTarget

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: ChatUiState,
    onOpenDrawer: () -> Unit,
    onSend: (ChatDraft) -> Unit,
    onStop: () -> Unit,
    onSelectPreset: (ModelPreset) -> Unit,
    onSetReasoningLevel: (ReasoningLevel) -> Unit,
    onToggleApprovalMode: () -> Unit,
    onResolveApproval: (PendingApproval, Boolean) -> Unit,
    onCompactContext: () -> Unit,
    onChooseThreshold: (Int) -> Unit,
    onChooseCompactionPreset: (String?) -> Unit,
    onRegenerateHere: (String, String) -> Unit,
    speech: ChatSpeech,
    onOpenSpeech: () -> Unit,
    onOpenSkills: () -> Unit,
    onBranch: (String, String?) -> Unit,
    onOpenConversation: (String) -> Unit,
    onConnectComputer: (() -> Unit)?,
    readingPositions: ChatReadingPositions,
    onTranslateMessage: (AgentMessage) -> Unit,
    onDeleteMessage: (String) -> Unit,
    onDismissError: () -> Unit,
    onConsumeDraftInsertion: (ChatDraft) -> Unit,
    onOpenWorkspace: () -> Unit,
    onOpenPresets: () -> Unit,
    onBeginPicking: (ChatDraft) -> Unit,
    onFinishPicking: (List<Uri>) -> Unit,
    onFinishVoice: (String?) -> Unit,
    onRemoveAttachment: (ChatDraft, String) -> Unit,
    onToggleSpeak: (AgentMessage) -> Unit,
    onConsumeJumpTarget: () -> Unit,
    onShowMessage: (String) -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
) {
    val draft = state.media.draft
    val speechConfig by speech.store.config.collectAsStateWithLifecycle()
    val activePreset = state.activePreset?.copy(reasoningLevel = state.activeReasoningLevel)
    val draftCost = remember(activePreset, draft.text, draft.attachments) {
        if (activePreset == null || (draft.text.isBlank() && draft.attachments.isEmpty())) 0
        else ContextTokens.messageCost(
            AgentMessage(role = MessageRole.USER, content = draft.text.trim(), attachments = draft.attachments),
            activePreset,
        )
    }
    val estimatedWithDraft = (state.estimatedContextTokens.toLong() + draftCost).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val contextLimit = activePreset?.let(ContextBudget::inputLimit) ?: 0
    val autoPercent = state.settings.autoCompactPercent
    val contextTrigger = if (autoPercent == ContextBudget.OFF) null else activePreset?.let { ContextBudget.trigger(it, autoPercent) }
    val compactionProfiles = remember(state.providerProfiles) {
        state.providerProfiles.mapNotNull { profile ->
            val configured = profile.models.filter { it.modelId.isNotBlank() }
            if (configured.isEmpty()) null else profile.copy(models = configured)
        }
    }
    val compactionPresetId = state.settings.compactionPresetId
    val separatePreset = remember(compactionProfiles, compactionPresetId) {
        compactionProfiles.firstNotNullOfOrNull { profile ->
            profile.models.firstOrNull { it.id == compactionPresetId }?.let(profile::toPreset)
        }
    }
    val summaryActive = remember(state.messages) { HistoryProjector.currentCheckpoint(state.messages) != null }
    val hasEarlierTurns = remember(state.messages) {
        val history = HistoryProjector.activeSlice(state.messages).filter(HistoryProjector::isRecord)
        history.indexOfLast { it.role == MessageRole.USER } > 0
    }
    val canDelete = !state.isGenerating && !state.saving && !state.isCompacting
    val canBranch = canDelete && state.busyElsewhere == null && state.activePreset != null
    val canTranslate = state.activePreset != null && state.translatingMessageId == null
    var regenerate by remember(draft) { mutableStateOf<AgentMessage?>(null) }
    var deleting by remember(draft) { mutableStateOf<AgentMessage?>(null) }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Do not restore editor focus on return from tools, pickers or dialogs.
    val leaveEditing: () -> Unit = {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    var expandedActionMessageId by remember(draft) { mutableStateOf<String?>(null) }
    var showModelPicker by remember { mutableStateOf(false) }
    var showContextSheet by remember { mutableStateOf(false) }
    var showCompactionModelPicker by remember { mutableStateOf(false) }
    var editingMessage by remember(draft) { mutableStateOf<AgentMessage?>(null) }
    var editDraft by remember(draft) { mutableStateOf("") }
    var confirmAutomatic by remember(draft) { mutableStateOf(false) }
    BackHandler(enabled = expandedActionMessageId != null && !showModelPicker && !showContextSheet && editingMessage == null) {
        expandedActionMessageId = null
    }

    val pickAttachments = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        onFinishPicking(uris)
    }
    val voiceInput = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        onFinishVoice(spoken.takeIf { result.resultCode == Activity.RESULT_OK })
    }
    fun pickFiles() {
        leaveEditing()
        onBeginPicking(draft)
        try {
            pickAttachments.launch(arrayOf("*/*"))
        } catch (e: ActivityNotFoundException) {
            onFinishPicking(emptyList())
            onShowMessage("无法打开文件选择器，请检查系统文件管理器是否已启用。")
        }
    }
    val startVoiceInput = rememberVoiceAction(speech, draft) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说话")
        }
        try {
            onBeginPicking(draft)
            voiceInput.launch(intent)
        } catch (e: ActivityNotFoundException) {
            onFinishVoice(null)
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

    LaunchedEffect(state.draftInsertion, draft, draft.saving) {
        if (state.draftInsertion != null && !draft.saving) onConsumeDraftInsertion(draft)
    }

    // Ordinary text deltas don't invalidate receipt matching for the entire conversation.
    val toolDraft = state.streamingMessage?.takeIf { it.toolCalls.isNotEmpty() }
    val timeline = remember(state.messages, toolDraft) {
        ToolTimeline(if (toolDraft == null) state.messages else state.messages + toolDraft)
    }
    val displayMessages = remember(timeline, state.streamingMessage) {
        if (state.streamingMessage != null && toolDraft == null) timeline.rows + state.streamingMessage else timeline.rows
    }

    val navigation = rememberMessageNavigation(
        conversationId = state.currentConversation?.id,
        messages = displayMessages,
        timeline = timeline,
        positions = readingPositions,
        autoScroll = state.settings.autoScroll,
        searchMessageId = state.media.jumpToMessageId,
        onSearchLanded = onConsumeJumpTarget,
    )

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
                            ChatWelcome(
                                hasPreset = state.activePreset != null,
                                onConnectComputer = onConnectComputer,
                                onConfigureModel = { leaveEditing(); onOpenPresets() },
                                onInsertSuggestion = draft::insert,
                            )
                        } else {
                            Column(Modifier.fillMaxSize()) {
                                LazyColumn(
                                    state = navigation.listState,
                                    modifier = Modifier.weight(1f).fillMaxWidth().then(navigation.gestureModifier),
                                    contentPadding = PaddingValues(vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    itemsIndexed(displayMessages, key = { _, m -> m.id }) { index, msg ->
                                      val highlightColor by animateColorAsState(
                                          if (navigation.highlightedMessageId == msg.id) MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f) else Color.Transparent,
                                          label = "jumpHighlight",
                                      )
                                      Box(
                                          modifier = Modifier
                                              .clip(RoundedCornerShape(16.dp))
                                              .background(highlightColor),
                                      ) {
                                        val activity = remember(timeline, msg.id, state.isGenerating, state.runningToolCall, state.pendingApproval) {
                                            timeline.activity(msg, state.isGenerating, state.runningToolCall?.id, state.pendingApproval?.call?.id)
                                        }
                                        when (msg.role) {
                                            MessageRole.USER -> Column {
                                                UserBubble(
                                                    message = msg,
                                                    canBranch = canBranch,
                                                    canDelete = canDelete,
                                                    canTranslate = canTranslate,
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
                                                        deleting = msg
                                                    },
                                                )
                                                state.versions[msg.id]?.let { ReplyVersionsButton(it) }
                                            }

                                            MessageRole.ASSISTANT -> AssistantBlock(
                                                message = msg,
                                                tools = activity,
                                                onInspectTools = { navigation.followEnd = false },
                                                canBranch = canBranch,
                                                canDelete = canDelete,
                                                canTranslate = canTranslate,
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
                                                    regenerate = displayMessages.take(index).lastOrNull { it.role == MessageRole.USER }
                                                },
                                                onTranslate = {
                                                    expandedActionMessageId = null
                                                    onTranslateMessage(msg)
                                                },
                                                onDelete = {
                                                    expandedActionMessageId = null
                                                    deleting = msg
                                                },
                                            )

                                            MessageRole.CHECKPOINT -> CheckpointDividerCard(message = msg)

                                            MessageRole.NOTICE -> {
                                                val question = if (msg.isError && index == displayMessages.lastIndex) {
                                                    displayMessages.take(index).lastOrNull { it.role == MessageRole.USER }
                                                } else null
                                                NoticeBanner(msg, if (canBranch) question else null,
                                                    onRetry = { regenerate = it },
                                                    onEdit = { editingMessage = it; editDraft = it.content })
                                            }

                                            MessageRole.TOOL -> ToolActivityBar(
                                                activity = requireNotNull(activity),
                                                onInspect = { navigation.followEnd = false },
                                                onSaveImage = saveImage,
                                            )
                                        }
                                      }
                                    }
                                }
                                MessageNavigation(navigation)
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
                            onApprove = { leaveEditing(); onResolveApproval(approval, true) },
                            onDecline = { leaveEditing(); onResolveApproval(approval, false) },
                        )
                    }
                }

                state.busyElsewhere?.let { id ->
                    TextButton(onClick = { leaveEditing(); onOpenConversation(id) }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (state.waitingElsewhere) "另一段对话等待你的确认 · 前往处理" else "另一段对话正在回复 · 返回查看")
                    }
                }
                if (state.busyElsewhere == null) state.interruptedElsewhere?.let { id ->
                    TextButton(onClick = { leaveEditing(); onOpenConversation(id) }, modifier = Modifier.fillMaxWidth()) {
                        Text("上次有一段回复中断了 · 查看记录")
                    }
                }
                draft.error?.let { error ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        IconButton(onClick = { draft.error = null }) { Icon(Icons.Rounded.Close, "关闭") }
                    }
                }
                if (state.pendingApproval == null) state.taskPlan?.let { TaskPlanBar(plan = it) }
                ChatAudioBar(speech)
                ChatComposer(
                    text = draft.text,
                    saving = state.saving,
                    blocked = state.busyElsewhere != null,
                    compact = compactHeight,
                    maxEditorLines = maxEditorLines,
                    onTextChange = { draft.text = it },
                    attachments = draft.attachments,
                    isImportingAttachment = draft.imports > 0,
                    onPickAttachment = ::pickFiles,
                    onRemoveAttachment = { leaveEditing(); onRemoveAttachment(draft, it) },
                    onVoiceInput = { leaveEditing(); startVoiceInput() },
                    hasVoiceConfiguration = speechConfig.asr.provider != AsrProvider.DISABLED,
                    onOpenSpeech = { leaveEditing(); onOpenSpeech() },
                    onOpenSkills = { leaveEditing(); onOpenSkills() },
                    activePreset = state.activePreset,
                    reasoningLevel = state.activeReasoningLevel,
                    approvalMode = state.activeApprovalMode,
                    estimatedTokens = estimatedWithDraft,
                    contextLimit = contextLimit,
                    contextTrigger = contextTrigger,
                    isGenerating = state.isGenerating,
                    isCompacting = state.isCompacting,
                    onOpenModelPicker = { leaveEditing(); showModelPicker = true },
                    onSetReasoning = onSetReasoningLevel,
                    onToggleApproval = {
                        leaveEditing()
                        if (state.activeApprovalMode == ApprovalMode.ASK) confirmAutomatic = true
                        else onToggleApprovalMode()
                    },
                    onOpenContext = { leaveEditing(); showContextSheet = true },
                    onSend = {
                        leaveEditing()
                        onSend(draft)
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

    if (showContextSheet) {
        val openModelManagement = {
            showCompactionModelPicker = false
            showContextSheet = false
            onOpenPresets()
        }
        val contextSheet = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
        ModalBottomSheet(sheetState = contextSheet, onDismissRequest = {
            showCompactionModelPicker = false
            showContextSheet = false
        }) {
            if (showCompactionModelPicker) {
                ModelPickerSheet(
                    profiles = compactionProfiles,
                    activePreset = separatePreset,
                    onSelectPreset = {
                        onChooseCompactionPreset(it.id)
                        showCompactionModelPicker = false
                    },
                    onManagePresets = openModelManagement,
                    onFollowChat = {
                        onChooseCompactionPreset(null)
                        showCompactionModelPicker = false
                    },
                    followsChatModel = compactionPresetId == null,
                    onBack = { showCompactionModelPicker = false },
                )
            } else {
                ContextUsageSheet(
                    estimatedTokens = estimatedWithDraft,
                    inputLimit = contextLimit,
                    trigger = contextTrigger,
                    activePreset = activePreset,
                    separatePreset = separatePreset,
                    followsChatModel = compactionPresetId == null,
                    summaryActive = summaryActive,
                    canCompact = canBranch && hasEarlierTurns,
                    autoPercent = autoPercent,
                    onChooseThreshold = onChooseThreshold,
                    isCompacting = state.isCompacting,
                    isGenerating = state.isGenerating,
                    onChooseModel = { showCompactionModelPicker = true },
                    onManageModels = openModelManagement,
                    onCompact = onCompactContext,
                    onStop = onStop,
                )
            }
        }
    }

    if (confirmAutomatic && state.activeApprovalMode == ApprovalMode.ASK) {
        AlertDialog(
            onDismissRequest = { confirmAutomatic = false },
            title = { Text(stringResource(R.string.composer_permission_confirm_title, ApprovalMode.AUTO.labelZh)) },
            text = { Text(stringResource(R.string.composer_permission_confirm_text)) },
            confirmButton = { TextButton(onClick = { confirmAutomatic = false; onToggleApprovalMode() }) { Text(stringResource(R.string.composer_permission_confirm)) } },
            dismissButton = { TextButton(onClick = { confirmAutomatic = false }) { Text(stringResource(R.string.context_cancel)) } },
        )
    }
    val branchTarget = editingMessage ?: regenerate
    if (branchTarget != null) {
        val editing = editingMessage != null
        val replaceHere = !editing && com.henry.dalapp.storage.latestReplaceableQuestion(state.messages)?.id == branchTarget.id
        var discard by remember(branchTarget.id) { mutableStateOf(false) }
        val close = { editingMessage = null; regenerate = null; editDraft = "" }
        val requestClose = {
            if (!draft.saving) {
                if (editing && editDraft != branchTarget.content) discard = true else close()
            }
        }
        if (discard) AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text("放弃这次修改？") },
            text = { Text("修改还没有发送。放弃后会保留原提问。") },
            dismissButton = { TextButton(onClick = { discard = false }) { Text("继续编辑") } },
            confirmButton = { TextButton(onClick = close) { Text("放弃修改") } },
        ) else AlertDialog(
            onDismissRequest = requestClose,
            title = { Text(if (editing) "编辑后在新对话发送" else if (replaceHere) "在这里重新回答？" else "在新对话中重答？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (editing) OutlinedTextField(value = editDraft, onValueChange = { editDraft = it },
                        readOnly = draft.saving, label = { Text("修改提问") },
                        modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8)
                    else Text(branchTarget.content.ifBlank { "附件消息" }, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (branchTarget.attachments.isNotEmpty()) {
                        Text("将一并发送：" + branchTarget.attachments.joinToString("、") { it.name })
                    }
                    if (replaceHere) Text("新回答完成后会替换当前回答。可在提问下方查看旧版本。之前对文件等内容的修改不会撤销，重答可能再次执行操作或计费。")
                    else Text("原对话会完整保留。再次发送可能重复计费或执行操作，请先核对上次结果。")
                    draft.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                Button(enabled = canBranch && (!editing || editDraft.isNotBlank()), onClick = {
                    // Successful branching changes the keyed draft and dismisses the dialog. Keep edits on failure.
                    if (replaceHere) {
                        onRegenerateHere(branchTarget.id, state.messages.last().id)
                        regenerate = null
                    } else onBranch(branchTarget.id, if (editing) editDraft else null)
                }) { Text(if (editing) "发送" else "重答") }
            },
            dismissButton = { TextButton(onClick = requestClose, enabled = !draft.saving) { Text("取消") } },
        )
    }
    deleting?.let { target ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除这条消息？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(target.content.ifBlank { target.attachments.joinToString("、") { it.name } }, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    Text("确认后可以短暂撤销，提示消失后无法恢复。" + if (target.toolCalls.isNotEmpty()) "关联的工具记录会一并删除，已经执行的操作不会撤销。" else "")
                }
            },
            confirmButton = { TextButton(onClick = { deleting = null; onDeleteMessage(target.id) }) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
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
) {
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
            Text(
                text = workspaceLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onWorkspaceClick, modifier = Modifier.size(ChatTouchTarget)) {
            Icon(Icons.Rounded.FolderOpen, contentDescription = "打开工作区")
        }
    }
}

@Composable
private fun MessageActions(expanded: Boolean, content: @Composable () -> Unit) {
    val requester = remember { BringIntoViewRequester() }
    val visibility = remember { MutableTransitionState(expanded) }
    visibility.targetState = expanded
    AnimatedVisibility(
        visibleState = visibility,
        enter = expandVertically(tween(190), expandFrom = Alignment.Top) + fadeIn(tween(160)),
        exit = shrinkVertically(tween(150), shrinkTowards = Alignment.Top) + fadeOut(tween(110)),
    ) {
        Box(Modifier.bringIntoViewRequester(requester)) { content() }
        if (expanded && visibility.isIdle) {
            LaunchedEffect(requester) { requester.bringIntoView() }
        }
    }
}

@Composable
private fun UserBubble(
    message: AgentMessage,
    canBranch: Boolean,
    canDelete: Boolean,
    canTranslate: Boolean,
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
        if (message.content.isNotBlank()) {
            UserMessageBubble(text = message.content, onClick = onToggleActions)
        } else if (canBranch || canDelete) {
            IconButton(onClick = onToggleActions) { Icon(Icons.Rounded.MoreHoriz, "附件消息操作") }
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

        MessageActions(actionsExpanded) {
            FlowRow(
                modifier = Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (message.content.isNotBlank()) MessageActionPill(
                    icon = Icons.Rounded.ContentCopy,
                    label = if (copied) "已复制" else "复制",
                    onClick = {
                        clipboard.setText(AnnotatedString(message.content))
                        copied = true
                    },
                )
                if (canBranch) MessageActionPill(Icons.Rounded.Edit, "编辑", onEdit)
                if (canTranslate && message.content.isNotBlank()) MessageActionPill(Icons.Rounded.Translate, "翻译", onTranslate)
                if (message.content.isNotBlank()) MoreMessageActions(message, canDelete, onDelete)
                else if (canDelete) MessageActionPill(Icons.Rounded.DeleteOutline, "删除", onDelete)
            }
        }
    }
}

@Composable
private fun AssistantBlock(
    message: AgentMessage,
    tools: ToolActivity?,
    onInspectTools: () -> Unit,
    canBranch: Boolean,
    canDelete: Boolean,
    canTranslate: Boolean,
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
        if (message.thoughts.isNotEmpty() && !message.isToolOnly) {
            ThoughtCard(
                text = message.thoughts.joinToString("\n\n") { it.text },
                streaming = message.isStreaming,
                key = message.id,
            )
            Spacer(Modifier.height(8.dp))
        }

        if (tools != null) {
            ToolActivityBar(tools, onInspectTools, onSaveImage)
            if (message.content.isNotBlank()) Spacer(Modifier.height(8.dp))
        }

        // 正文直接自然铺开，轻点正文展开/收起操作栏（小白助手风格，平时零操作噪声）
        if (message.content.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .combinedClickable(enabled = !message.isStreaming, onClick = onToggleActions, onLongClick = onToggleActions)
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

        MessageActions(actionsExpanded) {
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
                        if (canTranslate) MessageActionPill(Icons.Rounded.Translate, "翻译", onTranslate)
                        MessageActionPill(
                            if (isSpeaking) Icons.Rounded.StopCircle else Icons.Rounded.VolumeUp,
                            if (isSpeaking) "停止" else "朗读",
                            onSpeak,
                        )
                    }
                    if (canBranch) MessageActionPill(Icons.Rounded.Refresh, "重答", onRegenerate)
                    MoreMessageActions(message, canDelete, onDelete)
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
private fun NoticeBanner(
    message: AgentMessage,
    question: AgentMessage?,
    onRetry: (AgentMessage) -> Unit,
    onEdit: (AgentMessage) -> Unit,
) {
    if (!message.isError) {
        ChatNotice(text = message.content, isError = false)
        return
    }
    var details by remember { mutableStateOf(false) }
    Column {
        ChatNotice(text = "回复中断，提问已保留。重试前请先核对上次结果。", isError = true)
        FlowRow {
            if (question != null) {
                TextButton(onClick = { onRetry(question) }) { Text("重试") }
                if (question.content.isNotBlank()) TextButton(onClick = { onEdit(question) }) { Text("修改提问") }
            }
            TextButton(onClick = { details = !details }) { Text(if (details) "收起详情" else "查看详情") }
        }
        if (details) SelectionContainer { Text(message.content, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun MoreMessageActions(message: AgentMessage, canDelete: Boolean, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Rounded.MoreHoriz, "更多消息操作") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (message.content.isNotBlank()) DropdownMenuItem(text = { Text("选择文字") },
                onClick = { open = false; selecting = true })
            if (canDelete) DropdownMenuItem(text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) }, onClick = { open = false; onDelete() })
        }
    }
    if (selecting) AlertDialog(
        onDismissRequest = { selecting = false }, title = { Text("选择文字") },
        text = { SelectionContainer { Text(message.content, Modifier.verticalScroll(rememberScrollState())) } },
        confirmButton = { TextButton(onClick = { selecting = false }) { Text("完成") } },
    )
}

/** 本机工具审批 → 共用审批卡。 */
@Composable
private fun ToolApprovalInlineCard(
    approval: PendingApproval,
    compact: Boolean,
    onOpenDetails: () -> Unit,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    val action = toolAction(approval.call.name)
    val proposal = remember(approval.call) { skillProposal(approval.call) }
    val title = if (proposal != null) stringResource(
        if (proposal.update) R.string.skill_confirm_update else R.string.skill_confirm_new, proposal.name,
    ) else "${approval.workspaceName} · $action"
    val detail = if (proposal == null) approval.call.argumentsJson else {
        val effect = stringResource(if (proposal.update) R.string.skill_confirm_keep else R.string.skill_confirm_off)
        "$effect\n${proposal.id} · ${proposal.description}\n\n${proposal.body}"
    }
    var showDetails by remember(approval) { mutableStateOf(proposal != null) }
    if (compact || proposal != null) {
        FilledTonalButton(onClick = { onOpenDetails(); showDetails = true }, modifier = Modifier.heightIn(min = ChatTouchTarget)) {
            Text("待确认 · $action", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        ToolApprovalCard(title, detail, onApprove, onDecline, modifier = Modifier)
    }
    if (showDetails) {
        AlertDialog(
            onDismissRequest = { showDetails = false },
            title = { Text(title) },
            text = {
                Text(
                    detail,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = { Button(onClick = { showDetails = false; onApprove() }) { Text("允许一次") } },
            dismissButton = { TextButton(onClick = { showDetails = false; onDecline() }) { Text("拒绝") } },
        )
    }
}

@Composable
private fun ModelPickerSheet(
    profiles: List<ProviderProfile>,
    activePreset: ModelPreset?,
    onSelectPreset: (ModelPreset) -> Unit,
    onManagePresets: () -> Unit,
    onFollowChat: (() -> Unit)? = null,
    followsChatModel: Boolean = false,
    onBack: (() -> Unit)? = null,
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
            if (onBack != null) {
                IconButton(onClick = { finishSearch(); onBack() }) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.context_title))
                }
            }
            Text(
                text = if (onFollowChat == null) stringResource(R.string.composer_choose_model) else stringResource(R.string.context_model_picker_title),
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
            if (onFollowChat == null) {
                TextButton(onClick = { finishSearch(); onManagePresets() },
                    modifier = Modifier.heightIn(min = ChatTouchTarget)) { Text("管理供应商") }
            }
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

        if (onFollowChat != null) {
            TextButton(onClick = { finishSearch(); onManagePresets() }) {
                Text(stringResource(R.string.context_manage_models))
            }
            Surface(
                onClick = { finishSearch(); onFollowChat() },
                shape = RoundedCornerShape(16.dp),
                color = if (followsChatModel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth().heightIn(min = ChatTouchTarget).semantics { selected = followsChatModel },
            ) {
                Text(stringResource(R.string.context_follow_chat), modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp))
            }
        }
        Spacer(Modifier.height(10.dp))

        if (filteredGroups.isEmpty()) {
            Text(
                text = if (profiles.none { it.models.isNotEmpty() }) {
                    if (onFollowChat == null) "还没有配置模型，点击右上角「管理供应商」添加。"
                    else stringResource(R.string.context_no_separate_models)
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
