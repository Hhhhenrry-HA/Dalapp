package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

internal fun Vps.spaces(target: JsonObject) {
    open(R.string.vps_spaces, { intent("project_permissions") { put("target", target) } }) { result ->
        SectionCard(stringResource(R.string.vps_add_space)) {
            var title by remember { mutableStateOf("") }
            PlainField(stringResource(R.string.vps_name), title) { title = it }
            Action(R.string.vps_create, title.isNotBlank()) {
                val name = title.trim()
                change {
                    intent("project") { put("target", target); put("name", name) }
                    title = ""
                }
            }
        }
        result.jsonArray.map { it.jsonObject }.forEach { permission ->
            val item = permission.obj("item")
            val writable = permission.string("access") == "write"
            val space = buildJsonObject {
                put("target", target); put("project", item.string("id"))
                put("revision", item.number("revision")); put("epoch", permission.number("epoch"))
            }
            SectionCard(item.string("name"), stringResource(if (writable) R.string.vps_writable else R.string.vps_readonly)) {
                Action(R.string.devices_files) { folder(space, item.string("name"), writable) }
            }
        }
    }
}

private fun Vps.rename(space: JsonObject, entry: JsonObject, old: String) {
    open(R.string.vps_rename, { JsonNull }) {
        var name by remember { mutableStateOf(old) }
        SectionCard(entry.string("path")) {
            PlainField(stringResource(R.string.vps_filename), name) { name = it }
            Action(R.string.ext_save, name.isNotBlank() && name.trim() != old) {
                val next = name.trim()
                change(up = true) {
                    workspace(space, "relocate") {
                        put("entry", entry); put("destination", next); put("rename", true)
                    }
                }
            }
        }
    }
}

private fun Vps.editor(space: JsonObject, name: String, directory: JsonObject?, entry: JsonObject?, write: Boolean) {
    open(R.string.devices_files, {
        if (entry == null) buildJsonObject {} else workspace(space, "preview") { put("entry", entry) }
    }) { result ->
        val original = result.jsonObject.text("text")
        var body by remember(result) { mutableStateOf(original) }
        SectionCard(name) {
            if (write) {
                MultilineField(stringResource(R.string.vps_document), body, maxLines = 20) { body = it }
                Action(R.string.ext_save, body != original || entry == null) {
                    val saved = body
                    change(up = true) {
                        val choice = if (entry == null) workspace(space, "new") {
                            put("directory", checkNotNull(directory)); put("name", name); put("import", false)
                        } else workspace(space, "edit") { put("entry", entry) }
                        intent("upload_text") { put("choice", choice); put("text", saved) }
                    }
                }
            } else androidx.compose.foundation.text.selection.SelectionContainer { Text(body) }
        }
    }
}

private suspend fun Vps.workspace(space: JsonObject, op: String, fields: JsonObjectBuilder.() -> Unit) =
    intent("workspace") {
        put("space", space)
        putJsonObject("operation") { put("op", op); fields() }
    }

private fun Vps.folder(space: JsonObject, title: String, write: Boolean, path: String = "", offset: Int = 0) {
    open(R.string.devices_files, {
        workspace(space, "list") { put("path", path); put("query", ""); put("offset", offset) }
    }) { result ->
        val listing = result.jsonObject
        val entries = listing.rows("entries")
        SectionCard(title, path.ifEmpty { null }) {
            if (write) {
                val directory = listing.obj("directory")
                var name by remember(result) { mutableStateOf("") }
                PlainField(stringResource(R.string.vps_filename), name) { name = it }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.vps_add_file, name.isNotBlank()) {
                        editor(space, name.trim(), directory, null, true)
                    }
                    Action(R.string.vps_add_folder, name.isNotBlank()) {
                        val newName = name.trim()
                        change {
                            workspace(space, "folder") { put("directory", directory); put("name", newName) }
                            name = ""
                        }
                    }
                }
            }
            if (entries.isEmpty()) Text(stringResource(R.string.vps_empty))
        }
        entries.forEach { row ->
            val entry = row.obj("key")
            val isDirectory = row.on("directory")
            val full = entry.string("path")
            val filename = full.substringAfterLast('/')
            SectionCard(filename, if (isDirectory) stringResource(R.string.vps_children, row.number("child_count"))
                else android.text.format.Formatter.formatShortFileSize(
                    androidx.compose.ui.platform.LocalContext.current, row.number("size"))) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.vps_open) {
                        if (isDirectory) folder(space, title, write, full)
                        else editor(space, full, null, entry, write)
                    }
                    if (write) {
                        Action(R.string.vps_rename) { rename(space, entry, filename) }
                        if (!isDirectory || row.number("child_count") == 0L) Action(R.string.vps_delete) {
                            confirm(R.string.vps_delete, R.string.vps_delete_file, full) {
                                change { workspace(space, "remove") { put("entry", entry) } }
                            }
                        }
                    }
                }
            }
        }
        val next = offset + entries.size
        if (next < listing.number("total")) Action(R.string.vps_next) {
            folder(space, title, write, path, next)
        }
    }
}
