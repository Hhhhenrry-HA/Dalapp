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

internal fun Vps.rooms() {
    open(R.string.peer_rooms, { peer("rooms") }) { result ->
        Menu(R.string.peer_link_rooms) { linkRooms() }
        if (result.jsonArray.isEmpty()) Text(stringResource(R.string.peer_room_tip))
        result.jsonArray.map { it.jsonObject }.forEach { pair ->
            SectionCard(pair.string("local"), pair.string("remote")) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.vps_open) { room(pair) }
                    Action(R.string.peer_unlink) {
                        confirm(R.string.peer_unlink, R.string.peer_unlink_tip, pair.string("local")) {
                            change { peer("unpair_room") { put("id", pair.string("id")) } }
                        }
                    }
                }
            }
        }
    }
}

private suspend fun Vps.groups(remote: Boolean): JsonArray {
    val groups = mutableListOf<JsonElement>()
    do {
        val last = groups.lastOrNull()?.jsonObject?.number("id")
        val page = readAt(remote, "groups") { put("after", last); put("limit", 40) }.jsonArray
        groups.addAll(page)
    } while (page.size == 40)
    return JsonArray(groups)
}

private fun Vps.linkRooms() {
    open(R.string.peer_link_rooms, {
        val local = groups(false)
        val other = groups(true)
        buildJsonObject { put("phone", local); put("server", other) }
    }) { result ->
        var phone by remember { mutableStateOf<JsonObject?>(null) }
        var server by remember { mutableStateOf<JsonObject?>(null) }
        Text(stringResource(R.string.peer_room_tip))
        listOf(false, true).forEach { remote ->
            val selected = if (remote) server else phone
            SectionCard(stringResource(if (remote) R.string.peer_server else R.string.peer_phone)) {
                result.jsonObject.rows(if (remote) "server" else "phone").forEach { group ->
                    val label = group.string("title") + " · " + group.getValue("members").jsonArray.size
                    PeerChoice(label, selected == group, ready) { if (remote) server = group else phone = group }
                }
                Action(R.string.peer_create) { createRoom(remote) }
            }
        }
        val a = phone
        val b = server
        if (a != null && b != null) Action(R.string.peer_link_rooms) {
            confirm(R.string.peer_link_rooms, R.string.peer_room_share, a.string("title") + " ↔ " + b.string("title")) {
                change(up = true) { peer("pair_room") { put("phone", a); put("server", b) } }
            }
        }
    }
}

private fun Vps.createRoom(remote: Boolean) {
    open(R.string.peer_create, { people(remote) }) { entries ->
        var title by remember { mutableStateOf("") }
        val selected = remember { mutableStateListOf<JsonObject>() }
        Text(stringResource(if (remote) R.string.peer_server else R.string.peer_phone))
        PlainField(stringResource(R.string.vps_name), title) { title = it }
        entries.jsonArray.map { it.jsonObject }.forEach { row ->
            val target = row.obj("target")
            Row {
                Checkbox(target in selected, { if (it) selected.add(target) else selected.remove(target) })
                Text(row.summary())
            }
        }
        Action(R.string.peer_create, selected.isNotEmpty() && title.isNotBlank()) {
            change(up = true) {
                peer("create_room") {
                    put("remote", remote); put("members", JsonArray(selected.toList())); put("title", title.trim())
                }
            }
        }
    }
}

private fun Vps.room(pair: JsonObject, before: Long? = null) {
    open(R.string.peer_rooms, {
        val room = peer("room") { put("id", pair.string("id")); put("before", before) }.jsonObject
        val endpoints = listOf(false, true).map { remote ->
            val group = room.obj(if (remote) "server" else "phone")
            val key = submission("send_group", id = group.number("id"))
            val seen = receipt(remote, key)
            val names = people(remote).map { it.jsonObject }.filter { row ->
                row.obj("target").getValue("assistant") in group.getValue("members").jsonArray
            }
            buildJsonObject {
                put("group", group); put("remote", remote); put("key", key)
                put("receipt", seen); put("names", JsonArray(names))
            }
        }
        buildJsonObject { put("posts", room.getValue("posts")); put("ends", JsonArray(endpoints)) }
    }) { result ->
        val posts = result.jsonObject.rows("posts")
        if (before == null) Reconnect()
        if (posts.size == 16) Action(R.string.peer_older) { room(pair, posts.first().number("id")) }
        posts.filterNot { it.on("profile") }.forEach { post ->
            SectionCard(post.text("author_name").ifEmpty { stringResource(R.string.peer_shared) }) {
                Text(post.string("body"))
            }
        }
        if (before == null) {
            var body by remember { mutableStateOf("") }
            MultilineField(stringResource(R.string.peer_message), body) { body = it }
            result.jsonObject.rows("ends").forEach { end ->
                val remote = end.on("remote")
                val group = end.obj("group")
                val key = end.obj("key")
                SectionCard(group.string("title"), stringResource(if (remote) R.string.peer_server else R.string.peer_phone)) {
                    Checked(end.getValue("receipt"), remote, key) {
                        val invited = remember(group) { mutableStateListOf<JsonObject>() }
                        end.rows("names").forEach { row ->
                            val target = row.obj("target")
                            Row {
                                Checkbox(target in invited, { if (it) invited.add(target) else invited.remove(target) })
                                Text("@" + row.string("name"))
                            }
                        }
                        Action(R.string.peer_send, body.isNotBlank()) {
                            val request = buildJsonObject {
                                put("action", "send_group"); put("room", group.number("id"))
                                put("revision", group.number("revision"))
                                putJsonObject("input") {
                                    put("body", body); put("mentions", JsonArray(invited.toList())); putJsonArray("files") {}
                                }
                            }
                            change { sendAt(remote, request); body = ""; invited.clear() }
                        }
                    }
                }
            }
        }
    }
}
