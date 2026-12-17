package com.henry.dalapp.feature.extensions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.SkillDocument
import com.henry.dalapp.agent.isValidSkillId
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import com.henry.dalapp.ui.markdown.MarkdownText

private class SkillEditSession(val original: SkillDocument?)

@Composable
fun SkillsScreen(
    skills: List<SkillDocument>,
    activeSkillIds: Set<String>,
    onSaveSkill: (SkillDocument?, SkillDocument, () -> Unit) -> Unit,
    onToggleSkill: (SkillDocument, Boolean) -> Unit,
    onDeleteSkill: (SkillDocument) -> Unit,
    onGenerate: () -> Unit,
    onBack: () -> Unit,
    isMutating: Boolean,
) {
    var editor by remember { mutableStateOf<SkillEditSession?>(null) }
    var deleting by remember { mutableStateOf<SkillDocument?>(null) }
    val listState = rememberLazyListState()

    val opened = editor
    if (opened != null) {
        key(opened) {
            SkillEditor(
                original = opened.original,
                isSaving = isMutating,
                onSave = { changed ->
                    onSaveSkill(opened.original, changed) {
                        if (editor === opened) editor = null
                    }
                },
                onClose = { editor = null },
            )
        }
        return
    }

    SubPageScaffold(
        title = stringResource(R.string.skills_title),
        onBack = onBack,
        actions = {
            DalappIconButton(Icons.Rounded.Add, stringResource(R.string.skills_create), { editor = SkillEditSession(null) })
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(padding).dalappPageWidth(),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                    Button(onClick = onGenerate) {
                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null)
                        Text(stringResource(R.string.skills_generate), modifier = Modifier.padding(start = 8.dp))
                    }
                    Text(
                        stringResource(if (skills.isEmpty()) R.string.skills_empty else R.string.skills_generate_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(skills, key = { it.id }) { skill ->
                SkillRow(
                    skill = skill,
                    active = skill.enabled && skill.id in activeSkillIds,
                    enabled = !isMutating,
                    onOpen = { editor = SkillEditSession(skill) },
                    onToggle = { onToggleSkill(skill, it) },
                    onDelete = { deleting = skill },
                )
            }
        }
    }
    deleting?.let { skill ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.skills_delete)) },
            text = { Text(stringResource(R.string.skills_delete_confirm, skill.name)) },
            confirmButton = {
                Button(onClick = { deleting = null; onDeleteSkill(skill) }) {
                    Text(stringResource(R.string.skills_delete))
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.skills_cancel)) } },
        )
    }
}

@Composable
private fun SkillRow(
    skill: SkillDocument,
    active: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(onClick = onOpen, enabled = enabled, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.weight(1f)) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(skill.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(skill.id, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (skill.description.isNotBlank()) {
                        Text(skill.description, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (active) {
                        Text(stringResource(R.string.skills_active), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            val enableLabel = stringResource(R.string.skills_enable_switch, skill.name)
            Switch(checked = skill.enabled, onCheckedChange = onToggle, enabled = enabled,
                modifier = Modifier.semantics { contentDescription = enableLabel })
            Box {
                DalappIconButton(
                    Icons.Rounded.MoreVert,
                    stringResource(R.string.skills_actions, skill.name),
                    { menuOpen = true },
                    enabled = enabled,
                )
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.skills_edit)) },
                        onClick = { menuOpen = false; onOpen() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.skills_delete)) },
                        onClick = { menuOpen = false; onDelete() },
                    )
                }
            }
        }
    }
}

@Composable
private fun SkillEditor(
    original: SkillDocument?,
    isSaving: Boolean,
    onSave: (SkillDocument) -> Unit,
    onClose: () -> Unit,
) {
    var id by remember { mutableStateOf(original?.id.orEmpty()) }
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var description by remember { mutableStateOf(original?.description.orEmpty()) }
    var body by remember { mutableStateOf(TextFieldValue(original?.body.orEmpty())) }
    var preview by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val editorScroll = rememberScrollState()
    val previewScroll = rememberScrollState()
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val focusManager = LocalFocusManager.current
    val dirty = id != original?.id.orEmpty() || name != original?.name.orEmpty() ||
        description != original?.description.orEmpty() || body.text != original?.body.orEmpty()
    val canSave = !isSaving && isValidSkillId(id.trim()) && name.isNotBlank() && body.text.isNotBlank() && dirty
    val back: () -> Unit = {
        when {
            isSaving -> Unit
            imeVisible -> focusManager.clearFocus()
            preview -> preview = false
            dirty -> confirmDiscard = true
            else -> onClose()
        }
    }
    BackHandler(onBack = back)

    SubPageScaffold(
        title = stringResource(if (original == null) R.string.skills_create else R.string.skills_edit),
        onBack = back,
        actions = {
            TextButton(onClick = { focusManager.clearFocus(); preview = !preview }) {
                Text(stringResource(if (preview) R.string.skills_back_to_edit else R.string.skills_preview))
            }
            TextButton(
                enabled = canSave,
                onClick = {
                    focusManager.clearFocus()
                    onSave(SkillDocument(id.trim(), name.trim(), description.trim(), body.text, enabled = original?.enabled ?: true))
                },
            ) { Text(stringResource(R.string.skills_save)) }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().dalappPageWidth()
                .verticalScroll(if (preview) previewScroll else editorScroll).padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            if (preview) {
                if (name.isNotBlank()) Text(name, style = MaterialTheme.typography.headlineSmall)
                if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (body.text.isBlank()) Text(stringResource(R.string.skills_empty_preview))
                else MarkdownText(body.text, Modifier.fillMaxWidth())
            } else {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.skills_name)) }, singleLine = true, readOnly = isSaving)
                val invalidId = id.isNotBlank() && !isValidSkillId(id.trim())
                OutlinedTextField(id, { id = it }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.skills_id)) }, singleLine = true, isError = invalidId, readOnly = isSaving,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                    supportingText = { Text(stringResource(R.string.skills_id_help)) })
                OutlinedTextField(description, { description = it }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.skills_description)) }, minLines = 2, maxLines = 5, readOnly = isSaving,
                    supportingText = { Text(stringResource(R.string.skills_description_help)) })
                OutlinedTextField(body, { body = it }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.skills_body)) }, minLines = 10, readOnly = isSaving,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
            }
        }
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.skills_unsaved)) },
            text = { Text(stringResource(R.string.skills_discard_confirm)) },
            confirmButton = {
                TextButton(onClick = onClose) { Text(stringResource(R.string.skills_discard)) }
            },
            dismissButton = {
                Button(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.skills_continue_editing)) }
            },
        )
    }
}
