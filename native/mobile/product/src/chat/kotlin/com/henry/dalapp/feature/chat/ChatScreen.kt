package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.markdown.CopyFeedback
import com.henry.dalapp.ui.markdown.MarkdownText
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

private enum class ContextPage { MAIN, CHAT_MODEL }

/** The original private chat and a worker's own transcript have one set of controls. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatScreen(
    chat: LocalChat,
    title: String,
    names: Map<String, String>,
    draft: EditorDraft,
    readThrough: (Long) -> Unit,
    onBack: () -> Unit,
    onWork: (WorkHead) -> Unit,
    onProfile: () -> Unit,
    onOpenPresets: () -> Unit,
    onOpenCompactionSettings: () -> Unit,
    onTasks: () -> Unit,
    onWorkspace: () -> Unit,
    onSkills: () -> Unit,
    onSpeech: () -> Unit,
    onSource: (WorkHead?, com.henry.dalapp.mobile.ChatLocation) -> Unit,
    searchInitially: Boolean = false,
    hit: com.henry.dalapp.mobile.ChatLocation? = null,
) {
    val changes by chat.models.changes.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { draft.flush() }
    DisposableEffect(draft) { onDispose { draft.flush() } }
    LaunchedEffect(chat, changes) { chat.open() }
    val generation = chat.observation
    val audio = com.henry.dalapp.speech.LocalAudio.current
    var search by remember { mutableStateOf(searchInitially) }
    LaunchedEffect(chat, chat.ref, generation) {
        chat.ref?.let { chat.observe(it, generation) { turn ->
            if (!search) audio.readNew(turn.lines.last(), chat.owner, turn.speechDelivery())
        } }
    }
    val stamp = chat.stamp
    if (stamp == null || draft.loading) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val issue = chat.error ?: draft.error
            if (issue == null) CircularProgressIndicator()
            else TextButton({
                scope.launch {
                    if (draft.loading) draft.restore()
                    chat.open()
                }
            }) { Text(stringResource(issue)) }
        }
        return
    }
    var enteringHit by remember(chat, hit) { mutableStateOf(hit != null) }
    LaunchedEffect(chat, hit) { if (hit != null) chat.locate(hit) }
    LaunchedEffect(chat.focusSeq, chat.error) {
        if (chat.focusSeq != null || chat.error != null) enteringHit = false
    }
    val work = chat.work
    val job = work?.work
    val frame = chat.frame
    val foldNotice = when {
        frame?.phase != "Unchanged" || frame.failure != null -> null
        frame.summaryPending -> R.string.context_pending_receipt
        else -> R.string.context_unchanged
    }
    val compacting = frame?.compacting == true
    val activePreset = chat.preset
    val settings = chat.settings
    val question = chat.page?.turns?.firstOrNull()?.takeIf { it.version != null && it.version == chat.page?.replaceable }
    val idle = chat.focusSeq == null && !chat.active && chat.unknown == null && !chat.saving && activePreset != null
    val turns = remember(chat.older, chat.work, chat.page) { chat.turns }
    val mark = chat.page?.checkpoint ?: work?.checkpoint
    val history = remember(turns, mark) {
        buildList {
            for (turn in turns) {
                addAll(turn.lines)
                if (turn.topicAfter) {
                    add(AgentMessage(
                        id = "topic:" + turn.seq, role = MessageRole.CHECKPOINT,
                        content = "", createdAt = turn.lines.last().createdAt,
                    ))
                } else if (turn.seq == mark?.get("through")?.jsonPrimitive?.long) {
                    add(
                        AgentMessage(
                            id = "summary:" + turn.seq,
                            role = MessageRole.CHECKPOINT,
                            content = mark.getValue("text").jsonPrimitive.content,
                            createdAt = mark.getValue("at").jsonPrimitive.long
                        )
                    )
                }
            }
        }
    }
    val contextLimit = chat.model?.inputLimit ?: 0
    val contextTrigger = chat.model?.trigger
    var reading by remember(chat, stamp, work?.latest, chat.active, chat.observation) { mutableStateOf<JsonObject?>(null) }
    var contextUsage by remember(chat) { mutableStateOf<ContextUsage>(ContextUsage.Pending) }
    val cache = reading?.get("cache")?.jsonPrimitive?.doubleOrNull?.let { CacheHits(it) }
    LaunchedEffect(chat, stamp, work?.latest, chat.active, chat.observation, draft.text, draft.files) {
        if (chat.active) return@LaunchedEffect
        if (reading != null) kotlinx.coroutines.delay(175)
        val text = draft.text
        val files = draft.files
        val base = reading
        try {
            val next = chat.resident.read {
                command("context_reading") {
                    put("target", target(chat.owner))
                    job?.let { put("thread", it.id) }
                    base?.let { put("base", it) }
                    putJsonObject("draft") {
                        put("text", text)
                        put("files", ResidentJson.encodeToJsonElement(files))
                    }
                } as? JsonObject
            }
            reading = next
            contextUsage = next?.let { ContextUsage.Ready(it.getValue("units").jsonPrimitive.int) }
                ?: ContextUsage.Unavailable
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            reading = null
            contextUsage = ContextUsage.Unavailable
        }
    }
    val actions = rememberMessageActions(
        owner = chat.address, messages = history, questionId = question?.lines?.firstOrNull()?.id,
        canChange = idle && job == null, recovery = chat.resumeStep?.let { ReplyRecovery(question?.lines.orEmpty().count { it.role == MessageRole.TOOL }) },
        expectedTail = question?.version?.toString().orEmpty(), onRepeat = chat::repeat,
        onDelete = { id -> turns.singleOrNull { it.lines.any { line -> line.id == id } }?.root?.let(chat::remove) },
        hasToolActivity = question?.lines?.any { it.toolCalls.isNotEmpty() } == true,
    )
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val leaveEditing: () -> Unit = {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    val media = rememberComposerMedia(draft, leaveEditing)
    var showLogs by remember { mutableStateOf(false) }
    if (!search && !enteringHit && chat.focusSeq == null && chat.observation > 0) {
        com.henry.dalapp.integration.VisibleConversation(chat.owner, chat.thread?.id)
    }
    var showContextSheet by remember { mutableStateOf(false) }
    var contextPage by remember { mutableStateOf(ContextPage.MAIN) }
    val pending = frame?.takeIf { it.review != null || it.delegation != null }
    val presence = when {
        pending != null -> AssistantPresence.APPROVAL
        compacting -> AssistantPresence.COMPACTING
        chat.active -> AssistantPresence.BUSY
        else -> AssistantPresence.IDLE
    }
    if (showLogs) WorkPicker(
        chat.jobs,
        chat.owner,
        names,
        {
            showLogs = false
            onWork(it)
        },
        { showLogs = false },
        if (chat.jobs.size >= 32) chat::moreWorks else null
    )
    if (search) ChatSearch(chat) { search = false }
    fun send(later: Boolean) {
        leaveEditing()
        chat.send(draft, later)
    }
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val compactHeight = maxHeight < 440.dp
        val composerHeight = chatComposerHeight(maxHeight, pending != null)
        Column(
            Modifier.fillMaxHeight().padding(horizontal = DalappSpacing.Page)
                .widthIn(max = DalappSpacing.ContentMaxWidth).fillMaxWidth()
        ) {
            if (job != null) WorkHeader(
                job, title, onBack, onWorkspace, { leaveEditing(); search = true },
                if (job.handoff == null && !chat.active) ({ chat.removeWork(job, draft, onBack) }) else null
            )
            else Row(
                Modifier.fillMaxWidth().padding(vertical = chatHeaderPadding(compactHeight)),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ChatBackButton(onBack, 0)
                AssistantChatHeading(title, presence, Modifier.weight(1f), onProfile)
                AssistantTopBarRight(
                    DalappSpacing.TouchTarget,
                    onWorkspace,
                    {
                        leaveEditing()
                        showLogs = true
                    },
                    AssistantTopBarActions(
                        activeWorks = chat.jobs.count { it.active },
                        onTasks = onTasks,
                        onSearch = {
                            leaveEditing()
                            search = true
                        },
                        onProfile = onProfile,
                        onRefresh = chat::latest,
                        settings = ChatQuickSettings(chat.model?.mode ?: ApprovalMode.ASK,
                            { chat.permissions(stamp, it) }, leaveEditing),
                    )
                )
            }
            com.henry.dalapp.network.BrowserEntry(leaveEditing)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (history.isEmpty() && chat.tray.items.isEmpty() && chat.tray.preview == null && !chat.active) {
                    ChatWelcome(activePreset != null, draft::insert)
                } else Transcript(
                    chat, title, history, question, actions, !chat.active && !chat.saving && job == null,
                    chat.page?.readMark?.takeUnless {
                        enteringHit || search || showLogs || showContextSheet || actions.modal || chat.saving
                    }, readThrough, names, onWork
                )
            }
            ChatDock(notices = {
                if (job == null && chat.focusSeq == null && !enteringHit) {
                    MemoryNotice(chat, changes) { work, location ->
                        leaveEditing()
                        onSource(work, location)
                    }
                }
                ChatAudioControls(draft)
                pending?.let { ApprovalStrip(chat, it, names) }
                if (pending == null && frame?.active == true && chat.focusSeq == null) {
                    chat.turns.lastOrNull { it.version == frame.ref.run }?.let { TaskPlanBar(it) }
                }
                chat.unknown?.let { action ->
                    ReceiptDialog(action, title, chat.saving, chat.error, end = chat::endUnconfirmedModel) { text, focused ->
                        chat.record(action, text, focused)
                    }
                }
                val failure = frame?.failure
                var expandedFailure by remember(frame?.ref, failure) { mutableStateOf(false) }
                var dismissed by remember(frame?.ref, frame?.phase, failure, foldNotice) { mutableStateOf(false) }
                if (failure != null && expandedFailure) {
                    AlertDialog(
                        onDismissRequest = { expandedFailure = false },
                        title = { Text(stringResource(R.string.usage_upstream)) },
                        text = { SelectionContainer { Text(failure.explanation(), Modifier.verticalScroll(rememberScrollState())) } },
                        confirmButton = { TextButton({ expandedFailure = false }) { Text(stringResource(android.R.string.ok)) } },
                    )
                }
                val turnIssue = foldNotice ?: when (frame?.phase) {
                    "Unconfirmed" -> if (failure == null && chat.unknown == null) R.string.resident_uncertain else null
                    "Failed", "Interrupted" -> if (failure == null) R.string.work_interrupted else null
                    else -> null
                }
                val issue = chat.error ?: draft.error ?: turnIssue.takeUnless { dismissed }
                val detail = failure.takeUnless { dismissed }
                if (issue != null || detail != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        listOfNotNull(detail?.explanation(), issue?.let { stringResource(it) }).joinToString("\n"),
                        Modifier.weight(1f).clickable(enabled = detail != null) { expandedFailure = true },
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    if (detail != null) TextButton({ expandedFailure = true }) {
                        Text(stringResource(R.string.usage_open_details))
                    }
                    if (chat.resumeStep != null && actions.canResume)
                        TextButton({ actions.repeat(resume = true) }) { Text(stringResource(R.string.message_resume)) }
                    if (chat.error != null || draft.error != null) IconButton({
                        draft.error = null
                        chat.error = null
                        scope.launch { chat.open() }
                    }) { Icon(Icons.Rounded.Refresh, stringResource(R.string.resident_load)) }
                    IconButton({
                        dismissed = true
                        chat.error = null
                        draft.error = null
                    }) { Icon(Icons.Rounded.Close, stringResource(R.string.chat_dismiss_issue)) }
                }
            }) {
                if (chat.focusSeq != null) {
                    FilledTonalButton(chat::latest, Modifier.fillMaxWidth()) { Text(stringResource(R.string.resident_bottom)) }
                } else ChatComposer(
                    text = draft.text, saving = chat.saving,
                    blocked = actions.modal || draft.importing || chat.unknown != null || audio.capturing(), textHeightBudget = composerHeight,
                    onTextChange = { draft.text = it }, attachments = draft.files, isImportingAttachment = draft.importing,
                    media = media, onRemoveAttachment = draft::remove,
                    onOpenSpeech = onSpeech, onOpenSkills = onSkills, hasModel = activePreset != null,
                    context = ComposerContext(contextUsage, contextLimit, contextTrigger) {
                        leaveEditing()
                        showContextSheet = true
                    },
                    isGenerating = chat.active, isCompacting = compacting, onSend = { send(false) },
                    onQueue = if (frame?.inputToken != null) ({ send(true) }) else null,
                    onStop = {
                        leaveEditing()
                        chat.stop()
                    },
                )
            }
        }
    }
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
                contextPage = ContextPage.MAIN
            }
            BackHandler(enabled = contextPage != ContextPage.MAIN, onBack = backFromModels)
            when (contextPage) {
                ContextPage.CHAT_MODEL -> ModelPickerSheet(
                    profiles = chat.profiles,
                    activePreset = activePreset,
                    onSelectPreset = {
                        chat.choose(stamp, it)
                        closePanel()
                    },
                    onManagePresets = {
                        closePanel()
                        onOpenPresets()
                    },
                    onBack = backFromModels,
                )

                ContextPage.MAIN -> {
                    val summary = if (settings.compactionPresetId == null) activePreset else settings.selectedCompactionPreset(chat.profiles)
                    ContextSheetContent(
                        model = ChatModelControl(
                            label = activePreset?.let { modelLabel(it.name, it.providerName) },
                            reasoning = chat.model?.effort?.takeIf { activePreset?.supportsReasoning == true },
                            onChoose = { contextPage = ContextPage.CHAT_MODEL },
                            onReasoning = { chat.reasoning(stamp, it) },
                        ),
                        contextUsage = contextUsage,
                        notice = frame?.failure?.takeIf { it.summary }?.explanation()
                            ?: foldNotice?.let { stringResource(it) }
                            ?: if (contextLimit > 0 && ((contextUsage as? ContextUsage.Ready)?.estimate ?: 0) > contextLimit)
                                stringResource(R.string.context_overflow) else null,
                        inputLimit = contextLimit,
                        trigger = contextTrigger,
                        cache = cache,
                        canCompact = idle && (work?.canCompact ?: chat.page?.canCompact) == true,
                        compactModel = summary?.takeIf { it.model.isNotBlank() }?.let { modelLabel(it.name, it.providerName) },
                        compactModelKey = Triple(stamp to work?.latest, settings, summary),
                        compactionProblem = if (settings.compactionPresetId != null && summary == null)
                            stringResource(R.string.context_model_missing) else null,
                        isCompacting = compacting,
                        isGenerating = chat.active,
                        onCompact = { chat.compact(stamp, work, settings) },
                        onStop = chat::stop,
                        compactionSettingsSummary = compactionSettingsSummary(settings, chat.profiles),
                        onCompactionSettings = {
                            closePanel()
                            onOpenCompactionSettings()
                        },
                        topic = if (job != null || chat.focusSeq != null) null else NewTopicAction(
                            stamp, title,
                            enabled = !chat.saving && chat.unknown == null && turns.lastOrNull()?.topicAfter == false
                        ) {
                            closePanel()
                            chat.newTopic(stamp)
                        },
                    )
                }
            }
        }
    }
    MessageChangeDialogs(actions) { null }
}
