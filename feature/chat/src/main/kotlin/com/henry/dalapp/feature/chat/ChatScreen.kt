package com.henry.dalapp.feature.chat

import com.henry.dalapp.env.fileApprovalPreview
import com.henry.dalapp.storage.compactionPolicy
import com.henry.dalapp.storage.summaryPreset

import com.henry.dalapp.designsystem.R as DesignR

import com.henry.dalapp.agent.hasRepeatRisk
import com.henry.dalapp.agent.replyContinuation
import com.henry.dalapp.ui.chat.ChatNotice
import com.henry.dalapp.ui.chat.GeneratingIndicator
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.chat.ThoughtCard
import com.henry.dalapp.ui.chat.ToolApprovalCard
import com.henry.dalapp.ui.chat.UserMessageBubble

import com.henry.dalapp.ui.components.ModelCapabilityBadgesRow
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Search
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
import androidx.compose.runtime.key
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
import com.henry.dalapp.host.isToolOnly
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
    onSelectPreset: (com.henry.dalapp.storage.ConversationSummary, ModelPreset) -> Unit,
    onSetReasoningLevel: (ReasoningLevel) -> Unit,
    onSetApprovalMode: (ApprovalMode) -> Unit,
    /** Approved or declined; a decline may carry the user's note for the assistant. */
    onResolveApproval: (PendingApproval, Boolean, String) -> Unit,
    onCompactContext: (ChatUiState) -> Unit,
    onOpenCompactionSettings: () -> Unit,
    onRepeat: (questionId: String, expectedTail: String, editedText: String?, resume: Boolean,
        versionId: String?, expectedVersionTail: String?, accepted: () -> Unit) -> Unit,
    speech: ChatSpeech,
    onOpenSpeech: () -> Unit,
    onOpenSkills: () -> Unit,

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
    val policy = state.settings.compactionPolicy
    val contextTrigger = activePreset?.let(policy::trigger)
    val canDelete = isAssistant && !state.isGenerating && !state.saving && !state.isCompacting
    val canSubmit = canDelete && !scheduledElsewhere && state.activePreset != null
    val referenceProduct: ((String) -> Unit)? = if (canSubmit && draft.owner == conversation.id && !draft.saving) draft::insert else null
    val latestReplaceable = remember(state.messages) { com.henry.dalapp.storage.latestReplaceableQuestion(state.messages)?.id }
    val canTranslate = isAssistant && state.activePreset != null && state.translatingMessageId == null
    val attempt = remember(state.messages, state.versions) {
        com.henry.dalapp.storage.latestRegenerationAttempt(state.messages, state.versions)
    }
    val candidate = remember(state.messages, attempt) {
        com.henry.dalapp.storage.latestRegenerationContinuation(state.messages, state.versions)
    }
    val recoveryNotice = if (attempt != null) candidate?.notice else remember(state.messages) {
        state.messages.lastOrNull()?.takeIf { state.messages.replyContinuation() != null }
    }
    val actions = rememberMessageActions(
        owner = conversation.id, messages = state.messages, questionId = latestReplaceable,
        canChange = canSubmit && !draft.saving && draft.imports == 0,
        recovery = recoveryNotice?.recovery,
        expectedTail = state.messages.lastOrNull()?.id.orEmpty(),
        onRepeat = { id, tail, edit, resume, accepted ->
            val pendingReply = candidate.takeIf { resume }
            onRepeat(id, tail, edit, resume, pendingReply?.versionId, pendingReply?.notice?.id, accepted)
        },
        onDelete = onDeleteMessage,
        hasToolActivity = remember(state.messages, attempt) {
            state.messages.hasRepeatRisk(latestReplaceable) || attempt?.messages?.any { it.hasRepeatRisk() } == true
        },
    )

    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Do not restore editor focus on return from tools, pickers or dialogs.
    val leaveEditing: () -> Unit = {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    fun leaveThen(action: (() -> Unit)?): (() -> Unit)? = action?.let { { leaveEditing(); it() } }

    var showContextSheet by remember(draft) { mutableStateOf(false) }
    var contextPage by remember(draft) { mutableStateOf(ContextPage.MAIN) }
    val openChatModels = { leaveEditing(); contextPage = ContextPage.DIRECT_MODEL; showContextSheet = true }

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
    val replyDraft = state.streamingMessage.takeUnless { draftCommitted }
    val retry = state.retry?.takeIf {
        replyDraft?.isStreaming == true && replyDraft.toolCalls.isEmpty() && replyDraft.thoughts.isEmpty()
    }
    val timeline = rememberTranscript(state.messages, replyDraft, isolateDraft = retry != null, privateChat = isAssistant)
    val displayMessages = timeline.rows
    val delegationSnapshot = remember(conversation.id, state.delegations, state.activities, communications.fleet) {
        DelegationSnapshot(conversation.id, state.delegations, state.activities, communications.fleet)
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
            !showContextSheet && !actions.modal,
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
                                onModel = openChatModels,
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

                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (displayMessages.isEmpty() && isAssistant && taskReceipt == null) {
                            ChatWelcome(
                                hasPreset = state.activePreset != null,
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
                                    val activity = timeline.rememberActivity(msg, state.isGenerating, state.runningTools,
                                        state.pendingApproval?.call?.wireId())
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
                                                actions = actions,
                                                canDelete = canDelete,
                                                canTranslate = canTranslate,
                                                isTranslating = state.translatingMessageId == msg.id,
                                                onTranslate = { onTranslateMessage(msg) },
                                            )
                                            state.versions[msg.id]?.let {
                                                ReplyVersionsButton(it, delegations = delegationSnapshot,
                                                    onOpenRecipient = { id -> leaveEditing(); onOpenConversation(id) }, onSaveImage = saveImage)
                                            }
                                        }

                                        MessageRole.ASSISTANT -> {
                                            val projected = remember(activity) { DelegationActivity(activity) }
                                            AssistantBlock(
                                                message = msg,
                                                deliveredBody = timeline.deliveredBody(msg),
                                                retry = retry.takeIf { msg.id == replyDraft?.id },
                                                hasToolHistory = projected.otherTools != null,
                                                toolContent = { historyActions ->
                                                    projected.otherTools?.let {
                                                        ToolActivityBar(it, saveImage, state.workspaceStatus?.rootPath, referenceProduct,
                                                            pendingThought = timeline.pendingThought(msg.id), historyActions = historyActions)
                                                    }
                                                    if (projected.cards.isNotEmpty() && projected.otherTools != null) Spacer(Modifier.height(8.dp))
                                                    DelegationCards(projected.cards, delegationSnapshot,
                                                        onOpenRecipient = { id -> leaveEditing(); onOpenConversation(id) }, onSaveImage = saveImage)
                                                    if (activity != null && (msg.content.isNotBlank() || timeline.deliveredBody(msg) != null)) {
                                                        Spacer(Modifier.height(8.dp))
                                                    }
                                                },
                                                actions = actions,
                                                canBranch = canSubmit && latestReplaceable != null &&
                                                    displayMessages.ownerQuestionBefore(index)?.id == latestReplaceable,
                                                canDelete = canDelete,
                                                canTranslate = canTranslate,
                                                isTranslating = state.translatingMessageId == msg.id,
                                                isSpeaking = state.media.speakingMessageId == msg.id,
                                                onSpeak = { if (audio != null) speech.toggleVisible(audio, conversation.id,
                                                    msg.writtenForSpeech(conversation.id.takeIf { isAssistant }, timeline.deliveredBody(msg))) },
                                                onTranslate = { onTranslateMessage(msg) },
                                            )
                                            if (msg.expression == null) ChatAttachments(
                                                msg.attachments.filter { it.kind == com.henry.dalapp.agent.AttachmentKind.IMAGE },
                                                onSaveImage = saveImage,
                                            )
                                        }

                                        MessageRole.CHECKPOINT -> CheckpointDividerCard(message = msg)

                                        MessageRole.NOTICE -> if (!isAssistant) ChatNotice(msg.content, msg.isError)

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
                            onApprove = { leaveEditing(); onResolveApproval(approval, true, "") },
                            onDecline = { leaveEditing(); onResolveApproval(approval, false, "") },
                            onDeclineNote = { note: String -> leaveEditing(); onResolveApproval(approval, false, note) }
                                .takeIf { approval.call.name != com.henry.dalapp.agent.SEND_EXPRESSION },
                            onRememberSite = {
                                leaveEditing()
                                approval.rememberBrowserSite = true
                                onResolveApproval(approval, true, "")
                            },
                        )
                    } }
                }

                if (!isAssistant && (state.isGenerating || state.isCompacting)) {
                    TextButton(onClick = onStop) { Text(stringResource(R.string.local_tasks_stop)) }
                }
                if (isAssistant) DraftImportNotice(draft, offered, { !recording && communications.canImportInto(draft) },
                    { communications.consumeSystemDraft(conversation.id, it) }) { communications.importInto(draft, it) }
                val error = draft.error ?: state.errorBanner
                ChatIssue(
                    actions, latest = (if (attempt != null) attempt.messages.lastOrNull() else state.messages.lastOrNull())
                        .takeIf { isAssistant && !state.isGenerating && !state.isCompacting },
                    continuationIssueId = recoveryNotice?.id,
                    error = error, onDismissError = {
                        if (draft.error != null) draft.error = null else onDismissError()
                    }, dismissals = communications.issueDismissals,
                )

                if (state.pendingApproval == null) state.taskPlan?.let { TaskPlanBar(plan = it) }
                ChatAudioBar(speech)
                if (scheduledElsewhere) {
                    Text(stringResource(if (currentActivity?.conversationId != null) R.string.assistant_scheduled_busy
                        else R.string.assistant_scheduled_starting), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp))
                }
                if (canDelete && !scheduledElsewhere) {
                    ChatModelButton(activePreset?.let { modelLabel(it.name, it.providerName) }, openChatModels)
                }
                }) {
                if (isAssistant) ChatComposer(
                    text = draft.text,
                    saving = state.saving || draft.saving,
                    blocked = scheduledElsewhere || recording || actions.modal,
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
        ModalBottomSheet(sheetState = contextSheet, onDismissRequest = closePanel) {
            val backFromModels = {
                if (contextPage == ContextPage.DIRECT_MODEL) closePanel() else contextPage = ContextPage.MAIN
            }
            BackHandler(enabled = contextPage != ContextPage.MAIN, onBack = backFromModels)
            when (contextPage) {
                ContextPage.DIRECT_MODEL, ContextPage.CHAT_MODEL -> ModelPickerSheet(
                    profiles = state.providerProfiles,
                    activePreset = state.activePreset,
                    onSelectPreset = {
                        onSelectPreset(conversation, it)
                        closePanel()
                    },
                    onManagePresets = { closePanel(); onOpenPresets() },
                    onBack = backFromModels,
                )
                ContextPage.MAIN -> {
                    val hasEarlierTurns = remember(state.messages) {
                        val history = HistoryProjector.activeSlice(state.messages)
                        history.indexOfLast { it.role == MessageRole.USER } > history.indexOfFirst(HistoryProjector::isRecord)
                    }
                    val tail = state.messages.lastOrNull()?.id.orEmpty()
                    val chatModel = state.activePreset
                    val summary = activePreset?.let { state.settings.summaryPreset(it, state.providerProfiles) }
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
                        compactModel = summary?.takeIf { it.model.isNotBlank() }?.let { modelLabel(it.name, it.providerName) },
                        compactModelKey = Triple(conversation.id, policy, summary),
                        compactionProblem = if (policy.modelId != null && summary == null)
                            stringResource(R.string.context_model_missing) else null,
                        isCompacting = state.isCompacting,
                        isGenerating = state.isGenerating,
                        onCompact = { onCompactContext(state) },
                        onStop = onStop,
                        compactionSettingsSummary = compactionSettingsSummary(state.settings, state.providerProfiles),
                        onCompactionSettings = { closePanel(); onOpenCompactionSettings() },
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

    if (isAssistant) MessageChangeDialogs(actions, timeline::deliveredBody)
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
        if (assistant) key(assistantKey) {
            AssistantChatHeading(title, presence, Modifier.weight(1f), assistantActions.onProfile)
            AssistantTopBarRight(ChatTouchTarget, onWorkspaceClick, onCommunications, assistantActions)
        } else {
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (activity != null) AssistantWorkStatus(activity, maxLines = if (compact) 1 else 2)
                else Text(stringResource(R.string.task_journal_caption), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.size(ChatTouchTarget))
        }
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
internal fun CopyMessageAction(text: String, onCopied: () -> Unit = {}) {
    val context = LocalContext.current
    CopyFeedback(text) { copied, copy ->
        DalappIconButton(
            if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            stringResource(if (copied) R.string.message_copied else R.string.message_copy),
            onClick = {
                val copiedSuccessfully = try {
                    copy()
                    true
                } catch (_: RuntimeException) {
                    android.widget.Toast.makeText(context, R.string.message_copy_failed, android.widget.Toast.LENGTH_SHORT).show()
                    false
                }
                if (copiedSuccessfully) onCopied()
            },
        )
    }
}

@Composable
internal fun UserBubble(
    message: AgentMessage,
    actions: MessageActions,
    canDelete: Boolean,
    canTranslate: Boolean,
    isTranslating: Boolean,
    onTranslate: () -> Unit,
) {
    val source = message.delegationSource
    val canBranch = source == null && message.id == actions.questionId
    val editor = actions.editing?.takeIf { it.question.id == message.id }
    val toggle = { actions.toggle(message.id) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (source == null) Alignment.End else Alignment.Start,
    ) {
        val hasText = message.content.isNotBlank()
        if (message.attachments.isNotEmpty()) {
            ChatAttachments(
                message.attachments,
                alignEnd = source == null,
                onLongClick = if (!hasText && (canBranch || canDelete)) toggle else null,
                received = source != null,
            )
            if (hasText || editor != null) Spacer(Modifier.height(6.dp))
        }
        if (editor != null) {
            InlineQuestionEditor(actions, editor)
        } else {
            if (hasText) {
                if (source == null) UserMessageBubble(text = message.content, onClick = toggle)
                else DelegatedMessageBubble(message.content, source, onClick = toggle)
            }
            TranslationState(message, isTranslating)
            MessageActionBar(actions, message, message.content, canBranch, canDelete, canTranslate, onTranslate)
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
        }
        if (retry != null) RetryIndicator(retry)
    }
}

@Composable
internal fun AssistantBlock(
    message: AgentMessage,
    deliveredBody: String?,
    retry: ChatRetry?,
    hasToolHistory: Boolean,
    toolContent: @Composable ((@Composable () -> Unit)?) -> Unit,
    actions: MessageActions,
    canBranch: Boolean,
    canDelete: Boolean,
    canTranslate: Boolean,
    isTranslating: Boolean,
    isSpeaking: Boolean,
    onSpeak: () -> Unit,
    onTranslate: () -> Unit,
) {
    val effectiveText = deliveredBody ?: message.writtenText()
    val insideHistory = hasToolHistory && message.isToolOnly && deliveredBody == null
    val actionBar: @Composable () -> Unit = {
        MessageActionBar(actions, message, effectiveText, canBranch, canDelete, canTranslate, onTranslate, insideHistory) {
            if (message.writtenForSpeech(owner = null, legacyDelivery = deliveredBody) != null) {
                MessageReadAction(isSpeaking, onSpeak)
            }
        }
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        AssistantMessageBody(message, deliveredBody, retry, toolContent = {
            toolContent(if (insideHistory) actionBar else null)
        }, onToggleActions = {
            if (!message.isStreaming) actions.toggle(message.id)
        })
        TranslationState(message, isTranslating)
        if (!insideHistory) actionBar()
    }
}

@Composable
private fun TranslationState(message: AgentMessage, isTranslating: Boolean) {
    if (isTranslating) {
        Row(modifier = Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.8.dp)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.message_translating), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    message.translation?.takeIf { it.isNotBlank() }?.let {
        Spacer(Modifier.height(6.dp))
        TranslationCard(text = it)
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
                text = stringResource(R.string.message_translation),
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
private fun RetryIndicator(retry: ChatRetry) {
    fun remaining() = (retry.retryAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
    var ms by remember(retry) { mutableStateOf(remaining()) }
    LaunchedEffect(retry) {
        while (ms > 0) {
            delay(minOf(ms, 1000))
            ms = remaining()
        }
    }
    GeneratingIndicator(if (ms > 0) stringResource(R.string.message_reconnect_wait, ((ms + 999) / 1000).toInt())
        else stringResource(R.string.message_reconnecting))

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
    /** When set, the review dialog offers an optional note that goes to the assistant with a decline. */
    onDeclineNote: ((String) -> Unit)? = null,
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
    val mention = groupMembers.isNotEmpty() && (call.name == com.henry.dalapp.agent.GROUP_REPLY ||
        call.name == com.henry.dalapp.agent.DeliverResponseProtocol.DELIVER_RESPONSE_TOOL)
    val action = if (mention) stringResource(R.string.group_ask_members) else toolAction(call.name, memory)
    val proposal = remember(call) {
        if (call.name == com.henry.dalapp.agent.SKILL_SAVE_TOOL_NAME && args != null)
            com.henry.dalapp.agent.SkillProposal.parse(args)?.document else null
    }
    val profile = remember(call.name, preview) {
        if (call.name == UpdateProfileTool.TOOL_NAME) profileChangePreview(preview) else null
    }
    val delegation = (preview ?: args)?.takeIf { call.name == DELEGATE_TASK_TOOL }
    val file = remember(call, args, preview) { args?.let { fileApprovalPreview(call.name, it, preview) } }
    val diffs = rememberFileDiffs(call.name, args, preview)
    val shell = call.name == ToolNames.SHELL
    val title = when {
        proposal != null -> stringResource(if (proposal.enabled) R.string.skill_confirm_update else R.string.skill_confirm_new, proposal.name)
        delegation?.text("targetName") != null -> stringResource(R.string.assistant_delegate_confirm_title, delegation.text("targetName").orEmpty())
        workspaceLabel != null -> stringResource(R.string.tool_action_workspace, action, workspaceLabel)
        else -> action
    }
    val browser = preview?.takeIf { com.henry.dalapp.feature.chat.browser.BrowserOp.named(call.name) != null }
    val detail = when {
        mention && preview != null -> {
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
            // A change drawn as a comparison carries its own path heading.
            for (change in file.changes) if (diffs.none { it.change == change }) lines += change.label()
            lines.joinToString("\n").ifBlank { if (diffs.isEmpty()) stringResource(R.string.tool_file_request_review) else "" }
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
    var declineNote by remember(approvalKey) { mutableStateOf("") }
    if (compact || reviewInDialog) {
        ApprovalReviewButton(title, requester) { onOpenDetails(); showDetails = true }
    } else {
        Column(Modifier.fillMaxWidth()) {
            ToolApprovalCard(title, detail, onApprove, onDecline, modifier = Modifier, evidence = if (diffs.isEmpty()) null else {
                {
                    Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (diff in diffs) FileDiffSection(diff)
                    }
                }
            })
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
                    // Shrinks for the note field below instead of pushing it out of the dialog.
                    SelectionContainer(Modifier.weight(1f, fill = false)) {
                        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (requester != null) Text(requester, style = MaterialTheme.typography.titleSmall)
                            if (remoteReview && workspaceLabel != null) Text(workspaceLabel, fontWeight = FontWeight.SemiBold)
                            if (rawRequest) Text(call.argumentsJson)
                            else {
                                if (detail.isNotBlank()) Text(detail)
                                profile?.forEach { change -> ProfileChangeReview(change) }
                                if (diffs.isNotEmpty()) {
                                    for (diff in diffs) FileDiffSection(diff)
                                } else if (file != null && args != null) {
                                    fileRequestText(call.name, args, includePaths = false)
                                        ?.takeIf { it.isNotBlank() }?.let { Text(it) }
                                }
                            }
                        }
                    }
                    if (onDeclineNote != null) {
                        OutlinedTextField(
                            value = declineNote,
                            onValueChange = { declineNote = it.take(com.henry.dalapp.agent.ApprovalDecision.MAX_NOTE_CHARS) },
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                            label = { Text(stringResource(R.string.tool_decline_note)) },
                            maxLines = 4,
                        )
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
            dismissButton = { TextButton(onClick = {
                showDetails = false
                val note = com.henry.dalapp.agent.ApprovalDecision.cleanNote(declineNote).orEmpty()
                if (onDeclineNote != null) onDeclineNote(note) else onDecline()
            }) { Text("拒绝") } },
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

private enum class ContextPage { MAIN, CHAT_MODEL, DIRECT_MODEL }

/** Always show the destination before Send. Selection is independent of the editor and its draft. */
@Composable
internal fun ChatModelButton(label: String?, choose: () -> Unit) {
    TextButton(onClick = choose) {
        Text(if (label == null) stringResource(R.string.composer_choose_model)
            else stringResource(R.string.chat_menu_model_value, label),
            style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false))
        Icon(Icons.Rounded.ExpandMore, contentDescription = null, modifier = Modifier.size(18.dp))
    }
}

@Composable
internal fun ModelPickerSheet(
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

        if (onFollowChat == null) {
            Text(stringResource(R.string.chat_welcome_model_cost), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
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
            val empty = profiles.none { it.models.isNotEmpty() }
            Text(
                text = stringResource(when {
                    !empty -> R.string.chat_model_no_match
                    onFollowChat == null -> R.string.chat_model_empty
                    else -> R.string.context_no_separate_models
                }),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
            if (empty && onFollowChat == null) {
                TextButton(onClick = { finishSearch(); onManagePresets() }) {
                    Text(stringResource(R.string.context_manage_models))
                }
            }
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
