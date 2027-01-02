package com.henry.dalapp.ui.screens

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
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.navigation.Route
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.DocumentPage
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth

/** [draft] 是导入文件得到的未保存内容；[original] 为空表示新建。 */
private class SkillEditSession(val original: WireSkill?, val draft: WireSkillDraft? = null)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SkillsScreen(
    resident: AndroidResident,
    source: Route.Chat?,
    friends: List<InboxRow>,
    onGenerate: suspend (String, String) -> Unit,
    onBack: () -> Unit,
) {
    val friend = source?.id
    val binding = remember(resident, source) { SkillBinding(resident, friend, source?.thread?.id) }
    var library by remember { mutableStateOf<WireSkillLibrary?>(null) }
    var editor by remember { mutableStateOf<SkillEditSession?>(null) }
    var viewing by remember { mutableStateOf<WireSkill?>(null) }
    var deleting by remember { mutableStateOf<WireSkill?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf<Int?>(null) }
    var isMutating by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    suspend fun reload() {
        library = binding.catalog()
    }
    fun perform(failure: Int = R.string.skill_failed, action: suspend () -> Unit) {
        if (isMutating) return
        issue = null
        isMutating = true
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue = failure }
            finally { isMutating = false }
        }
    }
    LaunchedEffect(binding) { perform { reload() } }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        perform(R.string.skills_import_failed) {
            val imported = withContext(Dispatchers.IO) {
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
                binding.importMarkdown(fileName, text)
            }
            editor = SkillEditSession(null, imported)
        }
    }
    fun generate(id: String) {
        choosing = false
        perform { onGenerate(id, checkNotNull(library).generate) }
    }
    val viewed = viewing
    val opened = editor
    if (viewed != null && opened == null) {
        DocumentPage(
            title = viewed.name, text = viewed.body, onBack = { viewing = null }, onSave = null, failure = "",
            subtitle = viewed.description.ifBlank { null },
            readActions = {
                TextButton(enabled = !isMutating, onClick = { editor = SkillEditSession(viewed) }) {
                    Text(stringResource(R.string.skills_edit))
                }
            },
        )
        return
    }
    if (opened != null) {
        key(opened) {
            SkillEditor(opened.original, opened.draft, binding, isMutating, issue,
                onSave = { changed ->
                    perform(R.string.skill_draft_failed) {
                        viewing = binding.save(opened.original, changed)
                        editor = null
                        reload()
                    }
                },
                onClose = { editor = null; issue = null },
            )
        }
        return
    }
    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text(stringResource(R.string.skills_generate)) },
        text = {
            LazyColumn {
                items(friends, key = { it.key }) { row ->
                    TextButton(onClick = { generate(row.key) }) { Text(row.name) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.skills_cancel)) } },
    )
    val skills = library?.entries.orEmpty()
    SubPageScaffold(
        title = stringResource(R.string.skills_title),
        onBack = onBack,
        actions = {
            DalappIconButton(Icons.Rounded.Add, stringResource(R.string.skills_create),
                { issue = null; editor = SkillEditSession(null) }, enabled = library != null && !isMutating)
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(padding).dalappPageWidth(),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            item {
                Text(stringResource(R.string.skills_scope), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                    FilledTonalButton(
                        onClick = { if (friend != null) generate(friend) else choosing = true },
                        enabled = !isMutating && library != null && (friend != null || friends.isNotEmpty())
                    ) {
                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null)
                        Text(stringResource(R.string.skills_generate), modifier = Modifier.padding(start = 8.dp))
                    }
                    OutlinedButton(enabled = !isMutating && library != null,
                        onClick = { importLauncher.launch(arrayOf("text/markdown", "text/plain", "text/*", "application/octet-stream")) }) {
                        Icon(Icons.Rounded.FileOpen, contentDescription = null)
                        Text(stringResource(R.string.skills_import), modifier = Modifier.padding(start = 8.dp))
                    }
                }
                issue?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { perform { reload() } }) { Text(stringResource(R.string.memory_retry)) }
                }
            }
            if (library != null && skills.isEmpty()) item {
                Text(stringResource(R.string.skills_empty), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(skills, key = { it.id }) { skill ->
                SkillRow(
                    skill,
                    if (library?.active?.contains(skill.id) == true) stringResource(R.string.skills_active) else null,
                    enabled = !isMutating,
                    onOpen = { perform { viewing = binding.open(skill) } },
                    onToggle = { enabled -> perform { binding.enable(skill, enabled); reload() } },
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
                TextButton(onClick = { deleting = null; perform { binding.delete(skill); reload() } }) {
                    Text(stringResource(R.string.skills_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.skills_cancel)) } },
        )
    }
}

@Composable
private fun SkillRow(
    skill: WireSkill,
    status: String?,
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
            if (onToggle != null) {
                val switchLabel = stringResource(R.string.skills_enable_switch, skill.name)
                Switch(checked = skill.enabled, onCheckedChange = onToggle, enabled = enabled,
                    modifier = Modifier.semantics { contentDescription = switchLabel })
            }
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
    original: WireSkill?,
    draft: WireSkillDraft?,
    binding: SkillBinding,
    isSaving: Boolean,
    issue: Int?,
    onSave: (WireSkillDraft) -> Unit,
    onClose: () -> Unit,
) {
    val start = original?.let { WireSkillDraft(it.id, it.name, it.description, it.body, it.enabled) } ?: draft
    var name by remember { mutableStateOf(start?.name.orEmpty()) }
    // 新建时标识跟随名称自动生成；用户点「自定义标识」后才手动编辑。已有技能保持原标识。
    var customId by remember { mutableStateOf<String?>(original?.id ?: draft?.id) }
    var editingId by remember { mutableStateOf(original != null) }
    var suggestion by remember(name, customId) { mutableStateOf<WireSkillName?>(null) }
    var failed by remember(name, customId) { mutableStateOf(false) }
    LaunchedEffect(name, customId) {
        try { suggestion = binding.identifier(name, customId) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val id = customId ?: suggestion?.id.orEmpty()
    var description by remember { mutableStateOf(start?.description.orEmpty()) }
    var body by remember { mutableStateOf(TextFieldValue(start?.body.orEmpty())) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val editorScroll = rememberScrollState()
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val focusManager = LocalFocusManager.current
    // 自动生成的标识只是名称的派生值，不单独算作修改；导入的草稿本身就是未保存内容。
    val dirty = draft != null || (customId != null && id != original?.id.orEmpty()) || name != original?.name.orEmpty() ||
        description != original?.description.orEmpty() || body.text != original?.body.orEmpty()
    val canSave = !isSaving && suggestion?.valid == true && name.isNotBlank() && body.text.isNotBlank() && dirty
    val back: () -> Unit = {
        when {
            isSaving -> Unit
            imeVisible -> focusManager.clearFocus()
            dirty -> confirmDiscard = true
            else -> onClose()
        }
    }
    BackHandler(onBack = back)

    SubPageScaffold(
        title = stringResource(if (original == null) R.string.skills_create else R.string.skills_edit),
        onBack = back,
        actions = {
            TextButton(
                enabled = canSave,
                onClick = {
                    focusManager.clearFocus()
                    onSave(WireSkillDraft(id.trim(), name.trim(), description.trim(), body.text, enabled = start?.enabled ?: true))
                },
            ) { Text(stringResource(R.string.skills_save)) }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().dalappPageWidth()
                .verticalScroll(editorScroll).padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
                if (failed) Text(stringResource(R.string.skill_failed), color = MaterialTheme.colorScheme.error)
                issue?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.skills_name)) }, singleLine = true, readOnly = isSaving)
                if (editingId) {
                    val invalidId = id.isNotBlank() && suggestion?.valid == false
                    OutlinedTextField(id, { customId = it }, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.skills_id)) }, singleLine = true, isError = invalidId, readOnly = isSaving,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                        supportingText = { Text(stringResource(R.string.skills_id_help)) })
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.skills_id_auto, id), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        TextButton(enabled = !isSaving && suggestion != null, onClick = { customId = id; editingId = true }) {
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
