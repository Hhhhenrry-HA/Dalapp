package com.henry.dalapp.integration

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.R
import com.henry.dalapp.feature.chat.EditorDraft
import com.henry.dalapp.feature.chat.chatIssue
import com.henry.dalapp.mobile.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@Composable
internal fun UnsentReply(draft: EditorDraft) {
    val scope = rememberCoroutineScope()
    val changes by draft.resident.changes.collectAsState()
    var entry by remember(draft) { mutableStateOf<JsonObject?>(null) }
    var busy by remember(draft) { mutableStateOf(false) }
    var later by remember(draft) { mutableStateOf(false) }
    LaunchedEffect(draft, changes, draft.loading, busy) {
        if (draft.loading || busy || later) return@LaunchedEffect
        try {
            entry = draft.resident.read {
                command("reply_draft") { put("address", draft.address) } as? JsonObject
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { draft.error = e.chatIssue() }
    }
    val item = entry ?: return
    fun decide(accept: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                draft.recoverReply(item.number("run"), accept)
                entry = null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { draft.error = e.chatIssue() }
            finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) { later = true; entry = null } },
        title = { Text(stringResource(R.string.reply_pending_title)) },
        text = { Text(item.string("body"), maxLines = 8) },
        confirmButton = {
            TextButton({ decide(true) }, enabled = !busy && !draft.importing) {
                Text(stringResource(R.string.reply_pending_accept))
            }
        },
        dismissButton = {
            TextButton({ decide(false) }, enabled = !busy && !draft.importing) {
                Text(stringResource(R.string.integration_capture_discard))
            }
        }
    )
}
