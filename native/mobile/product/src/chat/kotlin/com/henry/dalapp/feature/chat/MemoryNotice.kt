package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.SourceLinks
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*

@Composable
private fun MemoryChangeView(
    book: AutomaticMemories, row: WireMemoryChange, chat: LocalChat, back: () -> Unit,
    jump: (WireWorkHead?, ChatLocation) -> Unit, busy: (Boolean) -> Unit, removed: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var ask by remember { mutableStateOf(false) }
    var waiting by remember { mutableStateOf(false) }
    var sourceMissing by remember { mutableStateOf(false) }
    var failure by remember { mutableIntStateOf(0) }
    var detail by remember { mutableStateOf<WireMemoryChangeDetail?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    fun fail(e: Exception) {
        failure = when (e.bindingCode()) {
            "stale", "conflict", "missing" -> R.string.memory_change_stale
            else -> R.string.memory_change_failed
        }
    }
    LaunchedEffect(attempt) {
        failure = 0
        try { detail = book.detail(row.id) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { fail(e) }
    }
    fun perform(source: Boolean = false, operation: suspend () -> Unit) {
        if (waiting) return
        busy(true)
        waiting = true
        sourceMissing = false
        if (!source) failure = 0
        scope.launch {
            try { operation() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (source) sourceMissing = true else fail(e) }
            finally { busy(false); waiting = false }
        }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(if (failure == R.string.memory_change_stale) removed else back, enabled = !waiting) {
            Text(stringResource(R.string.memory_changes_back))
        }
        Text(row.label(), style = MaterialTheme.typography.titleMedium)
        if (failure != 0) {
            Text(stringResource(failure), color = MaterialTheme.colorScheme.error)
            if (failure != R.string.memory_change_stale && detail == null) {
                TextButton({ attempt++ }) { Text(stringResource(R.string.memory_retry)) }
            }
        }
        val data = detail
        if (waiting || data == null && failure == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (data != null) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (data.before != null) {
                        Text(stringResource(R.string.memory_change_before), style = MaterialTheme.typography.labelLarge)
                        Text(data.before)
                    }
                    Text(stringResource(R.string.memory_change_after), style = MaterialTheme.typography.labelLarge)
                    Text(data.after)
                    Text(stringResource(if (row.thread == null) R.string.memory_source_chat else R.string.memory_source_work),
                        style = MaterialTheme.typography.labelLarge)
                    Text(data.source)
                }
            }
            SourceLinks(data.after, data.from, enabled = !waiting) { seq ->
                perform(source = true) {
                    val origin = chat.resident.journalLocation(seq)
                    if (origin.owner == chat.owner) jump(origin.work, origin.position)
                    else sourceMissing = true
                }
            }
            if (sourceMissing) Text(stringResource(R.string.memory_source_missing), color = MaterialTheme.colorScheme.error)
            if (failure != R.string.memory_change_stale) {
                OutlinedButton({ ask = true }, enabled = !waiting, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.memory_change_undo))
                }
                Text(stringResource(R.string.memory_changes_hint), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (ask) AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text(stringResource(R.string.memory_change_undo)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (row.created) R.string.memory_remove_created else R.string.memory_restore_updated, row.path))
                if (row.shared) Text(stringResource(R.string.memory_undo_shared), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton({ ask = false }) { Text(stringResource(R.string.memory_cancel)) } },
        confirmButton = {
            TextButton({
                ask = false
                perform {
                    book.undo(row.id)
                    removed()
                }
            }) { Text(stringResource(R.string.memory_confirm_undo)) }
        }
    )
}

@Composable
private fun WireMemoryChange.label(): String {
    val title = stringResource(if (created) R.string.memory_created_path else R.string.memory_updated_path, path)
    return if (shared) stringResource(R.string.memory_shared_change, title) else title
}

@Composable
private fun WireMemoryChanges.summary(): String {
    val names = entries.take(2).map { it.label() }
    val total = counts.created + counts.updated
    return buildList {
        if (paused.isNotEmpty()) add(stringResource(R.string.memory_changes_paused, paused.size))
        if (total > 0) add(stringResource(R.string.memory_changed_total, total))
        if (counts.shared > 0) add(stringResource(R.string.memory_shared_total, counts.shared))
        addAll(names)
    }.joinToString(" · ")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MemoryNotice(chat: LocalChat, revision: Long, source: (WireWorkHead?, ChatLocation) -> Unit) {
    val book = remember(chat) { AutomaticMemories(chat.resident, chat.owner) }
    val scope = rememberCoroutineScope()
    var recent by remember(book) { mutableStateOf<WireMemoryChanges?>(null) }
    var visible by remember(book) { mutableStateOf(false) }
    var failed by remember(book) { mutableStateOf(false) }
    var retry by remember(book) { mutableIntStateOf(0) }
    LifecycleResumeEffect(book, revision, chat.active, visible, retry) {
        val check = scope.launch {
            while (!visible && !chat.active) {
                try {
                    recent = book.list()
                    failed = false
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed = true; break }
                delay(30_000)
            }
        }
        onPauseOrDispose { check.cancel() }
    }
    if (failed) TextButton({ retry++ }) { Text(stringResource(R.string.memory_changes_retry)) }
    val page = recent?.takeIf { it.entries.isNotEmpty() || it.paused.isNotEmpty() } ?: return
    Surface(onClick = { visible = true }, shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Text(page.summary(), Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (visible) {
        var entries by remember { mutableStateOf(page.entries) }
        var next by remember { mutableStateOf(page.next) }
        var selected by remember { mutableStateOf<WireMemoryChange?>(null) }
        var loading by remember { mutableStateOf(false) }
        var loadFailed by remember { mutableStateOf(false) }
        var undoing by remember { mutableStateOf(false) }
        var paused by remember { mutableStateOf(page.paused) }
        var confirm by remember { mutableStateOf<Long?>(null) }
        var retryFailed by remember { mutableStateOf(false) }
        fun close() { if (!undoing) visible = false }
        confirm?.let { through ->
            AlertDialog(
                onDismissRequest = { confirm = null },
                title = { Text(stringResource(R.string.memory_retry_title, through)) },
                text = { Text(stringResource(R.string.memory_retry_body)) },
                dismissButton = { TextButton({ confirm = null }) { Text(stringResource(R.string.memory_cancel)) } },
                confirmButton = {
                    TextButton(onClick = {
                        if (undoing || confirm != through) return@TextButton
                        confirm = null
                        undoing = true
                        retryFailed = false
                        scope.launch {
                            try {
                                book.retry(through)
                                paused = paused - through
                                if (paused.isEmpty() && entries.isEmpty()) visible = false
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { retryFailed = true }
                            finally { undoing = false }
                        }
                    }) { Text(stringResource(R.string.memory_retry_confirm)) }
                },
            )
        }
        ModalBottomSheet(onDismissRequest = ::close,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            val item = selected
            if (item == null) LazyColumn(
                Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Text(stringResource(R.string.memory_changes_title), style = MaterialTheme.typography.titleLarge)
                    Text(stringResource(R.string.memory_changes_hint), style = MaterialTheme.typography.bodySmall)
                }
                if (retryFailed) item { Text(stringResource(R.string.memory_retry_failed), color = MaterialTheme.colorScheme.error) }
                items(paused, key = { "paused:$it" }) { through ->
                    Text(stringResource(R.string.memory_paused_range, through))
                    TextButton({ confirm = through }, enabled = !undoing) {
                        Text(stringResource(R.string.memory_retry))
                    }
                }
                items(entries, key = { it.id }) { row ->
                    Surface(onClick = { selected = row }, enabled = !undoing, modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Column(Modifier.padding(12.dp)) {
                            Text(row.label(), style = MaterialTheme.typography.titleSmall)
                            Text(DateFormat.getDateTimeInstance().format(Date(row.created_ms)),
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                next?.let { cursor -> item {
                    TextButton(enabled = !loading, onClick = {
                        loading = true
                        loadFailed = false
                        scope.launch {
                            try {
                                val more = book.list(cursor)
                                entries = entries + more.entries
                                next = more.next
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { loadFailed = true }
                            finally { loading = false }
                        }
                    }) {
                        Text(stringResource(when {
                            loading -> R.string.memory_page_loading
                            loadFailed -> R.string.memory_page_failed
                            else -> R.string.memory_page_more
                        }))
                    }
                } }
            } else key(item.id) {
                MemoryChangeView(book, item, chat, back = { selected = null },
                    jump = { work, position ->
                        visible = false
                        source(work, position)
                    },
                    busy = { undoing = it },
                    removed = {
                        entries = entries.filterNot { it.id == item.id }
                        selected = null
                        if (entries.isEmpty() && paused.isEmpty()) visible = false
                    })
            }
        }
    }
}
