package com.henry.dalapp.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.text.DateFormat
import java.util.Date

@Composable
internal fun BackupScreen(resident: AndroidResident, inbox: Inbox, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val friends = inbox.friends
    var omit by rememberSaveable { mutableStateOf(emptySet<String>()) }
    var resources by rememberSaveable { mutableStateOf(true) }
    var channels by rememberSaveable { mutableStateOf(true) }
    var copies by remember { mutableStateOf<JsonObject?>(null) }
    var issue by remember { mutableIntStateOf(0) }
    var result by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<JsonObject?>(null) }
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    var exporting by rememberSaveable { mutableStateOf<Boolean?>(null) }
    // Android may recreate the Activity while its file picker is in front.
    // Preserve only the chosen scope and the returned document, never a secret.
    var selection by rememberSaveable { mutableStateOf<String?>(null) }
    var document by rememberSaveable { mutableStateOf<Uri?>(null) }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        issue = 0
        result = 0
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                issue = when (e.bindingCode()) {
                    "denied", "content", "format" -> R.string.archive_damaged
                    "busy", "locked" -> R.string.archive_busy
                    "budget" -> R.string.archive_limit
                    "missing", "stale" -> R.string.archive_changed
                    else -> R.string.archive_failed
                }
            } finally { busy = false }
        }
    }
    suspend fun load() { copies = resident.archiveIo { archive("list").jsonObject } }
    LaunchedEffect(resident) { run { load() } }
    fun reset() {
        password = ""
        confirm = ""
        exporting = null
        selection = null
        document = null
    }
    fun picked(uri: Uri?, save: Boolean) {
        if (uri == null) return reset()
        if (save != (selection != null)) {
            reset()
            issue = R.string.archive_retry_selection
            return
        }
        document = uri
    }
    LaunchedEffect(document, copies, exporting, busy) {
        val uri = document ?: return@LaunchedEffect
        val limit = copies?.number("limit") ?: return@LaunchedEffect
        if (busy || exporting != null) return@LaunchedEffect
        val secret = password
        if (secret.isEmpty()) {
            exporting = selection != null
            return@LaunchedEffect
        }
        val choice = selection?.let { Json.parseToJsonElement(it).jsonObject }
        reset()
        run {
            resident.backupDocument(context, uri, secret, choice, limit)
            result = if (choice == null) R.string.archive_restored else R.string.archive_saved
            if (choice == null) load()
        }
    }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { picked(it, true) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked(it, false) }
    val copy = opened
    if (copy != null) {
        key(copy) { ArchiveReader(resident, copy) { opened = null } }
        return
    }
    val cancel = { if (!busy) back() }
    BackHandler(onBack = cancel)
    val chosen = friends.map { it.key }.filterNot { it in omit }
    val subset = chosen.size != friends.size
    SubPageScaffold(stringResource(R.string.archive_title), cancel) { padding ->
        LazyColumn(Modifier.dalappPageWidth().fillMaxSize().padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (busy || inbox.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (issue != 0 || inbox.failed) item {
                Text(stringResource(if (issue != 0) issue else R.string.archive_changed), color = MaterialTheme.colorScheme.error)
                TextButton({ inbox.retry(); run { load() } }, enabled = !busy) { Text(stringResource(R.string.archive_reload)) }
            }
            if (result != 0) item { Text(stringResource(result), color = MaterialTheme.colorScheme.primary) }
            item {
                SectionCard(stringResource(R.string.archive_export), stringResource(R.string.archive_scope)) {
                    ArchiveOption(stringResource(R.string.archive_resources), resources, !busy) { resources = it }
                    ArchiveOption(stringResource(R.string.archive_channels), channels && !subset, !busy && !subset) { channels = it }
                    if (subset) Text(stringResource(R.string.archive_partial))
                    Button({ exporting = true }, enabled = !busy && !inbox.loading && !inbox.failed &&
                        copies != null && (chosen.isNotEmpty() || friends.isEmpty())) {
                        Text(stringResource(R.string.archive_export))
                    }
                }
            }
            if (friends.isNotEmpty()) item {
                ArchiveOption(stringResource(R.string.archive_all), !subset, !busy) { all ->
                    omit = if (all) emptySet() else friends.map { it.key }.toSet()
                }
            }
            items(friends, key = { it.key }) { row ->
                ArchiveOption(row.name, row.key !in omit, !busy) { checked ->
                    omit = if (checked) omit - row.key else omit + row.key
                }
            }
            item {
                SectionCard(stringResource(R.string.archive_restore), stringResource(R.string.archive_isolation)) {
                    OutlinedButton({ exporting = false }, enabled = !busy && copies != null) {
                        Text(stringResource(R.string.archive_select))
                    }
                }
            }
            items(copies?.get("copies")?.jsonArray.orEmpty(), key = { it.jsonObject.string("id") }) { item ->
                val value = item.jsonObject
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(dateLabel(value))
                        if (!value.flag("ready")) Text(stringResource(R.string.archive_incomplete))
                    }
                    TextButton({ opened = value.string("id") }, enabled = !busy && value.flag("ready")) { Text(stringResource(R.string.archive_view)) }
                    TextButton({ remove = value }, enabled = !busy) { Text(stringResource(R.string.archive_remove)) }
                }
            }
        }
    }
    remove?.let { entry ->
        AlertDialog(onDismissRequest = { remove = null },
            title = { Text(stringResource(R.string.archive_remove)) },
            text = { Text(stringResource(R.string.archive_confirm_remove, dateLabel(entry))) },
            confirmButton = { TextButton({
                remove = null
                run {
                    resident.archiveIo { archive("delete", entry.string("id")) }
                    load()
                }
            }) { Text(stringResource(R.string.archive_remove)) } },
            dismissButton = { TextButton({ remove = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
    exporting?.takeIf { copies != null }?.let { save ->
        val min = checkNotNull(copies).number("minimum")
        AlertDialog(onDismissRequest = ::reset, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(stringResource(if (save) R.string.archive_export else R.string.archive_restore)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (save) stringResource(R.string.archive_secret_hint, min) else stringResource(R.string.archive_unlock_hint))
                    OutlinedTextField(password, { password = it }, singleLine = true,
                        label = { Text(stringResource(R.string.archive_password)) }, visualTransformation = PasswordVisualTransformation())
                    if (save) {
                        OutlinedTextField(confirm, { confirm = it }, singleLine = true,
                            label = { Text(stringResource(R.string.archive_repeat)) }, visualTransformation = PasswordVisualTransformation())
                        if (confirm.isNotEmpty() && confirm != password) Text(stringResource(R.string.archive_mismatch))
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = password.isNotBlank() && (!save || password == confirm && password.length >= min), onClick = {
                    exporting = null
                    if (document != null) return@TextButton
                    selection = if (save) buildJsonObject {
                        putJsonArray("assistants") { chosen.forEach { add(it) } }
                        put("include_resources", resources)
                        put("include_channels", channels && !subset)
                    }.toString() else null
                    try {
                        if (save) create.launch("Dalapp.dalappbk") else open.launch(arrayOf("*/*"))
                    } catch (_: android.content.ActivityNotFoundException) { reset(); issue = R.string.archive_failed }
                }) {
                    Text(stringResource(when {
                        document != null -> if (save) R.string.archive_export else R.string.archive_restore
                        save -> R.string.archive_destination
                        else -> R.string.archive_select
                    }))
                }
            }, dismissButton = { TextButton(::reset) { Text(stringResource(android.R.string.cancel)) } })
    }
}

private fun dateLabel(copy: JsonObject): String = DateFormat.getDateTimeInstance().format(Date(copy.number("at")))

@Composable
private fun ArchiveOption(title: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change, enabled = enabled)
        Text(title)
    }
}
