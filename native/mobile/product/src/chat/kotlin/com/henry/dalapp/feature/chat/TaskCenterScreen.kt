package com.henry.dalapp.feature.chat

import com.henry.dalapp.contract.resident.*

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.*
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
import androidx.compose.runtime.LaunchedEffect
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
import com.henry.dalapp.R
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class TasksTab(val label: Int) {
    ACTIVE(R.string.local_tasks_active),
    PLANS(R.string.local_tasks_plans),
    HISTORY(R.string.local_tasks_history),
}

@Composable
private fun TaskPlanCard(
    task: WirePlanCard,
    running: Boolean,
    mutating: Boolean,
    assistantName: String?,
    modelIssue: Int?,
    onEdit: () -> Unit,
    onActive: () -> Unit,
    onRun: () -> Unit,
    onToggle: (WirePlanToggle) -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val state = task.state
    TaskSurface {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                TaskHeading(task.title)
                TaskCaption(
                    stringResource(
                        R.string.local_tasks_option_qualified,
                        stringResource(task.kind.label()),
                        if (task.cadence == WireRepeatChoice.Interval) stringResource(R.string.local_tasks_repeat_minutes, checkNotNull(task.minutes))
                        else stringResource(task.cadence.label())
                    )
                )
                if (task.assistant != null) {
                    task.assistant?.workspace?.let { TaskCaption(stringResource(R.string.task_space_selected, taskSpaceLabel(it))) }
                    if (task.assistant.workspace_missing) TaskError(R.string.task_space_changed)
                    TaskCaption(
                        if (assistantName == null) stringResource(R.string.local_tasks_assistant_unavailable)
                        else stringResource(R.string.local_tasks_assigned_assistant, assistantName)
                    )
                }
            }
            if (!running) Box {
                IconButton(onClick = { menu = true }, enabled = !mutating) {
                    Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.local_tasks_actions))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.local_tasks_run_now)) },
                        enabled = !mutating && task.can_run,
                        onClick = {
                            menu = false
                            onRun()
                        },
                    )
                    task.toggle?.let { toggle ->
                        val label = when (toggle) {
                            WirePlanToggle.Pause -> R.string.local_tasks_pause
                            WirePlanToggle.Resume -> R.string.local_tasks_resume
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(label)) },
                            enabled = !mutating,
                            onClick = {
                                menu = false
                                onToggle(toggle)
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.local_tasks_delete), color = MaterialTheme.colorScheme.error) },
                        enabled = !mutating,
                        onClick = {
                            menu = false
                            onDelete()
                        },
                    )
                }
            }
        }
        TaskCaption(
            if (running) stringResource(R.string.local_tasks_run_running) else when (state) {
                WireCalendarState.Waiting -> stringResource(R.string.local_tasks_waiting)
                is WireCalendarState.Due -> stringResource(R.string.local_tasks_next, taskDateTime(state.at, task.timing.zone))
                WireCalendarState.Paused -> stringResource(R.string.local_tasks_paused)
                WireCalendarState.Ended -> stringResource(R.string.local_tasks_no_next)
                WireCalendarState.ZoneLost -> stringResource(R.string.local_tasks_timezone_lost)
            }
        )
        if (modelIssue != null) TaskError(modelIssue)
        if (running) {
            TaskCaption(stringResource(R.string.local_tasks_running_block))
            TextButton(onClick = onActive) { Text(stringResource(R.string.local_tasks_active)) }
        } else TextButton(onClick = onEdit, enabled = !mutating) { Text(stringResource(R.string.local_tasks_edit)) }
    }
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

private data class EditSession(val row: WirePlanCard?, val options: TaskOptions)
private data class ConfirmChange(
    val row: WirePlanCard,
    val change: WireClockChange,
)


@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TaskCenterScreen(
    resident: AndroidResident,
    assistant: String?,
    link: WireTaskLink?,
    names: Map<String, String>,
    onBack: () -> Unit,
    onOpenNotifications: () -> Unit,
    chat: (String) -> Unit
) {
    val binding = remember(resident) { TaskBinding(resident) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableStateOf(TasksTab.ACTIVE) }
    val activeScroll = rememberLazyListState()
    val plansScroll = rememberLazyListState()
    val historyScroll = rememberLazyListState()
    var plans by remember { mutableStateOf<List<WirePlanCard>?>(null) }
    var morePlans by remember { mutableStateOf(false) }
    var active by remember { mutableStateOf<List<WireTaskRow>?>(null) }
    var chats by remember { mutableStateOf(emptyList<WireEntry>()) }
    var history by remember { mutableStateOf<List<WireTaskRow>?>(null) }
    var moreHistory by remember { mutableStateOf<WireBeforeTask?>(null) }
    var editor by remember { mutableStateOf<EditSession?>(null) }
    var confirm by remember { mutableStateOf<ConfirmChange?>(null) }
    var issue by remember { mutableStateOf<Int?>(null) }
    var mutating by remember { mutableStateOf(false) }
    var updated by remember { mutableStateOf(0) }
    var notificationsAvailable by remember { mutableStateOf<Boolean?>(null) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        updated++
    }
    LaunchedEffect(resident, updated) {
        try {
            notificationsAvailable = resident.read { WirePhoneControls.read(command(Command.PhoneControls())).alerts } &&
                androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { issue = e.chatIssue() }
    }
    fun submit(refresh: Boolean = true, action: suspend () -> Unit) {
        if (mutating) return
        mutating = true
        issue = null
        scope.launch {
            try {
                action()
                if (refresh) updated++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = if (e is HomeFailure && e.code == "invalid") R.string.local_tasks_invalid_spec else e.chatIssue()
            } finally {
                mutating = false
            }
        }
    }
    fun edit(row: WirePlanCard?) = submit(false) { editor = EditSession(row, binding.options()) }
    var journal by remember(link) { mutableStateOf(link) }
    val shown = journal
    if (shown != null) {
        TaskJournal(binding, shown, names, updated, mutating, issue, {
            journal = null
            issue = null
            tab = TasksTab.HISTORY
        }) { submit(action = it) }
        return
    }
    val editing = editor
    if (editing != null) {
        TaskEditorScreen(editing.row, editing.options, assistant, mutating, issue, {
            editor = null
            issue = null
        }) { data ->
            submit {
                binding.save(data)
                tab = TasksTab.PLANS
                editor = null
            }
        }
        return
    }

    LaunchedEffect(tab, updated) {
        try {
            if (tab == TasksTab.PLANS) {
                val page = binding.calendars()
                plans = page
                morePlans = page.size == TaskBinding.PAGE
            }
            if (tab == TasksTab.HISTORY) {
                val page = binding.entries(false)
                history = page.entries
                moreHistory = page.more
            }
            do {
                val open = mutableListOf<WireTaskRow>()
                var cursor: WireBeforeTask? = null
                do {
                    val page = binding.entries(true, cursor)
                    open.addAll(page.entries)
                    cursor = page.more
                } while (cursor != null)
                active = open
                if (tab == TasksTab.ACTIVE) chats = binding.chats()
                if (tab == TasksTab.HISTORY) break
                if (tab == TasksTab.PLANS) {
                    val visible = plans.orEmpty()
                    val delayMs = if (open.isNotEmpty() || visible.any { it.state == WireCalendarState.Waiting }) {
                        1400L
                    } else {
                        visible.mapNotNull { (it.state as? WireCalendarState.Due)?.at }.minOrNull()
                            ?.let { (it - System.currentTimeMillis()).coerceAtLeast(1L) } ?: break
                    }
                    delay(delayMs)
                    val visibleCount = plans.orEmpty().size
                    val refreshed = mutableListOf<WirePlanCard>()
                    do {
                        val page = binding.calendars(refreshed.lastOrNull()?.id)
                        refreshed.addAll(page)
                        morePlans = page.size == TaskBinding.PAGE
                    } while (morePlans && refreshed.size < visibleCount)
                    plans = refreshed
                } else delay(if (open.isEmpty()) 1400 else 400)
            } while (true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = e.chatIssue()
        }
    }
    val openPlans = active.orEmpty().map { it.plan }.toSet()
    Box(Modifier.fillMaxSize()) {
        SubPageScaffold(
            title = stringResource(R.string.local_tasks_title),
            onBack = onBack,
            actions = {
                IconButton(onClick = { edit(null) }, enabled = !mutating) {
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
                if (notificationsAvailable == false) item {
                    TaskSurface {
                        TaskCaption(stringResource(R.string.local_tasks_notifications_off))
                        TextButton(onClick = onOpenNotifications) { Text(stringResource(R.string.local_tasks_notifications)) }
                    }
                }
                issue?.let { message ->
                    item {
                        TextButton({
                            issue = null
                            updated++
                        }) { TaskError(message) }
                    }
                }
                when (tab) {
                    TasksTab.ACTIVE -> {
                        items(chats, key = { "chat:" + it.address }) { row ->
                            TaskSurface {
                                TaskHeading(row.name)
                                TaskCaption(row.excerpt)
                                FlowRow {
                                    TextButton({ chat(row.address) }) {
                                        Text(stringResource(if (row.attention) R.string.local_tasks_open_approval else R.string.local_tasks_open_chat))
                                    }
                                    TextButton({ submit { binding.stop(TurnRef(row.address, checkNotNull(row.run))) } }, enabled = !mutating) {
                                        Text(stringResource(R.string.local_tasks_stop))
                                    }
                                }
                            }
                        }
                        if (active == null) item { TaskCaption(stringResource(R.string.local_tasks_loading)) }
                        else if (active.isNullOrEmpty() && chats.isEmpty()) item { TaskCaption(stringResource(R.string.local_tasks_no_active)) }
                        items(active.orEmpty(), key = { it.entryKey }) { row ->
                            TaskRunCard(binding, row, names, mutating, true, { journal = row.link }) { submit(action = it) }
                        }
                    }

                    TasksTab.PLANS -> {
                        if (plans == null) item { TaskCaption(stringResource(R.string.local_tasks_loading)) }
                        else if (plans.isNullOrEmpty()) item { TaskCaption(stringResource(R.string.local_tasks_no_plans)) }
                        items(plans.orEmpty(), key = { it.id }) { row ->
                            TaskPlanCard(
                                row, row.id in openPlans, mutating, row.assistant?.target?.assistant?.let(names::get),
                                if (row.assistant?.needs_confirmation == true) R.string.vps_needs_review else null,
                                { edit(row) }, { tab = TasksTab.ACTIVE },
                                { confirm = ConfirmChange(row, WireClockChange.Run(java.util.UUID.randomUUID().toString())) },
                                { toggle ->
                                    when (toggle) {
                                        WirePlanToggle.Resume -> confirm = ConfirmChange(row, WireClockChange.Resume)
                                        WirePlanToggle.Pause -> submit { binding.change(row, WireClockChange.Pause) }
                                    }
                                }, { confirm = ConfirmChange(row, WireClockChange.Delete) }
                            )
                        }
                        if (morePlans) item {
                            TextButton({
                                submit(false) {
                                    val current = checkNotNull(plans)
                                    val page = binding.calendars(current.last().id)
                                    plans = current + page
                                    morePlans = page.size == TaskBinding.PAGE
                                }
                            }, enabled = !mutating) { Text(stringResource(R.string.resident_earlier)) }
                        }
                    }

                    TasksTab.HISTORY -> {
                        if (history == null) item { TaskCaption(stringResource(R.string.local_tasks_loading)) }
                        else if (history.isNullOrEmpty()) item { TaskCaption(stringResource(R.string.local_tasks_no_history)) }
                        items(history.orEmpty(), key = { it.entryKey }) { row ->
                            TaskRunCard(binding, row, names, mutating, false, { journal = row.link }) { submit(action = it) }
                        }
                        moreHistory?.let { cursor ->
                            item {
                                TextButton({
                                    submit(false) {
                                        val page = binding.entries(false, cursor)
                                        history = history.orEmpty() + page.entries
                                        moreHistory = page.more
                                    }
                                }, enabled = !mutating) { Text(stringResource(R.string.resident_earlier)) }
                            }
                        }
                    }
                }
            }
        }
    }

    confirm?.let { pending ->
        val task = pending.row
        val removing = pending.change == WireClockChange.Delete
        val action = when (pending.change) {
            WireClockChange.Resume -> R.string.local_tasks_resume
            is WireClockChange.Run -> R.string.local_tasks_run_now
            WireClockChange.Delete -> R.string.local_tasks_delete
            WireClockChange.Pause -> R.string.local_tasks_pause
        }
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(action)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (removing) Text(stringResource(R.string.local_tasks_delete_prompt, task.title))
                    else {
                        TaskCaption(stringResource(R.string.local_tasks_reconfirm))
                        Text(task.title)
                        task.assistant?.let { who ->
                            Text(names[who.target.assistant]?.let { stringResource(R.string.local_tasks_assigned_assistant, it) }
                                ?: stringResource(R.string.local_tasks_assistant_unavailable))
                            Text(
                                stringResource(
                                    R.string.local_tasks_preview_settings,
                                    who.model,
                                    who.workspace?.let { taskSpaceLabel(it) } ?: stringResource(R.string.task_space_none),
                                    stringResource(who.mode.label())
                                )
                            )
                        }
                        Text(task.instruction)
                    }
                    issue?.let { TaskError(it) }
                }
            },
            confirmButton = {
                InFocusedWindow { focused ->
                    TextButton(enabled = !mutating && task.id !in openPlans, onClick = {
                        submit {
                            val link = binding.change(task, pending.change, focused)
                            confirm = null
                            tab = when (link) {
                                is WireTaskLink.Clock -> TasksTab.HISTORY
                                is WireTaskLink.Run -> TasksTab.ACTIVE
                                null -> tab
                            }
                        }
                    }) { Text(stringResource(action)) }
                }
            },
            dismissButton = { TextButton({ confirm = null }) { Text(stringResource(R.string.local_tasks_cancel)) } },
        )
    }
}

private val WireTaskRow.entryKey: String get() = com.henry.dalapp.taskLocation(link).toString()
private val WireTaskRow.runId: Long? get() = (link as? WireTaskLink.Run)?.value

private fun taskStatus(status: WireTaskOutcome) = when (status) {
    WireTaskOutcome.Active -> R.string.local_tasks_run_running
    WireTaskOutcome.Approval -> R.string.local_tasks_open_approval
    WireTaskOutcome.Suspended -> R.string.local_tasks_run_continuing
    WireTaskOutcome.Completed, WireTaskOutcome.Matched -> R.string.local_tasks_run_succeeded
    WireTaskOutcome.Clear, WireTaskOutcome.Repeated -> R.string.local_tasks_run_quiet
    WireTaskOutcome.Baseline -> R.string.resident_release_first
    WireTaskOutcome.Unknown -> R.string.resident_check_receipt
    WireTaskOutcome.Interrupted -> R.string.local_tasks_run_interrupted
    WireTaskOutcome.Stopped -> R.string.local_tasks_run_stopped
    WireTaskOutcome.Denied -> R.string.vps_denied
    WireTaskOutcome.Failed -> R.string.local_tasks_run_failed
}

@Composable
private fun TaskRunCard(
    binding: TaskBinding,
    row: WireTaskRow,
    names: Map<String, String>,
    busy: Boolean,
    controls: Boolean,
    open: (() -> Unit)?,
    submit: (suspend () -> Unit) -> Unit
) {
    val title = row.title
    val status = row.status
    val owner = row.assistant
    val run = row.runId
    val ref = if (owner == null) null else TurnRef(owner, checkNotNull(run))
    var expanded by rememberSaveable(row.entryKey) { mutableStateOf(open == null) }
    var detail by remember(row.entryKey, status) { mutableStateOf<WireTaskLog?>(null) }
    var problem by remember(row.entryKey) { mutableStateOf<Int?>(null) }
    LaunchedEffect(expanded, run, status) {
        if (run != null && (expanded || status == WireTaskOutcome.Suspended)) {
            problem = null
            try {
                detail = binding.detail(run)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.chatIssue()
            }
        }
    }
    val result = when (row.release_issue) {
        WireReleaseIssue.Limited -> stringResource(R.string.resident_release_limit)
        WireReleaseIssue.Missing -> stringResource(R.string.resident_release_missing)
        WireReleaseIssue.Oversize, WireReleaseIssue.Malformed -> stringResource(R.string.resident_release_invalid)
        WireReleaseIssue.Network, WireReleaseIssue.Unavailable -> stringResource(R.string.resident_release_connect)
        null -> if (expanded) detail?.answer ?: row.answer else row.answer
    }

    TaskSurface {
        TaskHeading(title)
        TaskCaption(stringResource(taskStatus(status)))
        row.workspace?.let { TaskCaption(stringResource(R.string.task_space_selected, taskSpaceLabel(it))) }
        if (owner != null) TaskCaption(names[owner]?.let { stringResource(R.string.local_tasks_assigned_assistant, it) }
            ?: stringResource(R.string.local_tasks_assistant_unavailable))
        TaskCaption(stringResource(R.string.local_tasks_run_started, taskDateTime(row.started)))
        if (status == WireTaskOutcome.Interrupted) TaskCaption(stringResource(R.string.local_tasks_run_interrupted_hint))
        if (expanded || ref == null) SelectionContainer { Text(row.instruction) }
        if (result != null) {
            if (expanded) SelectionContainer { Text(result, style = MaterialTheme.typography.bodyMedium) }
            else Text(result, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        }
        problem?.let { TaskError(it) }
        if (controls && ref != null) {
            val tool = row.tool
            val approval = row.review
            if (tool != null || approval != null) {
                ScopeDecision(binding.resident, ref, title, tool, approval, names, busy, submit)
            }
            row.receipt?.unresolved(ref)?.let {
                ScopeReceipt(binding.resident, it, title, busy, submit)
            }
        }
        FlowRow {
            open?.let { TextButton(it) { Text(stringResource(R.string.local_tasks_open_result)) } }
            TextButton({ expanded = !expanded }) {
                Text(stringResource(if (expanded) R.string.local_tasks_hide_details else R.string.local_tasks_run_details))
            }
            if (controls && ref != null) {
                detail?.cursor?.let { cursor ->
                    TextButton({ submit { binding.resume(cursor) } }, enabled = !busy) {
                        Text(stringResource(R.string.local_tasks_resume))
                    }
                }
                if (row.can_stop) TextButton({ submit { binding.stop(ref) } }, enabled = !busy) {
                    Text(stringResource(R.string.local_tasks_stop))
                }
            }
        }
    }
}

private data class JournalFailure(val label: Int, val retryable: Boolean)

@Composable
private fun TaskJournal(
    binding: TaskBinding,
    link: WireTaskLink,
    names: Map<String, String>,
    refresh: Int,
    busy: Boolean,
    issue: Int?,
    back: () -> Unit,
    submit: (suspend () -> Unit) -> Unit
) {
    var shown by remember(link) { mutableStateOf<WireTaskRow?>(null) }
    var transcript by remember(link) { mutableStateOf<PrivateTurn?>(null) }
    var error by remember(link) { mutableStateOf<JournalFailure?>(null) }
    var reread by remember(link) { mutableStateOf(0) }
    BackHandler(onBack = back)
    LaunchedEffect(link, refresh, reread) {
        try {
            do {
                val row = binding.entry(link)
                shown = row
                val running = row.active
                val run = row.runId
                if (run != null && (!running || transcript == null || row.tool != null)) {
                    transcript = binding.transcript(run)
                }
                error = null
                if (!running) break
                delay(500)
            } while (true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is HomeFailure && e.code == "missing") {
                shown = null
                transcript = null
                error = JournalFailure(R.string.local_tasks_journal_missing, retryable = false)
            } else error = JournalFailure(e.chatIssue(), retryable = (e as? HomeFailure)?.code != "denied")
        }
    }
    SubPageScaffold(stringResource(R.string.local_tasks_open_result), back) { padding ->
        LazyColumn(
            Modifier.dalappPageWidth().fillMaxSize().padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)
        ) {
            issue?.let { message -> item { TaskError(message) } }
            error?.let { failure ->
                item {
                    TaskError(failure.label)
                    if (failure.retryable) TextButton({ reread++ }) {
                        Text(stringResource(R.string.message_retry_step))
                    }
                }
            }
            val current = shown
            if (current == null) {
                if (error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            } else {
                item { TaskRunCard(binding, current, names, busy, current.active, null, submit) }
                val journal = transcript
                if (journal != null) {
                    val tools = groupReceipts(journal.lines).filter { it.batches.isNotEmpty() }
                    items(tools, key = { it.message.id }) { batch -> ToolHistory(batch, null, journal.toolHistory) }
                    if (journal.audience != null) item {
                        val ref = TurnRef(checkNotNull(current.assistant), checkNotNull(current.runId))
                        ReleasedParts(binding.resident, ref, journal.audience)
                    }
                }
            }
        }
    }
}
