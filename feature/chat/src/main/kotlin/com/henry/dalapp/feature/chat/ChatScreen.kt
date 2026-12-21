package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.isDelegationEvent

import com.henry.dalapp.ui.chat.ChatNotice
import com.henry.dalapp.ui.chat.GeneratingIndicator
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.chat.ThoughtCard
import com.henry.dalapp.ui.chat.ToolApprovalCard
import com.henry.dalapp.ui.chat.UserMessageBubble

import com.henry.dalapp.ui.components.ModelCapabilityBadgesRow
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.henry.dalapp.agent.UpdateProfileTool
import com.henry.dalapp.ui.markdown.MarkdownText
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.animateColorAsState
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.VolumeUp
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.env.LOCAL_WORKSPACE_ID
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.media.GallerySaver
import com.henry.dalapp.speech.AsrProvider
import com.henry.dalapp.ui.components.DalappSpacing
import kotlinx.coroutines.delay

private val ChatContentMaxWidth = DalappSpacing.ContentMaxWidth
private val ChatPageGutter = DalappSpacing.Page
private val ChatTouchTarget = DalappSpacing.TouchTarget

// 委托同样开启新一轮；取到它时不能回退到更早的主人消息。
private fun List<AgentMessage>.ownerQuestionBefore(index: Int): AgentMessage? =
    subList(0, index).lastOrNull { it.role == MessageRole.USER }?.takeIf { it.delegationSource == null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    communications: LocalChat,
    state: ChatUiState,
    onOpenDrawer: () -> Unit,
    onCreateAssistant: () -> Unit,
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
    onResubmit: (String, String, () -> Unit) -> Unit,
    onOpenConversation: (String) -> Unit,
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
    val conversation = state.currentConversation
    if (conversation == null) {
        SelectAssistantPrompt(onOpenDrawer, onCreateAssistant)
        return
    }
    val isAssistant = conversation.isAssistant
    val pending by communications.pendingDelegationContinuations.collectAsStateWithLifecycle()
    var showLogs by remember(conversation.id) { mutableStateOf(false) }
    if (showLogs) key(conversation.id) {
        CommunicationsDialog({ communications.received(conversation.id) },
            { communications.communication(conversation.id, it) }) { showLogs = false }
    }
    val currentActivity = state.activities[conversation.id]
    val scheduledElsewhere = isAssistant && currentActivity?.scheduled == true &&
        currentActivity.conversationId != conversation.id
    val draft = state.media.draft
    val speechConfig by speech.store.config.collectAsStateWithLifecycle()
    val audio = LocalVoiceMessages.current?.output
    val activePreset = state.activePreset?.copy(reasoningLevel = state.activeReasoningLevel)
    val draftCost = remember(activePreset, draft.text, draft.attachments) {
        if (activePreset == null || (draft.text.isBlank() && draft.attachments.isEmpty())) 0
        else ContextTokens.messageCost(
            AgentMessage(role = MessageRole.USER, content = draft.text.trim(), attachments = draft.attachments),
            activePreset,
        )
    }
    val contextUsage = state.contextUsage.withDraft(draftCost,
        editing = draft.text.isNotEmpty() || draft.attachments.isNotEmpty() || draft.imports != 0)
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
    val canDelete = isAssistant && !state.isGenerating && !state.saving && !state.isCompacting
    val canSubmit = canDelete && !scheduledElsewhere && state.activePreset != null
    val latestReplaceable = remember(state.messages) { com.henry.dalapp.storage.latestReplaceableQuestion(state.messages)?.id }
    val canTranslate = isAssistant && state.activePreset != null && state.translatingMessageId == null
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
    var showModelPicker by remember(draft) { mutableStateOf(false) }
    var showContextSheet by remember(draft) { mutableStateOf(false) }
    var showCompactionModelPicker by remember(draft) { mutableStateOf(false) }
    var editingMessage by remember(draft) { mutableStateOf<AgentMessage?>(null) }
    var editDraft by remember(draft) { mutableStateOf("") }
    var confirmAutomatic by remember(draft) { mutableStateOf(false) }
    BackHandler(enabled = expandedActionMessageId != null && !showModelPicker && !showContextSheet && editingMessage == null) {
        expandedActionMessageId = null
    }

    val context = LocalContext.current
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(), onFinishPicking)
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), onFinishPicking)
    var cameraShot by rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val shot = cameraShot?.let(Uri::parse)
        cameraShot = null
        onFinishPicking(if (saved && shot != null) listOf(shot) else emptyList())
    }
    val voiceInput = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (speech.finishSystemInput(draft)) onFinishVoice(spoken.takeIf { result.resultCode == Activity.RESULT_OK })
    }
    fun pickAttachments(@StringRes unavailable: Int, launch: () -> Unit) {
        leaveEditing()
        onBeginPicking(draft)
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            onFinishPicking(emptyList())
            onShowMessage(context.getString(unavailable))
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
            if (speech.finishSystemInput(draft)) onFinishVoice(null)
            onShowMessage("这台设备没有可用的语音识别服务")
        }
    }

    fun takePhoto() {
        pickAttachments(R.string.composer_camera_unavailable) {
            val uri = cameraCaptureUri(context)
            cameraShot = uri.toString()
            camera.launch(uri)
        }
    }
    val systemDrafts by communications.systemDrafts.collectAsStateWithLifecycle()
    val offered = draft.owner?.let { systemDrafts[it] }
    LaunchedEffect(offered?.id, state.ready, draft.saving) {
        if (offered == null || !state.ready || draft.saving || !communications.isSelected(offered.target)) return@LaunchedEffect
        val accepted = communications.consumeSystemDraft(offered.target, offered.id) ?: return@LaunchedEffect
        when (accepted.action) {
            "camera" -> takePhoto()
            "voice" -> {
                leaveEditing()
                if (speechConfig.asr.provider == AsrProvider.DISABLED) onOpenSpeech() else startVoiceInput()
            }
        }
    }

    var pendingGallerySave by remember { mutableStateOf<MessageAttachment?>(null) }
    val galleryPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val target = pendingGallerySave
        pendingGallerySave = null
        if (target == null) return@rememberLauncherForActivityResult
        if (granted) onSaveImage(target) else onShowMessage("未获得存储权限，无法保存到相册")
    }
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

    val draftCommitted = rememberDraftCommitted(state.messages, state.streamingMessage?.id)
    val timeline = rememberTranscript(state.messages, state.streamingMessage.takeUnless { draftCommitted })
    val displayMessages = timeline.rows
    val delegationSnapshot = remember(conversation.id, state.delegations, state.activities) {
        DelegationSnapshot(conversation.id, state.delegations, state.activities)
    }

    val navigation = rememberMessageNavigation(
        conversationId = state.currentConversation?.id,
        timeline = timeline,
        positions = readingPositions,
        turnFinished = state.runId == null,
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
                        onCommunications = { showLogs = true },
                        title = conversation.title,
                        assistant = isAssistant,
                        activity = currentActivity,
                        onOpenActivity = currentActivity?.conversationId?.takeIf { it != conversation.id }?.let { id ->
                            { leaveEditing(); onOpenConversation(id) }
                        },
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
                        if (displayMessages.isEmpty() && isAssistant) {
                            ChatWelcome(
                                hasPreset = state.activePreset != null,
                                onConfigureModel = { leaveEditing(); onOpenPresets() },
                                onInsertSuggestion = draft::insert,
                            )
                        } else {
                            LazyColumn(
                                state = navigation.listState,
                                modifier = Modifier.fillMaxSize().then(navigation.gestureModifier),
                                contentPadding = PaddingValues(vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                itemsIndexed(displayMessages, key = { _, m -> m.id }) { index, msg ->
                                  val highlightColor by animateColorAsState(
                                      if (navigation.highlightedMessageId == msg.id) MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f) else Color.Transparent,
                                      label = "jumpHighlight",
                                  )
                                  Box(Modifier.background(highlightColor, RoundedCornerShape(16.dp))) {
                                    val activity = remember(timeline.activityKey(msg.id), msg.id, state.isGenerating, state.runningToolCall, state.pendingApproval) {
                                        timeline.activity(msg, state.isGenerating, state.runningToolCall?.id, state.pendingApproval?.call?.id)
                                    }
                                    val prelude = timeline.prelude(msg)
                                    if (prelude != null) {
                                        DeliveryPreludeBar(prelude)
                                    } else when (msg.role) {
                                        MessageRole.USER -> Column {
                                            UserBubble(
                                                message = msg,
                                                canBranch = canSubmit && msg.delegationSource == null,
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
                                            state.versions[msg.id]?.let {
                                                ReplyVersionsButton(it, delegations = delegationSnapshot,
                                                    onOpenRecipient = { id -> leaveEditing(); onOpenConversation(id) }, onSaveImage = saveImage)
                                            }
                                        }

                                        MessageRole.ASSISTANT -> AssistantBlock(
                                            message = msg,
                                            deliveredBody = timeline.deliveredBody(msg),
                                            retry = state.retry.takeIf { msg.isStreaming },
                                            toolContent = {
                                                val projected = remember(activity) { DelegationActivity(activity) }
                                                projected.otherTools?.let { ToolActivityBar(it, saveImage, state.workspaceStatus?.rootPath) }
                                                if (projected.cards.isNotEmpty() && projected.otherTools != null) Spacer(Modifier.height(8.dp))
                                                DelegationCards(projected.cards, delegationSnapshot,
                                                    onOpenRecipient = { id -> leaveEditing(); onOpenConversation(id) }, onSaveImage = saveImage)
                                                if (activity != null && (msg.content.isNotBlank() || timeline.deliveredBody(msg) != null)) {
                                                    Spacer(Modifier.height(8.dp))
                                                }
                                            },
                                            canBranch = canSubmit && latestReplaceable != null &&
                                                displayMessages.ownerQuestionBefore(index)?.id == latestReplaceable,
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
                                            onSpeak = { if (audio != null && speech.audio.isVisible(audio)) onToggleSpeak(msg) },
                                            onRegenerate = {
                                                expandedActionMessageId = null
                                                regenerate = displayMessages.ownerQuestionBefore(index)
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

                                        MessageRole.NOTICE -> if (msg.isDelegationEvent) DelegationDivider(msg) else {
                                            val question = if (msg.isError && index == displayMessages.lastIndex) {
                                                displayMessages.ownerQuestionBefore(index)
                                            } else null
                                            NoticeBanner(msg, if (canSubmit && question?.id == latestReplaceable) question else null,
                                                onRetry = { regenerate = it },
                                                onEdit = { editingMessage = it; editDraft = it.content })
                                        }

                                        MessageRole.TOOL -> ToolActivityBar(
                                            activity = requireNotNull(activity),
                                            workspaceRoot = state.workspaceStatus?.rootPath,
                                            onSaveImage = saveImage,
                                        )
                                    }
                                  }
                                }
                            }
                            MessageNavigation(navigation, Modifier.align(Alignment.BottomCenter))
                        }
                    }
                }

                ContinuationBar(pending[conversation.id].orEmpty().size, true) {
                    communications.cancelDelegationContinuations(conversation.id)
                }
                // 3. 非阻断工具审批条（挂起时贴在输入坞上方）
                AnimatedVisibility(visible = state.pendingApproval != null) {
                    state.pendingApproval?.let { approval -> key(conversation.id) {
                        ToolApprovalInlineCard(
                            approvalKey = approval, call = approval.call, preview = approval.preview,
                            compact = compactHeight,
                            onOpenDetails = leaveEditing,
                            onApprove = { leaveEditing(); onResolveApproval(approval, true) },
                            onDecline = { leaveEditing(); onResolveApproval(approval, false) },
                        )
                    } }
                }

                if (!isAssistant && (state.isGenerating || state.isCompacting)) {
                    TextButton(onClick = onStop) { Text(stringResource(R.string.local_tasks_stop)) }
                }
                draft.error?.let { error ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        IconButton(onClick = { draft.error = null }) { Icon(Icons.Rounded.Close, "关闭") }
                    }
                }
                if (state.pendingApproval == null) state.taskPlan?.let { TaskPlanBar(plan = it) }
                ChatAudioBar(speech)
                if (scheduledElsewhere) {
                    Text(stringResource(if (currentActivity?.conversationId != null) R.string.assistant_scheduled_busy
                        else R.string.assistant_scheduled_starting), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp))
                }
                if (isAssistant) ChatComposer(
                    text = draft.text,
                    saving = state.saving,
                    blocked = scheduledElsewhere,
                    compact = compactHeight,
                    maxEditorLines = maxEditorLines,
                    onTextChange = { draft.text = it },
                    attachments = draft.attachments,
                    isImportingAttachment = draft.imports > 0,
                    onPickImages = {
                        pickAttachments(R.string.composer_image_picker_unavailable) {
                            imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        }
                    },
                    onPickFiles = {
                        pickAttachments(R.string.composer_file_picker_unavailable) {
                            filePicker.launch(arrayOf("*/*"))
                        }
                    },
                    onTakePhoto = ::takePhoto,
                    onRemoveAttachment = { leaveEditing(); onRemoveAttachment(draft, it) },
                    onVoiceInput = { leaveEditing(); startVoiceInput() },
                    hasVoiceConfiguration = speechConfig.asr.provider != AsrProvider.DISABLED,
                    onOpenSpeech = { leaveEditing(); onOpenSpeech() },
                    onOpenSkills = { leaveEditing(); onOpenSkills() },
                    activePreset = state.activePreset,
                    reasoningLevel = state.activeReasoningLevel,
                    approvalMode = state.activeApprovalMode,
                    contextUsage = contextUsage,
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
                val hasEarlierTurns = remember(state.messages) {
                    val history = HistoryProjector.activeSlice(state.messages)
                    history.indexOfLast { it.role == MessageRole.USER } > history.indexOfFirst(HistoryProjector::isRecord)
                }
                ContextUsageSheet(
                    contextUsage = contextUsage,
                    cache = remember(state.messages) { conversationCache(state.messages) },
                    inputLimit = contextLimit,
                    trigger = contextTrigger,
                    activePreset = activePreset,
                    separatePreset = separatePreset,
                    followsChatModel = compactionPresetId == null,
                    canCompact = canSubmit && hasEarlierTurns,
                    autoPercent = autoPercent,
                    onChooseThreshold = onChooseThreshold,
                    isCompacting = state.isCompacting,
                    isGenerating = state.isGenerating,
                    onChooseModel = { showCompactionModelPicker = true },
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
    if (branchTarget != null && isAssistant) {
        val editing = editingMessage != null
        val replaceHere = !editing && latestReplaceable == branchTarget.id
        val usesTools = remember(state.messages, branchTarget.id) {
            state.messages.asSequence().dropWhile { it.id != branchTarget.id }.drop(1)
                .takeWhile { it.role != MessageRole.USER }.any { it.toolCalls.isNotEmpty() }
        }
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
            dismissButton = { TextButton(onClick = { discard = false }) { Text("继续编辑") } },
            confirmButton = { TextButton(onClick = close) { Text("放弃修改") } },
        ) else AlertDialog(
            onDismissRequest = requestClose,
            title = { Text(if (editing) stringResource(R.string.assistant_edit_resubmit) else "重新回答？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (editing) OutlinedTextField(value = editDraft, onValueChange = { editDraft = it },
                        readOnly = draft.saving, label = { Text("修改提问") },
                        modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8)
                    else Text(branchTarget.content.ifBlank { "附件消息" }, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (branchTarget.attachments.isNotEmpty()) {
                        Text("附件：" + branchTarget.attachments.joinToString("、") { it.name })
                    }
                    Text(if (replaceHere) "原回答将保存在「旧回复」中。" else stringResource(R.string.assistant_edit_resubmit_hint))
                    if (usesTools && replaceHere) Text("已执行的操作不会撤销，可能再次执行。")
                    draft.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                Button(enabled = canSubmit && (if (editing) editDraft.isNotBlank() else replaceHere), onClick = {
                    // Resubmit within this assistant; the original message is not replaced.
                    if (replaceHere) {
                        onRegenerateHere(branchTarget.id, state.messages.last().id)
                        regenerate = null
                    } else if (editing) {
                        onResubmit(branchTarget.id, editDraft, close)
                    }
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
                    val preview = timeline.deliveredBody(target) ?: target.content
                    Text(preview.ifBlank { target.attachments.joinToString("、") { it.name } }, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    if (target.toolCalls.isNotEmpty()) Text("关联记录一并删除，已执行的操作不会撤销。")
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
internal fun FloatingTopBar(
    onCommunications: (() -> Unit)?,
    title: String,
    assistant: Boolean,
    activity: AssistantActivity?,
    onOpenActivity: (() -> Unit)?,
    compact: Boolean,
    onOpenDrawer: () -> Unit,
    onWorkspaceClick: (() -> Unit)? = null,
    status: (@Composable () -> Unit)? = null,
    actions: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = if (compact) 0.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onOpenDrawer, modifier = Modifier.size(ChatTouchTarget)) {
            if (assistant) Icon(Icons.Rounded.Menu, contentDescription = "打开菜单")
            else Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.task_journal_back))
        }
        if (assistant) {
            IconButton(onClick = { onCommunications?.invoke() }, enabled = onCommunications != null, modifier = Modifier.size(ChatTouchTarget)) {
                Icon(Icons.Rounded.Forum, contentDescription = stringResource(R.string.communication_title))
            }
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
            val statusLine: @Composable () -> Unit = {
                if (status != null) status()
                else if (assistant || activity != null) AssistantWorkStatus(activity, maxLines = if (compact) 1 else 2)
                else Text(stringResource(R.string.task_journal_caption), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (onOpenActivity != null) {
                Row(Modifier.clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.local_tasks_open_result), onClick = onOpenActivity)
                    .heightIn(min = ChatTouchTarget), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f, fill = false)) { statusLine() }
                    Icon(Icons.Rounded.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else statusLine()
        }
        if (actions != null) actions() else if (assistant && onWorkspaceClick != null) {
            Spacer(Modifier.width(ChatTouchTarget))
            IconButton(onClick = onWorkspaceClick, modifier = Modifier.size(ChatTouchTarget)) {
                Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.assistant_open_files, title))
            }
        } else Spacer(Modifier.size(ChatTouchTarget))
    }
}

@Composable
private fun MessageActions(expanded: Boolean, canDelete: Boolean, onDelete: () -> Unit, content: @Composable () -> Unit) {
    val requester = remember { BringIntoViewRequester() }
    AnimatedVisibility(expanded, enter = fadeIn(tween(120)), exit = fadeOut(tween(90))) {
        FlowRow(Modifier.bringIntoViewRequester(requester)) {
            content()
            if (canDelete) DalappIconButton(Icons.Rounded.DeleteOutline, "删除消息", onDelete)
        }
        if (expanded) LaunchedEffect(requester) { requester.bringIntoView() }
    }
}

@Composable
internal fun CopyMessageAction(text: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(text) { mutableStateOf(false) }
    if (copied) LaunchedEffect(Unit) {
        delay(1400)
        copied = false
    }
    DalappIconButton(
        if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
        if (copied) "已复制" else "复制",
        onClick = {
            clipboard.setText(AnnotatedString(text))
            copied = true
        },
    )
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
    val source = message.delegationSource
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (source == null) Alignment.End else Alignment.Start,
    ) {
        val hasText = message.content.isNotBlank()
        if (message.attachments.isNotEmpty()) {
            val attachmentTap = if (!hasText && (canBranch || canDelete)) {
                Modifier.clickable(onClickLabel = stringResource(R.string.chat_message_actions), onClick = onToggleActions)
            } else Modifier
            Box(attachmentTap) { ChatAttachments(message.attachments, alignEnd = source == null) }
            if (hasText) Spacer(Modifier.height(6.dp))
        }
        if (hasText) {
            if (source == null) UserMessageBubble(text = message.content, onClick = onToggleActions)
            else DelegatedMessageBubble(message.content, source, onClick = onToggleActions)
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

        MessageActions(actionsExpanded, canDelete, onDelete) {
            if (hasText) CopyMessageAction(message.content)
            if (canBranch) DalappIconButton(Icons.Rounded.Edit, "编辑", onEdit)
            if (canTranslate && hasText) DalappIconButton(Icons.Rounded.Translate, "翻译", onTranslate)
        }
    }
}

@Composable
internal fun AssistantMessageBody(
    message: AgentMessage,
    deliveredBody: String?,
    retry: ChatRetry?,
    toolContent: @Composable () -> Unit,
    onToggleActions: () -> Unit,
    streaming: Boolean = message.isStreaming,
) {
    val hasDeliveredBody = deliveredBody != null
    val effectiveText = deliveredBody ?: message.content
    Column(modifier = Modifier.fillMaxWidth()) {
        // 思考折叠卡
        if (message.thoughts.isNotEmpty() && (!message.isToolOnly || hasDeliveredBody)) {
            ThoughtCard(
                text = message.thoughts.joinToString("\n\n") { it.text },
                streaming = streaming,
                key = message.id,
            )
            Spacer(Modifier.height(8.dp))
        }

        toolContent()

        if (hasDeliveredBody && message.content.isNotBlank()) {
            MarkdownText(markdown = message.content, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
        }
        // 轻点展开操作栏，长按交给正文的 SelectionContainer。
        if (effectiveText.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !streaming, onClick = onToggleActions)
                    .padding(vertical = 2.dp),
            ) {
                MarkdownText(markdown = effectiveText)
            }
        } else if (streaming && message.thoughts.isEmpty() && message.toolCalls.isEmpty()) {
            if (retry == null) GeneratingIndicator()
        }
        if (streaming && retry != null && message.toolCalls.isEmpty() && message.thoughts.isEmpty()) {
            RetryIndicator(retry, hasText = message.content.isNotBlank())
        }
    }
}

@Composable
private fun AssistantBlock(
    message: AgentMessage,
    deliveredBody: String?,
    retry: ChatRetry?,
    toolContent: @Composable () -> Unit,
    canBranch: Boolean,
    canDelete: Boolean,
    canTranslate: Boolean,
    actionsExpanded: Boolean,
    isTranslating: Boolean,
    isSpeaking: Boolean,
    onToggleActions: () -> Unit,
    onSpeak: () -> Unit,
    onRegenerate: () -> Unit,
    onTranslate: () -> Unit,
    onDelete: () -> Unit,
) {
    val effectiveText = deliveredBody ?: message.content
    Column(modifier = Modifier.fillMaxWidth()) {
        AssistantMessageBody(message, deliveredBody, retry, toolContent, onToggleActions)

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

        MessageActions(actionsExpanded, canDelete, onDelete) {
            CopyMessageAction(effectiveText)
            if (canTranslate && effectiveText.isNotBlank()) DalappIconButton(Icons.Rounded.Translate, "翻译", onTranslate)
            DalappIconButton(
                if (isSpeaking) Icons.Rounded.StopCircle else Icons.Rounded.VolumeUp,
                if (isSpeaking) "停止朗读" else "朗读",
                onSpeak,
            )
            if (canBranch) DalappIconButton(Icons.Rounded.Refresh, "重答", onRegenerate)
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
private fun RetryIndicator(retry: ChatRetry, hasText: Boolean) {
    fun remaining() = (retry.retryAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
    var ms by remember(retry) { mutableStateOf(remaining()) }
    LaunchedEffect(retry) {
        while (ms > 0) {
            delay(minOf(ms, 1000))
            ms = remaining()
        }
    }
    if (hasText && ms == 0L) return
    val event = retry.event
    val reason = when (event.status) {
        null -> event.issue?.label ?: "连接失败"
        429 -> "请求过多"
        else -> "服务异常（${event.status}）"
    }
    val operation = if (event.continuing) "续写" else "重试"
    val action = if (ms > 0) "${(ms + 999) / 1000} 秒后$operation" else "正在$operation"
    GeneratingIndicator("$reason · $action ${event.attempt}/${event.limit}")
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
        val headline = message.content.substringBefore('\n').takeIf { it.startsWith("回复中断，已自动重试 ") }
        ChatNotice(text = headline ?: "回复中断", isError = true)
        FlowRow {
            if (question != null) {
                TextButton(onClick = { onRetry(question) }) { Text("重试") }
                if (question.content.isNotBlank()) TextButton(onClick = { onEdit(question) }) { Text("修改提问") }
            }
            TextButton(onClick = { details = !details }) { Text(if (details) "收起详情" else "查看详情") }
        }
        if (details) SelectionContainer {
            Text(if (headline == null) message.content else message.content.substringAfter('\n'), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Both hosts present the exact prepared action; only the host owns the approval response. */
@Composable
internal fun ToolApprovalInlineCard(
    approvalKey: Any,
    call: com.henry.dalapp.agent.ToolCall,
    preview: kotlinx.serialization.json.JsonObject?,
    hostedTarget: String? = null,
    compact: Boolean,
    onOpenDetails: () -> Unit,
    onApprove: () -> Unit,
    onDecline: () -> Unit,
) {
    val args = remember(call) { call.argumentsJson.toolJson() }
    val memory = memoryScope(call.name, args, preview)
    val target = remember(call.name, args, preview) { workspaceToolTarget(call.name, args, preview) }
    val workspaceLabel = hostedTarget ?: target?.label() ?: if (isWorkspaceTool(call.name) && memory == null) {
        stringResource(R.string.tool_workspace_unrecorded)
    } else null
    val action = toolAction(call.name, memory)
    val proposal = remember(call) { skillProposal(call) }
    val profile = preview?.takeIf { call.name == UpdateProfileTool.TOOL_NAME }
    val delegation = (preview ?: args)?.takeIf { call.name == DELEGATE_TASK_TOOL }
    val file = remember(call, args, preview) { args?.let { fileApprovalPreview(call.name, it, preview) } }
    val shell = call.name == ToolNames.SHELL
    val title = when {
        proposal != null -> stringResource(if (proposal.update) R.string.skill_confirm_update else R.string.skill_confirm_new, proposal.name)
        delegation?.text("targetName") != null -> stringResource(R.string.assistant_delegate_confirm_title, delegation.text("targetName").orEmpty())
        workspaceLabel != null -> stringResource(R.string.tool_action_workspace, action, workspaceLabel)
        else -> action
    }
    val detail = when {
        call.name == com.henry.dalapp.tasks.SCHEDULE_TASK && preview != null -> taskChangePreview(preview)
        delegation != null -> listOfNotNull(
            when (delegation.text("approval")) {
                ApprovalMode.AUTO.name.lowercase() -> stringResource(R.string.assistant_delegate_confirm_auto)
                ApprovalMode.ASK.name.lowercase() -> stringResource(R.string.assistant_delegate_confirm_ask)
                else -> null
            },
            stringResource(if (delegation.flag(com.henry.dalapp.agent.RESUME_ON_COMPLETION))
                R.string.assistant_delegate_resume else R.string.assistant_delegate_collect),
            delegation.text("title")?.let { stringResource(R.string.assistant_delegate_confirm_task, it) },
            delegation.text("task"),
        ).joinToString("\n\n")
        profile != null -> stringResource(R.string.tool_profile_confirm) + "\n\n" + profileChangesText(profile)
        proposal != null -> {
            val effect = stringResource(if (proposal.update) R.string.skill_confirm_keep else R.string.skill_confirm_off)
            "$effect\n${proposal.id} · ${proposal.description}\n\n${proposal.body}"
        }
        file != null -> {
            val lines = mutableListOf<String>()
            val folder = preview?.text("mode") == "directory"
            val move = call.name == ToolNames.MOVE
            if (file.mayOverwrite) lines += when {
                preview == null || "overwritten" !in preview -> stringResource(if (move) R.string.tool_file_move_overwrite else R.string.tool_file_write_overwrite)
                folder -> stringResource(R.string.tool_file_replace_folder, preview.number("replacedCount") ?: 0)
                move -> stringResource(R.string.tool_file_replace_target)
                preview.flag("descriptionPreserved") -> stringResource(R.string.tool_memory_replace_body)
                else -> stringResource(R.string.tool_file_replace_all)
            }
            when {
                preview?.flag("noOp") == true -> lines += stringResource(R.string.tool_file_move_unchanged)
                preview?.text("phase") == "unchanged" -> lines += stringResource(R.string.tool_file_patch_unchanged)
                move && folder -> lines += stringResource(R.string.tool_file_move_folder, preview?.number("movedCount") ?: 0)
                folder -> lines += stringResource(R.string.tool_file_delete_folder, preview?.number("removedCount") ?: 0)
                preview?.text("mode") == null && call.name == ToolNames.DELETE ->
                    lines += stringResource(R.string.tool_file_delete_warning)
            }
            for (change in file.changes) lines += change.label()
            lines.joinToString("\n").ifBlank { stringResource(R.string.tool_file_request_review) }
        }
        shell && args != null -> shellRequestText(args, preview)
        else -> call.argumentsJson
    }
    val hasFullRequest = file != null || (shell && args != null)
    val remoteReview = hostedTarget != null || target != null && target.id != LOCAL_WORKSPACE_ID
    val reviewInDialog = delegation != null || proposal != null || profile != null || remoteReview || call.name == com.henry.dalapp.tasks.SCHEDULE_TASK
    var showDetails by remember(approvalKey) { mutableStateOf(reviewInDialog) }
    var rawRequest by remember(approvalKey, showDetails) { mutableStateOf(false) }
    if (compact || reviewInDialog) {
        FilledTonalButton(onClick = { onOpenDetails(); showDetails = true }, modifier = Modifier.heightIn(min = ChatTouchTarget)) {
            Text(stringResource(R.string.tool_file_waiting, title), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            ToolApprovalCard(title, detail, onApprove, onDecline, modifier = Modifier)
            if (hasFullRequest) TextButton(onClick = { onOpenDetails(); showDetails = true }) {
                Text(stringResource(R.string.tool_file_full_request))
            }
        }
    }
    if (showDetails) {
        AlertDialog(
            onDismissRequest = { showDetails = false },
            title = { Text(if (remoteReview && delegation == null) action else title) },
            text = {
                if (!hasFullRequest || args == null) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (remoteReview && workspaceLabel != null) Text(workspaceLabel)
                        Text(detail)
                    }
                } else {
                    Column {
                        TextButton(onClick = { rawRequest = !rawRequest }) {
                            Text(stringResource(if (rawRequest) R.string.tool_formatted else R.string.tool_raw))
                        }
                        SelectionContainer {
                            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                if (remoteReview && workspaceLabel != null) Text(workspaceLabel, fontWeight = FontWeight.SemiBold)
                                if (rawRequest) Text(call.argumentsJson)
                                else {
                                    Text(detail)
                                    if (file != null) {
                                        fileRequestText(call.name, args, includePaths = false)
                                            ?.takeIf { it.isNotBlank() }?.let { Text(it) }
                                    }
                                }
                            }
                        }
                    }
                }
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
            DalappIconButton(Icons.Rounded.Settings, stringResource(R.string.context_manage_models),
                onClick = { finishSearch(); onManagePresets() })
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
                    if (onFollowChat == null) "尚未添加模型"
                    else stringResource(R.string.context_no_separate_models)
                } else {
                    "没有匹配的模型"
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
                            if (profile.provider.label != profile.effectiveName()) Text(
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
