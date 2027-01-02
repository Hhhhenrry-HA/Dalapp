package com.henry.dalapp.ui.screens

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
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MemoryBrowserScreen(
    resident: AndroidResident, friend: String?, onBack: () -> Unit, source: (JournalLocation) -> Unit,
) {
    val isShared = friend == null
    val binding = remember(resident, friend) { MemoryBinding(resident, friend) }
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var descriptionLimit by remember { mutableIntStateOf(0) }
    var current by remember(query, retry) { mutableStateOf<WireMemoryPage?>(null) }
    var failed by remember(query, retry) { mutableStateOf(false) }
    var pageFailed by remember(query, retry) { mutableStateOf(false) }
    var cursor by remember(query, retry) { mutableStateOf<WireMemoryCursor?>(null) }
    val loadingMore = cursor != null
    val page = current
    LaunchedEffect(binding, query, retry, cursor) {
        if (cursor == null && page != null) return@LaunchedEffect
        try {
            val next = binding.page(query, cursor)
            descriptionLimit = next.description_limit
            current = if (page == null) next else next.copy(entries = (page.entries + next.entries).distinctBy { it.key.id })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (page == null) failed = true else pageFailed = true
        } finally { cursor = null }
    }
    fun loadMore(next: WireMemoryCursor) { pageFailed = false; cursor = next }
    var opened by remember { mutableStateOf<WireMemoryEdit?>(null) }
    var pendingDelete by remember { mutableStateOf<WireMemoryRow?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var deleteFailed by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf<WireMemoryKey?>(null) }
    var openFailed by remember { mutableStateOf(false) }
    fun open(row: WireMemoryRow, delete: Boolean) {
        if (opening != null) return
        openFailed = false
        if (delete) {
            deleteFailed = false
            pendingDelete = row
        } else {
            opening = row.key
            scope.launch {
                try { opened = binding.read(row.key).edit() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { openFailed = true; retry++ }
                finally { opening = null }
            }
        }
    }
    val example = stringResource(R.string.memory_new_example)
    val newMemory = {
        if (opening == null) opened = WireMemoryEdit(null, "notes/preference.md", "", example)
    }
    opened?.let { doc ->
        MemoryDocumentPage(doc, descriptionLimit, resident, source, onClose = { opened = null; retry++ }) { draft ->
            try {
                opened = binding.save(draft).edit()
                true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
        }
        return
    }
    SubPageScaffold(title = stringResource(if (isShared) R.string.memory_shared_title else R.string.memory_private_title),
        onBack = onBack, actions = {
            DalappIconButton(Icons.Rounded.Add, stringResource(R.string.memory_new), newMemory, enabled = page != null)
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
                        onValueChange = { query = it },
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
                failed -> item {
                    Text(stringResource(if (query.isBlank()) R.string.memory_read_failed else R.string.memory_search_failed),
                        color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { retry++ }) {
                        Text(stringResource(R.string.memory_retry))
                    }
                }
                page == null -> item { Text(stringResource(if (query.isBlank()) R.string.memory_loading else R.string.memory_searching)) }
                page.entries.isEmpty() && page.next == null -> item {
                    Text(stringResource(if (query.isBlank()) R.string.memory_empty else R.string.memory_no_results),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (query.isBlank()) FilledTonalButton(onClick = newMemory) { Text(stringResource(R.string.memory_new)) }
                }
                else -> items(page.entries, key = { it.key.id }) { doc ->
                    Surface(onClick = { open(doc, false) }, shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.padding(start = DalappSpacing.Page, top = DalappSpacing.Small, bottom = DalappSpacing.Small),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                                Text(doc.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(doc.path, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (doc.individual) Text(stringResource(R.string.memory_grant_only), style = MaterialTheme.typography.labelSmall)
                                val preview = doc.preview
                                if (preview.isNotBlank()) Text(preview, style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            DalappIconButton(Icons.Rounded.DeleteOutline, stringResource(R.string.memory_delete_action, doc.path),
                                onClick = { open(doc, true) }, enabled = opening == null)
                        }
                    }
                }
            }
            page?.next?.takeUnless { failed }?.let { next -> item {
                TextButton(enabled = !loadingMore, onClick = { loadMore(next) }) {
                    Text(stringResource(when {
                        loadingMore -> R.string.memory_page_loading
                        pageFailed -> R.string.memory_page_failed
                        else -> R.string.memory_page_more
                    }))
                }
            } }
        }
    }

    pendingDelete?.let { doc ->
        val close = { if (!deleting) pendingDelete = null }
        AlertDialog(
            onDismissRequest = close, title = { Text(stringResource(R.string.memory_delete_title)) },
            text = {
                Column {
                    Text(stringResource(if (isShared) R.string.memory_delete_shared else R.string.memory_delete_private, doc.path))
                    if (deleteFailed) Text(stringResource(R.string.memory_delete_failed), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(enabled = !deleting && !deleteFailed, onClick = {
                    deleting = true
                    scope.launch {
                        try { binding.delete(doc.key); pendingDelete = null }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { deleteFailed = true }
                        finally { deleting = false; retry++ }
                    }
                }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text(stringResource(R.string.memory_delete))
                }
            },
            dismissButton = { TextButton(enabled = !deleting, onClick = close) { Text(stringResource(R.string.memory_cancel)) } },
        )
    }
}

@Composable
private fun MemoryDocumentPage(
    doc: WireMemoryEdit, limit: Int, resident: AndroidResident, source: (JournalLocation) -> Unit,
    onClose: () -> Unit, save: suspend (WireMemoryEdit) -> Boolean,
) {
    val isNew = doc.key == null
    val savedDescription = doc.description
    var path by remember(doc.path) { mutableStateOf(doc.path) }
    var description by remember(savedDescription) { mutableStateOf(savedDescription) }
    val valid = description.length <= limit && "-->" !in description && description.none(Char::isISOControl)
    DocumentPage(
        title = if (isNew) stringResource(R.string.memory_new_document) else doc.path,
        text = doc.body,
        onBack = onClose,
        startEditing = isNew,
        failure = stringResource(when {
            isNew -> R.string.memory_create_failed
            else -> R.string.memory_edit_failed
        }),
        canSave = { path.isNotBlank() && valid },
        headerDirty = description != savedDescription || path != doc.path,
        onDiscard = { description = savedDescription; path = doc.path },
        onSave = { _, body -> save(doc.copy(path = path, description = description, body = body)) },
    ) { editing, saving ->
        if (isNew) OutlinedTextField(value = path, onValueChange = { path = it }, readOnly = saving,
            label = { Text(stringResource(R.string.memory_path)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (editing) OutlinedTextField(value = description, onValueChange = { description = it },
            readOnly = saving, label = { Text(stringResource(R.string.memory_description)) },
            singleLine = true, isError = !valid, modifier = Modifier.fillMaxWidth(), supportingText = {
                Text(when {
                    description.length > limit -> stringResource(R.string.memory_description_limit, limit)
                    !valid -> stringResource(R.string.memory_description_invalid)
                    else -> stringResource(R.string.memory_description_hint)
                })
            })
        else if (savedDescription.isNotBlank()) Text(stringResource(R.string.memory_description_shown, savedDescription),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!editing) {
            val scope = rememberCoroutineScope()
            var loading by remember { mutableStateOf(false) }
            var failed by remember { mutableStateOf(false) }
            SourceLinks(doc.body, enabled = !loading) { seq ->
                loading = true
                failed = false
                scope.launch {
                    try { source(resident.journalLocation(seq)) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true }
                    finally { loading = false }
                }
            }
            if (failed) Text(stringResource(R.string.memory_source_missing), color = MaterialTheme.colorScheme.error)
        }
    }
}
