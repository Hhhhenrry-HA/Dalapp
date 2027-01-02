package com.henry.dalapp.ui.screens

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireAccountRow
import com.henry.dalapp.contract.resident.WireDeviceCommand
import com.henry.dalapp.contract.resident.WireRemoteFileAction
import com.henry.dalapp.contract.resident.WireRemoteFileEntry
import com.henry.dalapp.contract.resident.WireRemoteFileReply
import com.henry.dalapp.ui.components.*

private data class Document(val path: String, val original: String, val nonce: ULong?)
private enum class Naming { Folder, Copy }

@Composable
internal fun RemoteFiles(devices: DeviceList, account: WireAccountRow, close: () -> Unit) {
    val context = LocalContext.current
    var folder by remember { mutableStateOf("") }
    var listing by remember { mutableStateOf<WireRemoteFileReply.Listing?>(null) }
    var entries by remember { mutableStateOf(emptyList<WireRemoteFileEntry>()) }
    var opened by remember { mutableStateOf<Document?>(null) }
    var text by remember { mutableStateOf("") }
    var naming by remember { mutableStateOf<Naming?>(null) }
    var discard by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val file = opened
    val changed = file != null && file.original != text
    fun request(input: WireRemoteFileAction, done: (WireRemoteFileReply) -> Unit) {
        devices.remoteFile(WireDeviceCommand.Files(account.id, account.pin, input), done)
    }
    fun load(path: String, after: String? = null) {
        request(WireRemoteFileAction.List(path, after)) { result ->
            val page = result as WireRemoteFileReply.Listing
            entries = if (after == null) page.entries else entries + page.entries
            folder = path
            listing = page
        }
    }
    fun showDocument(document: WireRemoteFileReply.Document) {
        text = document.text
        opened = Document(document.path, document.text, document.nonce)
    }
    fun save(name: String?) {
        val input = if (name == null) {
            val document = checkNotNull(file)
            WireRemoteFileAction.Save(document.path, checkNotNull(document.nonce), text)
        } else WireRemoteFileAction.Create(folder, name, text)
        request(input) { result ->
            showDocument(result as WireRemoteFileReply.Document)
            naming = null
            Toast.makeText(context, R.string.remote_files_saved, Toast.LENGTH_SHORT).show()
        }
    }
    fun finishEditing() {
        opened = null
        text = ""
        discard = false
        devices.issue = 0
        reload++
    }
    fun back() {
        val parent = listing?.up
        when {
            devices.busy -> return
            changed -> discard = true
            file != null -> finishEditing()
            parent != null -> load(parent)
            else -> close()
        }
    }
    LaunchedEffect(reload) { load(folder) }
    BackHandler { back() }
    SubPageScaffold(stringResource(R.string.devices_files), ::back) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding().padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(account.id, style = MaterialTheme.typography.titleSmall)
            val root = account.root.ifBlank { stringResource(R.string.remote_files_home) }
            val path = file?.path ?: folder
            Text(when {
                path.isNotEmpty() -> root.trimEnd('/') + "/" + path
                file == null -> root
                else -> stringResource(R.string.remote_files_new)
            })
            devices.Status()
            if (file != null) {
                Row {
                    TextButton({ naming = Naming.Copy }, enabled = !devices.busy) {
                        Text(stringResource(R.string.remote_files_copy))
                    }
                    Button({ if (file.nonce == null) naming = Naming.Copy else save(null) },
                        enabled = !devices.busy && (changed || file.nonce == null)) {
                        Text(stringResource(R.string.devices_save))
                    }
                }
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().weight(1f), readOnly = devices.busy)
            } else {
                Text(stringResource(R.string.remote_files_note), style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton({ load(folder) }, enabled = !devices.busy) {
                        Text(stringResource(R.string.remote_files_refresh))
                    }
                    TextButton({ naming = Naming.Folder }, enabled = !devices.busy && listing != null) {
                        Text(stringResource(R.string.remote_files_folder))
                    }
                    TextButton({ opened = Document("", "", null); devices.issue = 0 }, enabled = !devices.busy && listing != null) {
                        Text(stringResource(R.string.remote_files_new))
                    }
                }
                key(folder) {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                        if (listing != null && entries.isEmpty()) item { Text(stringResource(R.string.remote_files_empty)) }
                        items(entries, key = { it.name }) { entry ->
                            TextButton({
                                if (entry.directory) load(entry.path)
                                else request(WireRemoteFileAction.Read(entry.path)) { result ->
                                    showDocument(result as WireRemoteFileReply.Document)
                                }
                            }, Modifier.fillMaxWidth(), enabled = !devices.busy) {
                                Icon(if (entry.directory) Icons.Rounded.Folder else Icons.Rounded.Description,
                                    if (entry.directory) stringResource(R.string.remote_files_directory) else null)
                                Spacer(Modifier.width(10.dp))
                                Text(entry.name, Modifier.weight(1f))
                            }
                        }
                        listing?.after?.let { after ->
                            item { TextButton({ load(folder, after) }, enabled = !devices.busy) {
                                Text(stringResource(R.string.remote_files_more))
                            } }
                        }
                    }
                }
            }
        }
    }
    if (discard) AlertDialog(onDismissRequest = { discard = false },
        title = { Text(stringResource(R.string.remote_files_discard)) },
        confirmButton = { TextButton(::finishEditing) { Text(stringResource(R.string.ext_discard)) } },
        dismissButton = { TextButton({ discard = false }) { Text(stringResource(R.string.devices_continue_editing)) } })
    naming?.let { action ->
        val addFolder = action == Naming.Folder
        val title = if (addFolder) R.string.remote_files_folder
            else if (file?.nonce == null) R.string.remote_files_new else R.string.remote_files_copy
        var name by remember { mutableStateOf("") }
        fun dismiss() { if (!devices.busy) { naming = null; devices.issue = 0 } }
        AlertDialog(onDismissRequest = ::dismiss,
            title = { Text(stringResource(title)) },
            text = { Column {
                PlainField(stringResource(R.string.remote_files_filename), name) { if (!devices.busy) name = it }
                devices.Status()
            } },
            confirmButton = { TextButton({
                if (addFolder) request(WireRemoteFileAction.Mkdir(folder, name)) { result ->
                    check(result == WireRemoteFileReply.DirectoryCreated)
                    naming = null
                    reload++
                } else save(name)
            }, enabled = !devices.busy && name.isNotBlank()) { Text(stringResource(R.string.devices_save)) } },
            dismissButton = { TextButton(::dismiss, enabled = !devices.busy) { Text(stringResource(R.string.devices_cancel)) } })
    }
}
