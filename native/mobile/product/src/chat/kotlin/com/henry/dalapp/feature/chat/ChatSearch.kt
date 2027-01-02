package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireJournalCursor
import com.henry.dalapp.contract.resident.WireJournalHit
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
internal fun ChatSearch(chat: LocalChat, close: () -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
                var value by rememberSaveable { mutableStateOf("") }
                val request = remember { FocusRequester() }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChatBackButton(close, 0)
                    OutlinedTextField(
                        value, { value = it }, Modifier.weight(1f).focusRequester(request),
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.inbox_search_history_hint)) }
                    )
                }
                LaunchedEffect(Unit) { request.requestFocus() }
                JournalResults(chat.resident, value.trim(), chat.owner, chat.thread?.id) { hit ->
                    chat.locate(hit.location)
                    close()
                }
            }
        }
    }
}

@Composable
internal fun JournalResults(
    resident: AndroidResident,
    query: String,
    owner: String? = null,
    thread: Long? = null,
    room: Long? = null,
    names: LazyListScope.() -> Unit = {},
    showEmpty: Boolean = true,
    open: (WireJournalHit) -> Unit,
) = key(resident, query, owner, thread, room) {
    var hits by remember { mutableStateOf(emptyList<WireJournalHit>()) }
    var next by remember { mutableStateOf<WireJournalCursor?>(null) }
    var busy by remember { mutableStateOf(query.isNotBlank()) }
    var error by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(busy) {
        if (!busy) return@LaunchedEffect
        error = null
        try {
            if (next == null) delay(220)
            val page = resident.findMessages(query, next, owner, thread, room)
            hits = hits + page.hits
            next = page.next
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.chatIssue()
        }
        busy = false
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
        names()
        items(hits, key = { hit -> if (hit.room == null) "question:${hit.seq}" else "post:${hit.seq}" }) { hit ->
            SearchHitCard(hit, query) { open(hit) }
        }
        item {
            when {
                busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                error != null -> {
                    Text(stringResource(checkNotNull(error)), color = MaterialTheme.colorScheme.error)
                    TextButton({ busy = true }) { Text(stringResource(R.string.inbox_search_retry)) }
                }
                next != null -> TextButton({ busy = true }) { Text(stringResource(R.string.resident_earlier)) }
                showEmpty && hits.isEmpty() && query.isNotBlank() -> Text(stringResource(R.string.inbox_search_empty))
            }
        }
    }
}
