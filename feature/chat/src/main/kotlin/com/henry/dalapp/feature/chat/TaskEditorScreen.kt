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
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.tasks.ScheduledTask
import com.henry.dalapp.tasks.TaskKind
import com.henry.dalapp.tasks.TaskNotice
import com.henry.dalapp.tasks.TaskRepeat
import com.henry.dalapp.tasks.TaskSpec
import com.henry.dalapp.tasks.TaskTiming
import com.henry.dalapp.tasks.forSchedule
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

private val TaskStartDisplay = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)
private val TaskStartIso = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm", Locale.ROOT)

@Composable
internal fun TaskEditorScreen(
    original: ScheduledTask?,
    models: List<ModelPreset>,
    workspaces: List<SshEnvironmentConfig>,
    defaultModelId: String?,
    defaultApproval: ApprovalMode,
    currentAssistantId: String?,
    assistantNames: Map<String, String>,
    assistantModes: Map<String, ApprovalMode>,
    saving: Boolean,
    blocked: Int?,
    failed: Int?,
    onBack: () -> Unit,
    onSave: (TaskSpec) -> Unit,
) {
    val originalSpec = original?.spec
    var assistantId by rememberSaveable { mutableStateOf(if (originalSpec == null) currentAssistantId else originalSpec.assistantId) }
    var title by rememberSaveable { mutableStateOf(originalSpec?.title.orEmpty()) }
    var kind by rememberSaveable { mutableStateOf(originalSpec?.kind ?: TaskKind.REMINDER) }
    var instruction by rememberSaveable { mutableStateOf(originalSpec?.instruction.orEmpty()) }
    val zone = rememberSaveable { originalSpec?.timing?.zone ?: ZoneId.systemDefault().id }
    var start by rememberSaveable {
        mutableStateOf(originalSpec?.timing?.start?.let { LocalDateTime.parse(it).format(TaskStartDisplay) }
            ?: LocalDateTime.now(ZoneId.of(zone)).plusHours(1).truncatedTo(ChronoUnit.MINUTES).format(TaskStartDisplay))
    }
    var repeat by rememberSaveable { mutableStateOf(originalSpec?.timing?.repeat ?: TaskRepeat.ONCE) }
    var minutes by rememberSaveable { mutableStateOf((originalSpec?.timing?.minutes ?: 60).toString()) }
    var modelId by rememberSaveable { mutableStateOf(if (originalSpec == null) defaultModelId else originalSpec.presetId) }
    // A null target uses the assistant's workspace on the phone. Keep a revoked target visible.
    var workspaceId by rememberSaveable { mutableStateOf(originalSpec?.workspaceId) }
    var confirmWorkspace by rememberSaveable { mutableStateOf(false) }
    val ownerMode = assistantId?.let(assistantModes::get) ?: ApprovalMode.ASK
    var approval by rememberSaveable(assistantId, ownerMode) {
        val initial = originalSpec?.approval ?: defaultApproval
        mutableStateOf(if (assistantId == (originalSpec?.assistantId ?: currentAssistantId)) initial.forSchedule(ownerMode) else ApprovalMode.ASK)
    }
    var notice by rememberSaveable { mutableStateOf(originalSpec?.notice ?: TaskNotice.ALL) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val whenLocal = parseTaskStart(start)
    val zoneId = ZoneId.of(zone)
    val invalidMinutes = repeat == TaskRepeat.INTERVAL && (minutes.toIntOrNull() ?: 0) < TaskTiming.MIN_INTERVAL
    val usesModel = kind.usesModel
    val owner = assistantId?.takeIf(assistantNames::containsKey)
    val selectedModel = models.find { it.id == modelId }
    val authorizedWorkspaces = owner?.let { id -> workspaces.filter { it.allowsAssistant(id) } }.orEmpty()
    val selectedWorkspace = authorizedWorkspaces.find { it.id == workspaceId }
    val workspaceIssue = if (usesModel && owner != null && workspaceId != null && selectedWorkspace == null) {
        if (workspaces.none { it.id == workspaceId }) R.string.local_tasks_workspace_missing
        else R.string.local_tasks_workspace_revoked
    } else null
    val unsupportedCheck = kind == TaskKind.CHECK && selectedModel?.supportsTools == false
    val missingModel = usesModel && (selectedModel == null || selectedModel.model.isBlank() || unsupportedCheck)
    val invalidTitle = title.isBlank() || title.trim().length > TaskSpec.MAX_TITLE
    val invalidInstruction = instruction.isBlank() || instruction.trim().length > TaskSpec.MAX_INSTRUCTION
    val invalidProject = kind == TaskKind.RELEASE && !TaskSpec.validProject(instruction.trim())
    val pastOnce = repeat == TaskRepeat.ONCE && whenLocal?.atZone(zoneId)?.toInstant()?.toEpochMilli()?.let {
        it <= System.currentTimeMillis()
    } == true
    val invalid = whenLocal == null || pastOnce || invalidMinutes || invalidTitle || invalidInstruction ||
        invalidProject || missingModel || (usesModel && (owner == null || workspaceIssue != null || confirmWorkspace))
    val canEdit = !saving && blocked == null

    fun submit() {
        attempted = true
        if (invalid || whenLocal == null || (repeat == TaskRepeat.ONCE &&
                whenLocal.atZone(zoneId).toInstant().toEpochMilli() <= System.currentTimeMillis())) return
        val timing = TaskTiming(
            start = whenLocal.format(TaskStartIso),
            zone = zone,
            repeat = repeat,
            minutes = if (repeat == TaskRepeat.INTERVAL) requireNotNull(minutes.toIntOrNull()) else originalSpec?.timing?.minutes ?: 60,
        )
        onSave(TaskSpec(
            title = title.trim(), kind = kind, instruction = instruction.trim(), timing = timing,
            presetId = modelId.takeIf { usesModel }, workspaceId = workspaceId.takeIf { usesModel },
            approval = if (usesModel) approval.forSchedule(ownerMode) else approval, notice = notice,
            assistantId = if (usesModel) owner else originalSpec?.takeUnless { it.usesModel }?.assistantId,
        ))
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
            if (blocked != null) TaskError(blocked)
            if (failed != null) TaskError(failed)
            else if (attempted && invalid) TaskError(R.string.local_tasks_invalid_spec)
            if (original != null && original.nextAt == null && blocked == null) {
                Text(stringResource(R.string.local_tasks_save_enables), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedTextField(
                value = title, onValueChange = { title = it }, enabled = canEdit,
                label = { Text(stringResource(R.string.local_tasks_field_title)) }, singleLine = true,
                isError = attempted && invalidTitle,
                supportingText = if (attempted && invalidTitle) ({ Text(stringResource(R.string.local_tasks_text_length, TaskSpec.MAX_TITLE)) }) else null,
                modifier = Modifier.fillMaxWidth(),
            )
            TaskChoiceField(
                label = stringResource(R.string.local_tasks_kind),
                selected = stringResource(kind.label()),
                choices = TaskKind.entries.map { it to stringResource(it.label()) },
                enabled = canEdit,
                onChoose = { kind = it },
            )
            OutlinedTextField(
                value = instruction, onValueChange = { instruction = it }, enabled = canEdit,
                label = { Text(stringResource(kind.instructionLabel())) },
                singleLine = kind == TaskKind.RELEASE, minLines = if (kind == TaskKind.RELEASE) 1 else 3, maxLines = 8,
                isError = attempted && (invalidInstruction || invalidProject),
                supportingText = when {
                    attempted && invalidProject -> ({ Text(stringResource(R.string.local_tasks_release_error)) })
                    attempted && invalidInstruction -> ({ Text(stringResource(R.string.local_tasks_text_length, TaskSpec.MAX_INSTRUCTION)) })
                    kind == TaskKind.REMINDER -> ({ Text(stringResource(R.string.local_tasks_reminder_hint)) })
                    kind == TaskKind.RELEASE -> ({ Text(stringResource(R.string.local_tasks_release_hint)) })
                    kind == TaskKind.CHECK -> ({ Text(stringResource(R.string.local_tasks_check_hint)) })
                    else -> null
                },
                modifier = Modifier.fillMaxWidth(),
            )
            SectionCard(stringResource(R.string.local_tasks_schedule)) {
                OutlinedTextField(
                    value = start, onValueChange = {}, readOnly = true, enabled = canEdit,
                    label = { Text(stringResource(R.string.local_tasks_start)) }, singleLine = true,
                    isError = attempted && (whenLocal == null || pastOnce),
                    supportingText = when {
                        attempted && whenLocal == null -> ({ Text(stringResource(R.string.local_tasks_invalid_start)) })
                        pastOnce -> ({ Text(stringResource(R.string.local_tasks_past_start)) })
                        else -> null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(stringResource(R.string.local_tasks_timezone, zone), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = canEdit, onClick = {
                        val initial = whenLocal ?: LocalDateTime.now(ZoneId.of(zone))
                        DatePickerDialog(context, { _, year, month, day ->
                            start = LocalDate.of(year, month + 1, day).atTime(initial.toLocalTime()).format(TaskStartDisplay)
                        }, initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
                    }) { Text(stringResource(R.string.local_tasks_pick_date)) }
                    TextButton(enabled = canEdit, onClick = {
                        val initial = whenLocal ?: LocalDateTime.now(ZoneId.of(zone))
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
                    supportingText = { Text(stringResource(R.string.local_tasks_invalid_interval, TaskTiming.MIN_INTERVAL)) },
                    isError = attempted && invalidMinutes,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(stringResource(R.string.local_tasks_delay), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                approval = ApprovalMode.ASK
                                if (originalSpec?.usesModel == true || workspaceId != null) confirmWorkspace = true
                            }
                            assistantId = id
                        },
                    )
                    if (owner == null) {
                        if (assistantId != null) TaskError(R.string.task_owner_deleted)
                        else if (attempted || assistantNames.isEmpty()) TaskError(R.string.task_owner_choose)
                    }
                    val modelLabels = models.map { model ->
                        val name = model.name.ifBlank { model.model }
                        model.id to if (model.providerName.isBlank()) name
                        else stringResource(R.string.local_tasks_option_qualified, name, model.providerName)
                    }
                    TaskChoiceField(
                        label = stringResource(R.string.local_tasks_model),
                        selected = modelLabels.find { it.first == modelId }?.second ?: stringResource(R.string.local_tasks_choose_model),
                        choices = modelLabels,
                        enabled = canEdit,
                        onChoose = { modelId = it },
                    )
                    if (models.isEmpty()) TaskError(R.string.local_tasks_model_empty)
                    else if (unsupportedCheck) TaskError(R.string.local_tasks_check_model)
                    else if (missingModel && (attempted || modelId != null)) TaskError(R.string.local_tasks_model_missing)
                    val phone = stringResource(R.string.local_tasks_phone)
                    val workspaceLabels = authorizedWorkspaces.map { workspace ->
                        workspace.id to if (authorizedWorkspaces.count { it.name == workspace.name } > 1) {
                            stringResource(R.string.local_tasks_option_qualified, workspace.name, "${workspace.username}@${workspace.host}:${workspace.port}")
                        } else workspace.name
                    }
                    TaskChoiceField(
                        label = stringResource(R.string.local_tasks_workspace),
                        selected = when {
                            workspaceId == null -> phone
                            selectedWorkspace != null -> workspaceLabels.first { it.first == workspaceId }.second
                            else -> workspaces.find { it.id == workspaceId }?.name
                                ?: stringResource(R.string.local_tasks_workspace_unavailable)
                        },
                        choices = listOf(null to phone) + workspaceLabels,
                        enabled = canEdit && owner != null,
                        onChoose = { workspaceId = it; confirmWorkspace = false },
                    )
                    if (workspaceIssue != null) TaskError(workspaceIssue)
                    else if (confirmWorkspace && owner != null) TaskError(R.string.local_tasks_workspace_confirm)
                    TaskApprovalField(approval, ownerMode, canEdit && owner != null) { approval = it }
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

@Composable
internal fun TaskApprovalField(mode: ApprovalMode, owner: ApprovalMode, enabled: Boolean, change: (ApprovalMode) -> Unit) {
    val choices = ApprovalMode.entries.filter { it.forSchedule(owner) == it }
    TaskChoiceField(
        label = stringResource(R.string.local_tasks_approval),
        selected = stringResource(mode.forSchedule(owner).label()),
        choices = choices.map { it to stringResource(it.label()) },
        enabled = enabled && choices.size > 1,
        onChoose = change,
    )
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
            for ((value, text) in choices) DropdownMenuItem(
                text = { Text(text) },
                onClick = { expanded = false; onChoose(value) },
            )
        }
    }
}

private fun parseTaskStart(value: String): LocalDateTime? = kotlin.runCatching {
    LocalDateTime.parse(value.trim().replace('T', ' '), TaskStartDisplay).takeIf { it.year in 1970..9999 }
}.getOrNull()

internal fun TaskKind.label(): Int = when (this) {
    TaskKind.REMINDER -> R.string.local_tasks_kind_reminder
    TaskKind.ASSISTANT -> R.string.local_tasks_kind_assistant
    TaskKind.CHECK -> R.string.local_tasks_kind_check
    TaskKind.RELEASE -> R.string.local_tasks_kind_release
}

internal fun TaskKind.instructionLabel(): Int = when (this) {
    TaskKind.REMINDER -> R.string.local_tasks_instruction_reminder
    TaskKind.ASSISTANT -> R.string.local_tasks_instruction_assistant
    TaskKind.CHECK -> R.string.local_tasks_instruction_check
    TaskKind.RELEASE -> R.string.local_tasks_instruction_release
}

@Composable
internal fun taskChangePreview(fields: kotlinx.serialization.json.JsonObject): String {
    val title = fields.text("title").orEmpty()
    val action = when (fields.text("action")) {
        "create" -> R.string.local_tasks_add
        "edit" -> R.string.local_tasks_edit
        "run_now" -> R.string.local_tasks_run_now
        "pause" -> R.string.local_tasks_pause
        "resume" -> R.string.local_tasks_resume
        "delete" -> R.string.local_tasks_delete
        else -> R.string.local_tasks_manage
    }
    val rows = mutableListOf(if (action == R.string.local_tasks_delete) stringResource(R.string.local_tasks_delete_prompt, title)
        else stringResource(R.string.local_tasks_option_qualified, stringResource(action), title))
    val kind = TaskKind.entries.find { it.name.equals(fields.text("kind"), ignoreCase = true) }
    if (kind != null) rows += stringResource(kind.label())
    val repeat = TaskRepeat.entries.find { it.name.equals(fields.text("repeat"), ignoreCase = true) }
    if (repeat != null && fields.text("action") != "run_now") {
        val rule = if (repeat == TaskRepeat.INTERVAL) stringResource(R.string.local_tasks_repeat_minutes, fields.number("minutes") ?: 0)
            else stringResource(repeat.label())
        rows += stringResource(R.string.local_tasks_preview_time, rule, fields.text("start").orEmpty().replace('T', ' '), fields.text("zone").orEmpty())
    }
    if (action == R.string.local_tasks_edit) rows += stringResource(R.string.local_tasks_save_enables)
    val approval = ApprovalMode.entries.find { it.name.equals(fields.text("approval"), ignoreCase = true) }
    if (approval != null) {
        val model = fields.text("modelName") ?: fields.text("modelId").orEmpty()
        val provider = fields.text("providerName")?.takeIf { it.isNotBlank() }
        val qualified = if (provider == null) model else stringResource(R.string.local_tasks_option_qualified, provider, model)
        rows += stringResource(R.string.local_tasks_preview_settings, qualified, fields.text("workspaceName").orEmpty(),
            stringResource(approval.label()))
    }
    val notice = TaskNotice.entries.find { it.name.equals(fields.text("notice"), ignoreCase = true) }
    if (notice != null) rows += stringResource(R.string.local_tasks_option_qualified, stringResource(R.string.local_tasks_notice), stringResource(notice.label()))
    rows += fields.text("instruction").orEmpty()
    return rows.joinToString("\n\n")
}

internal fun ApprovalMode.label(): Int = when (this) {
    ApprovalMode.ASK -> R.string.local_tasks_approval_ask
    ApprovalMode.AUTO -> R.string.local_tasks_approval_auto
}

private fun TaskNotice.label(): Int = when (this) {
    TaskNotice.ALL -> R.string.local_tasks_notice_all
    TaskNotice.ERRORS -> R.string.local_tasks_notice_errors
    TaskNotice.NONE -> R.string.local_tasks_notice_none
}
