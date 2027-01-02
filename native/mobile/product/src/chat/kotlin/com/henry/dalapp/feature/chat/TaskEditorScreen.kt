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
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.mobile.preview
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
import kotlinx.serialization.json.Json

private data class SpaceSelection(val space: WireTaskSpace?)
private val spaceSelectionSaver = Saver<SpaceSelection, String>(
    save = { it.space?.wire()?.toString().orEmpty() },
    restore = { SpaceSelection(it.takeIf(String::isNotEmpty)?.let { WireTaskSpace.read(Json.parseToJsonElement(it)) }) },
)

private val TaskStartDisplay = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)
private val TaskStartIso = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm", Locale.ROOT)

@Composable
internal fun taskSpaceLabel(space: WireTaskSpace, choices: List<WireTaskSpace> = emptyList()): String {
    val name = space.name
    val shared = space.shared
    val peers = choices.filter { it.name == name && it.shared == shared }
    val tag = identityMarker(space.id, peers.map { it.id })
    var label = if (tag == null) name else stringResource(R.string.local_tasks_option_qualified, name, tag)
    if (shared) label = stringResource(R.string.task_space_shared, label)
    return if (space.access == WireAccess.Read) stringResource(R.string.task_space_read, label) else label
}

@Composable
internal fun TaskEditorScreen(
    original: WirePlanCard?,
    options: TaskOptions,
    assistant: String?,
    saving: Boolean,
    failed: Int?,
    onBack: () -> Unit,
    remoteDevice: String? = null,
    onCreateWorkspace: ((WireTarget, String) -> Unit)? = null,
    onSave: (WirePlanEdit) -> Unit,
) {
    val choices = options.choices
    var assistantId by rememberSaveable { mutableStateOf(original?.assistant?.target?.assistant ?: assistant) }
    var title by rememberSaveable { mutableStateOf(original?.title.orEmpty()) }
    var chosenKind by rememberSaveable { mutableStateOf(original?.kind) }
    var instruction by rememberSaveable { mutableStateOf(original?.instruction.orEmpty()) }
    var zone by rememberSaveable { mutableStateOf(original?.timing?.zone ?: ZoneId.systemDefault().id) }
    var start by rememberSaveable {
        mutableStateOf(original?.timing?.start
            ?: LocalDateTime.now(ZoneId.of(zone)).plusHours(1).truncatedTo(ChronoUnit.MINUTES).format(TaskStartIso))
    }
    var repeat by rememberSaveable { mutableStateOf(original?.cadence ?: WireRepeatChoice.Once) }
    var minutes by rememberSaveable { mutableStateOf((original?.minutes ?: 60).toString()) }
    var service by rememberSaveable { mutableStateOf(original?.assistant?.service) }
    var modelId by rememberSaveable { mutableStateOf(original?.assistant?.model) }
    var approval by rememberSaveable { mutableStateOf(original?.assistant?.mode ?: WireApprovalMode.Ask) }
    var notice by rememberSaveable { mutableStateOf(original?.notice ?: WireTaskNotice.All) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val whenLocal = LocalDateTime.parse(start)
    val owner = choices.people.singleOrNull { it.target.assistant == assistantId }
    var spaceDraft by rememberSaveable(stateSaver = spaceSelectionSaver) {
        mutableStateOf(SpaceSelection(if (original == null) owner?.personal else original.assistant?.workspace))
    }
    val spaces = owner?.workspaces.orEmpty()
    val seenSpace = spaceDraft.space
    val space = spaces.singleOrNull { it == seenSpace }
    val assistantNames = choices.people.associate { it.target.assistant to it.name }
    val models = remember(choices) { choices.services.flatMap { provider -> provider.models.map { provider to it } } }
    val selectedModel = models.singleOrNull { (provider, model) -> provider.id == service && model.name == modelId }
    val draft = WireTaskDraft(
        choices, remoteDevice != null, original?.stamp, original?.timing, title, instruction, start, zone, repeat,
        minutes, notice, chosenKind, assistantId, service, modelId, seenSpace, approval,
    )
    val preview = remember(draft) {
        try { draft.preview() } catch (_: Exception) { null }
    }
    val kinds = preview?.kinds.orEmpty()
    // With no preview the form still retains its draft and offers Back.
    val kind = chosenKind ?: kinds.firstOrNull()
    val usesModel = kind == WireCalendarKind.Work || kind == WireCalendarKind.Check
    val canEdit = !saving

    fun submit() {
        attempted = true
        preview?.edit?.let(onSave)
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
            else if (preview == null) TaskError(R.string.local_tasks_mutation_failed)
            else if (attempted && preview.edit == null) TaskError(R.string.local_tasks_invalid_spec)
            if (original != null && original.state !is WireCalendarState.Due && original.state != WireCalendarState.Waiting) {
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
                isError = attempted && preview?.title_invalid == true,
                supportingText = if (attempted && preview?.title_invalid == true) ({ Text(stringResource(R.string.local_tasks_text_length, choices.title_limit)) }) else null,
                modifier = Modifier.fillMaxWidth(),
            )
            TaskChoiceField(
                label = stringResource(R.string.local_tasks_kind),
                selected = kind?.let { stringResource(it.label()) }.orEmpty(),
                choices = kinds.map { it to stringResource(it.label()) },
                enabled = canEdit,
                onChoose = { chosenKind = it },
            )
            OutlinedTextField(
                value = instruction, onValueChange = { instruction = it }, enabled = canEdit,
                label = { Text(stringResource(kind?.instructionLabel() ?: R.string.local_tasks_instruction_assistant)) },
                singleLine = kind == WireCalendarKind.Release, minLines = if (kind == WireCalendarKind.Release) 1 else 3, maxLines = 8,
                isError = attempted && (preview?.instruction_invalid == true || preview?.release_invalid == true),
                supportingText = when {
                    attempted && preview?.release_invalid == true && !preview.instruction_invalid -> ({ Text(stringResource(R.string.local_tasks_release_error)) })
                    attempted && preview?.instruction_invalid == true -> ({ Text(stringResource(R.string.local_tasks_text_length, choices.instruction_limit)) })
                    kind == WireCalendarKind.Reminder -> ({ Text(stringResource(R.string.local_tasks_reminder_hint)) })
                    kind == WireCalendarKind.Release -> ({ Text(stringResource(R.string.local_tasks_release_hint)) })
                    kind == WireCalendarKind.Check -> ({ Text(stringResource(R.string.local_tasks_check_hint)) })
                    else -> null
                },
                modifier = Modifier.fillMaxWidth(),
            )
            SectionCard(stringResource(R.string.local_tasks_schedule)) {
                OutlinedTextField(
                    value = whenLocal.format(TaskStartDisplay),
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
                if (original?.state == WireCalendarState.ZoneLost && zone != ZoneId.systemDefault().id) {
                    TaskError(R.string.local_tasks_timezone_lost)
                    TextButton({ zone = ZoneId.systemDefault().id }, enabled = canEdit) {
                        Text(stringResource(R.string.local_tasks_use_device_timezone))
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = canEdit, onClick = {
                        val initial = whenLocal
                        DatePickerDialog(context, { _, year, month, day ->
                            start = LocalDate.of(year, month + 1, day).atTime(initial.toLocalTime()).toString()
                        }, initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
                    }) { Text(stringResource(R.string.local_tasks_pick_date)) }
                    TextButton(enabled = canEdit, onClick = {
                        val initial = whenLocal
                        TimePickerDialog(context, { _, hour, minute ->
                            start = initial.toLocalDate().atTime(LocalTime.of(hour, minute)).format(TaskStartIso)
                        }, initial.hour, initial.minute, android.text.format.DateFormat.is24HourFormat(context)).show()
                    }) { Text(stringResource(R.string.local_tasks_pick_time)) }
                }
                TaskChoiceField(
                    label = stringResource(R.string.local_tasks_repeat),
                    selected = stringResource(repeat.label()),
                    choices = WireRepeatChoice.entries.map { it to stringResource(it.label()) },
                    enabled = canEdit,
                    onChoose = { repeat = it },
                )
                if (repeat == WireRepeatChoice.Interval) OutlinedTextField(
                    value = minutes, onValueChange = { minutes = it }, enabled = canEdit,
                    label = { Text(stringResource(R.string.local_tasks_interval_minutes)) },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    supportingText = { Text(stringResource(R.string.local_tasks_invalid_interval, choices.min_minutes)) },
                    isError = attempted && preview?.interval_invalid == true,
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
                                spaceDraft = SpaceSelection(if (assistantId == null && original == null)
                                    choices.people.single { it.target.assistant == id }.personal else null)
                                approval = WireApprovalMode.Ask
                                modelId = null
                                service = null
                            }
                            assistantId = id
                        },
                    )
                    if (preview?.owner_missing == true) {
                        if (assistantId != null) TaskError(R.string.task_owner_deleted)
                        else if (attempted || assistantNames.isEmpty()) TaskError(R.string.task_owner_choose)
                    }
                    val labels = models.map { option ->
                        val (provider, model) = option
                        val name = model.record?.display_name.orEmpty().ifBlank { model.name }
                        val label = options.labels[provider.id] ?: provider.id
                        option to if (label.isBlank()) name
                        else stringResource(R.string.local_tasks_option_qualified, name, label)
                    }
                    TaskChoiceField(
                        label = stringResource(R.string.local_tasks_model),
                        selected = labels.find { it.first == selectedModel }?.second ?: stringResource(R.string.local_tasks_choose_model),
                        choices = labels,
                        enabled = canEdit,
                        onChoose = { (provider, model) ->
                            modelId = model.name
                            service = provider.id
                        },
                    )
                    if (models.isEmpty()) TaskError(R.string.local_tasks_model_empty)
                    else if (preview?.check_unsupported == true) TaskError(R.string.local_tasks_check_model)
                    else if (preview?.model_missing == true && (attempted || modelId != null)) TaskError(R.string.local_tasks_model_missing)
                    val workspaces = spaces.map { entry -> entry to taskSpaceLabel(entry, spaces) }
                    TaskChoiceField(
                        label = stringResource(R.string.local_tasks_workspace),
                        selected = workspaces.find { it.first == space }?.second ?: stringResource(R.string.task_space_choose),
                        choices = workspaces,
                        enabled = canEdit,
                        onChoose = { spaceDraft = SpaceSelection(it) },
                    )
                    when {
                        owner != null && spaces.isEmpty() -> {
                            TaskError(R.string.task_space_empty)
                            if (onCreateWorkspace != null) {
                                var name by remember(owner.target.assistant) { mutableStateOf("") }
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
                        preview?.workspace_missing == true && seenSpace != null -> TaskError(R.string.task_space_changed)
                        preview?.workspace_missing == true && attempted -> TaskError(R.string.task_space_required)
                    }
                    if (preview?.mode_invalid == true) TaskError(R.string.local_tasks_approval_changed)
                    TaskChoiceField(
                        label = stringResource(R.string.local_tasks_approval),
                        selected = stringResource(approval.label()),
                        choices = owner?.modes.orEmpty().map { it to stringResource(it.label()) },
                        enabled = canEdit && (preview?.mode_invalid == true || owner?.modes.orEmpty().size > 1),
                        onChoose = { approval = it },
                    )
                }
                TaskChoiceField(
                    label = stringResource(R.string.local_tasks_notice),
                    selected = stringResource(notice.label()),
                    choices = WireTaskNotice.entries.map { it to stringResource(it.label()) },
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

internal fun WireCalendarKind.label(): Int = when (this) {
    WireCalendarKind.Reminder -> R.string.local_tasks_kind_reminder
    WireCalendarKind.Work -> R.string.local_tasks_kind_assistant
    WireCalendarKind.Check -> R.string.local_tasks_kind_check
    WireCalendarKind.Release -> R.string.local_tasks_kind_release
}

internal fun WireCalendarKind.instructionLabel(): Int = when (this) {
    WireCalendarKind.Reminder -> R.string.local_tasks_instruction_reminder
    WireCalendarKind.Work -> R.string.local_tasks_instruction_assistant
    WireCalendarKind.Check -> R.string.local_tasks_instruction_check
    WireCalendarKind.Release -> R.string.local_tasks_instruction_release
}

internal fun WireApprovalMode.label(): Int = when (this) {
    WireApprovalMode.Ask -> R.string.local_tasks_approval_ask
    WireApprovalMode.Automatic -> R.string.local_tasks_approval_auto
}

private fun WireTaskNotice.label(): Int = when (this) {
    WireTaskNotice.All -> R.string.local_tasks_notice_all
    WireTaskNotice.Errors -> R.string.local_tasks_notice_errors
    WireTaskNotice.None -> R.string.local_tasks_notice_none
}

internal fun WireRepeatChoice.label(): Int = when (this) {
    WireRepeatChoice.Once -> R.string.local_tasks_repeat_once
    WireRepeatChoice.Daily -> R.string.local_tasks_repeat_daily
    WireRepeatChoice.Weekly -> R.string.local_tasks_repeat_weekly
    WireRepeatChoice.Monthly -> R.string.local_tasks_repeat_monthly
    WireRepeatChoice.Interval -> R.string.local_tasks_repeat_interval
}
