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

private class Parcel(val name: String, val data: JsonObject)

internal fun Vps.transfer() {
    open(R.string.peer_files, { JsonNull }) {
        Text(stringResource(R.string.peer_files_tip))
        Menu(R.string.peer_out) { selectDevice(false, null) }
        Menu(R.string.peer_in) { selectDevice(true, null) }
    }
}

internal fun Vps.delivery(remote: Boolean, target: JsonObject, run: Long, audience: JsonElement) {
    open(R.string.peer_output, {
        readAt(remote, "released") {
            put("target", target); put("run", run); put("audience", audience)
        }
    }) { result ->
        val reply = result.jsonObject
        val parts = reply.rows("parts")
        if (parts.none { "file" in it }) Text(stringResource(R.string.peer_no_files))
        parts.forEachIndexed { index, item ->
            val file = item["file"] as? JsonObject ?: return@forEachIndexed
            val name = file.string("path").substringAfterLast('/')
            SectionCard(name, file.string("path")) {
                Action(if (remote) R.string.peer_in else R.string.peer_out) {
                    selectDevice(!remote, Parcel(name, buildJsonObject {
                        put("target", target); put("reply", reply); put("position", index)
                    }))
                }
            }
        }
    }
}

private fun Vps.selectDevice(remote: Boolean, parcel: Parcel?) {
    open(if (parcel == null) R.string.peer_source else R.string.peer_destination, { people(remote) }) { result ->
        Text(stringResource(if (remote) R.string.peer_server else R.string.peer_phone))
        if (result.jsonArray.isEmpty()) Text(stringResource(R.string.vps_empty))
        result.jsonArray.map { it.jsonObject }.forEach { row ->
            OutlinedButton(onClick = { selectSpace(remote, row, parcel) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                Text(row.summary())
            }
        }
    }
}

private fun Vps.selectSpace(remote: Boolean, row: JsonObject, parcel: Parcel?) {
    val target = row.obj("target")
    open(R.string.vps_spaces, { readAt(remote, "project_permissions") { put("target", target) } }) { result ->
        Text(row.summary())
        val spaces = result.jsonArray.map { it.jsonObject }.filter { parcel == null || it.string("access") == "write" }
        if (spaces.isEmpty()) Text(stringResource(R.string.peer_no_space))
        spaces.forEach { permission ->
            val item = permission.obj("item")
            OutlinedButton(enabled = ready, modifier = Modifier.fillMaxWidth(), onClick = {
                val space = buildJsonObject {
                    put("target", target); put("project", item.string("id"))
                    put("revision", item.number("revision")); put("epoch", permission.number("epoch"))
                }
                pick(remote, space, row.string("name") + " · " + item.string("name"), parcel)
            }) { Text(item.string("name")) }
        }
    }
}

private fun Vps.pick(remote: Boolean, space: JsonObject, label: String, parcel: Parcel?,
    path: String = "", offset: Int = 0) {
    open(if (parcel == null) R.string.peer_source else R.string.peer_destination, {
        readAt(remote, "workspace") {
            put("space", space)
            putJsonObject("operation") {
                put("op", "list"); put("path", path); put("query", ""); put("offset", offset)
            }
        }
    }) { result ->
        val listing = result.jsonObject
        val entries = listing.rows("entries")
        SectionCard(label, path.ifEmpty { "/" }) {
            Text(stringResource(if (remote) R.string.peer_server else R.string.peer_phone))
            if (parcel != null) {
                var name by remember { mutableStateOf(parcel.name) }
                var delivered by remember { mutableStateOf<String?>(null) }
                if (delivered == null) {
                    PlainField(stringResource(R.string.vps_filename), name) { name = it }
                    Action(R.string.peer_copy, name.isNotBlank()) {
                        val file = name.trim()
                        confirm(R.string.peer_copy, R.string.peer_copy_tip, listOf(label, path, file).joinToString(" / ")) {
                            launch {
                                val receipt = peer("transfer") {
                                    put("source", parcel.data); put("remote", !remote)
                                    put("space", space); put("directory", listing.obj("directory")); put("name", file)
                                }
                                delivered = receipt.jsonObject.string("path")
                            }
                        }
                    }
                }
                delivered?.let { Text(stringResource(R.string.peer_delivered, it)) }
            }
            if (entries.isEmpty()) Text(stringResource(R.string.vps_empty))
        }
        entries.forEach { entry ->
            val key = entry.obj("key")
            val full = key.string("path")
            val name = full.substringAfterLast('/')
            if (entry.on("directory")) {
                OutlinedButton(onClick = { pick(remote, space, label, parcel, full) }, enabled = ready) {
                    Text(name + "/")
                }
            } else if (parcel == null) {
                OutlinedButton(onClick = {
                    selectDevice(!remote, Parcel(name, buildJsonObject { put("space", space); put("entry", key) }))
                }, enabled = ready) { Text(name) }
            } else Text(name)
        }
        val next = offset + entries.size
        if (next < listing.number("total")) Action(R.string.vps_next) { pick(remote, space, label, parcel, path, next) }
    }
}
