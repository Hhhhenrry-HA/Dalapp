package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireEntryKey
import com.henry.dalapp.contract.resident.WireFilePreview
import com.henry.dalapp.contract.resident.WireFolderListing
import com.henry.dalapp.contract.resident.WireImportTarget
import com.henry.dalapp.contract.resident.WireTarget
import com.henry.dalapp.contract.resident.WireWorkspace
import com.henry.dalapp.contract.resident.WireWorkspaceAction
import com.henry.dalapp.contract.resident.WireWorkspaceNaming
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

internal fun Vps.spaces(target: WireTarget) {
    open(R.string.vps_spaces, { projectPermissions(target, intent(Command.ProjectPermissions(target))) }) { result ->
        SectionCard(stringResource(R.string.vps_add_space)) {
            var title by remember { mutableStateOf("") }
            PlainField(stringResource(R.string.vps_name), title) { title = it }
            Action(R.string.vps_create, title.isNotBlank()) {
                val name = title.trim()
                change {
                    intent(Command.Project(target, name))
                    title = ""
                }
            }
        }
        result.forEach { permission ->
            val writable = permission.writable
            val space = permission.space
            SectionCard(permission.name, stringResource(if (writable) R.string.vps_writable else R.string.vps_readonly)) {
                Action(R.string.devices_files) { folder(space, permission.name, writable) }
            }
        }
    }
}

private fun Vps.rename(space: WireWorkspace, entry: WireEntryKey, old: String) {
    open(R.string.vps_rename, { JsonNull }) {
        var name by remember { mutableStateOf(old) }
        SectionCard(entry.path) {
            PlainField(stringResource(R.string.vps_filename), name) { name = it }
            val previewName = workspaceNames.checkedName(WireWorkspaceNaming.Rename(entry.path), name)
            previewName.Feedback()
            val next = previewName.value
            Action(R.string.ext_save, next != null) {
                change(up = true) {
                    workspace(space, WireWorkspaceAction.Relocate(entry, checkNotNull(next), rename = true))
                }
            }
        }
    }
}

private fun Vps.editor(space: WireWorkspace, name: String, directory: WireEntryKey?, entry: WireEntryKey?, write: Boolean) {
    open(R.string.devices_files, {
        if (entry == null) JsonNull else workspace(space, WireWorkspaceAction.Preview(entry))
    }) { result ->
        val original = if (result == JsonNull) "" else WireFilePreview.read(result).text
        var body by remember(result) { mutableStateOf(original) }
        SectionCard(name) {
            if (write) {
                MultilineField(stringResource(R.string.vps_document), body, maxLines = 20) { body = it }
                Action(R.string.ext_save, body != original || entry == null) {
                    val saved = body
                    change(up = true) {
                        val operation = if (entry == null) {
                            WireWorkspaceAction.New(checkNotNull(directory), name, false)
                        } else WireWorkspaceAction.Edit(entry)
                        val choice = WireImportTarget.read(workspace(space, operation))
                        intent(Command.UploadText(choice, saved))
                    }
                }
            } else androidx.compose.foundation.text.selection.SelectionContainer { Text(body) }
        }
    }
}


private suspend fun Vps.workspace(space: WireWorkspace, operation: WireWorkspaceAction) =
    intent(Command.Workspace(space, operation))

private fun Vps.folder(space: WireWorkspace, title: String, write: Boolean, path: String = "", offset: Int = 0) {
    open(R.string.devices_files, {
        workspace(space, WireWorkspaceAction.List(path, "", offset))
    }) { result ->
        val listing = WireFolderListing.read(result)
        val entries = listing.entries
        SectionCard(title, path.ifEmpty { null }) {
            if (write) {
                val directory = listing.directory
                var name by remember(result) { mutableStateOf("") }
                PlainField(stringResource(R.string.vps_filename), name) { name = it }
                val previewName = workspaceNames.checkedName(WireWorkspaceNaming.Child(directory.path), name)
                previewName.Feedback()
                val newName = previewName.value
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.vps_add_file, newName != null) {
                        editor(space, checkNotNull(newName), directory, null, true)
                    }
                    Action(R.string.vps_add_folder, newName != null) {
                        change {
                            workspace(space, WireWorkspaceAction.Folder(directory, checkNotNull(newName)))
                            name = ""
                        }
                    }
                }
            }
            if (entries.isEmpty()) Text(stringResource(R.string.vps_empty))
        }
        entries.forEach { row ->
            val entry = row.key
            val isDirectory = row.directory
            val full = row.path
            val filename = row.name
            SectionCard(filename, if (isDirectory) stringResource(R.string.vps_children, row.child_count)
                else android.text.format.Formatter.formatShortFileSize(
                    androidx.compose.ui.platform.LocalContext.current, row.size)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.vps_open) {
                        if (isDirectory) folder(space, title, write, full)
                        else editor(space, full, null, entry, write)
                    }
                    if (write) {
                        Action(R.string.vps_rename) { rename(space, entry, filename) }
                        if (!row.empty_first) Action(R.string.vps_delete) {
                            confirm(R.string.vps_delete, R.string.vps_delete_file, full) {
                                change { workspace(space, WireWorkspaceAction.Remove(entry)) }
                            }
                        }
                    }
                }
            }
        }
        val next = listing.next
        if (next != null) Action(R.string.vps_next) {
            folder(space, title, write, path, next)
        }
    }
}
