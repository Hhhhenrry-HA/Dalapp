package com.henry.dalapp.feature.chat

import com.henry.dalapp.designsystem.R as DesignR
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.tasks.ScheduledTask
import com.henry.dalapp.tasks.TaskController
import com.henry.dalapp.tasks.TaskQueueUnavailable
import com.henry.dalapp.tasks.TaskRepeat
import com.henry.dalapp.tasks.TaskRun
import com.henry.dalapp.tasks.TaskTargetIssue
import com.henry.dalapp.tasks.TaskTargetUnavailable
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class TasksTab(val label: Int) {
    ACTIVE(R.string.local_tasks_active), PLANS(R.string.local_tasks_plans), HISTORY(R.string.local_tasks_history),
}

private data class TaskEdit(val original: ScheduledTask?)

/** A running chat is a live item, not a synthetic scheduled-task record. */
data class RunningTaskChat(val id: String, val title: String?, val activity: AssistantActivity)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TaskCenterScreen(
    controller: TaskController,
    models: List<ModelPreset>,
    workspaces: List<SshEnvironmentConfig>,
    currentModelId: String?,
    currentApproval: ApprovalMode,
    currentAssistantId: String?,
    assistantNames: Map<String, String>,
    assistantModes: Map<String, ApprovalMode>,
    runningChats: List<RunningTaskChat>,
    focusedRunId: String?,
    notificationsAvailable: Boolean,
    onOpenNotifications: () -> Unit,
    onOpenConversation: suspend (String) -> Boolean,
    onDeleteTaskJournal: suspend (String) -> Unit,
    onStopChat: (String) -> Boolean,
    onBack: () -> Unit,
) {
    val tasks: List<ScheduledTask>? by controller.tasks.collectAsStateWithLifecycle(initialValue = null)
    val runs: List<TaskRun>? by controller.runs.collectAsStateWithLifecycle(initialValue = null)
    var tab by rememberSaveable(focusedRunId) { mutableStateOf(if (focusedRunId == null) TasksTab.ACTIVE else TasksTab.HISTORY) }
    val activeScroll = rememberLazyListState()
    val plansScroll = rememberLazyListState()
    val historyScroll = rememberLazyListState()
    var editor by remember(focusedRunId) { mutableStateOf<TaskEdit?>(null) }
    var deleteRequest by remember(focusedRunId) { mutableStateOf<ScheduledTask?>(null) }
    var reconfirm by remember(focusedRunId) { mutableStateOf<Pair<ScheduledTask, Boolean>?>(null) }
    var deleteJournal by remember(focusedRunId) { mutableStateOf<String?>(null) }
    var mutating by remember { mutableStateOf(false) }
    var editorFailure by remember { mutableStateOf<Int?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val activeRuns = runs.orEmpty().filter(TaskRun::active)
    val activeTasks = activeRuns.mapTo(HashSet(), TaskRun::taskId)
    val queuedTasks = tasks.orEmpty().filter { it.manualAt != null && it.id !in activeTasks }
    val activeJournals = activeRuns.mapNotNullTo(HashSet(), TaskRun::conversationId)

    fun feedback(resource: Int) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(context.getString(resource))
        }
    }
    fun mutate(success: Int, inEditor: Boolean = false, action: suspend () -> Unit) {
        if (mutating) return
        mutating = true
        editorFailure = null
        scope.launch {
            try {
                action()
                feedback(success)
            } catch (e: CancellationException) {
                throw e
            } catch (_: TaskQueueUnavailable) {
                if (inEditor) editorFailure = R.string.local_tasks_queue_unavailable
                else feedback(R.string.local_tasks_queue_unavailable)
            } catch (e: TaskTargetUnavailable) {
                val resource = when (e.issue) {
                    TaskTargetIssue.ASSISTANT_MISSING -> R.string.local_tasks_assistant_unavailable
                    TaskTargetIssue.APPROVAL_CHANGED -> R.string.local_tasks_approval_changed
                    TaskTargetIssue.DEVICE_MISSING -> R.string.local_tasks_workspace_missing
                    TaskTargetIssue.DEVICE_NOT_AUTHORIZED -> R.string.local_tasks_workspace_revoked
                }
                if (inEditor) editorFailure = resource else feedback(resource)
            } catch (_: IllegalArgumentException) {
                if (inEditor) editorFailure = R.string.local_tasks_invalid_spec else feedback(R.string.local_tasks_mutation_failed)
            } catch (_: Exception) {
                if (inEditor) editorFailure = R.string.local_tasks_mutation_failed else feedback(R.string.local_tasks_mutation_failed)
            } finally {
                mutating = false
            }
        }
    }
    fun openConversation(id: String, journal: Boolean = false) {
        scope.launch {
            val opened = try {
                onOpenConversation(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!opened) feedback(if (journal) R.string.local_tasks_journal_missing else R.string.local_tasks_missing_conversation)
        }
    }
    val openJournal: (String) -> Unit = { openConversation(it, journal = true) }
    fun journalDeleteAction(run: TaskRun): (() -> Unit)? = run.conversationId
        ?.takeIf { !mutating && it !in activeJournals }
        ?.let { id -> { deleteJournal = id } }

    Box(Modifier.fillMaxSize()) {
        val editing = editor
        if (editing != null) key(editing.original?.revision) {
            val original = editing.original
            val current = original?.let { target -> tasks?.find { it.id == target.id } }
            val stale = original != null && tasks != null && (current?.revision != original.revision ||
                current?.nextAt != original.nextAt || current?.manualAt != original.manualAt)
            val blocked = when {
                original != null && original.id in activeTasks -> R.string.local_tasks_running_block
                stale -> R.string.local_tasks_stale_editor
                else -> null
            }
            TaskEditorScreen(
                original = original,
                models = models,
                workspaces = workspaces,
                defaultModelId = currentModelId,
                defaultApproval = currentApproval,
                currentAssistantId = currentAssistantId,
                assistantNames = assistantNames,
                assistantModes = assistantModes,
                saving = mutating,
                blocked = blocked,
                failed = editorFailure,
                onBack = { if (!mutating) editor = null },
                onSave = { spec ->
                    mutate(R.string.local_tasks_saved, inEditor = true) {
                        controller.save(original, spec)
                        editor = null
                        tab = TasksTab.PLANS
                    }
                },
            )
        } else SubPageScaffold(
            title = stringResource(R.string.local_tasks_title),
            onBack = onBack,
            actions = {
                IconButton(onClick = { editorFailure = null; editor = TaskEdit(null) }, enabled = !mutating) {
                    Icon(Icons.Rounded.Add, stringResource(R.string.local_tasks_add))
                }
            },
        ) { padding ->
            LazyColumn(
                modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding),
                state = when (tab) {
                    TasksTab.ACTIVE -> activeScroll
                    TasksTab.PLANS -> plansScroll
                    TasksTab.HISTORY -> historyScroll
                },
                contentPadding = PaddingValues(DalappSpacing.Page),
                verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
            ) {
                stickyHeader {
                    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (choice in TasksTab.entries) {
                                FilterChip(
                                    selected = tab == choice,
                                    onClick = { tab = choice },
                                    label = { Text(stringResource(choice.label)) },
                                )
                            }
                        }
                    }
                }
                if (!notificationsAvailable) item {
                    TaskSurface {
                        TaskCaption(stringResource(R.string.local_tasks_notifications_off))
                        TextButton(onClick = onOpenNotifications) { Text(stringResource(R.string.local_tasks_notifications)) }
                    }
                }
                when (tab) {
                    TasksTab.ACTIVE -> {
                        items(runningChats, key = { "chat:${it.id}" }) { manual ->
                            TaskSurface {
                                TaskHeading(manual.title ?: stringResource(R.string.local_tasks_untitled_chat))
                                AssistantWorkStatus(manual.activity)
                                RunActions(
                                    awaitingApproval = manual.activity.awaitingApproval,
                                    onOpen = { openConversation(manual.id) },
                                    onStop = { feedback(if (onStopChat(manual.activity.runId)) R.string.local_tasks_stop_requested
                                    else R.string.local_tasks_chat_ended) },
                                )
                            }
                        }
                        if (runs == null || tasks == null) item { TaskCaption(stringResource(R.string.local_tasks_loading)) }
                        else if (activeRuns.isEmpty() && queuedTasks.isEmpty() && runningChats.isEmpty()) item {
                            TaskCaption(stringResource(R.string.local_tasks_no_active))
                        }
                        items(queuedTasks, key = { "queued:${it.id}" }) { task ->
                            TaskSurface {
                                TaskHeading(task.spec.title)
                                TaskCaption(stringResource(R.string.local_tasks_queued))
                                TextButton(onClick = { tab = TasksTab.PLANS }) { Text(stringResource(R.string.local_tasks_plans)) }
                            }
                        }
                        items(activeRuns, key = TaskRun::id) { run ->
                            TaskRunCard(run, false, openJournal) {
                                controller.stop(run.id)
                                feedback(R.string.local_tasks_stop_requested)
                            }
                        }
                    }
                    TasksTab.PLANS -> {
                        item { TaskCaption(stringResource(R.string.local_tasks_delay)) }
                        val plans = tasks
                        if (plans == null) item { TaskCaption(stringResource(R.string.local_tasks_loading)) }
                        else if (plans.isEmpty()) item {
                            TaskSurface {
                                TaskCaption(stringResource(R.string.local_tasks_no_plans))
                                TextButton(onClick = { editorFailure = null; editor = TaskEdit(null) }, enabled = !mutating) {
                                    Text(stringResource(R.string.local_tasks_add))
                                }
                            }
                        }
                        items(plans.orEmpty(), key = ScheduledTask::id) { task ->
                            val model = models.singleOrNull { it.id == task.spec.presetId && it.model.isNotBlank() }
                            val modelIssue = when {
                                !task.spec.usesModel -> null
                                model == null -> R.string.local_tasks_model_missing
                                task.spec.kind == com.henry.dalapp.tasks.TaskKind.CHECK && !model.supportsTools -> R.string.local_tasks_check_model
                                else -> null
                            }
                            val assistant = task.spec.assistantId?.takeIf(assistantNames::containsKey)
                            val workspaceIssue = if (task.spec.usesModel && assistant != null) task.spec.workspaceId?.let { id ->
                                val device = workspaces.firstOrNull { it.id == id }
                                when {
                                    device == null -> R.string.local_tasks_workspace_missing
                                    !device.allowsAssistant(assistant) -> R.string.local_tasks_workspace_revoked
                                    else -> null
                                }
                            } else null
                            TaskPlanCard(
                                task = task,
                                running = task.id in activeTasks,
                                mutating = mutating,
                                assistantName = task.spec.assistantId?.let(assistantNames::get),
                                modelIssue = modelIssue,
                                workspaceIssue = workspaceIssue,
                                onEdit = { editorFailure = null; editor = TaskEdit(task) },
                                onActive = { tab = TasksTab.ACTIVE },
                                onRun = {
                                    if (task.spec.usesModel && task.nextAt == null) reconfirm = task to false
                                    else mutate(R.string.local_tasks_enqueued) { controller.runNow(task) }
                                },
                                onToggle = { enabled ->
                                    if (enabled && task.spec.usesModel) reconfirm = task to true
                                    else mutate(if (enabled) R.string.local_tasks_resumed else R.string.local_tasks_paused) {
                                        controller.setEnabled(task, enabled)
                                    }
                                },
                                onDelete = { deleteRequest = task },
                            )
                        }
                    }
                    TasksTab.HISTORY -> {
                        val records = runs?.sortedByDescending(TaskRun::startedAt)
                        if (records == null) item { TaskCaption(stringResource(R.string.local_tasks_loading)) }
                        else {
                            val focused = records.find { it.id == focusedRunId }
                            if (focusedRunId != null && focused == null) item {
                                TaskSurface { TaskCaption(stringResource(R.string.local_tasks_missing_run)) }
                            }
                            if (focused != null) item(key = focused.id) {
                                TaskRunCard(focused, true, openJournal, journalDeleteAction(focused)) {
                                    controller.stop(focused.id)
                                    feedback(R.string.local_tasks_stop_requested)
                                }
                            }
                            if (records.isEmpty() && focusedRunId == null) item {
                                TaskCaption(stringResource(R.string.local_tasks_no_history))
                            }
                            items(records.filterNot { it.id == focused?.id }, key = TaskRun::id) { run ->
                                TaskRunCard(run, false, openJournal, journalDeleteAction(run)) {
                                    controller.stop(run.id)
                                    feedback(R.string.local_tasks_stop_requested)
                                }
                            }
                        }
                    }
                }
            }
        }
        SnackbarHost(snackbar, modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
    }

    reconfirm?.let { (task, resume) ->
        val spec = task.spec
        val owner = spec.assistantId?.let(assistantNames::get)
        val model = models.singleOrNull { it.id == spec.presetId && it.model.isNotBlank() &&
            (spec.kind != com.henry.dalapp.tasks.TaskKind.CHECK || it.supportsTools) }
        val target = if (spec.workspaceId == null) stringResource(R.string.local_tasks_phone)
            else workspaces.find { device -> device.id == spec.workspaceId && spec.assistantId?.let(device::allowsAssistant) == true }
                ?.let { "${it.name} · ${it.username}@${it.host}:${it.port}" }
        val current = tasks?.any { it.id == task.id && it.revision == task.revision } == true &&
            task.id !in activeTasks && owner != null && model != null && target != null
        val action = if (resume) R.string.local_tasks_resume else R.string.local_tasks_run_now
        AlertDialog(
            onDismissRequest = { reconfirm = null },
            title = { Text(stringResource(action)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!current) TaskError(R.string.local_tasks_stale_editor)
                    else {
                        TaskCaption(stringResource(R.string.local_tasks_reconfirm))
                        Text(stringResource(R.string.local_tasks_option_qualified, spec.title, checkNotNull(owner)))
                        val preset = checkNotNull(model)
                        Text(stringResource(R.string.local_tasks_preview_settings,
                            listOf(preset.name, preset.providerName).filter { it.isNotBlank() }.joinToString(" · "),
                            checkNotNull(target), stringResource(spec.approval.label())))
                        Text(spec.instruction)
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = current && !mutating, onClick = {
                    reconfirm = null
                    if (resume) mutate(R.string.local_tasks_resumed) { controller.setEnabled(task, true) }
                    else mutate(R.string.local_tasks_enqueued) { controller.runNow(task) }
                }) { Text(stringResource(action)) }
            },
            dismissButton = { TextButton(onClick = { reconfirm = null }) { Text(stringResource(R.string.local_tasks_cancel)) } },
        )
    }
    deleteJournal?.let { id ->
        val blocked = id in activeJournals
        AlertDialog(
            onDismissRequest = { deleteJournal = null },
            title = { Text(stringResource(R.string.local_tasks_journal_delete)) },
            text = { Text(stringResource(if (blocked) R.string.local_tasks_running_block else R.string.local_tasks_journal_delete_prompt)) },
            confirmButton = {
                TextButton(enabled = !blocked && !mutating, onClick = {
                    deleteJournal = null
                    mutate(R.string.local_tasks_journal_deleted) { onDeleteTaskJournal(id) }
                }) { Text(stringResource(R.string.local_tasks_journal_delete)) }
            },
            dismissButton = { TextButton(onClick = { deleteJournal = null }) { Text(stringResource(R.string.local_tasks_cancel)) } },
        )
    }
    deleteRequest?.let { task ->
        val blocked = task.id in activeTasks
        AlertDialog(
            onDismissRequest = { deleteRequest = null },
            title = { Text(stringResource(R.string.local_tasks_delete)) },
            text = { Text(if (blocked) stringResource(R.string.local_tasks_running_block)
            else stringResource(R.string.local_tasks_delete_prompt, task.spec.title)) },
            confirmButton = {
                TextButton(enabled = !blocked && !mutating, onClick = {
                    deleteRequest = null
                    mutate(R.string.local_tasks_deleted) { controller.delete(task) }
                }) { Text(stringResource(R.string.local_tasks_delete), color = if (blocked || mutating) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteRequest = null }) { Text(stringResource(R.string.local_tasks_cancel)) } },
        )
    }
}

@Composable
private fun TaskPlanCard(
    task: ScheduledTask,
    running: Boolean,
    mutating: Boolean,
    assistantName: String?,
    modelIssue: Int?,
    workspaceIssue: Int?,
    onEdit: () -> Unit,
    onActive: () -> Unit,
    onRun: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val now = System.currentTimeMillis()
    val canResume = task.nextAt == null && task.spec.timing.nextAfter(now) != null
    val ownerMissing = task.spec.usesModel && assistantName == null
    val next = task.nextAt
    TaskSurface {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                TaskHeading(task.spec.title)
                val timing = task.spec.timing
                TaskCaption(stringResource(R.string.local_tasks_option_qualified, stringResource(task.spec.kind.label()),
                    if (timing.repeat == TaskRepeat.INTERVAL) stringResource(R.string.local_tasks_repeat_minutes, timing.minutes)
                    else stringResource(timing.repeat.label())))
                if (task.spec.usesModel) {
                    TaskCaption(if (assistantName == null) stringResource(R.string.local_tasks_assistant_unavailable)
                    else stringResource(R.string.local_tasks_assigned_assistant, assistantName))
                }
            }
            if (!running) Box {
                IconButton(onClick = { menu = true }, enabled = !mutating) {
                    Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.local_tasks_actions))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.local_tasks_run_now)) },
                        enabled = !mutating && task.manualAt == null && modelIssue == null && workspaceIssue == null && !ownerMissing,
                        onClick = { menu = false; onRun() },
                    )
                    if (next != null || task.manualAt != null || canResume) {
                        val enabling = next == null && task.manualAt == null
                        DropdownMenuItem(
                            text = { Text(stringResource(if (enabling) R.string.local_tasks_resume else R.string.local_tasks_pause)) },
                            enabled = !mutating && (!enabling || (!ownerMissing && workspaceIssue == null && modelIssue == null)),
                            onClick = { menu = false; onToggle(enabling) },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.local_tasks_delete), color = MaterialTheme.colorScheme.error) },
                        enabled = !mutating,
                        onClick = { menu = false; onDelete() },
                    )
                }
            }
        }
        TaskCaption(when {
            running -> stringResource(R.string.local_tasks_run_running)
            task.manualAt != null -> stringResource(R.string.local_tasks_queued)
            next != null && next <= now -> stringResource(R.string.local_tasks_waiting)
            next != null -> stringResource(R.string.local_tasks_next, taskDateTime(next, task.spec.timing.zone))
            canResume -> stringResource(R.string.local_tasks_paused)
            else -> stringResource(R.string.local_tasks_no_next)
        })
        if (modelIssue != null) TaskError(modelIssue)
        if (workspaceIssue != null) TaskError(workspaceIssue)
        if (running) {
            TaskCaption(stringResource(R.string.local_tasks_running_block))
            TextButton(onClick = onActive) { Text(stringResource(R.string.local_tasks_active)) }
        } else TextButton(onClick = onEdit, enabled = !mutating) { Text(stringResource(R.string.local_tasks_edit)) }
    }
}

@Composable
private fun TaskRunCard(
    run: TaskRun,
    focused: Boolean,
    onOpen: (String) -> Unit,
    onDeleteJournal: (() -> Unit)? = null,
    onStop: () -> Unit,
) {
    var expanded by rememberSaveable(run.id, focused) { mutableStateOf(focused) }
    TaskSurface(focused) {
        TaskHeading(run.title)
        TaskRunStatus(run.status)
        if (run.status == RunStatus.INTERRUPTED && run.detail.isBlank()) {
            TaskCaption(stringResource(R.string.local_tasks_run_interrupted_hint))
        }
        TaskCaption(stringResource(R.string.local_tasks_run_started, taskDateTime(run.startedAt)))
        if (expanded) {
            run.finishedAt?.let { TaskCaption(stringResource(R.string.local_tasks_run_finished, taskDateTime(it))) }
            if (run.detail.isNotBlank()) SelectionContainer { Text(run.detail, style = MaterialTheme.typography.bodyMedium) }
        } else if (run.detail.isNotBlank()) {
            Text(run.detail, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        }
        RunActions(
            awaitingApproval = run.status == RunStatus.APPROVAL,
            onOpen = run.conversationId?.let { id -> { onOpen(id) } },
            onStop = onStop.takeIf { run.active },
            onDetails = { expanded = !expanded }.takeIf { run.finishedAt != null || run.detail.isNotBlank() },
            expanded = expanded,
            openLabel = R.string.local_tasks_open_result,
        )
        if (expanded && onDeleteJournal != null) {
            TextButton(onClick = onDeleteJournal) { Text(stringResource(R.string.local_tasks_journal_delete)) }
        }
    }
}

@Composable
private fun RunActions(
    awaitingApproval: Boolean,
    onOpen: (() -> Unit)?,
    onStop: (() -> Unit)?,
    onDetails: (() -> Unit)? = null,
    expanded: Boolean = false,
    openLabel: Int = R.string.local_tasks_open_chat,
) {
    if (onOpen == null && onStop == null && onDetails == null) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (onOpen != null) TextButton(onClick = onOpen) {
            Text(stringResource(if (awaitingApproval) R.string.local_tasks_open_approval else openLabel))
        }
        if (onStop != null) TextButton(onClick = onStop) { Text(stringResource(R.string.local_tasks_stop)) }
        if (onDetails != null) TextButton(onClick = onDetails) {
            Text(stringResource(if (expanded) R.string.local_tasks_hide_details else R.string.local_tasks_run_details))
        }
    }
}

fun taskRunStatusLabel(status: RunStatus): Int = when (status) {
    RunStatus.CONTINUING -> R.string.local_tasks_run_continuing
    RunStatus.RUNNING -> R.string.local_tasks_run_running
    RunStatus.APPROVAL -> DesignR.string.status_waiting_for_you
    RunStatus.SUCCEEDED -> R.string.local_tasks_run_succeeded
    RunStatus.QUIET -> R.string.local_tasks_run_quiet
    RunStatus.FAILED -> R.string.local_tasks_run_failed
    RunStatus.INTERRUPTED -> R.string.local_tasks_run_interrupted
    RunStatus.STOPPED -> R.string.local_tasks_run_stopped
}

@Composable
private fun TaskRunStatus(status: RunStatus) {
    Text(
        stringResource(taskRunStatusLabel(status)), style = MaterialTheme.typography.labelLarge,
        color = when (status) {
            RunStatus.FAILED, RunStatus.INTERRUPTED -> MaterialTheme.colorScheme.error
            RunStatus.RUNNING, RunStatus.APPROVAL -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
    )
}

@Composable
private fun TaskSurface(focused: Boolean = false, content: @Composable () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = if (focused) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
    }
}

@Composable
private fun TaskHeading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun TaskCaption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun TaskError(label: Int) {
    Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

private fun taskDateTime(epoch: Long, zone: String? = null): String = DateTimeFormatter
    .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    .withZone(zone?.let(ZoneId::of) ?: ZoneId.systemDefault())
    .format(Instant.ofEpochMilli(epoch))

internal fun TaskRepeat.label(): Int = when (this) {
    TaskRepeat.ONCE -> R.string.local_tasks_repeat_once
    TaskRepeat.DAILY -> R.string.local_tasks_repeat_daily
    TaskRepeat.WEEKLY -> R.string.local_tasks_repeat_weekly
    TaskRepeat.MONTHLY -> R.string.local_tasks_repeat_monthly
    TaskRepeat.INTERVAL -> R.string.local_tasks_repeat_interval
}
