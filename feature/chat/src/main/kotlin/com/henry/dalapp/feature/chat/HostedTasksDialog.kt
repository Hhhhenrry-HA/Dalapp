package com.henry.dalapp.feature.chat

import com.henry.dalapp.host.ToolTimeline
import com.henry.dalapp.host.ToolActivity
import com.henry.dalapp.designsystem.R as DesignR
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostTask
import com.henry.dalapp.storage.HostFailure
import com.henry.dalapp.storage.HostedModel
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.tasks.TaskKind
import com.henry.dalapp.tasks.TaskRepeat
import com.henry.dalapp.tasks.forSchedule
import com.henry.dalapp.tasks.TaskTiming
import com.henry.dalapp.ui.markdown.MarkdownText
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal enum class TaskChange(val action: String, val label: Int) {
    CREATE("schedule", R.string.hosted_tasks_create),
    PAUSE("pauseTask", R.string.local_tasks_pause),
    RESUME("resumeTask", R.string.local_tasks_resume),
    RUN_NOW(com.henry.dalapp.host.RUN_TASK_NOW, R.string.local_tasks_run_now),
    DELETE("deleteTask", R.string.hosted_tasks_delete_confirm);

    val needsGrant get() = this == CREATE || this == RESUME || this == RUN_NOW
}

internal data class TaskWrite(val change: TaskChange, val task: HostTask, val model: HostedModel? = null) {
    // An unchanged read cannot rule out a late commit. Never repeat a write on transport failure.
    fun reflected(tasks: List<HostTask>): Boolean {
        val current = tasks.find { it.id == task.id }
        return when (change) {
            TaskChange.RUN_NOW -> current?.manualAt != null && current.revision == task.revision + 1
            TaskChange.CREATE -> current != null
            TaskChange.DELETE -> current == null
            TaskChange.PAUSE -> current != null && current.revision > task.revision && current.paused
            TaskChange.RESUME -> current != null && current.revision > task.revision && !current.paused
        }
    }
}

internal data class TaskListing(val tasks: List<HostTask>, val runs: List<HostRun>)
internal data class TaskJournal(
    val run: HostRun,
    val rows: List<AgentMessage> = emptyList(),
    val first: Long? = null,
    val loaded: Boolean = false,
    val hasEarlier: Boolean = false,
)

internal class HostedTaskState(private val scope: CoroutineScope, private val request: suspend (HostRequest) -> HostReply) {
    var listing by mutableStateOf<TaskListing?>(null)
        private set
    var journal by mutableStateOf<TaskJournal?>(null)
        private set
    var reading by mutableStateOf(false)
        private set
    var sending by mutableStateOf(false)
        private set
    var pending by mutableStateOf<TaskWrite?>(null)
        private set
    var listCurrent by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
        private set
    var editor by mutableStateOf<HostedTaskEditor?>(null)
        private set
    var confirm by mutableStateOf<TaskWrite?>(null)
        private set
    var release by mutableStateOf(false)
        private set

    fun load() {
        if (reading || sending) return
        reading = true
        scope.launch { try { readTasks() } finally { reading = false } }
    }

    private suspend fun call(req: HostRequest): HostReply = request(req).also { if (!it.ok) throw HostFailure(it.error) }

    private fun showList(reply: HostReply) {
        listing = TaskListing(reply.tasks, reply.taskRuns)
        listCurrent = true
    }

    private suspend fun readTasks(keepError: Boolean = false) {
        if (!keepError) error = null
        try {
            val reply = call(HostRequest("tasks"))
            showList(reply)
            val write = pending ?: return
            if (write.reflected(reply.tasks)) {
                pending = null
                if (write.change == TaskChange.CREATE) editor = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            listCurrent = false
            if (!keepError) error = (e as? HostFailure)?.code.taskError() ?: R.string.hosted_tasks_read_failed
        }
    }

    fun startEditor() { editor = HostedTaskEditor(); error = null }
    fun propose(write: TaskWrite) { confirm = write; error = null }
    fun proposeRelease() { release = true }
    fun releasePending() {
        pending = null
        release = false
        editor = null
        listCurrent = false
        load()
    }

    fun back(): Boolean {
        when {
            sending -> Unit
            release -> release = false
            confirm != null -> confirm = null
            journal != null -> { journal = null; error = null }
            editor != null && pending == null -> editor = null
            else -> return false
        }
        return true
    }

    fun mutate(write: TaskWrite) {
        if (sending || reading || pending != null || !listCurrent) return
        confirm = null
        if ((write.change == TaskChange.CREATE || write.change == TaskChange.RESUME) &&
            write.task.timing.nextAfter(System.currentTimeMillis()) == null) {
            error = R.string.local_tasks_past_start
            return
        }
        sending = true
        error = null
        scope.launch {
            try {
                showList(call(HostRequest(write.change.action, task = write.task, modelGrant = write.model?.grant)))
                if (write.change == TaskChange.CREATE) editor = null
            } catch (e: CancellationException) {
                pending = write
                throw e
            } catch (e: Exception) {
                val code = (e as? HostFailure)?.code
                val rejection = code.taskError()
                if (rejection == null) {
                    pending = write
                    readTasks()
                } else {
                    error = rejection
                    if (code == "STALE" || code == "NOT_FOUND") {
                        listCurrent = false
                        readTasks(keepError = true)
                    }
                }
            } finally { sending = false }
        }
    }

    /** Reading a receipt does not depend on the plan still existing or the run fitting on page one. */
    fun selectReceipt(receipt: com.henry.dalapp.host.HostTaskReceipt) {
        journal = TaskJournal(HostRun(receipt.id, receipt.status, taskId = receipt.taskId,
            taskTitle = receipt.taskTitle, startedAt = receipt.startedAt))
        error = null
    }

    fun open(run: HostRun) {
        if (sending || reading) return
        journal = TaskJournal(run)
        loadJournal(earlier = false)
    }

    fun loadJournal(earlier: Boolean) {
        val current = journal ?: return
        if (reading || sending) return
        val before = if (earlier) current.first ?: return else null
        reading = true
        error = null
        scope.launch {
            try {
                val reply = call(HostRequest("taskLog", runId = current.run.id, before = before))
                val run = checkNotNull(reply.run).also { check(it.id == current.run.id) }
                check(!reply.hasEarlier || (reply.messages.isNotEmpty() && (before == null || reply.firstSequence < before)))
                if (journal === current) journal = TaskJournal(run,
                    if (earlier) (reply.messages + current.rows).distinctBy { it.id } else reply.messages,
                    if (reply.messages.isEmpty() && earlier) current.first else reply.firstSequence,
                    loaded = true, hasEarlier = reply.hasEarlier)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val code = (e as? HostFailure)?.code
                if (journal === current) error = if (code == "NOT_FOUND") R.string.local_tasks_journal_missing
                    else code.taskError() ?: R.string.hosted_tasks_journal_failed
            } finally { reading = false }
        }
    }
}

private fun String?.taskError(): Int? = when (this) {
    "STALE" -> R.string.hosted_chat_changed
    "NOT_FOUND" -> R.string.hosted_tasks_not_found
    "AUTH" -> R.string.hosted_chat_auth
    "UNSUPPORTED" -> R.string.hosted_chat_unsupported
    "INVALID" -> R.string.hosted_chat_invalid
    "MODEL_UNAVAILABLE" -> R.string.hosted_chat_model_missing
    "BUSY" -> R.string.local_tasks_running_block
    "TASK_LIMIT" -> R.string.hosted_tasks_limit
    "CHECK_REQUIRES_TOOLS" -> R.string.local_tasks_check_model
    else -> null
}

internal class HostedTaskEditor {
    var kind by mutableStateOf(TaskKind.ASSISTANT)
    var approval by mutableStateOf(ApprovalMode.ASK)
    private val id = UUID.randomUUID().toString()
    val zone: ZoneId = ZoneId.systemDefault()
    var start by mutableStateOf(LocalDateTime.now(zone).plusHours(1).truncatedTo(ChronoUnit.MINUTES))
    var title by mutableStateOf("")
    var instruction by mutableStateOf("")
    var repeat by mutableStateOf(TaskRepeat.ONCE)
    var interval by mutableStateOf("60")
    var attempted by mutableStateOf(false)

    val titleValid get() = title.isNotBlank() && title.trim().length <= HostTask.MAX_TITLE && title.none(Char::isISOControl)
    val dateValid get() = start.year in 1970..9999
    val instructionValid get() = instruction.isNotBlank() && instruction.trim().length <= HostTask.MAX_INSTRUCTION
    val intervalValid get() = repeat != TaskRepeat.INTERVAL || (interval.toIntOrNull() ?: 0) >= TaskTiming.MIN_INTERVAL
    val pastOnce get() = repeat == TaskRepeat.ONCE && start.atZone(zone).toInstant().toEpochMilli() <= System.currentTimeMillis()

    fun build(assistant: HostAssistant): HostTask? {
        attempted = true
        if (!titleValid || !instructionValid || !intervalValid || pastOnce || !dateValid) return null
        return HostTask(id, title.trim(), instruction.trim(),
            TaskTiming(start.toString(), zone.id, repeat, if (repeat == TaskRepeat.INTERVAL) interval.toInt() else 60),
            assistant.modelId, approval.forSchedule(assistant.mode), kind = kind)
    }
}

@Composable
internal fun HostedTasksDialog(
    assistant: HostAssistant,
    deviceName: String,
    model: HostedModel?,
    verified: Boolean,
    state: HostedTaskState,
    download: suspend (HostFileRequest) -> HostFileChunk,
    onClose: () -> Unit,
) {
    val journal = state.journal
    LaunchedEffect(state, journal?.run?.id) {
        snapshotFlow { !state.reading && !state.sending }.first { it }
        if (journal == null) state.load() else if (state.journal?.loaded == false && state.error == null) state.loadJournal(earlier = false)
    }
    val editor = state.editor
    val confirm = state.confirm
    val listing = state.listing
    val pending = state.pending
    val active = assistant.active?.let { run -> run.taskId.isNotBlank() || listing?.runs?.any { it.id == run.id } == true } == true
    val canRead = !state.reading && !state.sending
    val canWrite = verified && canRead && state.listCurrent && pending == null
    val hasModel = model != null
    val canCheck = model?.draftPreset?.supportsTools == true
    val needsGrant = confirm?.change?.needsGrant == true
    val permissionsMatch = !needsGrant || confirm != null && model != null && confirm.model == model && confirm.task.matches(assistant) &&
        (confirm.task.kind != TaskKind.CHECK || canCheck)
    val broadGrant = needsGrant && confirm?.task?.mode == ApprovalMode.AUTO
    var acknowledged by remember(confirm) { mutableStateOf(false) }
    fun back() { if (!state.back()) onClose() }

    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(horizontal = 12.dp)
                .widthIn(max = 560.dp).fillMaxWidth().fillMaxHeight(0.94f),
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val screen = when {
                    state.release -> R.string.hosted_chat_release
                    confirm != null -> confirm.change.label
                    journal != null -> R.string.hosted_tasks_journal
                    editor != null -> R.string.local_tasks_add
                    else -> R.string.local_tasks_plans
                }
                Text(stringResource(screen), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                HostedTaskCaption(stringResource(R.string.local_tasks_option_qualified, assistant.name, deviceName))
                if (active) TextButton(enabled = !state.sending, onClick = onClose) {
                    Text(stringResource(R.string.hosted_tasks_back_to_chat))
                }
                if (!verified) HostedTaskCaption(stringResource(R.string.hosted_tasks_unverified))
                if (state.sending || state.reading) LinearProgressIndicator(Modifier.fillMaxWidth())
                key(screen) {
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (state.error != null) item { state.error?.let { TaskError(it) } }
                        if (pending != null && !state.release) item {
                            HostedTaskCaption(stringResource(R.string.hosted_tasks_pending, pending.task.title))
                            if (journal == null) FlowRow {
                                TextButton(enabled = canRead, onClick = state::load) { Text(stringResource(R.string.hosted_chat_keep_checking)) }
                                TextButton(enabled = canRead, onClick = state::proposeRelease) { Text(stringResource(R.string.hosted_chat_release)) }
                            }
                        }
                        when {
                            state.release -> item { Text(stringResource(R.string.hosted_tasks_release_detail)) }
                            confirm != null -> item {
                                Text(stringResource(if (confirm.change == TaskChange.DELETE) R.string.hosted_tasks_delete_detail
                                    else R.string.hosted_tasks_confirm_permissions, confirm.task.title))
                                if (needsGrant) {
                                    confirm.model?.let { Text("${it.name} · ${it.service}", style = MaterialTheme.typography.titleMedium) }
                                    Text(stringResource(confirm.task.kind.label()))
                                    Text(confirm.task.instruction)
                                    if (confirm.change == TaskChange.RUN_NOW) HostedTaskCaption(stringResource(R.string.hosted_tasks_run_now_hint))
                                    else HostedTiming(confirm.task)
                                    TaskPermissions(confirm.task)
                                }
                                if (broadGrant) Row(
                                    Modifier.fillMaxWidth().toggleable(acknowledged, role = Role.Checkbox, onValueChange = { acknowledged = it }),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(checked = acknowledged, onCheckedChange = null, modifier = Modifier.padding(8.dp))
                                    Text(stringResource(R.string.hosted_tasks_accept_auto))
                                }
                                if (!permissionsMatch) TaskError(R.string.hosted_tasks_settings_changed)
                            }
                            journal != null -> {
                                item {
                                    HostedRunSummary(journal.run)
                                    if (journal.hasEarlier) TextButton(enabled = canRead, onClick = { state.loadJournal(true) }) {
                                        Text(stringResource(R.string.hosted_chat_earlier))
                                    }
                                    if (journal.loaded && journal.rows.isEmpty()) HostedTaskCaption(stringResource(R.string.hosted_tasks_empty_journal))
                                }
                                val timeline = ToolTimeline(journal.rows)
                                items(timeline.rows, key = { it.id }) { row ->
                                    JournalRow(row, timeline) { activity ->
                                        HostedFileDeliveries(activity.steps, verified && assistant.active == null,
                                            taskRunId = journal.run.id, fetch = download)
                                    }
                                }
                            }
                            editor != null -> item { HostedTaskFields(editor, canWrite, assistant.mode, canCheck) }
                            listing == null -> if (state.reading) item { HostedTaskCaption(stringResource(R.string.local_tasks_loading)) }
                            else -> {
                                if (listing.tasks.isEmpty()) item { HostedTaskCaption(stringResource(R.string.local_tasks_no_plans)) }
                                items(listing.tasks, key = { "task/${it.id}" }) { task ->
                                    val running = assistant.active?.taskId == task.id
                                    HostedTaskListRow(task, canWrite && !running, hasModel, canCheck) { change ->
                                        val write = TaskWrite(change, if (change.needsGrant) task.confirmedFor(assistant) else task,
                                            model.takeIf { change.needsGrant })
                                        if (change == TaskChange.PAUSE) state.mutate(write) else state.propose(write)
                                    }
                                }
                                item { Text(stringResource(R.string.hosted_tasks_latest_runs), Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.titleMedium) }
                                if (listing.runs.isEmpty()) item { HostedTaskCaption(stringResource(R.string.local_tasks_no_history)) }
                                items(listing.runs, key = { "run/${it.id}" }) { run ->
                                    HostedRunSummary(run)
                                    TextButton(enabled = canRead, onClick = { state.open(run) }) { Text(stringResource(R.string.hosted_tasks_journal)) }
                                }
                            }
                        }
                    }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(enabled = !state.sending, onClick = ::back) {
                        Text(stringResource(if (journal != null || confirm != null || state.release || (editor != null && pending == null))
                            R.string.hosted_tasks_back else R.string.hosted_chat_close))
                    }
                    when {
                        state.release -> Button(enabled = canRead, onClick = state::releasePending) {
                            Text(stringResource(R.string.hosted_chat_release))
                        }
                        confirm != null -> Button(enabled = canWrite && permissionsMatch && (!broadGrant || acknowledged), onClick = { state.mutate(confirm) }) {
                            Text(stringResource(confirm.change.label))
                        }
                        journal != null -> TextButton(enabled = canRead, onClick = { state.loadJournal(false) }) {
                            Text(stringResource(R.string.hosted_tasks_latest_page))
                        }
                        editor != null && pending == null -> {
                            if (!state.listCurrent) TextButton(enabled = canRead, onClick = state::load) {
                                Text(stringResource(R.string.hosted_chat_refresh))
                            }
                            Button(enabled = canWrite && hasModel && (editor.kind != TaskKind.CHECK || canCheck), onClick = {
                                editor.build(assistant)?.let { state.propose(TaskWrite(TaskChange.CREATE, it, model)) }
                            }) { Text(stringResource(R.string.hosted_tasks_review)) }
                        }
                        editor == null -> {
                            TextButton(enabled = canRead && pending == null, onClick = state::load) { Text(stringResource(R.string.hosted_chat_refresh)) }
                            Button(enabled = canWrite && hasModel, onClick = state::startEditor) { Text(stringResource(R.string.local_tasks_add)) }
                        }
                    }
                }
                if (!hasModel && confirm == null && journal == null) TaskError(R.string.hosted_chat_model_missing)
            }
        }
    }
}

@Composable
private fun HostedTaskFields(editor: HostedTaskEditor, enabled: Boolean, mode: ApprovalMode, canCheck: Boolean) {
    val context = LocalContext.current
    var choosingRepeat by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TaskChoiceField(
            label = stringResource(R.string.local_tasks_kind),
            selected = stringResource(editor.kind.label()),
            choices = TaskKind.entries.filter { it.usesModel }.map { it to stringResource(it.label()) },
            enabled = enabled,
            onChoose = { editor.kind = it },
        )
        if (editor.kind == TaskKind.CHECK) {
            if (canCheck) HostedTaskCaption(stringResource(R.string.hosted_tasks_check_hint))
            else TaskError(R.string.local_tasks_check_model)
        }
        TaskApprovalField(editor.approval, mode, enabled) { editor.approval = it }
        OutlinedTextField(editor.title, { editor.title = it }, Modifier.fillMaxWidth(), enabled = enabled,
            label = { Text(stringResource(R.string.local_tasks_field_title)) }, singleLine = true,
            isError = editor.attempted && !editor.titleValid,
            supportingText = if (editor.attempted && !editor.titleValid) ({ Text(stringResource(R.string.local_tasks_text_length, HostTask.MAX_TITLE)) }) else null)
        OutlinedTextField(editor.instruction, { editor.instruction = it }, Modifier.fillMaxWidth(), enabled = enabled,
            label = { Text(stringResource(editor.kind.instructionLabel())) }, minLines = 3, maxLines = 6,
            isError = editor.attempted && !editor.instructionValid,
            supportingText = if (editor.attempted && !editor.instructionValid) ({ Text(stringResource(R.string.local_tasks_text_length, HostTask.MAX_INSTRUCTION)) }) else null)
        Text(stringResource(R.string.local_tasks_schedule), style = MaterialTheme.typography.titleMedium)
        HostedTaskCaption(editor.start.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)))
        HostedTaskCaption(stringResource(R.string.local_tasks_timezone, editor.zone.id))
        if (editor.attempted && !editor.dateValid) TaskError(R.string.local_tasks_invalid_start)
        else if (editor.attempted && editor.pastOnce) TaskError(R.string.local_tasks_past_start)
        FlowRow {
            TextButton(enabled = enabled, onClick = {
                val start = editor.start
                DatePickerDialog(context, { _, y, m, d -> editor.start = LocalDate.of(y, m + 1, d).atTime(editor.start.toLocalTime()) },
                    start.year, start.monthValue - 1, start.dayOfMonth).show()
            }) { Text(stringResource(R.string.local_tasks_pick_date)) }
            TextButton(enabled = enabled, onClick = {
                val start = editor.start
                TimePickerDialog(context, { _, h, m -> editor.start = editor.start.toLocalDate().atTime(h, m) },
                    start.hour, start.minute, android.text.format.DateFormat.is24HourFormat(context)).show()
            }) { Text(stringResource(R.string.local_tasks_pick_time)) }
        }
        Box {
            TextButton(enabled = enabled, onClick = { choosingRepeat = true }) {
                Text(stringResource(R.string.local_tasks_option_qualified,
                    stringResource(R.string.local_tasks_repeat), stringResource(editor.repeat.label())))
            }
            DropdownMenu(expanded = choosingRepeat, onDismissRequest = { choosingRepeat = false }) {
                for (choice in TaskRepeat.entries) DropdownMenuItem(text = { Text(stringResource(choice.label())) },
                    onClick = { editor.repeat = choice; choosingRepeat = false })
            }
        }
        if (editor.repeat == TaskRepeat.INTERVAL) OutlinedTextField(editor.interval, { editor.interval = it },
            Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
            label = { Text(stringResource(R.string.local_tasks_interval_minutes)) },
            isError = editor.attempted && !editor.intervalValid,
            supportingText = { Text(stringResource(R.string.local_tasks_invalid_interval, TaskTiming.MIN_INTERVAL)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
}

@Composable
private fun HostedTiming(task: HostTask) {
    val timing = task.timing
    HostedTaskCaption(LocalDateTime.parse(timing.start).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)))
    HostedTaskCaption(stringResource(R.string.local_tasks_timezone, timing.zone))
    HostedTaskCaption(if (timing.repeat == TaskRepeat.INTERVAL) stringResource(R.string.local_tasks_repeat_minutes, timing.minutes)
        else stringResource(timing.repeat.label()))
}

@Composable
private fun TaskPermissions(task: HostTask) {
    HostedTaskCaption(stringResource(R.string.hosted_tasks_tool_approval, stringResource(task.mode.label())))
    HostedTaskCaption(stringResource(R.string.hosted_tasks_no_push))
}

@Composable
private fun HostedTaskListRow(task: HostTask, enabled: Boolean, hasModel: Boolean, canCheck: Boolean, onChange: (TaskChange) -> Unit) {
    val next = task.nextAt
    val queued = task.manualAt != null
    val missingTools = task.kind == TaskKind.CHECK && !canCheck
    val canStart = enabled && hasModel && !queued && !missingTools
    Text(stringResource(R.string.local_tasks_option_qualified, task.title, stringResource(task.kind.label())), style = MaterialTheme.typography.titleMedium)
    HostedTaskCaption(task.instruction)
    HostedTiming(task)
    HostedTaskCaption(when {
        queued -> stringResource(R.string.local_tasks_queued)
        task.paused -> stringResource(R.string.local_tasks_paused)
        next != null -> stringResource(R.string.local_tasks_next, formatTaskMoment(next, ZoneId.of(task.timing.zone)))
        else -> stringResource(R.string.local_tasks_no_next)
    })
    if (task.paused && !queued) HostedTaskCaption(stringResource(R.string.hosted_tasks_reconfirm))
    if (missingTools && hasModel) TaskError(R.string.local_tasks_check_model)
    FlowRow {
        TextButton(enabled = canStart, onClick = { onChange(TaskChange.RUN_NOW) }) { Text(stringResource(R.string.local_tasks_run_now)) }
        if (task.paused && !queued && task.timing.nextAfter(System.currentTimeMillis()) != null) {
            TextButton(enabled = canStart, onClick = { onChange(TaskChange.RESUME) }) {
                Text(stringResource(R.string.local_tasks_resume))
            }
        } else if (task.dueAt != null) {
            TextButton(enabled = enabled, onClick = { onChange(TaskChange.PAUSE) }) { Text(stringResource(R.string.local_tasks_pause)) }
        }
        TextButton(enabled = enabled, onClick = { onChange(TaskChange.DELETE) }) { Text(stringResource(R.string.local_tasks_delete)) }
    }
}

fun hostedTaskStatusLabel(status: String) = when (status) {
    "RUNNING" -> R.string.local_tasks_run_running
    "APPROVAL" -> DesignR.string.status_waiting_for_you
    "SUCCEEDED" -> R.string.local_tasks_run_succeeded
    RunStatus.QUIET.name -> R.string.local_tasks_run_quiet
    "FAILED" -> R.string.local_tasks_run_failed
    "INTERRUPTED" -> R.string.local_tasks_run_interrupted
    "STOPPED" -> R.string.local_tasks_run_stopped
    else -> R.string.hosted_tasks_unknown_status
}

@Composable
private fun HostedRunSummary(run: HostRun) {
    Text(run.taskTitle, style = MaterialTheme.typography.titleMedium)
    if (run.startedAt > 0) HostedTaskCaption(stringResource(R.string.local_tasks_run_started, formatTaskMoment(run.startedAt)))
    HostedTaskCaption(stringResource(hostedTaskStatusLabel(run.status)))
    if (run.detail.isNotBlank()) Text(run.detail)
}

@Composable
private fun JournalRow(row: AgentMessage, timeline: ToolTimeline, files: @Composable (ToolActivity) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val activity = timeline.activity(row, generating = false)
        if (activity != null) {
            ToolHistory(activity)
            files(activity)
            ChatAttachments(activity.hostedMedia)
        }
        if (row.role != MessageRole.TOOL && row.content.isNotBlank()) MarkdownText(row.content)
        timeline.deliveredBody(row)?.let { MarkdownText(it) }
        if (row.role != MessageRole.TOOL) ChatAttachments(row.attachments.filter { it.isHostedMedia })
        if (row.attachments.any { !it.isHostedMedia }) HostedTaskCaption(stringResource(R.string.hosted_tasks_attachment))
    }
}

private fun formatTaskMoment(epoch: Long, zone: ZoneId = ZoneId.systemDefault()) = DateTimeFormatter
    .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withZone(zone).format(Instant.ofEpochMilli(epoch))

@Composable
private fun HostedTaskCaption(text: String) = Text(text, style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant)
