package com.henry.dalapp.integration

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.R
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.feature.environment.importWorkspaceFile
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.DalappRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val MAX_WORKSPACE_IMPORT_FILES = 10
private const val MAX_BATCH_BYTES = 2 * MessageAttachment.MAX_BYTES
private const val MEBIBYTE = 1024 * 1024

@Composable
internal fun WorkspaceAccessSettings() {
    val app = LocalContext.current.applicationContext as DalappApplication
    val access = remember(app) { WorkspaceAccess.of(app) }
    val scope = rememberCoroutineScope()
    val roster = workspaceRoster(app)
    val current by access.grant.collectAsStateWithLifecycle()
    var choosing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var rootUnavailable by remember { mutableStateOf(false) }
    LifecycleResumeEffect(access) {
        val check = scope.launch {
            try {
                withContext(Dispatchers.IO) { access.refresh() }
                rootUnavailable = false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { rootUnavailable = true }
        }
        onPauseOrDispose { check.cancel() }
    }
    val grant = current
    Text(stringResource(R.string.integration_workspace_access), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.integration_workspace_access_hint), style = MaterialTheme.typography.bodySmall)
    if (grant == null) {
        Text(stringResource(R.string.integration_workspace_not_shared))
        TextButton(onClick = { choosing = true; error = null }, enabled = !busy) {
            Text(stringResource(R.string.integration_workspace_choose_shared))
        }
    } else {
        val name = roster?.firstOrNull { it.id == grant.owner }?.title
        Text(if (name == null || rootUnavailable) stringResource(R.string.integration_workspace_shared_unavailable)
             else stringResource(R.string.integration_workspace_shared, name))
        TextButton(onClick = {
            if (busy) return@TextButton
            busy = true
            error = null
            scope.launch {
                try { withContext(Dispatchers.IO) { access.revoke(grant.token) } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { error = R.string.integration_workspace_revoke_failed }
                finally { busy = false }
            }
        }, enabled = !busy) { Text(stringResource(R.string.integration_workspace_revoke)) }
    }
    error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
    if (choosing) WorkspaceTargetDialog(
        roster, R.string.integration_workspace_choose_shared, R.string.integration_workspace_allow,
        error = error, busy = busy, onDismiss = { choosing = false; error = null },
        hint = { Text(stringResource(R.string.integration_workspace_share_confirm), style = MaterialTheme.typography.bodySmall) },
    ) { owner ->
        busy = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val workspace = app.graph.storage.workspaceFor(owner)
                    workspace.files.exclusive {
                        check(app.graph.storage.workspaceFor(owner) === workspace)
                        access.enable(owner, workspace)
                    }
                }
                choosing = false
                rootUnavailable = false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = R.string.integration_workspace_share_failed }
            finally { busy = false }
        }
    }
}

@Composable
internal fun WorkspaceImport(files: List<Uri>, onDone: () -> Unit) {
    val app = LocalContext.current.applicationContext as DalappApplication
    val scope = rememberCoroutineScope()
    val roster = workspaceRoster(app)
    var choosing by remember(files) { mutableStateOf(false) }
    var busy by remember(files) { mutableStateOf(false) }
    var result by remember(files) { mutableStateOf<ImportResult?>(null) }
    val validCount = files.size in 1..MAX_WORKSPACE_IMPORT_FILES
    TextButton(onClick = { choosing = true }, enabled = validCount && !busy) {
        Text(stringResource(R.string.integration_workspace_import))
    }
    if (!validCount) Text(stringResource(R.string.integration_workspace_import_count, MAX_WORKSPACE_IMPORT_FILES))
    val completed = result
    if (completed != null) {
        AlertDialog(
            onDismissRequest = onDone,
            title = { Text(stringResource(R.string.integration_workspace_import_result)) },
            text = { Text(stringResource(R.string.integration_workspace_import_summary, completed.saved, completed.failed)) },
            confirmButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.integration_workspace_done)) } },
        )
    } else if (choosing) WorkspaceTargetDialog(
        roster, R.string.integration_workspace_import, R.string.integration_workspace_import_confirm,
        busy = busy, onDismiss = { choosing = false },
        hint = {
            Text(stringResource(R.string.integration_workspace_import_hint, files.size,
                (MessageAttachment.MAX_BYTES / MEBIBYTE).toInt(), (MAX_BATCH_BYTES / MEBIBYTE).toInt()))
        },
    ) { owner ->
        busy = true
        scope.launch {
            try { result = withContext(Dispatchers.IO) { importSharedFiles(app, app.graph.storage, owner, files) } }
            finally { busy = false; choosing = false }
        }
    }
}

@Composable
private fun workspaceRoster(app: DalappApplication): List<ConversationSummary>? {
    val ready by app.graph.localChat.restored.collectAsStateWithLifecycle()
    val repo = app.graph.storage
    val roster by remember(repo) { repo.observeConversations().catch { emit(emptyList()) } }
        .collectAsStateWithLifecycle(initialValue = null)
    return when (ready) {
        true -> roster
        false -> emptyList()
        null -> null
    }
}

@Composable
private fun WorkspaceTargetDialog(
    roster: List<ConversationSummary>?, title: Int, confirm: Int, busy: Boolean, onDismiss: () -> Unit,
    error: Int? = null, hint: @Composable () -> Unit, onSelect: (String) -> Unit,
) {
    var selected by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                hint()
                when {
                    busy -> Text(stringResource(R.string.integration_workspace_working))
                    roster == null -> Text(stringResource(R.string.integration_workspace_loading))
                    roster.isEmpty() -> Text(stringResource(R.string.integration_workspace_none))
                    else -> Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()).selectableGroup()) {
                        for (owner in roster) Row(
                            Modifier.fillMaxWidth().selectable(selected == owner.id, role = Role.RadioButton) { selected = owner.id }
                                .padding(vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected == owner.id, onClick = null)
                            Text(owner.title)
                        }
                    }
                }
                error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(android.R.string.cancel)) }
        },
        confirmButton = {
            Button(onClick = { if (!busy) selected?.let(onSelect) }, enabled = !busy && roster?.any { it.id == selected } == true) {
                Text(stringResource(confirm))
            }
        },
    )
}

private data class ImportResult(val saved: Int, val failed: Int)

private suspend fun importSharedFiles(app: Context, repo: DalappRepository, owner: String, files: List<Uri>): ImportResult {
    val resolver = app.contentResolver
    val workspace = try { repo.workspaceFor(owner) }
    catch (_: IllegalStateException) { return ImportResult(0, files.size) }
    var availableBytes = MAX_BATCH_BYTES
    var saved = 0
    for (uri in files) {
        if (availableBytes == 0L) break
        try {
            val authority = uri.authority ?: continue
            if (uri.scheme != ContentResolver.SCHEME_CONTENT || '@' in authority ||
                app.packageManager.resolveContentProvider(authority, 0)?.packageName == app.packageName) continue
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: app.getString(R.string.integration_workspace_unnamed_file)
            val imported = workspace.importWorkspaceFile("", name, availableBytes) { resolver.openInputStream(uri) }
            availableBytes -= imported.size
            saved++
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Report this file in the partial-failure count; other files can still be imported. */ }
    }
    return ImportResult(saved, files.size - saved)
}
