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
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

private data class Document(val path: String, val original: String, val nonce: Long?)
private enum class Naming { Folder, Copy }

@Composable
internal fun RemoteFiles(devices: DeviceList, account: JsonObject, close: () -> Unit) {
    val context = LocalContext.current
    var folder by remember { mutableStateOf("") }
    var listing by remember { mutableStateOf<JsonObject?>(null) }
    var entries by remember { mutableStateOf(emptyList<JsonObject>()) }
    var opened by remember { mutableStateOf<Document?>(null) }
    var text by remember { mutableStateOf("") }
    var naming by remember { mutableStateOf<Naming?>(null) }
    var discard by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val file = opened
    val changed = file != null && file.original != text
    fun request(method: String, path: String, fields: JsonObjectBuilder.() -> Unit = {}, done: (JsonObject) -> Unit) {
        devices.request("files", {
            put("account", account.string("id"))
            put("pin", account.string("pin"))
            put("method", method)
            put("path", path)
            fields()
        }, done)
    }
    fun load(path: String, after: JsonElement? = null) {
        request("list", path, { if (after != null) put("after", after) }) { page ->
            val rows = page.getValue("entries").jsonArray.map { it.jsonObject }
            entries = if (after == null) rows else entries + rows
            folder = path
            listing = page
        }
    }
    fun save(name: String?) {
        request(if (name == null) "save" else "create", if (name == null) checkNotNull(file).path else folder, {
            if (name == null) put("nonce", checkNotNull(file?.nonce)) else put("name", name)
            put("text", text)
        }) { result ->
            opened = Document(result.string("path"), text, result.number("nonce"))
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
        val parent = listing?.get("up")
        when {
            devices.busy -> return
            changed -> discard = true
            file != null -> finishEditing()
            parent != null -> load(parent.jsonPrimitive.content)
            else -> close()
        }
    }
    LaunchedEffect(reload) { load(folder) }
    BackHandler { back() }
    SubPageScaffold(stringResource(R.string.devices_files), ::back) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding().padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(account.string("id"), style = MaterialTheme.typography.titleSmall)
            val root = account.string("root").ifBlank { stringResource(R.string.remote_files_home) }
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
                        items(entries, key = { it.string("name") }) { entry ->
                            val directory = entry.flag("directory")
                            TextButton({
                                val path = entry.string("path")
                                if (directory) load(path) else request("read", path) { result ->
                                    text = result.string("text")
                                    opened = Document(result.string("path"), text, result.number("nonce"))
                                }
                            }, Modifier.fillMaxWidth(), enabled = !devices.busy) {
                                Icon(if (directory) Icons.Rounded.Folder else Icons.Rounded.Description,
                                    if (directory) stringResource(R.string.remote_files_directory) else null)
                                Spacer(Modifier.width(10.dp))
                                Text(entry.string("name"), Modifier.weight(1f))
                            }
                        }
                        listing?.get("after")?.let { after ->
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
                if (addFolder) request("mkdir", folder, { put("name", name) }) {
                    naming = null
                    reload++
                } else save(name)
            }, enabled = !devices.busy && name.isNotBlank()) { Text(stringResource(R.string.devices_save)) } },
            dismissButton = { TextButton(::dismiss, enabled = !devices.busy) { Text(stringResource(R.string.devices_cancel)) } })
    }
}
