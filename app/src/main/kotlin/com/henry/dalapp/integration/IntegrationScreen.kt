package com.henry.dalapp.integration

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.ui.components.SubPageScaffold
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** PROCESS_TEXT needs its own standard activity: singleTask cannot return an edited selection. */
class SelectedTextActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != Intent.ACTION_PROCESS_TEXT) return finish()
        val selection = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString() }.getOrNull()
        if (selection.isNullOrBlank() || selection.length > SYSTEM_DRAFT_TEXT_LIMIT) return finish()
        val editable = !intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        setContent {
            MaterialTheme {
                var text by rememberSaveable { mutableStateOf<String>(selection) }
                AlertDialog(onDismissRequest = ::finish, title = { Text(stringResource(R.string.integration_selection_title)) }, text = {
                    OutlinedTextField(text, { if (it.length <= SYSTEM_DRAFT_TEXT_LIMIT) text = it }, minLines = 3, maxLines = 8,
                        label = { Text(stringResource(R.string.integration_selection_label)) })
                }, confirmButton = {
                    TextButton(enabled = text.isNotBlank(), onClick = {
                        startActivity(systemIntent(this@SelectedTextActivity, action = "choose").putExtra(Intent.EXTRA_TEXT, text))
                        finish()
                    }) { Text(stringResource(R.string.integration_selection_handoff)) }
                }, dismissButton = {
                    if (editable) TextButton(onClick = {
                        setResult(RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, text)); finish()
                    }) { Text(stringResource(R.string.integration_selection_replace)) }
                    else TextButton(onClick = ::finish) { Text(stringResource(R.string.integration_screen_cancel)) }
                })
            }
        }
    }
}

@Composable
internal fun IncomingDialog(
    entry: Incoming,
    targets: List<SystemTarget>,
    ready: Boolean,
    dismiss: () -> Unit,
    skill: (Uri) -> Unit,
    backup: (Uri) -> Unit,
    device: () -> Unit,
    importWorkspace: (owner: String) -> Unit,
    open: (targetId: String, onRejected: () -> Unit) -> Unit,
) {
    val resolver = LocalContext.current.contentResolver
    val files by key(entry.id) {
        produceState<List<IncomingFile>?>(if (entry.files.isEmpty()) emptyList() else null, resolver, entry.files) {
            value = withContext(Dispatchers.IO) {
                entry.files.map { uri ->
                    ensureActive()
                    resolver.inspectIncomingFile(uri)
                }
            }
        }
    }
    val canAppend = entry.text.isNotEmpty() || entry.files.isNotEmpty()
    val inspection = files
    val kinds = inspection.orEmpty().mapTo(mutableSetOf()) { it.kind }
    val sensitive = IncomingFileKind.Backup in kinds || IncomingFileKind.PrivateKey in kinds
    val unreadable = IncomingFileKind.Unreadable in kinds
    val unknown = IncomingFileKind.Unknown in kinds
    var fileConsent by remember(entry.id) { mutableStateOf(false) }
    var pendingTarget by remember(entry.id) { mutableStateOf<String?>(null) }
    var rejected by remember(entry.id) { mutableStateOf(false) }
    val acceptable = targets.filter(entry::accepts).sortedByDescending { it.id == entry.target }
    val selected = acceptable.firstOrNull { it.id == pendingTarget }
    val eligible = ready && inspection != null && !sensitive && !unreadable && (!unknown || fileConsent)

    fun handoff(targetId: String) {
        open(targetId) { if (!canAppend || pendingTarget == targetId) rejected = true }
    }
    fun reselect() {
        pendingTarget = null
        rejected = false
    }
    AlertDialog(
        onDismissRequest = { if (pendingTarget != null) reselect() else dismiss() },
        title = {
            Text(stringResource(when {
                pendingTarget != null -> R.string.integration_incoming_append_title
                entry.mode == "voice" -> R.string.integration_incoming_voice
                entry.mode == "camera" -> R.string.integration_incoming_camera
                else -> R.string.integration_incoming_title
            }))
        },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (entry.text.isNotBlank()) Text(entry.text.take(180), maxLines = 4)
                if (entry.files.isNotEmpty()) {
                    val count = entry.files.size
                    Text(pluralStringResource(R.plurals.integration_incoming_files, count, count))
                    inspection.orEmpty().forEachIndexed { index, file ->
                        Text(file.name ?: stringResource(R.string.integration_incoming_unnamed, index + 1), maxLines = 2)
                    }
                }
                if (rejected) Text(stringResource(R.string.integration_incoming_rejected), color = MaterialTheme.colorScheme.error)
                when {
                    inspection == null -> {
                        Text(stringResource(R.string.integration_incoming_checking))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    unreadable -> Text(stringResource(R.string.integration_incoming_unreadable))
                    sensitive -> {
                        Text(stringResource(R.string.integration_incoming_sensitive))
                        if (entry.text.isEmpty() && inspection.size == 1) when (inspection.single().kind) {
                            IncomingFileKind.Backup -> TextButton(onClick = { backup(entry.files.single()) }) {
                                Text(stringResource(R.string.integration_incoming_restore))
                            }
                            IncomingFileKind.PrivateKey -> TextButton(onClick = { device() }) {
                                Text(stringResource(R.string.integration_incoming_device))
                            }
                            else -> Unit
                        }
                    }
                    unknown && !fileConsent -> {
                        Text(stringResource(R.string.integration_incoming_unknown))
                        OutlinedButton(onClick = { fileConsent = true }) { Text(stringResource(R.string.integration_incoming_confirm_files)) }
                    }
                    pendingTarget != null -> {
                        if (selected == null) Text(stringResource(R.string.integration_incoming_target_missing))
                        else {
                            Text(stringResource(R.string.integration_incoming_target_label, selected.displayName, selected.device))
                            Text(stringResource(R.string.integration_incoming_append_hint))
                        }
                    }
                    else -> {
                        if (entry.text.isEmpty() && inspection.isNotEmpty()) {
                            if (inspection.singleOrNull()?.name?.endsWith(".md", ignoreCase = true) == true) {
                                TextButton(onClick = { skill(entry.files.single()) }) { Text(stringResource(R.string.integration_incoming_skill)) }
                            }
                            WorkspaceImport(entry.files.size, importWorkspace)
                        }
                        if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else {
                            if (canAppend) Text(stringResource(R.string.integration_incoming_draft_hint), style = MaterialTheme.typography.bodySmall)
                            if (acceptable.isEmpty()) Text(stringResource(R.string.integration_incoming_empty_targets))
                            for (item in acceptable) OutlinedButton(onClick = {
                                if (canAppend) pendingTarget = item.id else handoff(item.id)
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.integration_incoming_target_label, item.displayName, item.device))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (pendingTarget != null) TextButton(enabled = eligible && selected != null, onClick = {
                selected?.id?.takeIf { eligible && it == pendingTarget }?.let(::handoff)
            }) { Text(stringResource(R.string.integration_incoming_append)) }
        },
        dismissButton = {
            if (pendingTarget != null) {
                TextButton(onClick = ::reselect) { Text(stringResource(R.string.integration_incoming_reselect)) }
            } else TextButton(onClick = dismiss) { Text(stringResource(R.string.integration_screen_cancel)) }
        },
    )
}

@Composable
internal fun SystemIntegrationScreen(targets: List<SystemTarget>, back: () -> Unit) {
    SubPageScaffold(stringResource(R.string.integration_screen_title), back) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(stringResource(R.string.integration_screen_intro_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.integration_screen_intro))
            HorizontalDivider()
            ShortcutSettings(targets)
            HorizontalDivider()
            ReplySettings()
            HorizontalDivider()
            AssistantSettings(targets)
            HorizontalDivider()
            WorkspaceAccessSettings()
        }
    }
}
