package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.ui.chat.ChatNotice
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

/** One request per owner; wait for the actual editor. A durable receipt also covers cancellation
 * between the storage transaction and consumption by a recreated screen. */
@Composable
internal fun DraftImportNotice(
    editor: Any, offered: SystemDraft?, ready: () -> Boolean, consume: (String) -> Unit,
    append: suspend (SystemDraft) -> DraftImportResult,
) {
    val item = offered?.takeIf { it.action == "compose" } ?: return
    key(item.target, item.id) {
        var retry by remember { mutableIntStateOf(0) }
        var error by rememberSaveable { mutableStateOf<DraftImportResult?>(null) }
        val available by rememberUpdatedState(ready)
        val commit by rememberUpdatedState(append)
        val acknowledge by rememberUpdatedState(consume)
        LaunchedEffect(editor, item.id, retry) {
            // A lifecycle or configuration change must not become an implicit Retry.
            if (error != null) return@LaunchedEffect
            val consumeForEditor = acknowledge
            while (true) {
                snapshotFlow { available() }.first { it }
                val result = commit(item)
                currentCoroutineContext().ensureActive()
                when (result) {
                    DraftImportResult.Wait -> snapshotFlow { available() }.first { !it }
                    DraftImportResult.Obsolete -> break
                    DraftImportResult.Committed -> { consumeForEditor(item.id); break }
                    else -> { error = result; break }
                }
            }
        }
        val message = when (error) {
            DraftImportResult.Full -> R.string.host_share_capacity
            DraftImportResult.ImportFailed -> R.string.host_share_copy_failed
            DraftImportResult.SaveFailed -> R.string.host_share_save_failed
            else -> null
        }
        if (message != null) Column {
            ChatNotice(stringResource(message), true)
            Row {
                TextButton(onClick = { error = null; retry++ }) { Text(stringResource(R.string.host_share_retry)) }
                TextButton(onClick = { acknowledge(item.id) }) { Text(stringResource(R.string.host_share_cancel)) }
            }
        }
    }
}
