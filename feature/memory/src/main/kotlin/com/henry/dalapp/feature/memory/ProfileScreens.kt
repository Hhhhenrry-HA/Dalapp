package com.henry.dalapp.feature.memory

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.AssistantPersona
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.ui.components.DalappDialogBody
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SectionCard
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth

/** The same phone-owned text is used regardless of which assistant, if any, is open. */
@Composable
fun MyProfileScreen(vm: MemoryViewModel, onBack: () -> Unit, header: @Composable () -> Unit = {}) {
    ProfilePane(
        editor = vm.myProfile, onBack = onBack, title = stringResource(R.string.profile_my_context),
        description = stringResource(R.string.profile_my_scope),
        valid = { value, _ -> value.length <= ResidentProfile.MAX_FIELD_LENGTH },
        fields = { value, edit, _ ->
            val tooLong = value.length > ResidentProfile.MAX_FIELD_LENGTH
            OutlinedTextField(value = value, onValueChange = { text -> edit?.invoke { text } }, readOnly = edit == null,
                label = { Text(stringResource(R.string.profile_my_context_label)) }, isError = tooLong,
                supportingText = if (tooLong) ({ Text(stringResource(R.string.profile_max_length, ResidentProfile.MAX_FIELD_LENGTH)) }) else null,
                minLines = 5, maxLines = 10, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth())
        },
    ) { leave, panel ->
        SubPageScaffold(title = stringResource(R.string.profile_my_title), onBack = leave) { padding ->
            Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
                header()
                panel()
            }
        }
    }
}

@Composable
fun SharedMemoryScreen(vm: MemoryViewModel, onBack: () -> Unit) {
    LaunchedEffect(vm) { vm.observeShared() }
    val memories by vm.shared.collectAsStateWithLifecycle()
    val failed by vm.sharedFailed.collectAsStateWithLifecycle()
    MemoryBrowserScreen(
        isShared = true, memories = memories?.let { MemoryBrowserPage(it) }, memoryReadFailed = failed,
        onRetryMemories = vm::observeShared,
        onSearchMemories = { query, _ -> MemoryBrowserPage(vm.searchShared(query)) },
        onSaveMemory = vm::saveShared, onDeleteMemory = vm::deleteShared, onBack = onBack,
    )
}

/** Local callers supply the stable assistant ID. Hosted callers supply a HostedId and its fleet. */
@Composable
fun MemoryAndPersonaScreen(
    vm: MemoryViewModel,
    ownerId: String,
    onBack: () -> Unit,
    hosted: HostedId? = null,
    fleet: HostFleet? = null,
) {
    require(ownerId.isNotBlank())
    require(hosted == null || ownerId == hosted.assistant || ownerId == hosted.key)
    key(vm, ownerId, hosted, fleet) {
        val scope = rememberCoroutineScope()
        val local = remember { if (hosted == null) vm.localEditor(ownerId, scope) else null }
        val remote = remember { hosted?.let { HostedMemoryEditor(it, requireNotNull(fleet), scope, vm) } }
        val editor = remote?.persona ?: checkNotNull(local).persona
        val memories by (remote?.memory ?: checkNotNull(local).memory).collectAsStateWithLifecycle()
        val failed by (remote?.memoryFailed ?: checkNotNull(local).memoryFailed).collectAsStateWithLifecycle()
        val loadMemory = { if (remote != null) remote.loadMemories() else checkNotNull(local).loadMemories() }
        LaunchedEffect(editor) { loadMemory() }
        ProfilePane(
            editor = editor, onBack = onBack, title = stringResource(R.string.profile_persona_heading),
            description = stringResource(R.string.profile_persona_scope),
            valid = { value, saved -> validPersona(value, saved) },
            reviewHint = stringResource(R.string.profile_review_persona),
            fields = { value, edit, saved -> PersonaFields(value, edit, saved) },
        ) { leave, panel ->
            MemoryBrowserScreen(
                isShared = false, memories = memories, memoryReadFailed = failed, onRetryMemories = loadMemory,
                onSearchMemories = { query, after -> if (remote != null) remote.list(query, after) else checkNotNull(local).list(query) },
                onReadMemory = { doc -> if (remote != null) remote.read(doc) else doc },
                onSaveMemory = { path, content, original ->
                    if (remote != null) remote.save(path, content, original) else checkNotNull(local).save(path, content, original)
                },
                onDeleteMemory = { if (remote != null) remote.delete(it) else checkNotNull(local).delete(it) },
                onBack = leave, remoteDocuments = remote != null, profilePanel = panel,
            )
        }
    }
}

private fun validPersona(value: AssistantPersona, saved: AssistantPersona?) =
    ResidentProfile.validEditedName(value.name, saved?.name) &&
        value.identity.length <= ResidentProfile.MAX_FIELD_LENGTH && value.soul.length <= ResidentProfile.MAX_FIELD_LENGTH

@Composable
private fun PersonaFields(value: AssistantPersona, edit: (((AssistantPersona) -> AssistantPersona) -> Unit)?, saved: AssistantPersona?) {
    val invalidName = !ResidentProfile.validEditedName(value.name, saved?.name)
    OutlinedTextField(value = value.name, onValueChange = { text -> edit?.invoke { it.copy(name = text) } },
        label = { Text(stringResource(R.string.profile_persona_name)) }, readOnly = edit == null, singleLine = true,
        isError = invalidName, supportingText = if (invalidName) ({
            Text(stringResource(com.henry.dalapp.designsystem.R.string.assistant_name_limit,
                ResidentProfile.DISPLAY_NAME_UNITS / 2, ResidentProfile.DISPLAY_NAME_UNITS))
        }) else null, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth())
    PersonaTextField(value.identity, R.string.profile_persona_identity, R.string.profile_persona_identity_hint,
        onEdit = edit?.let { apply -> { text: String -> apply { it.copy(identity = text) } } })
    PersonaTextField(value.soul, R.string.profile_persona_soul, R.string.profile_persona_soul_hint,
        onEdit = edit?.let { apply -> { text: String -> apply { it.copy(soul = text) } } })
}

@Composable
private fun PersonaTextField(value: String, label: Int, hint: Int, onEdit: ((String) -> Unit)?) {
    val tooLong = value.length > ResidentProfile.MAX_FIELD_LENGTH
    OutlinedTextField(value = value, onValueChange = { onEdit?.invoke(it) }, readOnly = onEdit == null,
        label = { Text(stringResource(label)) }, isError = tooLong,
        supportingText = {
            Text(if (tooLong) stringResource(R.string.profile_max_length, ResidentProfile.MAX_FIELD_LENGTH) else stringResource(hint))
        }, minLines = 3, maxLines = 6, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun <T : Any> ProfilePane(
    editor: ProfileEditor<T>, onBack: () -> Unit, title: String, description: String,
    valid: (T, T?) -> Boolean, reviewHint: String? = null,
    fields: @Composable (T, (((T) -> T) -> Unit)?, T?) -> Unit,
    content: @Composable (() -> Unit, @Composable () -> Unit) -> Unit,
) {
    LaunchedEffect(editor) { editor.load() }
    val state by editor.profile.collectAsStateWithLifecycle()
    var confirmDiscard by remember(editor) { mutableStateOf(false) }
    var reviewed by remember(editor) { mutableStateOf<T?>(null) }
    val dirty = state.draft != null
    val value = state.draft?.value ?: state.saved
    val readFailed = state.problem == ProfileProblem.ReadFailed
    val validDraft = value != null && valid(value, state.saved)
    val leave = { if (!state.saving) { if (dirty) confirmDiscard = true else onBack() } }
    BackHandler(enabled = dirty || state.saving, onBack = leave)
    content(leave) {
        SectionCard(title = title, subtitle = description) {
            if (value != null) fields(value, if (state.saving || readFailed) null else editor::edit, state.saved)
            when {
                readFailed -> {
                    Text(stringResource(R.string.profile_read_failed), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = editor::load) { Text(stringResource(R.string.memory_retry)) }
                }
                value == null -> Text(stringResource(R.string.profile_loading))
                else -> {
                    if (state.problem == ProfileProblem.SaveFailed) Text(stringResource(R.string.profile_save_failed),
                        color = MaterialTheme.colorScheme.error)
                    if (state.conflict && !state.saving) {
                        Text(stringResource(R.string.profile_conflict), color = MaterialTheme.colorScheme.error)
                        Button(onClick = { reviewed = state.saved }, enabled = state.saved != null) {
                            Text(stringResource(R.string.profile_view_saved))
                        }
                    } else Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                        Button(onClick = { editor.save(null) }, enabled = dirty && !state.saving && validDraft) {
                            Text(stringResource(if (state.saving) R.string.profile_saving else R.string.memory_save))
                        }
                        if (!state.saving && (dirty || state.savedFeedback)) Text(
                            stringResource(if (dirty) R.string.profile_unsaved else R.string.profile_saved),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
    reviewed?.let { snapshot ->
        AlertDialog(onDismissRequest = { reviewed = null }, title = { Text(stringResource(R.string.profile_view_saved)) },
            text = { DalappDialogBody {
                if (reviewHint != null) Text(reviewHint)
                fields(snapshot, null, snapshot)
                TextButton(onClick = { editor.discard(); reviewed = null }) { Text(stringResource(R.string.profile_use_saved)) }
            } }, confirmButton = {
                Button(onClick = { editor.save(snapshot); reviewed = null },
                    enabled = !state.saving && dirty && validDraft && !readFailed) { Text(stringResource(R.string.profile_use_draft)) }
            }, dismissButton = { TextButton(onClick = { reviewed = null }) { Text(stringResource(R.string.profile_continue)) } })
    }
    if (confirmDiscard) AlertDialog(onDismissRequest = { confirmDiscard = false },
        title = { Text(stringResource(R.string.profile_discard_title)) },
        text = { Text(stringResource(R.string.profile_discard_body)) },
        confirmButton = { TextButton(onClick = { editor.discard(); confirmDiscard = false; onBack() }) {
            Text(stringResource(R.string.profile_discard))
        } }, dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.profile_continue)) } })
}
