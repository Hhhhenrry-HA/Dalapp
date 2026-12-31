package com.henry.dalapp.feature.chat

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.flag
import com.henry.dalapp.mobile.string
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SectionCard
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.serialization.json.*

private val TaskStartDisplay = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)
private val TaskStartIso = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm", Locale.ROOT)

@Composable
internal fun taskSpaceLabel(space: JsonObject, choices: List<JsonObject> = emptyList()): String {
    val name = space.string("name")
    val shared = space.flag("shared")
    val peers = choices.filter { it.string("name") == name && it.flag("shared") == shared }
    val tag = identityMarker(space.string("id"), peers.map { it.string("id") })
    var label = if (tag == null) name else stringResource(R.string.local_tasks_option_qualified, name, tag)
    if (shared) label = stringResource(R.string.task_space_shared, label)
    return if (space.string("access") == "read") stringResource(R.string.task_space_read, label) else label
}

@Composable
internal fun TaskEditorScreen(
    original: CalendarRow?,
    options: TaskOptions,
    assistant: String?,
    saving: Boolean,
    failed: Int?,
    onBack: () -> Unit,
    remoteDevice: String? = null,
    onCreateWorkspace: ((JsonObject, String) -> Unit)? = null,
    onSave: (JsonObject) -> Unit,
) {
    val kinds = if (remoteDevice == null) TaskKind.entries else listOf(TaskKind.Work, TaskKind.Check)
    var assistantId by rememberSaveable { mutableStateOf(original?.assistant ?: assistant) }
    var title by rememberSaveable { mutableStateOf(original?.title.orEmpty()) }
    var kind by rememberSaveable { mutableStateOf(original?.kind ?: kinds.first()) }
    var instruction by rememberSaveable { mutableStateOf(original?.instruction.orEmpty()) }
    val zone = rememberSaveable { original?.zone ?: ZoneId.systemDefault().id }
    var start by rememberSaveable {
        mutableStateOf(
            original?.timing?.getValue("start")?.let { LocalDateTime.parse(it.jsonPrimitive.content).format(TaskStartDisplay) }
                ?: LocalDateTime.now(ZoneId.of(zone)).plusHours(1).truncatedTo(ChronoUnit.MINUTES).format(TaskStartDisplay)
        )
    }
    var repeat by rememberSaveable { mutableStateOf(original?.repeat ?: TaskRepeat.ONCE) }
    var minutes by rememberSaveable { mutableStateOf((original?.minutes ?: 60).toString()) }
    var service by rememberSaveable { mutableStateOf(original?.service) }
    var modelId by rememberSaveable { mutableStateOf(original?.model) }
    var approval by rememberSaveable { mutableStateOf(original?.mode ?: TaskMode.Ask) }
    var notice by rememberSaveable { mutableStateOf(original?.notice ?: TaskNotice.All) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val whenLocal = LocalDateTime.parse(start, TaskStartDisplay)
    val usesModel = kind == TaskKind.Work || kind == TaskKind.Check
    val owner = options.people.singleOrNull { it.id == assistantId }
    var spaceDraft by rememberSaveable {
        mutableStateOf((if (original == null) owner?.personal else original.workspace)?.toString())
    }
    val spaces = owner?.spaces.orEmpty()
    val seenSpace = spaceDraft?.let { Json.parseToJsonElement(it).jsonObject }
    val space = spaces.singleOrNull { it == seenSpace }
    val assistantNames = options.people.associate { it.id to it.name }
    val models = options.models
    val selectedModel = models.singleOrNull { it.service == service && it.model == modelId }
    val invalidMinutes = repeat == TaskRepeat.INTERVAL && (minutes.toIntOrNull() ?: 0) < options.minMinutes
    val unsupportedCheck = kind == TaskKind.Check && selectedModel?.tools == false
    val invalidTitle = title.isBlank() || title.trim().codePointCount(0, title.trim().length) > options.titleLimit
    val invalidInstruction = instruction.isBlank() || instruction.trim().codePointCount(0, instruction.trim().length) > options.instructionLimit
    val invalidMode = usesModel && owner != null && approval !in owner.modes
    val invalid = invalidTitle || invalidInstruction || invalidMinutes || invalidMode || unsupportedCheck ||
        (usesModel && (owner == null || selectedModel == null || space == null))
    val canEdit = !saving

    fun submit() {
        attempted = true
        if (invalid) return
        onSave(
            buildJsonObject {
                original?.let { put("previous", it.stamp) }
                put("title", title.trim())
                put("instruction", instruction.trim())
                put("notice", notice.name)
                putJsonObject("timing") {
                    put("start", whenLocal.format(TaskStartIso))
                    put("zone", zone)
                    when (repeat) {
                        TaskRepeat.INTERVAL -> putJsonObject("repeat") {
                            putJsonObject("interval") { put("ms", minutes.toLong() * 60_000L) }
                        }

                        TaskRepeat.WEEKLY -> putJsonObject("repeat") {
                            putJsonObject("weekly") { putJsonArray("days") { add(whenLocal.dayOfWeek.value) } }
                        }

                        else -> put("repeat", repeat.name.lowercase())
                    }
                }
                if (usesModel) putJsonObject("assignment") {
                    putJsonObject("Assistant") {
                        put("target", checkNotNull(owner).target)
                        put("policy", owner.policy)
                        put("workspace", checkNotNull(space))
                        put("service", checkNotNull(selectedModel).service)
                        put("service_revision", selectedModel.revision)
                        put("model", selectedModel.model)
                        put("mode", approval.name)
                        put("kind", kind.name)
                    }
                } else put("assignment", kind.name)
            }
        )
    }

    BackHandler(onBack = onBack)
    SubPageScaffold(
        title = stringResource(if (original == null) R.string.local_tasks_add else R.string.local_tasks_edit),
        onBack = onBack,
        actions = {
            TextButton(onClick = ::submit, enabled = canEdit) { Text(stringResource(R.string.local_tasks_save)) }
        },
    ) { padding ->
        Column(
            modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding()
                .verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            if (remoteDevice != null) Text(stringResource(R.string.remote_task_on, remoteDevice))
            if (failed != null) TaskError(failed)
            else if (attempted && invalid) TaskError(R.string.local_tasks_invalid_spec)
            if (original != null && original.due == null) {
                Text(
                    stringResource(R.string.local_tasks_save_enables),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                enabled = canEdit,
                label = { Text(stringResource(R.string.local_tasks_field_title)) },
                singleLine = true,
                isError = attempted && invalidTitle,
                supportingText = if (attempted && invalidTitle) ({ Text(stringResource(R.string.local_tasks_text_length, options.titleLimit)) }) else null,
                modifier = Modifier.fillMaxWidth(),
            )
            TaskChoiceField(
                label = stringResource(R.string.local_tasks_kind),
                selected = stringResource(kind.label()),
                choices = kinds.map { it to stringResource(it.label()) },
                enabled = canEdit,
                onChoose = { kind = it },
            )
            OutlinedTextField(
                value = instruction, onValueChange = { instruction = it }, enabled = canEdit,
                label = { Text(stringResource(kind.instructionLabel())) },
                singleLine = kind == TaskKind.Release, minLines = if (kind == TaskKind.Release) 1 else 3, maxLines = 8,
                isError = attempted && invalidInstruction,
                supportingText = when {
                    attempted && invalidInstruction -> ({ Text(stringResource(R.string.local_tasks_text_length, options.instructionLimit)) })
                    kind == TaskKind.Reminder -> ({ Text(stringResource(R.string.local_tasks_reminder_hint)) })
                    kind == TaskKind.Release -> ({ Text(stringResource(R.string.local_tasks_release_hint)) })
                    kind == TaskKind.Check -> ({ Text(stringResource(R.string.local_tasks_check_hint)) })
                    else -> null
                },
                modifier = Modifier.fillMaxWidth(),
            )
            SectionCard(stringResource(R.string.local_tasks_schedule)) {
                OutlinedTextField(
                    value = start,
                    onValueChange = {},
                    readOnly = true,
                    enabled = canEdit,
                    label = { Text(stringResource(R.string.local_tasks_start)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.local_tasks_timezone, zone),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = canEdit, onClick = {
                        val initial = whenLocal
                        DatePickerDialog(context, { _, year, month, day ->
                            start = LocalDate.of(year, month + 1, day).atTime(initial.toLocalTime()).format(TaskStartDisplay)
                        }, initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
                    }) { Text(stringResource(R.string.local_tasks_pick_date)) }
                    TextButton(enabled = canEdit, onClick = {
                        val initial = whenLocal
                        TimePickerDialog(context, { _, hour, minute ->
                            start = initial.toLocalDate().atTime(LocalTime.of(hour, minute)).format(TaskStartDisplay)
                        }, initial.hour, initial.minute, android.text.format.DateFormat.is24HourFormat(context)).show()
                    }) { Text(stringResource(R.string.local_tasks_pick_time)) }
                }
                TaskChoiceField(
                    label = stringResource(R.string.local_tasks_repeat),
                    selected = stringResource(repeat.label()),
                    choices = TaskRepeat.entries.map { it to stringResource(it.label()) },
                    enabled = canEdit,
                    onChoose = { repeat = it },
                )
                if (repeat == TaskRepeat.INTERVAL) OutlinedTextField(
                    value = minutes, onValueChange = { minutes = it }, enabled = canEdit,
                    label = { Text(stringResource(R.string.local_tasks_interval_minutes)) },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    supportingText = { Text(stringResource(R.string.local_tasks_invalid_interval, options.minMinutes)) },
                    isError = attempted && invalidMinutes,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.local_tasks_delay),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SectionCard(stringResource(R.string.local_tasks_execution)) {
                if (usesModel) {
                    val names = assistantNames.map { (id, name) ->
                        id to if (assistantNames.values.count { it == name } > 1) {
                            stringResource(R.string.local_tasks_option_qualified, name, id.takeLast(6))
                        } else name
                    }
                    TaskChoiceField(
                        label = stringResource(R.string.task_owner_field),
                        selected = names.find { it.first == assistantId }?.second ?: stringResource(R.string.task_owner_choose),
                        choices = names,
                        enabled = canEdit,
                        onChoose = { id ->
                            if (id != assistantId) {
                                spaceDraft = if (assistantId == null && original == null)
                                    options.people.single { it.id == id }.personal?.toString() else null
                                approval = TaskMode.Ask
                                modelId = null
                                service = null
                            }
                            assistantId = id
                        },
                    )
                    if (owner == null) {
                        if (assistantId != null) TaskError(R.string.task_owner_deleted)
                        else if (attempted || assistantNames.isEmpty()) TaskError(R.string.task_owner_choose)
                    }
                    val labels = models.map { model ->
                        val name = model.name.ifBlank { model.model }
                        model to if (model.provider.isBlank()) name
                        else stringResource(R.string.local_tasks_option_qualified, name, model.provider)
                    }
                    TaskChoiceField(
                        label = stringResource(R.string.local_tasks_model),
                        selected = labels.find { it.first == selectedModel }?.second ?: stringResource(R.string.local_tasks_choose_model),
                        choices = labels,
                        enabled = canEdit,
                        onChoose = { model ->
                            modelId = model.model
                            service = model.service
                        },
                    )
                    if (models.isEmpty()) TaskError(R.string.local_tasks_model_empty)
                    else if (unsupportedCheck) TaskError(R.string.local_tasks_check_model)
                    else if (selectedModel == null && (attempted || modelId != null)) TaskError(R.string.local_tasks_model_missing)
                    val workspaces = spaces.map { entry -> entry to taskSpaceLabel(entry, spaces) }
                    TaskChoiceField(
                        label = stringResource(R.string.local_tasks_workspace),
                        selected = workspaces.find { it.first == space }?.second ?: stringResource(R.string.task_space_choose),
                        choices = workspaces,
                        enabled = canEdit,
                        onChoose = { spaceDraft = it.toString() },
                    )
                    when {
                        owner != null && spaces.isEmpty() -> {
                            TaskError(R.string.task_space_empty)
                            if (onCreateWorkspace != null) {
                                var name by remember(owner.id) { mutableStateOf("") }
                                OutlinedTextField(
                                    name, { name = it }, Modifier.fillMaxWidth(),
                                    label = { Text(stringResource(R.string.vps_name)) },
                                    enabled = canEdit, singleLine = true
                                )
                                TextButton({ onCreateWorkspace(owner.target, name.trim()) }, enabled = canEdit && name.isNotBlank()) {
                                    Text(stringResource(R.string.vps_add_space))
                                }
                            }
                        }
                        space == null && seenSpace != null -> TaskError(R.string.task_space_changed)
                        space == null && attempted -> TaskError(R.string.task_space_required)
                    }
                    if (invalidMode) TaskError(R.string.local_tasks_approval_changed)
                    TaskChoiceField(
                        label = stringResource(R.string.local_tasks_approval),
                        selected = stringResource(approval.label()),
                        choices = owner?.modes.orEmpty().map { it to stringResource(it.label()) },
                        enabled = canEdit && (invalidMode || owner?.modes.orEmpty().size > 1),
                        onChoose = { approval = it },
                    )
                }
                TaskChoiceField(
                    label = stringResource(R.string.local_tasks_notice),
                    selected = stringResource(notice.label()),
                    choices = TaskNotice.entries.map { it to stringResource(it.label()) },
                    enabled = canEdit,
                    onChoose = { notice = it },
                )
            }
            Button(onClick = ::submit, enabled = canEdit, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.local_tasks_save))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> TaskChoiceField(
    label: String,
    selected: String,
    choices: List<Pair<T, String>>,
    enabled: Boolean,
    onChoose: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded && enabled,
        onExpandedChange = { if (enabled && choices.isNotEmpty()) expanded = it },
    ) {
        OutlinedTextField(
            value = selected,
            onValueChange = {},
            label = { Text(label) },
            readOnly = true,
            enabled = enabled && choices.isNotEmpty(),
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded && enabled) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled && choices.isNotEmpty()),
        )
        ExposedDropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            for ((value, text) in choices) {
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        expanded = false
                        onChoose(value)
                    },
                )
            }
        }
    }
}

internal fun TaskKind.label(): Int = when (this) {
    TaskKind.Reminder -> R.string.local_tasks_kind_reminder
    TaskKind.Work -> R.string.local_tasks_kind_assistant
    TaskKind.Check -> R.string.local_tasks_kind_check
    TaskKind.Release -> R.string.local_tasks_kind_release
}

internal fun TaskKind.instructionLabel(): Int = when (this) {
    TaskKind.Reminder -> R.string.local_tasks_instruction_reminder
    TaskKind.Work -> R.string.local_tasks_instruction_assistant
    TaskKind.Check -> R.string.local_tasks_instruction_check
    TaskKind.Release -> R.string.local_tasks_instruction_release
}

internal fun TaskMode.label(): Int = when (this) {
    TaskMode.Ask -> R.string.local_tasks_approval_ask
    TaskMode.Automatic -> R.string.local_tasks_approval_auto
}

private fun TaskNotice.label(): Int = when (this) {
    TaskNotice.All -> R.string.local_tasks_notice_all
    TaskNotice.Errors -> R.string.local_tasks_notice_errors
    TaskNotice.None -> R.string.local_tasks_notice_none
}

internal fun TaskRepeat.label(): Int = when (this) {
    TaskRepeat.ONCE -> R.string.local_tasks_repeat_once
    TaskRepeat.DAILY -> R.string.local_tasks_repeat_daily
    TaskRepeat.WEEKLY -> R.string.local_tasks_repeat_weekly
    TaskRepeat.MONTHLY -> R.string.local_tasks_repeat_monthly
    TaskRepeat.INTERVAL -> R.string.local_tasks_repeat_interval
}
