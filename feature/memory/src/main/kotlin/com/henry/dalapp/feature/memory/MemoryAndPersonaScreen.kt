package com.henry.dalapp.feature.memory

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.DialogProperties
import com.henry.dalapp.agent.MemoryDescription
import com.henry.dalapp.host.HOST_MEMORY_MAX_QUERY_LENGTH
import com.henry.dalapp.storage.MemoryDocEntity
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MemoryBrowserScreen(
    isShared: Boolean,
    memories: MemoryBrowserPage?,
    memoryReadFailed: Boolean,
    onRetryMemories: () -> Unit,
    onSearchMemories: suspend (String, String?) -> MemoryBrowserPage,
    onReadMemory: suspend (MemoryDocEntity) -> MemoryDocEntity = { it },
    onSaveMemory: suspend (String, String, String?) -> Boolean,
    onDeleteMemory: (MemoryDocEntity) -> Unit,
    onBack: () -> Unit,
    remoteDocuments: Boolean = false,
    profilePanel: (@Composable () -> Unit)? = null,
) {
    var query by remember { mutableStateOf("") }
    var searchRetry by remember { mutableIntStateOf(0) }
    var result by remember(query, memories, searchRetry) { mutableStateOf<MemoryBrowserPage?>(null) }
    var searchFailed by remember(query, memories, searchRetry) { mutableStateOf(false) }
    var more by remember(query, memories, searchRetry) { mutableStateOf<MemoryBrowserPage?>(null) }
    var cursor by remember(query, memories, searchRetry) { mutableStateOf<String?>(null) }
    var pageFailed by remember(query, memories, searchRetry) { mutableStateOf(false) }
    val page = more ?: if (query.isBlank()) memories else result
    LaunchedEffect(query, memories, searchRetry) {
        if (query.isBlank() || memories == null) return@LaunchedEffect
        try { result = onSearchMemories(query, null) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { searchFailed = true }
    }
    LaunchedEffect(query, memories, searchRetry, cursor) {
        val after = cursor ?: return@LaunchedEffect
        try {
            val next = onSearchMemories(query, after)
            more = next.copy(entries = (page?.entries.orEmpty() + next.entries).distinctBy { it.path })
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { pageFailed = true }
        cursor = null
    }

    var editing by remember { mutableStateOf<MemoryEdit?>(null) }
    var pendingDelete by remember { mutableStateOf<MemoryDocEntity?>(null) }
    var opening by remember { mutableStateOf<Pair<MemoryDocEntity, Boolean>?>(null) }
    var openFailed by remember { mutableStateOf(false) }
    LaunchedEffect(opening) {
        val (doc, delete) = opening ?: return@LaunchedEffect
        try {
            val current = onReadMemory(doc)
            if (delete) pendingDelete = current else editing = MemoryEdit(current.path, current.body, false)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { openFailed = true }
        finally { opening = null }
    }
    val open: (MemoryDocEntity, Boolean) -> Unit = { doc, delete ->
        if (opening == null) { openFailed = false; opening = doc to delete }
    }
    val example = stringResource(R.string.memory_new_example)
    val newMemory = { editing = MemoryEdit("notes/preference.md", example, true) }
    val title = when {
        isShared -> R.string.memory_shared_title
        profilePanel != null -> R.string.memory_persona_title
        else -> R.string.memory_private_title
    }
    SubPageScaffold(title = stringResource(title), onBack = onBack, actions = {
        DalappIconButton(Icons.Rounded.Add, stringResource(R.string.memory_new), newMemory, enabled = memories != null)
    }) { padding ->
        LazyColumn(
            modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            if (profilePanel != null) item { profilePanel() }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                    if (profilePanel != null) Text(stringResource(R.string.memory_private_title),
                        style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    Text(stringResource(if (isShared) R.string.memory_shared_scope else R.string.memory_private_scope),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(value = query,
                        onValueChange = { if (!remoteDocuments || it.length <= HOST_MEMORY_MAX_QUERY_LENGTH) query = it },
                        label = { Text(stringResource(R.string.memory_search)) },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        singleLine = true, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth())
                }
            }
            if (opening != null || openFailed) item {
                Text(stringResource(if (openFailed) R.string.memory_open_failed else R.string.memory_opening),
                    color = if (openFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            when {
                memoryReadFailed || searchFailed -> item {
                    Text(stringResource(if (memoryReadFailed) R.string.memory_read_failed else R.string.memory_search_failed),
                        color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { if (memoryReadFailed) onRetryMemories() else searchRetry++ }) {
                        Text(stringResource(R.string.memory_retry))
                    }
                }
                page == null -> item { Text(stringResource(if (memories == null) R.string.memory_loading else R.string.memory_searching)) }
                page.entries.isEmpty() && page.next == null -> item {
                    Text(stringResource(if (query.isBlank()) R.string.memory_empty else R.string.memory_no_results),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (query.isBlank()) FilledTonalButton(onClick = newMemory) { Text(stringResource(R.string.memory_new)) }
                }
                else -> items(page.entries, key = { it.path }) { doc ->
                    Surface(onClick = { open(doc, false) }, shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.padding(start = DalappSpacing.Page, top = DalappSpacing.Small, bottom = DalappSpacing.Small),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                                Text(doc.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(doc.path, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                val preview = MemoryDescription.parse(doc.body) ?: doc.body.take(120).replace('\n', ' ')
                                if (preview.isNotBlank()) Text(preview, style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            DalappIconButton(Icons.Rounded.DeleteOutline, stringResource(R.string.memory_delete_action, doc.path),
                                onClick = { open(doc, true) }, enabled = opening == null)
                        }
                    }
                }
            }
            page?.next?.takeUnless { memoryReadFailed || searchFailed }?.let { next -> item {
                TextButton(enabled = cursor == null, onClick = { pageFailed = false; cursor = next }) {
                    Text(stringResource(when {
                        cursor != null -> R.string.memory_page_loading
                        pageFailed -> R.string.memory_page_failed
                        else -> R.string.memory_page_more
                    }))
                }
            } }
        }
    }

    pendingDelete?.let { doc ->
        AlertDialog(onDismissRequest = { pendingDelete = null }, title = { Text(stringResource(R.string.memory_delete_title)) },
            text = { Text(stringResource(if (isShared) R.string.memory_delete_shared else R.string.memory_delete_private, doc.path)) },
            confirmButton = {
                TextButton(onClick = { onDeleteMemory(doc); pendingDelete = null },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text(stringResource(R.string.memory_delete))
                }
            }, dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.memory_cancel)) } })
    }
    editing?.let { edit -> MemoryDocumentDialog(edit, onSaveMemory, onClose = { editing = null }) }
}

private data class MemoryEdit(val path: String, val body: String, val isNew: Boolean)

@Composable
private fun MemoryDocumentDialog(edit: MemoryEdit, save: suspend (String, String, String?) -> Boolean, onClose: () -> Unit) {
    var path by remember(edit) { mutableStateOf(edit.path) }
    val originalDescription = remember(edit) { MemoryDescription.parse(edit.body).orEmpty() }
    val originalBody = remember(edit) { MemoryDescription.body(edit.body) }
    var description by remember(edit) { mutableStateOf(originalDescription) }
    var body by remember(edit) { mutableStateOf(originalBody) }
    var discard by remember(edit) { mutableStateOf(false) }
    var saving by remember(edit) { mutableStateOf(false) }
    var failed by remember(edit) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val valid = MemoryDescription.valid(description)
    val dirty = path != edit.path || description != originalDescription || body != originalBody
    val close = { if (!saving) { if (dirty) discard = true else onClose() } }
    AlertDialog(
        onDismissRequest = close,
        properties = DialogProperties(dismissOnClickOutside = !dirty),
        title = { Text(stringResource(if (edit.isNew) R.string.memory_new_document else R.string.memory_edit_document)) },
        text = { DalappDialogBody {
            OutlinedTextField(value = path, onValueChange = { path = it; failed = false },
                label = { Text(stringResource(R.string.memory_path)) },
                supportingText = if (!edit.isNew) ({ Text(stringResource(R.string.memory_path_locked)) }) else null,
                readOnly = !edit.isNew || saving, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = description, onValueChange = { description = it; failed = false },
                readOnly = saving, label = { Text(stringResource(R.string.memory_description)) },
                singleLine = true, isError = !valid, modifier = Modifier.fillMaxWidth(), supportingText = {
                    Text(when {
                        description.length > MemoryDescription.MAX_LENGTH -> stringResource(R.string.memory_description_limit, MemoryDescription.MAX_LENGTH)
                        !valid -> stringResource(R.string.memory_description_invalid)
                        else -> stringResource(R.string.memory_description_hint)
                    })
                })
            OutlinedTextField(value = body, onValueChange = { body = it; failed = false }, readOnly = saving,
                label = { Text(stringResource(R.string.memory_body)) }, minLines = 3, maxLines = 6, modifier = Modifier.fillMaxWidth())
            if (failed) Text(stringResource(if (edit.isNew) R.string.memory_create_failed else R.string.memory_edit_failed),
                color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = {
            Button(enabled = !saving && path.isNotBlank() && valid, onClick = {
                saving = true
                scope.launch {
                    try {
                        val markdown = MemoryDescription.compose(description, body, edit.body)
                        failed = !save(path, markdown, edit.body.takeUnless { edit.isNew })
                        if (!failed) onClose()
                    } finally { saving = false }
                }
            }) { Text(stringResource(if (saving) R.string.profile_saving else R.string.memory_save)) }
        }, dismissButton = { TextButton(onClick = close, enabled = !saving) { Text(stringResource(R.string.memory_cancel)) } },
    )
    if (discard) AlertDialog(onDismissRequest = { discard = false }, title = { Text(stringResource(R.string.memory_discard_title)) },
        text = { Text(stringResource(R.string.memory_discard_body, path.ifBlank { edit.path })) },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.profile_discard)) } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text(stringResource(R.string.profile_continue)) } })
}
