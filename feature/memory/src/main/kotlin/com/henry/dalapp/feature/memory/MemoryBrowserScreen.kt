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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import com.henry.dalapp.agent.MemoryDescription
import com.henry.dalapp.host.HOST_MEMORY_MAX_QUERY_LENGTH
import com.henry.dalapp.storage.MemoryDocEntity
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException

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

    var opened by remember { mutableStateOf<MemoryOpen?>(null) }
    var pendingDelete by remember { mutableStateOf<MemoryDocEntity?>(null) }
    var opening by remember { mutableStateOf<Pair<MemoryDocEntity, Boolean>?>(null) }
    var openFailed by remember { mutableStateOf(false) }
    LaunchedEffect(opening) {
        val (doc, delete) = opening ?: return@LaunchedEffect
        try {
            val current = onReadMemory(doc)
            if (delete) pendingDelete = current else opened = MemoryOpen(current.path, current.body, false)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { openFailed = true }
        finally { opening = null }
    }
    val open: (MemoryDocEntity, Boolean) -> Unit = { doc, delete ->
        if (opening == null) { openFailed = false; opening = doc to delete }
    }
    val example = stringResource(R.string.memory_new_example)
    val newMemory = { opened = MemoryOpen("notes/preference.md", example, true) }
    opened?.let { doc ->
        key(doc.path, doc.isNew) {
            MemoryDocumentPage(doc, onSaveMemory, onSaved = { opened = it }, onClose = { opened = null })
        }
        return
    }
    SubPageScaffold(title = stringResource(if (isShared) R.string.memory_shared_title else R.string.memory_private_title),
        onBack = onBack, actions = {
            DalappIconButton(Icons.Rounded.Add, stringResource(R.string.memory_new), newMemory, enabled = memories != null)
        }) { padding ->
        LazyColumn(
            modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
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
}

/** [markdown] is the whole stored file, including the optional directory description line. */
private data class MemoryOpen(val path: String, val markdown: String, val isNew: Boolean)

/** Reads first. The directory description is edited beside the body, never inside it. */
@Composable
private fun MemoryDocumentPage(
    doc: MemoryOpen,
    save: suspend (String, String, String?) -> Boolean,
    onSaved: (MemoryOpen) -> Unit,
    onClose: () -> Unit,
) {
    val savedDescription = MemoryDescription.parse(doc.markdown).orEmpty()
    var path by remember { mutableStateOf(doc.path) }
    var description by remember { mutableStateOf(savedDescription) }
    val valid = MemoryDescription.valid(description)
    DocumentPage(
        title = if (doc.isNew) stringResource(R.string.memory_new_document) else doc.path,
        text = MemoryDescription.body(doc.markdown),
        onBack = onClose,
        startEditing = doc.isNew,
        failure = stringResource(if (doc.isNew) R.string.memory_create_failed else R.string.memory_edit_failed),
        canSave = { path.isNotBlank() && valid },
        headerDirty = description != savedDescription || path != doc.path,
        onDiscard = { description = savedDescription; path = doc.path },
        onSave = { _, body ->
            val markdown = MemoryDescription.compose(description, body, doc.markdown)
            save(path.trim(), markdown, doc.markdown.takeUnless { doc.isNew }).also { saved ->
                if (saved) onSaved(MemoryOpen(path.trim(), markdown, false))
            }
        },
    ) { editing, saving ->
        if (doc.isNew) OutlinedTextField(value = path, onValueChange = { path = it }, readOnly = saving,
            label = { Text(stringResource(R.string.memory_path)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (editing) OutlinedTextField(value = description, onValueChange = { description = it },
            readOnly = saving, label = { Text(stringResource(R.string.memory_description)) },
            singleLine = true, isError = !valid, modifier = Modifier.fillMaxWidth(), supportingText = {
                Text(when {
                    description.length > MemoryDescription.MAX_LENGTH -> stringResource(R.string.memory_description_limit, MemoryDescription.MAX_LENGTH)
                    !valid -> stringResource(R.string.memory_description_invalid)
                    else -> stringResource(R.string.memory_description_hint)
                })
            })
        else if (savedDescription.isNotBlank()) Text(stringResource(R.string.memory_description_shown, savedDescription),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
