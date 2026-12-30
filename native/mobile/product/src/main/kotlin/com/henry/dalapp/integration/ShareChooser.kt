package com.henry.dalapp.integration

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.feature.chat.readAttachment
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.screens.InboxRow
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@Composable
internal fun ShareChooser(
    resident: AndroidResident, request: PhoneEntry, rows: List<InboxRow>, dismiss: () -> Unit,
    choose: suspend (InboxRow, List<MessageAttachment>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmed by remember { mutableStateOf(request.files.isEmpty()) }
    var checking by remember { mutableStateOf(!confirmed) }
    var busy by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var suggested by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(request.suggested) {
        val address = request.suggested ?: return@LaunchedEffect
        suggested = try {
            resident.read { command("phone_controls").jsonObject.shareTargets().firstOrNull { it == address } }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            android.widget.Toast.makeText(context, R.string.quick_assistant_load_failed, android.widget.Toast.LENGTH_LONG).show()
            null
        }
    }
    var error by remember { mutableIntStateOf(0) }
    var copies by remember { mutableStateOf<List<MessageAttachment>>(emptyList()) }
    LaunchedEffect(request, attempt) {
        if (request.files.isEmpty()) return@LaunchedEffect
        val staged = mutableListOf<MessageAttachment>()
        try {
            try {
                val home = resident.read { this }
                withContext(Dispatchers.IO) {
                    for (uri in request.files) {
                        ensureActive()
                        staged.add(context.readAttachment(home, uri, shared = true))
                    }
                }
                copies = staged.toList()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = if (e.bindingCode() == "denied") R.string.integration_incoming_sensitive
                    else R.string.integration_incoming_unreadable
                return@LaunchedEffect
            } finally { checking = false }
            awaitCancellation()
        } finally {
            // Release on error, cancellation during a copy and removal of this
            // chooser. The kernel keeps copies already owned by a draft/outbox.
            if (staged.isNotEmpty()) withContext(NonCancellable) {
                try {
                    resident.read {
                        command("discard_share") { putJsonArray("files") { staged.forEach { add(it.id) } } }
                    }
                } catch (_: Exception) {
                    android.widget.Toast.makeText(context, R.string.resident_failed, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    fun close() {
        if (!busy) dismiss()
    }
    AlertDialog(onDismissRequest = ::close, title = { Text(stringResource(R.string.integration_incoming_title)) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (error != 0) item { Text(stringResource(error), color = MaterialTheme.colorScheme.error) }
                if (busy || checking) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                else if (!confirmed) {
                    if (error == 0) item {
                        Text(stringResource(R.string.integration_incoming_unknown))
                        copies.forEach { Text(it.name) }
                    }
                } else {
                    if (request.text.isNotBlank()) item { Text(request.text, maxLines = 3) }
                    if (rows.isEmpty()) item { Text(stringResource(R.string.integration_incoming_empty_targets)) }
                    else if (copies.isNotEmpty() || request.text.isNotBlank()) item {
                        Text(stringResource(R.string.integration_incoming_draft_hint))
                    }
                    items(rows.sortedByDescending { it.key == suggested }, key = { it.key }) { target ->
                        TextButton({
                            if (!busy) {
                                try { context.requireReadable(request.files) }
                                catch (_: RuntimeException) {
                                    android.widget.Toast.makeText(context, R.string.entry_restore_failed,
                                        android.widget.Toast.LENGTH_LONG).show()
                                    dismiss()
                                    return@TextButton
                                }
                                busy = true
                                scope.launch {
                                    try { choose(target, copies.toList()) }
                                    catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { busy = false; error = R.string.integration_incoming_rejected }
                                }
                            }
                        }, Modifier.fillMaxWidth()) { Text(target.displayName(rows)) }
                    }
                }
            }
        },
        confirmButton = {
            if (!checking && !busy && !confirmed) when (error) {
                0 -> TextButton({ confirmed = true }) { Text(stringResource(R.string.integration_incoming_confirm_files)) }
                R.string.integration_incoming_unreadable -> TextButton({
                    checking = true
                    error = 0
                    attempt++
                }) { Text(stringResource(R.string.integration_capture_retry)) }
                else -> Unit
            }
        },
        dismissButton = { TextButton(::close, enabled = !busy) { Text(stringResource(android.R.string.cancel)) } })
}

@Composable
internal fun InboxRow.displayName(rows: List<InboxRow>): String {
    val source = stringResource(if (group) R.string.home_groups else R.string.web_local)
    val title = if (rows.any { it.key != key && it.name == name && it.group == group }) "$name · $key" else name
    return stringResource(R.string.integration_incoming_target_label, title, source)
}
