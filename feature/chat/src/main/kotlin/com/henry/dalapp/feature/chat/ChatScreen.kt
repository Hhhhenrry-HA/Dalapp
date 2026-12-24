package com.henry.dalapp.feature.chat

import com.henry.dalapp.designsystem.R as DesignR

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
import com.henry.dalapp.ui.markdown.CopyFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.writtenText
import com.henry.dalapp.agent.ContextBudget
import com.henry.dalapp.agent.HistoryProjector
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.UpdateProfileTool
import com.henry.dalapp.ui.markdown.MarkdownText
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.animateColorAsState
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.env.LOCAL_WORKSPACE_ID
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.media.GallerySaver
import com.henry.dalapp.feature.chat.browser.BrowserChat
import com.henry.dalapp.feature.chat.browser.BrowserEntry
import com.henry.dalapp.feature.chat.browser.BrowserHost
import com.henry.dalapp.feature.chat.browser.BrowserWindow
import com.henry.dalapp.ui.components.ChatAvatar
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.unit.Dp
import com.henry.dalapp.ui.components.DalappSpacing
import kotlinx.coroutines.delay

private val ChatContentMaxWidth = DalappSpacing.ContentMaxWidth
private val ChatPageGutter = DalappSpacing.Page
private val ChatTouchTarget = DalappSpacing.TouchTarget

internal fun chatHeaderPadding(compact: Boolean) = if (compact) 0.dp else 2.dp

// 委托同样开启新一轮；取到它时不能回退到更早的主人消息。
private fun List<AgentMessage>.ownerQuestionBefore(index: Int): AgentMessage? =
    subList(0, index).lastOrNull { it.role == MessageRole.USER }?.takeIf { it.delegationSource == null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    communications: LocalChat,
    state: ChatUiState,
    onBack: () -> Unit,
    onCreateAssistant: () -> Unit,
    onSend: (ChatDraft) -> Unit,
    onStop: () -> Unit,
    onSelectPreset: (ModelPreset) -> Unit,
    onSetReasoningLevel: (ReasoningLevel) -> Unit,
    onSetApprovalMode: (ApprovalMode) -> Unit,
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
    onClearHistory: (String, String) -> Unit,
    onDismissError: () -> Unit,
    onOpenWorkspace: () -> Unit,
    onOpenPresets: () -> Unit,
    onFinishVoice: (ChatDraft, String) -> Unit,
    onRemoveAttachment: (ChatDraft, String) -> Unit,
    initialMessageId: String?,
    onInitialMessageConsumed: () -> Unit,
    onShowMessage: (String) -> Unit,
    onSaveImage: (MessageAttachment) -> Unit,
    onOpenAssistantTasks: (() -> Unit)? = null,
    onSearchAssistantMessages: (() -> Unit)? = null,
    unreadElsewhere: Int = 0,
    onReadThrough: (String) -> Unit = {},
    onProfile: (() -> Unit)? = null,
    taskReceipt: (@Composable () -> Unit)? = null,
    portraitRepository: com.henry.dalapp.storage.DalappRepository? = null,
) {
    val conversation = state.currentConversation
    if (conversation == null) {
        SelectAssistantPrompt(onBack, onCreateAssistant)
        return
    }
    val isAssistant = conversation.isAssistant
    val pending by communications.pendingDelegationContinuations.collectAsStateWithLifecycle()
    var showLogs by remember(conversation.id) { mutableStateOf(false) }
    if (showLogs) key(conversation.id) {
        CommunicationsDialog(conversation.title, { communications.received(conversation.id) },
            { communications.communication(conversation.id, it) }) { showLogs = false }
    }
    val currentActivity = state.activities[conversation.id]
    val scheduledElsewhere = isAssistant && currentActivity?.scheduled == true &&
        currentActivity.conversationId != conversation.id
    val draft = state.media.draft
    val audio = LocalVoiceMessages.current?.output
    val activePreset = state.activePreset?.copy(reasoningLevel = state.activeReasoningLevel)
    val draftCost = remember(activePreset, draft.text, draft.attachments) {
        draftInputCost(activePreset, draft.text, draft.attachments, hosted = false)
    }
    val contextUsage = state.contextUsage.withDraft(draftCost, emptyHistory = state.ready && !state.isGenerating &&
        state.messages.isEmpty() && draft.text.isBlank() && draft.attachments.isEmpty())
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
    val referenceProduct: ((String) -> Unit)? = if (canSubmit && draft.owner == conversation.id && !draft.saving) draft::insert else null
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
    fun leaveThen(action: (() -> Unit)?): (() -> Unit)? = action?.let { { leaveEditing(); it() } }
    var expandedActionMessageId by remember(draft) { mutableStateOf<String?>(null) }
    var showContextSheet by remember(draft) { mutableStateOf(false) }
    var contextPage by remember(draft) { mutableStateOf(ContextPage.MAIN) }
    val openChatModels = { leaveEditing(); contextPage = ContextPage.CHAT_MODEL; showContextSheet = true }
    var editingMessage by remember(draft) { mutableStateOf<AgentMessage?>(null) }

    BackHandler(enabled = expandedActionMessageId != null && !showContextSheet && editingMessage == null) {
        expandedActionMessageId = null
    }

    val context = LocalContext.current
    val media = rememberComposerMedia(
        owner = draft, ownerId = conversation.id, speech = speech,
        canEdit = { isAssistant && !draft.saving && communications.isSelected(conversation.id) },
        leaveEditing = leaveEditing,
        onSpeech = { spoken -> onFinishVoice(draft, spoken) },
        onError = onShowMessage,
    )
    val systemDrafts by communications.systemDrafts.collectAsStateWithLifecycle()
    val offered = draft.owner?.let { systemDrafts[it] }
    LaunchedEffect(offered?.id, state.ready, draft.saving, speech.ready) {
        if (offered == null || offered.action == "compose" || !state.ready || draft.saving || !communications.isSelected(offered.target) ||
            (offered.action == "voice" && !speech.ready)) return@LaunchedEffect
        val accepted = communications.consumeSystemDraft(offered.target, offered.id) ?: return@LaunchedEffect
        media.runAction(accepted.action)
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

    val draftCommitted = rememberDraftCommitted(state.messages, state.streamingMessage?.id)
    val timeline = rememberTranscript(state.messages, state.streamingMessage.takeUnless { draftCommitted })
    val displayMessages = timeline.rows
    val delegationSnapshot = remember(conversation.id, state.delegations, state.activities) {
        DelegationSnapshot(conversation.id, state.delegations, state.activities)
    }

    val browserChat = BrowserChat.Private(conversation.id)
    val recording = speech.inputInProgress()
    val committedTail = remember(state.messages, isAssistant) {
        if (isAssistant) timeline.formalTail(state.messages) else null
    }
    val navigation = rememberMessageNavigation(
        conversationId = state.currentConversation?.id,
        timeline = timeline,
        positions = readingPositions,
        turnFinished = state.runId == null,
        searchMessageId = initialMessageId,
        onSearchLanded = onInitialMessageConsumed,
        committedTail = committedTail,
        historyReady = state.ready,
        transcriptVisible = state.ready && BrowserHost.shown(browserChat) == null && !showLogs &&
            !showContextSheet && editingMessage == null && deleting == null && regenerate == null,
        hasFooter = taskReceipt != null,
        onReadThrough = onReadThrough,
    )

    val phoneLabel = stringResource(R.string.chat_friend_photo_phone)
    val photoTargets = if (isAssistant && portraitRepository != null)
        listOf(FriendPhotoTarget(conversation.id, conversation.title, phoneLabel)) else emptyList()
    FriendPhotoHost(conversation.id, photoTargets, repository = portraitRepository) { BrowserWindow(browserChat.takeIf { isAssistant }) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val compactHeight = maxHeight < 440.dp
            val composerHeight = chatComposerHeight(maxHeight, state.pendingApproval != null)
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .padding(horizontal = ChatPageGutter)
                    .widthIn(max = ChatContentMaxWidth)
                    .fillMaxWidth(),
            ) {
                run {
                    FloatingTopBar(
                        onCommunications = { showLogs = true },
                        title = conversation.title,
                        assistant = isAssistant,
                        activity = currentActivity,
                        compact = compactHeight,
                        onBack = { leaveEditing(); onBack() },
                        unreadElsewhere = unreadElsewhere,
                        onWorkspaceClick = { leaveEditing(); onOpenWorkspace() },
                        assistantActions = AssistantTopBarActions(
                            onOpenActivity = currentActivity?.conversationId?.takeIf { it != conversation.id }?.let { id ->
                                { leaveEditing(); onOpenConversation(id) }
                            },
                            onProfile = leaveThen(onProfile),
                            settings = ChatQuickSettings(
                                model = state.activePreset?.name,
                                onModel = { leaveEditing(); showContextSheet = true },
                                approvalMode = state.activeApprovalMode,
                                onApproval = onSetApprovalMode,
                                leaveEditing = leaveEditing,
                            ),
                            onTasks = leaveThen(onOpenAssistantTasks),
                            onSearch = leaveThen(onSearchAssistantMessages),
                        ),
                        assistantKey = conversation.id,
                    )
                }

                if (isAssistant) BrowserEntry(browserChat, leaveEditing)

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
                        if (displayMessages.isEmpty() && isAssistant && taskReceipt == null) {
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
                                itemsIndexed(displayMessages, key = { _, m -> m.id },
                                    contentType = { _, m -> committedTail?.takeIf { it.rowId == m.id } }) { index, msg ->
                                  val highlightColor by animateColorAsState(
                                      if (navigation.highlightedMessageId == msg.id) MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f) else Color.Transparent,
                                      label = "jumpHighlight",
                                  )
                                  Box(Modifier.background(highlightColor, RoundedCornerShape(16.dp))) {
                                    val activity = remember(timeline.activityKey(msg.id), msg.id, state.isGenerating, state.runningTools, state.pendingApproval) {
                                        timeline.activity(msg, state.isGenerating, state.runningTools, state.pendingApproval?.call?.wireId())
                                    }
                                    val prelude = timeline.prelude(msg)
                                    ConversationIdentity(
                                        own = msg.role == MessageRole.USER && msg.delegationSource == null,
                                        personKey = if (msg.role == MessageRole.ASSISTANT && isAssistant && prelude == null) conversation.id else null,
                                        personName = conversation.title, body = timeline.deliveredBody(msg) ?: msg.content,
                                        spaciousBody = msg.toolCalls.isNotEmpty() || msg.attachments.isNotEmpty(),
                                        onProfile = leaveThen(onProfile),
                                    ) {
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

                                        MessageRole.ASSISTANT -> {
                                            AssistantBlock(
                                            message = msg,
                                            deliveredBody = timeline.deliveredBody(msg),
                                            retry = state.retry.takeIf { msg.isStreaming },
                                            toolContent = {
                                                val projected = remember(activity) { DelegationActivity(activity) }
                                                projected.otherTools?.let { ToolActivityBar(it, saveImage, state.workspaceStatus?.rootPath, referenceProduct) }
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
                                            onSpeak = { if (audio != null) speech.toggleVisible(audio, conversation.id,
                                                msg.writtenForSpeech(conversation.id.takeIf { isAssistant }, timeline.deliveredBody(msg))) },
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
                                            if (msg.expression == null) ChatAttachments(
                                                msg.attachments.filter { it.kind == com.henry.dalapp.agent.AttachmentKind.IMAGE },
                                                onSaveImage = saveImage,
                                            )
                                        }

                                        MessageRole.CHECKPOINT -> CheckpointDividerCard(message = msg)

                                        MessageRole.NOTICE -> {
                                            val question = if (msg.isError && index == displayMessages.lastIndex) {
                                                displayMessages.ownerQuestionBefore(index)
                                            } else null
                                            NoticeBanner(msg, if (canSubmit && question?.id == latestReplaceable) question else null,
                                                onRetry = { regenerate = it },
                                                onEdit = { editingMessage = it })
                                        }

                                        MessageRole.TOOL -> ToolActivityBar(
                                            activity = requireNotNull(activity),
                                            workspaceRoot = state.workspaceStatus?.rootPath,
                                            onSaveImage = saveImage,
                                            onReference = referenceProduct,
                                        )
                                    }
                                    }
                                  }
                                }
                                if (taskReceipt != null) item(key = ChatTaskReceiptKey) { taskReceipt() }
                            }
                            MessageNavigation(navigation, Modifier.align(Alignment.BottomCenter))
                        }
                    }
                }

                ChatDock(notices = {
                ContinuationBar(pending[conversation.id].orEmpty().size, true) {
                    communications.cancelDelegationContinuations(conversation.id)
                }
                // 3. 非阻断工具审批条（挂起时贴在输入坞上方）
                AnimatedVisibility(visible = state.pendingApproval != null) {
                    state.pendingApproval?.let { approval -> key(conversation.id) {
                        ToolApprovalInlineCard(
                            approvalKey = approval, call = approval.call, preview = approval.preview,
                            requester = when (approval.call.name) {
                                UpdateProfileTool.TOOL_NAME -> conversation.title
                                com.henry.dalapp.agent.SEND_EXPRESSION -> stringResource(R.string.hosted_chat_status,
                                    stringResource(R.string.chat_delegation_phone), conversation.title)
                                else -> null
                            },
                            compact = compactHeight, autoShow = BrowserHost.shown(browserChat) == null,
                            onOpenDetails = leaveEditing,
                            onApprove = { leaveEditing(); onResolveApproval(approval, true) },
                            onDecline = { leaveEditing(); onResolveApproval(approval, false) },
                            onRememberSite = {
                                leaveEditing()
                                approval.rememberBrowserSite = true
                                onResolveApproval(approval, true)
                            },
                        )
                    } }
                }

                if (!isAssistant && (state.isGenerating || state.isCompacting)) {
                    TextButton(onClick = onStop) { Text(stringResource(R.string.local_tasks_stop)) }
                }
                if (isAssistant) DraftImportNotice(draft, offered, { !recording && communications.canImportInto(draft) },
                    { communications.consumeSystemDraft(conversation.id, it) }) { communications.importInto(draft, it) }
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
                if (isAssistant && activePreset == null && displayMessages.isNotEmpty()) {
                    TextButton(onClick = openChatModels) {
                        Text(stringResource(R.string.composer_choose_model))
                    }
                }
                }) {
                if (isAssistant) ChatComposer(
                    text = draft.text,
                    saving = state.saving || draft.saving,
                    blocked = scheduledElsewhere || recording,
                    textHeightBudget = composerHeight,
                    onTextChange = { draft.text = it },
                    attachments = draft.attachments,
                    isImportingAttachment = draft.imports > 0,
                    media = media,
                    onRemoveAttachment = { leaveEditing(); onRemoveAttachment(draft, it) },
                    onOpenSpeech = { leaveEditing(); onOpenSpeech() },
                    onOpenSkills = { leaveEditing(); onOpenSkills() },
                    hasModel = activePreset != null,
                    context = ComposerContext(contextUsage, contextLimit, contextTrigger) { leaveEditing(); showContextSheet = true },
                    isGenerating = state.isGenerating,
                    isCompacting = state.isCompacting,
                    onSend = {
                        leaveEditing()
                        onSend(draft)
                    },
                    onStop = { leaveEditing(); onStop() },
                )
                }
            }
        }
    } }

    if (showContextSheet) {
        val closePanel = {
            contextPage = ContextPage.MAIN
            showContextSheet = false
        }
        val contextSheet = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
        val busy = state.isCompacting || state.isGenerating
        ModalBottomSheet(sheetState = contextSheet, onDismissRequest = closePanel) {
            BackHandler(enabled = contextPage != ContextPage.MAIN) {
                contextPage = if (contextPage == ContextPage.SUMMARY_MODEL) ContextPage.SETTINGS else ContextPage.MAIN
            }
            when (contextPage) {
                ContextPage.CHAT_MODEL -> ModelPickerSheet(
                    profiles = state.providerProfiles,
                    activePreset = state.activePreset,
                    onSelectPreset = {
                        onSelectPreset(it)
                        contextPage = ContextPage.MAIN
                    },
                    onManagePresets = { closePanel(); onOpenPresets() },
                    onBack = { contextPage = ContextPage.MAIN },
                )
                ContextPage.SUMMARY_MODEL -> ModelPickerSheet(
                    profiles = compactionProfiles,
                    activePreset = separatePreset,
                    onSelectPreset = {
                        onChooseCompactionPreset(it.id)
                        contextPage = ContextPage.SETTINGS
                    },
                    onManagePresets = { closePanel(); onOpenPresets() },
                    onFollowChat = {
                        onChooseCompactionPreset(null)
                        contextPage = ContextPage.SETTINGS
                    },
                    followsChatModel = compactionPresetId == null,
                    onBack = { contextPage = ContextPage.SETTINGS },
                )
                ContextPage.SETTINGS -> CompactionSettingsPage(
                    autoPercent = autoPercent,
                    onChooseThreshold = onChooseThreshold,
                    summaryModel = when {
                        compactionPresetId == null -> stringResource(R.string.context_follow_chat)
                        separatePreset == null -> stringResource(R.string.context_model_missing)
                        else -> modelLabel(separatePreset.name, separatePreset.providerName)
                    },
                    onChooseModel = { contextPage = ContextPage.SUMMARY_MODEL },
                    enabled = !busy,
                    onBack = { contextPage = ContextPage.MAIN },
                )
                ContextPage.MAIN -> {
                    val hasEarlierTurns = remember(state.messages) {
                        val history = HistoryProjector.activeSlice(state.messages)
                        history.indexOfLast { it.role == MessageRole.USER } > history.indexOfFirst(HistoryProjector::isRecord)
                    }
                    val tail = state.messages.lastOrNull()?.id.orEmpty()
                    val chatModel = state.activePreset
                    val summary = if (compactionPresetId == null) chatModel else separatePreset
                    ContextSheetContent(
                        model = ChatModelControl(
                            label = chatModel?.let { modelLabel(it.name, it.providerName) },
                            reasoning = state.activeReasoningLevel.takeIf { chatModel?.supportsReasoning == true },
                            onChoose = { contextPage = ContextPage.CHAT_MODEL },
                            onReasoning = onSetReasoningLevel,
                        ),
                        contextUsage = contextUsage,
                        inputLimit = contextLimit,
                        trigger = contextTrigger,
                        cache = state.committedUsage.cache?.total,
                        canCompact = canSubmit && hasEarlierTurns,
                        compactModel = summary?.let { modelLabel(it.name, it.providerName) },
                        isCompacting = state.isCompacting,
                        isGenerating = state.isGenerating,
                        onCompact = onCompactContext,
                        onStop = onStop,
                        onCompactionSettings = { contextPage = ContextPage.SETTINGS },
                        clear = if (!isAssistant) null else ClearHistoryAction(conversation.id, conversation.title, tail,
                            enabled = !state.saving && !draft.saving && !scheduledElsewhere) {
                            closePanel()
                            onClearHistory(conversation.id, tail)
                        },
                    )
                }
            }
        }
    }

    if (isAssistant) MessageChangeDialogs(editingMessage, regenerate, deleting, state.messages, latestReplaceable,
        canSubmit, draft.saving, draft.error, timeline::deliveredBody, onRegenerateHere, onResubmit, onDeleteMessage,
        onClose = { editingMessage = null; regenerate = null; deleting = null })
}

@Composable
internal fun MessageChangeDialogs(
    editingMessage: AgentMessage?, regenerate: AgentMessage?, deleting: AgentMessage?, messages: List<AgentMessage>,
    latestReplaceable: String?, canSubmit: Boolean, saving: Boolean, error: String?, deliveredBody: (AgentMessage) -> String?,
    onRegenerateHere: (String, String) -> Unit, onResubmit: (String, String, () -> Unit) -> Unit,
    onDeleteMessage: (String) -> Unit, onClose: () -> Unit,
) {
    val branchTarget = editingMessage ?: regenerate
    if (branchTarget != null) {
        var editDraft by remember(branchTarget.id) { mutableStateOf(branchTarget.content) }
        val editing = editingMessage != null
        val replaceHere = !editing && latestReplaceable == branchTarget.id
        val usesTools = remember(messages, branchTarget.id) {
            messages.asSequence().dropWhile { it.id != branchTarget.id }.drop(1)
                .takeWhile { it.role != MessageRole.USER }.any { it.toolCalls.isNotEmpty() }
        }
        var discard by remember(branchTarget.id) { mutableStateOf(false) }
        val close = onClose
        val requestClose = {
            if (!saving) {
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
                        readOnly = saving, label = { Text("修改提问") },
                        modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8)
                    else Text(branchTarget.content.ifBlank { "附件消息" }, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (branchTarget.attachments.isNotEmpty()) {
                        Text("附件：" + branchTarget.attachments.joinToString("、") { it.name })
                    }
                    Text(if (replaceHere) "原回答将保存在「旧回复」中。" else stringResource(R.string.assistant_edit_resubmit_hint))
                    if (usesTools && replaceHere) Text("已执行的操作不会撤销，可能再次执行。")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                Button(enabled = canSubmit && (if (editing) editDraft.isNotBlank() else replaceHere), onClick = {
                    // Resubmit within this assistant; the original message is not replaced.
                    if (replaceHere) {
                        onRegenerateHere(branchTarget.id, messages.last().id)
                        onClose()
                    } else if (editing) {
                        onResubmit(branchTarget.id, editDraft, close)
                    }
                }) { Text(if (editing) "发送" else "重答") }
            },
            dismissButton = { TextButton(onClick = requestClose, enabled = !saving) { Text("取消") } },
        )
    }
    deleting?.let { target ->
        AlertDialog(
            onDismissRequest = { onClose() },
            title = { Text("删除这条消息？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val preview = deliveredBody(target) ?: target.content
                    Text(preview.ifBlank { target.attachments.joinToString("、") { it.name } }, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    if (target.toolCalls.isNotEmpty()) Text("关联记录一并删除，已执行的操作不会撤销。")
                }
            },
            confirmButton = { TextButton(onClick = { onClose(); onDeleteMessage(target.id) }) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            } },
            dismissButton = { TextButton(onClick = { onClose() }) { Text("取消") } },
        )
    }
}

/** Keep the name and its short status together, reserving room for both at large font scales. */
@Composable
internal fun ChatHeading(
    title: String,
    status: String,
    modifier: Modifier,
    actionLabel: String,
    onClick: (() -> Unit)?,
) {
    val action = if (onClick == null) Modifier else Modifier.clip(RoundedCornerShape(12.dp))
        .clickable(role = Role.Button, onClickLabel = actionLabel, onClick = onClick)
    BoxWithConstraints(modifier.heightIn(min = ChatTouchTarget).then(action), contentAlignment = Alignment.CenterStart) {
        val statusLimit = maxWidth * 0.56f
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("·", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelMedium)
            Text(status, Modifier.widthIn(max = statusLimit), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun FloatingTopBar(
    onCommunications: (() -> Unit)?,
    title: String,
    assistant: Boolean,
    activity: AssistantActivity?,
    compact: Boolean,
    onBack: () -> Unit,
    unreadElsewhere: Int = 0,
    onWorkspaceClick: (() -> Unit)? = null,
    presence: AssistantPresence = AssistantPresence.local(activity),
    assistantActions: AssistantTopBarActions = AssistantTopBarActions(),
    assistantKey: String = title,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = if (assistant || compact) chatHeaderPadding(compact) else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChatBackButton(onBack, unreadElsewhere, ChatTouchTarget)
        if (assistant) {
            ChatHeading(title, stringResource(presence.label), Modifier.weight(1f),
                stringResource(R.string.chat_profile), assistantActions.onProfile)
        } else Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (activity != null) AssistantWorkStatus(activity, maxLines = if (compact) 1 else 2)
            else Text(stringResource(R.string.task_journal_caption), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (assistant) key(assistantKey) {
            AssistantTopBarRight(ChatTouchTarget, onWorkspaceClick, onCommunications, assistantActions)
        } else Spacer(Modifier.size(ChatTouchTarget))
    }
}

internal fun chatComposerHeight(available: Dp, hasApproval: Boolean): Dp =
    (available - if (hasApproval) 224.dp else 160.dp).coerceAtLeast(48.dp)

/** An identity rail for short turns; reports, tool timelines and media retain the full reading measure. */
@Composable
internal fun ConversationIdentity(
    own: Boolean,
    personKey: String?,
    personName: String,
    body: String,
    spaciousBody: Boolean,
    onProfile: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    if (!own && personKey == null || body.isBlank() && !spaciousBody) {
        content()
        return
    }
    val name = if (own) stringResource(R.string.chat_self_name) else personName
    val avatarKey = if (own) "self" else requireNotNull(personKey)
    val avatarAction = if (!own && onProfile != null) Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onProfile) else Modifier
    val spacious = spaciousBody || body.length > 160 || body.count { it == '\n' } >= 3 || "```" in body
    if (spacious) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = if (own) Alignment.End else Alignment.Start) {
            Row(avatarAction.padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChatAvatar(avatarKey, name, Modifier.size(28.dp))
                Text(name, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            content()
        }
    } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!own) ChatAvatar(avatarKey, name, avatarAction.size(32.dp))
        Box(Modifier.weight(1f)) { content() }
        if (own) ChatAvatar(avatarKey, name, Modifier.size(32.dp))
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
    CopyFeedback(text) { copied, copy ->
        DalappIconButton(
            if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            if (copied) "已复制" else "复制",
            onClick = copy,
        )
    }
}

@Composable
internal fun UserBubble(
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
            ChatAttachments(
                message.attachments,
                alignEnd = source == null,
                onLongClick = if (!hasText && (canBranch || canDelete)) onToggleActions else null,
                received = source != null,
            )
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
        if (message.expression != null) {
            OrderedReply(checkNotNull(message.expression), message.content, message.attachments, streaming, onToggleActions)
        } else if (effectiveText.isNotBlank()) {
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
internal fun AssistantBlock(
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
    val effectiveText = deliveredBody ?: message.writtenText()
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
            if (effectiveText.isNotBlank()) CopyMessageAction(effectiveText)
            if (canTranslate && effectiveText.isNotBlank()) DalappIconButton(Icons.Rounded.Translate, "翻译", onTranslate)
            if (message.writtenForSpeech(owner = null, legacyDelivery = deliveredBody) != null) MessageReadAction(isSpeaking, onSpeak)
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
    val status = event.status
    val reason = when (status) {
        null -> event.issue?.label ?: stringResource(R.string.retry_connection_failed)
        429 -> stringResource(R.string.retry_rate_limited)
        else -> stringResource(R.string.retry_service_error, status)
    }
    val action = when {
        ms > 0 -> stringResource(if (event.continuing) R.string.retry_waiting_continue else R.string.retry_waiting, ((ms + 999) / 1000).toInt())
        else -> stringResource(if (event.continuing) R.string.retry_now_continue else R.string.retry_now)
    }
    GeneratingIndicator(stringResource(R.string.retry_status, reason, action, event.attempt, event.limit))
}

@Composable
internal fun NoticeBanner(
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

@Composable
internal fun ApprovalReviewButton(title: String, requester: String?, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, modifier = Modifier.heightIn(min = ChatTouchTarget)) {
        Column {
            Text(stringResource(DesignR.string.status_waiting_for_you_topic, title), maxLines = if (requester == null) 2 else 1,
                overflow = TextOverflow.Ellipsis)
            if (requester != null) Text(requester, style = MaterialTheme.typography.labelMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    requester: String? = null,
    onRememberSite: (() -> Unit)? = null,
    autoShow: Boolean = true,
    groupMembers: List<com.henry.dalapp.agent.GroupMember> = emptyList(),
    speakerId: String? = null,
) {
    if (call.name == com.henry.dalapp.agent.SEND_EXPRESSION) {
        key(approvalKey) {
            ExpressionReview(preview, groupMembers, speakerId, hostedTarget, requester, autoShow, onOpenDetails, onApprove, onDecline)
        }
        return
    }
    val args = remember(call) { call.argumentsJson.toolJson() }
    val memory = memoryScope(call.name, args, preview)
    val target = remember(call.name, args, preview) { workspaceToolTarget(call.name, args, preview) }
    val workspaceLabel = hostedTarget ?: target?.label() ?: if (isWorkspaceTool(call.name) && memory == null) {
        stringResource(R.string.tool_workspace_unrecorded)
    } else null
    val action = toolAction(call.name, memory)
    val proposal = remember(call) {
        if (call.name == com.henry.dalapp.agent.SKILL_SAVE_TOOL_NAME && args != null)
            com.henry.dalapp.agent.SkillProposal.parse(args)?.document else null
    }
    val profile = remember(call.name, preview) {
        if (call.name == UpdateProfileTool.TOOL_NAME) profileChangePreview(preview) else null
    }
    val delegation = (preview ?: args)?.takeIf { call.name == DELEGATE_TASK_TOOL }
    val file = remember(call, args, preview) { args?.let { fileApprovalPreview(call.name, it, preview) } }
    val shell = call.name == ToolNames.SHELL
    val title = when {
        proposal != null -> stringResource(if (proposal.enabled) R.string.skill_confirm_update else R.string.skill_confirm_new, proposal.name)
        delegation?.text("targetName") != null -> stringResource(R.string.assistant_delegate_confirm_title, delegation.text("targetName").orEmpty())
        workspaceLabel != null -> stringResource(R.string.tool_action_workspace, action, workspaceLabel)
        else -> action
    }
    val browser = preview?.takeIf { com.henry.dalapp.feature.chat.browser.BrowserOp.named(call.name) != null }
    val detail = when {
        call.name == com.henry.dalapp.agent.GROUP_REPLY && preview != null -> {
            val recipients = mutableListOf<String>()
            for (id in preview.strings("mentions")) {
                val member = groupMembers.singleOrNull { it.id == id } ?: continue
                recipients += stringResource(R.string.group_mention_chip, member.approvalLabel(groupMembers))
            }
            stringResource(R.string.group_confirm_mentions, recipients.joinToString("、"), preview.text("text").orEmpty())
        }
        call.name == ToolNames.PRESENT && groupMembers.isNotEmpty() && preview != null ->
            stringResource(R.string.group_confirm_present, preview.text("path").orEmpty(), preview.number("sizeBytes") ?: 0)
        call.name == com.henry.dalapp.agent.LIST_CONVERSATIONS -> stringResource(R.string.group_confirm_history_list)
        call.name == com.henry.dalapp.agent.READ_MESSAGES || call.name == com.henry.dalapp.agent.SEARCH_MESSAGES ->
            stringResource(R.string.group_confirm_history, preview?.text("sourceTitle").orEmpty()) +
                args?.text("query")?.let { "\n" + stringResource(R.string.group_confirm_history_query, it) }.orEmpty()
        browser != null -> com.henry.dalapp.feature.chat.browser.browserApproval(args, browser)
        call.name.startsWith(com.henry.dalapp.agent.MCP_HTTP_PREFIX) && preview != null ->
            stringResource(R.string.tool_mcp_destination, preview.text("server").orEmpty(), preview.text("host").orEmpty(),
                preview.text("tool").orEmpty()) + "\n\n" + call.argumentsJson
        call.name.startsWith(com.henry.dalapp.agent.MCP_SSH_PREFIX) && preview != null ->
            listOfNotNull(preview.text("summary"), call.argumentsJson).joinToString("\n\n")
        call.name == "workspace_runtime" && preview != null ->
            listOfNotNull(preview.text("summary"), preview.text("command")).joinToString("\n\n").ifBlank { call.argumentsJson }
        call.name == "run_javascript" && args != null -> listOfNotNull(
            args.text("input")?.let { stringResource(R.string.tool_script_input, it) },
            args.text("output")?.let { stringResource(R.string.tool_script_output, it) },
            args.text("code"),
        ).joinToString("\n\n")
        call.name == com.henry.dalapp.agent.IMPORT_ATTACHMENT_TOOL_NAME && preview != null ->
            stringResource(R.string.tool_copy_detail, preview.text("name").orEmpty(), preview.text("path").orEmpty())
        call.name == ToolNames.EDIT_OFFICE && preview != null && args != null ->
            stringResource(R.string.tool_edit_detail, preview.text("source").orEmpty(), preview.text("path").orEmpty()) +
                "\n\n" + officeEditReview(args)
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
        profile != null -> when {
            profile.isEmpty() -> stringResource(R.string.tool_profile_unavailable)
            preview?.containsKey(UpdateProfileTool.USER) == true -> stringResource(R.string.tool_profile_confirm) +
                "\n" + stringResource(R.string.tool_profile_shared)
            else -> stringResource(R.string.tool_profile_confirm)
        }
        proposal != null -> {
            val effect = stringResource(if (proposal.enabled) R.string.skill_confirm_keep else R.string.skill_confirm_off)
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
    val workRequest = call.name == "run_javascript" || call.name == ToolNames.EDIT_OFFICE ||
        call.name == "workspace_runtime" || com.henry.dalapp.agent.isMcpTool(call.name)
    val hasFullRequest = workRequest || browser != null || file != null || (shell && args != null) ||
        call.name == com.henry.dalapp.agent.READ_MESSAGES || call.name == com.henry.dalapp.agent.SEARCH_MESSAGES
    val remoteReview = hostedTarget != null || target != null && target.id != LOCAL_WORKSPACE_ID
    val reviewInDialog = workRequest || browser != null || delegation != null || proposal != null || profile != null || remoteReview || call.name == com.henry.dalapp.tasks.SCHEDULE_TASK
    var showDetails by remember(approvalKey) { mutableStateOf(autoShow && reviewInDialog) }
    var rawRequest by remember(approvalKey, showDetails) { mutableStateOf(false) }
    if (compact || reviewInDialog) {
        ApprovalReviewButton(title, requester) { onOpenDetails(); showDetails = true }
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
            title = { Text(if (remoteReview && delegation == null && proposal == null) action else title) },
            text = {
                Column {
                    if (hasFullRequest && args != null) {
                        TextButton(onClick = { rawRequest = !rawRequest }) {
                            Text(stringResource(if (rawRequest) R.string.tool_formatted else R.string.tool_raw))
                        }
                    }
                    SelectionContainer {
                        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (requester != null) Text(requester, style = MaterialTheme.typography.titleSmall)
                            if (remoteReview && workspaceLabel != null) Text(workspaceLabel, fontWeight = FontWeight.SemiBold)
                            if (rawRequest) Text(call.argumentsJson)
                            else {
                                Text(detail)
                                profile?.forEach { change -> ProfileChangeReview(change) }
                                if (file != null && args != null) {
                                    fileRequestText(call.name, args, includePaths = false)
                                        ?.takeIf { it.isNotBlank() }?.let { Text(it) }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    Button(enabled = profile?.isEmpty() != true, onClick = { showDetails = false; onApprove() }) {
                        Text(if (profile != null) stringResource(R.string.tool_profile_save_changes) else "允许一次")
                    }
                    if (onRememberSite != null && browser?.text("rememberOrigin") != null) {
                        TextButton(onClick = { showDetails = false; onRememberSite() }) {
                            Text(stringResource(R.string.browser_always_allow))
                        }
                    }
                }
            },
            dismissButton = { TextButton(onClick = { showDetails = false; onDecline() }) { Text("拒绝") } },
        )
    }
}

@Composable
private fun ProfileChangeReview(change: ProfileChange) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(change.label), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.tool_profile_before), style = MaterialTheme.typography.labelMedium)
        Text(change.before.ifBlank { stringResource(R.string.tool_profile_empty) },
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.tool_profile_after), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary)
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            if (change.after.isBlank()) Text(stringResource(R.string.tool_profile_clear), Modifier.padding(8.dp),
                color = MaterialTheme.colorScheme.error)
            else Text(change.after, Modifier.padding(8.dp))
        }
    }
}

/** Pages of the chat panel sheet. Model pickers return to the page that opened them. */
private enum class ContextPage { MAIN, CHAT_MODEL, SETTINGS, SUMMARY_MODEL }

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
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.task_journal_back))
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
