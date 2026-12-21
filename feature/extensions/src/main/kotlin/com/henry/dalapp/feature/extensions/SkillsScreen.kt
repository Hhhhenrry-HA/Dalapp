package com.henry.dalapp.feature.extensions

import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import com.henry.dalapp.agent.SkillMarkdownCodec
import com.henry.dalapp.agent.isValidSkillId
import com.henry.dalapp.agent.suggestSkillId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import com.henry.dalapp.ui.markdown.MarkdownText

/** [draft] 是导入文件得到的未保存内容；[original] 为空表示新建。 */
private class SkillEditSession(val original: SkillDocument?, val draft: SkillDocument? = null)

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
    incoming: android.net.Uri? = null, consumed: () -> Unit = {},
) = SkillsContent(skills, activeSkillIds, onSaveSkill, onToggleSkill, onDeleteSkill, onGenerate, onBack, isMutating, incoming, consumed)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SkillsContent(
    skills: List<SkillDocument>,
    activeSkillIds: Set<String> = emptySet(),
    onSaveSkill: ((SkillDocument?, SkillDocument, () -> Unit) -> Unit)? = null,
    onToggleSkill: (SkillDocument, Boolean) -> Unit,
    onDeleteSkill: ((SkillDocument) -> Unit)? = null,
    onGenerate: (() -> Unit)?,
    onBack: () -> Unit,
    isMutating: Boolean,
    incoming: android.net.Uri? = null,
    consumed: () -> Unit = {},
    hosted: HostedSkillControls? = null,
) {
    var editor by remember { mutableStateOf<SkillEditSession?>(null) }
    var viewing by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<SkillDocument?>(null) }
    val listState = rememberLazyListState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var importFailed by remember { mutableStateOf(false) }
    fun loadMarkdown(uri: android.net.Uri) {
        scope.launch {
            val imported = withContext(Dispatchers.IO) {
                runCatching {
                    val resolver = context.contentResolver
                    val fileName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }.orEmpty()
                    val bytes = resolver.openInputStream(uri)?.use { stream ->
                        val buffer = ByteArray(8192)
                        val output = java.io.ByteArrayOutputStream()
                        while (true) {
                            val n = stream.read(buffer)
                            if (n < 0) break
                            require(n > 0 && output.size() + n <= 1024 * 1024)
                            output.write(buffer, 0, n)
                        }
                        output.toByteArray()
                    } ?: error("unreadable")
                    require(bytes.size <= 1024 * 1024 && 0.toByte() !in bytes)
                    val text = bytes.decodeToString(throwOnInvalidSequence = true)
                    val stem = fileName.substringBeforeLast('.').let { if (it.equals("SKILL", ignoreCase = true)) "" else it }
                    val parsed = SkillMarkdownCodec.parse("", text)
                    val name = parsed.name.ifBlank { stem }
                    parsed.copy(id = suggestSkillId(stem.ifBlank { name }, skills.map { it.id }.toSet()), name = name)
                }.getOrNull()
            }
            if (imported == null) importFailed = true else editor = SkillEditSession(null, imported)
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::loadMarkdown) }
    androidx.compose.runtime.LaunchedEffect(incoming) {
        if (incoming != null) {
            if (editor == null && !isMutating) loadMarkdown(incoming)
            else android.widget.Toast.makeText(context, "请先完成当前技能编辑，再重新分享。", android.widget.Toast.LENGTH_LONG).show()
            consumed()
        }
    }
    val viewed = skills.firstOrNull { it.id == viewing }
    if (viewed != null) {
        SubPageScaffold(title = viewed.name, onBack = { viewing = null }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).dalappPageWidth().verticalScroll(rememberScrollState())
                .padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                Text(stringResource(R.string.hosted_skills_phone_preview), style = MaterialTheme.typography.bodySmall)
                MarkdownText(viewed.body, Modifier.fillMaxWidth())
            }
        }
        BackHandler { viewing = null }
        return
    }
    val opened = editor
    if (opened != null && onSaveSkill != null) {
        key(opened) {
            SkillEditor(
                original = opened.original,
                draft = opened.draft,
                takenIds = skills.map { it.id }.toSet(),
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
        title = if (hosted == null) stringResource(R.string.skills_title) else stringResource(R.string.hosted_skills_title),
        onBack = onBack,
        actions = {
            if (onSaveSkill != null) {
                DalappIconButton(Icons.Rounded.Add, stringResource(R.string.skills_create), { editor = SkillEditSession(null) })
            }
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(padding).dalappPageWidth(),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            item {
                if (hosted != null) {
                    Text(hosted.scope, style = MaterialTheme.typography.titleSmall)
                    hosted.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                    FilledTonalButton(onClick = { onGenerate?.invoke() }, enabled = onGenerate != null && !isMutating) {
                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null)
                        Text(stringResource(R.string.skills_generate), modifier = Modifier.padding(start = 8.dp))
                    }
                    if (onSaveSkill != null) {
                        OutlinedButton(onClick = { importLauncher.launch(arrayOf("text/markdown", "text/plain", "text/*", "application/octet-stream")) }) {
                            Icon(Icons.Rounded.FileOpen, contentDescription = null)
                            Text(stringResource(R.string.skills_import), modifier = Modifier.padding(start = 8.dp))
                        }
                    } else if (hosted != null) {
                        OutlinedButton(onClick = hosted.onOpenCatalog, enabled = !isMutating) {
                            Text(stringResource(R.string.hosted_skills_open_catalog))
                        }
                    }
                }
                if (importFailed) {
                    Text(stringResource(R.string.skills_import_failed), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
            }
            if (skills.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.skills_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(skills, key = { it.id }) { skill ->
                val status = hosted?.statuses?.get(skill.id)
                SkillRow(
                    skill = skill,
                    status = status?.let { stringResource(it.label) }
                        ?: if (skill.enabled && skill.id in activeSkillIds) stringResource(R.string.skills_active) else null,
                    checked = status?.shared ?: skill.enabled,
                    switchLabel = stringResource(if (hosted == null) R.string.skills_enable_switch else R.string.hosted_skills_share_switch, skill.name),
                    enabled = !isMutating,
                    onOpen = { if (hosted == null) editor = SkillEditSession(skill) else viewing = skill.id },
                    onToggle = if (hosted?.canChange == false) null else ({ onToggleSkill(skill, it) }),
                    onDelete = onDeleteSkill?.let { { deleting = skill } },
                )
            }
            if (hosted != null) {
                items(hosted.unlisted, key = { "missing:${it.id}" }) { missing ->
                    ListItem(
                        headlineContent = { Text(missing.id) },
                        supportingContent = { Text(stringResource(missing.status.label)) },
                        trailingContent = {
                            if (missing.status.shared) TextButton(
                                onClick = { hosted.onRevokeUnlisted(missing.id) },
                                enabled = hosted.canChange && !isMutating,
                            ) { Text(stringResource(R.string.hosted_skills_revoke)) }
                        },
                    )
                }
            }
        }
    }
    deleting?.takeIf { onDeleteSkill != null }?.let { skill ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.skills_delete)) },
            text = { Text(stringResource(R.string.skills_delete_confirm, skill.name)) },
            confirmButton = {
                TextButton(onClick = { deleting = null; onDeleteSkill?.invoke(skill) }) {
                    Text(stringResource(R.string.skills_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.skills_cancel)) } },
        )
    }
}

@Composable
private fun SkillRow(
    skill: SkillDocument,
    status: String?,
    checked: Boolean,
    switchLabel: String,
    enabled: Boolean,
    onOpen: () -> Unit,
    onToggle: ((Boolean) -> Unit)?,
    onDelete: (() -> Unit)?,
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
                    status?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            Switch(checked = checked, onCheckedChange = onToggle, enabled = enabled && onToggle != null,
                modifier = Modifier.semantics { contentDescription = switchLabel })
            if (onDelete != null) Box {
                DalappIconButton(
                    Icons.Rounded.MoreVert,
                    stringResource(R.string.skills_actions, skill.name),
                    { menuOpen = true },
                    enabled = enabled,
                )
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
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
    draft: SkillDocument?,
    takenIds: Set<String>,
    isSaving: Boolean,
    onSave: (SkillDocument) -> Unit,
    onClose: () -> Unit,
) {
    val start = original ?: draft
    var name by remember { mutableStateOf(start?.name.orEmpty()) }
    // 新建时标识跟随名称自动生成；用户点「自定义标识」后才手动编辑。已有技能保持原标识。
    var customId by remember { mutableStateOf<String?>(original?.id ?: draft?.id) }
    var editingId by remember { mutableStateOf(original != null) }
    val id = customId ?: suggestSkillId(name, takenIds)
    var description by remember { mutableStateOf(start?.description.orEmpty()) }
    var body by remember { mutableStateOf(TextFieldValue(start?.body.orEmpty())) }
    var preview by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val editorScroll = rememberScrollState()
    val previewScroll = rememberScrollState()
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val focusManager = LocalFocusManager.current
    // 自动生成的标识只是名称的派生值，不单独算作修改；导入的草稿本身就是未保存内容。
    val dirty = draft != null || (customId != null && id != original?.id.orEmpty()) || name != original?.name.orEmpty() ||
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
                if (editingId) {
                    val invalidId = id.isNotBlank() && !isValidSkillId(id.trim())
                    OutlinedTextField(id, { customId = it }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.skills_id)) }, singleLine = true, isError = invalidId, readOnly = isSaving,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                        supportingText = { Text(stringResource(R.string.skills_id_help)) })
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.skills_id_auto, id), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        TextButton(enabled = !isSaving, onClick = { customId = id; editingId = true }) {
                            Text(stringResource(R.string.skills_id_customize))
                        }
                    }
                }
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
