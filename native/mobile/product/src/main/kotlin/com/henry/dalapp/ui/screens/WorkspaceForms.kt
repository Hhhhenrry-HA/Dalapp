package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireWorkspaceNaming
import com.henry.dalapp.contract.resident.WireWorkspaceNamePreview
import com.henry.dalapp.contract.resident.WireEntryKey
import com.henry.dalapp.contract.resident.WireFolderEntry
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun WorkspaceError(issue: Int, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        text = { Text(stringResource(issue)) },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.ws_close)) } },
    )
}

internal enum class FileAction(val title: Int, val label: Int, val failure: Int) {
    File(R.string.ws_title_create, R.string.ws_name, R.string.ws_create_failed),
    Folder(R.string.ws_new_folder, R.string.ws_folder_name, R.string.workspace_create_directory_failed),
    Rename(R.string.ws_rename, R.string.ws_new_name, R.string.workspace_move_failed),
    Move(R.string.workspace_move, R.string.workspace_move_path, R.string.workspace_move_failed)
}

internal data class FileForm(val action: FileAction, val entry: WireFolderEntry? = null)

internal class CheckedName(val result: WireWorkspaceNamePreview?, val retry: (() -> Unit)?) {
    val value get() = result?.value
    val invalid get() = result?.invalid == true

    @Composable
    fun Feedback(moving: Boolean = false) {
        if (retry != null) {
            Text(stringResource(R.string.ws_name_check_failed), color = MaterialTheme.colorScheme.error)
            TextButton(retry) { Text(stringResource(R.string.workspace_retry)) }
        } else if (invalid) {
            Text(stringResource(if (moving) R.string.ws_path_invalid else R.string.ws_name_invalid),
                color = MaterialTheme.colorScheme.error)
        }
    }
}

// Do not leave a previous valid name enabled while the new text is being checked.
@Composable
internal fun WorkspaceNames.checkedName(naming: WireWorkspaceNaming, raw: String): CheckedName {
    var result by remember(this, naming, raw) { mutableStateOf<WireWorkspaceNamePreview?>(null) }
    var failed by remember(this, naming, raw) { mutableStateOf(false) }
    LaunchedEffect(this, naming, raw, failed) {
        if (failed) return@LaunchedEffect
        kotlinx.coroutines.delay(100)
        try {
            result = preview(naming, raw)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    return CheckedName(result, if (failed) ({ failed = false }) else null)
}

@Composable
internal fun WorkspaceForm(
    form: FileForm,
    directory: WireEntryKey,
    binding: WorkspaceBinding,
    close: () -> Unit,
    saved: () -> Unit,
) {
    val action = form.action
    val original = when (action) {
        FileAction.File -> "note.md"
        FileAction.Folder -> ""
        FileAction.Move -> checkNotNull(form.entry).path
        FileAction.Rename -> checkNotNull(form.entry).name
    }
    val initial = stringResource(R.string.ws_note)
    var name by remember { mutableStateOf(original) }
    var body by remember { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val naming = when (action) {
        FileAction.File, FileAction.Folder -> WireWorkspaceNaming.Child(directory.path)
        FileAction.Rename -> WireWorkspaceNaming.Rename(checkNotNull(form.entry).path)
        FileAction.Move -> WireWorkspaceNaming.Move(checkNotNull(form.entry).path)
    }
    val checked = binding.names.checkedName(naming, name)
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(stringResource(action.title)) },
        text = {
            DalappDialogBody {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; failed = false },
                    enabled = !busy,
                    label = { Text(stringResource(action.label)) },
                    supportingText = {
                        if (form.entry == null) Text(stringResource(
                            R.string.ws_create_at, directory.path.ifEmpty { stringResource(R.string.ws_root) }
                        ))
                    },
                    isError = failed || checked.invalid,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                checked.Feedback(moving = action == FileAction.Move)
                if (action == FileAction.File) OutlinedTextField(
                    value = body,
                    onValueChange = { body = it; failed = false },
                    label = { Text(stringResource(R.string.ws_body)) },
                    minLines = 3,
                    maxLines = 6,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (failed) Text(stringResource(action.failure), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(
                enabled = checked.value != null && !busy,
                onClick = {
                    val destination = checkNotNull(checked.value)
                    busy = true
                    scope.launch {
                        try {
                            when (action) {
                                FileAction.File -> binding.create(directory, destination, body)
                                FileAction.Folder -> binding.folder(directory, destination)
                                FileAction.Rename, FileAction.Move ->
                                    binding.relocate(checkNotNull(form.entry), destination, action == FileAction.Rename)
                            }
                            saved()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            failed = true
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(stringResource(if (form.entry == null) R.string.ws_create else R.string.ws_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = close, enabled = !busy) { Text(stringResource(R.string.ws_cancel)) }
        },
    )
}

@Composable
internal fun WorkspaceDelete(target: WireFolderEntry, close: () -> Unit, pending: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.ws_delete_confirm)) },
        text = { Text(stringResource(if (target.directory) R.string.ws_delete_folder else R.string.ws_delete_file, target.path)) },
        confirmButton = { Button(pending) { Text(stringResource(R.string.ws_delete)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.ws_cancel)) } },
    )
}
