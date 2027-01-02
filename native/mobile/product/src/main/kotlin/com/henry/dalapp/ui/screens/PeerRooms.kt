package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

internal fun Vps.rooms() {
    open(R.string.peer_rooms, { peer(WirePeerOperation.Rooms) }) { result ->
        Menu(R.string.peer_link_rooms) { linkRooms() }
        val pairs = result.jsonArray.map(WireRoomLink::read)
        if (pairs.isEmpty()) Text(stringResource(R.string.peer_room_tip))
        pairs.forEach { pair ->
            SectionCard(pair.local, pair.remote) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.vps_open) { room(pair.id) }
                    Action(R.string.peer_unlink) {
                        confirm(R.string.peer_unlink, R.string.peer_unlink_tip, pair.local) {
                            change { peer(WirePeerOperation.UnpairRoom(pair.id)) }
                        }
                    }
                }
            }
        }
    }
}

private suspend fun Vps.groups(remote: Boolean): List<WireGroup> {
    val groups = mutableListOf<WireGroup>()
    do {
        val page = readAt(remote, Command.Groups(groups.lastOrNull()?.id, 40)).jsonArray.map(WireGroup::read)
        groups.addAll(page)
    } while (page.size == 40)
    return groups
}

private class RoomChoices(val phone: List<WireGroup>, val server: List<WireGroup>)

private fun WireGroup.stamp() = WireRoomStamp(home, id, revision)

private fun Vps.linkRooms() {
    open(R.string.peer_link_rooms, {
        RoomChoices(groups(false), groups(true))
    }) { result ->
        var phone by remember { mutableStateOf<WireGroup?>(null) }
        var server by remember { mutableStateOf<WireGroup?>(null) }
        Text(stringResource(R.string.peer_room_tip))
        listOf(false, true).forEach { remote ->
            val selected = if (remote) server else phone
            SectionCard(stringResource(if (remote) remoteLabel else R.string.peer_phone)) {
                (if (remote) result.server else result.phone).forEach { group ->
                    val label = group.title + " · " + group.members.size
                    PeerChoice(label, selected == group, ready) { if (remote) server = group else phone = group }
                }
                Action(R.string.peer_create) { createRoom(remote) }
            }
        }
        val a = phone
        val b = server
        if (a != null && b != null) Action(R.string.peer_link_rooms) {
            confirm(R.string.peer_link_rooms, R.string.peer_room_share, a.title + " ↔ " + b.title) {
                change(up = true) { peer(WirePeerOperation.PairRoom(a.stamp(), b.stamp())) }
            }
        }
    }
}

private fun Vps.createRoom(remote: Boolean) {
    open(R.string.peer_create, { people(remote) }) { entries ->
        var title by remember { mutableStateOf("") }
        val selected = remember { mutableStateListOf<WireTarget>() }
        Text(stringResource(if (remote) remoteLabel else R.string.peer_phone))
        PlainField(stringResource(R.string.vps_name), title) { title = it }
        entries.forEach { row ->
            val target = row.target
            Row {
                Checkbox(target in selected, { if (it) selected.add(target) else selected.remove(target) })
                Text(row.summary())
            }
        }
        Action(R.string.peer_create, selected.isNotEmpty() && title.isNotBlank()) {
            change(up = true) {
                peer(WirePeerOperation.CreateRoom(remote, selected.toList(), title.trim()))
            }
        }
    }
}

private class RoomSide(val group: WireRoomEnd, val remote: Boolean, val receipt: WirePeerDispatch, val names: List<WireContactRow>)
private class RoomScreen(val posts: List<WireRoomPost>, val older: Long?, val ends: List<RoomSide>)

private fun Vps.room(pair: String, before: Long? = null) {
    open(R.string.peer_rooms, {
        val room = WireRoomView.read(peer(WirePeerOperation.Room(pair, before)))
        val ends = listOf(false, true).map { remote ->
            val group = if (remote) room.server else room.phone
            val names = people(remote).filter { it.target.assistant in group.members }
            RoomSide(group, remote, receipt(remote, WirePeerAddress.SendGroup(group.room)), names)
        }
        RoomScreen(room.posts, room.older, ends)
    }) { result ->
        val posts = result.posts
        if (before == null) Reconnect()
        result.older?.let { older -> Action(R.string.peer_older) { room(pair, older) } }
        posts.forEach { post ->
            SectionCard(post.author_name ?: stringResource(R.string.peer_shared)) {
                Text(post.body)
            }
        }
        if (before == null) {
            var body by remember { mutableStateOf("") }
            MultilineField(stringResource(R.string.peer_message), body) { body = it }
            result.ends.forEach { end ->
                val remote = end.remote
                val group = end.group
                val key = WirePeerAddress.SendGroup(group.room)
                SectionCard(group.title, stringResource(if (remote) remoteLabel else R.string.peer_phone)) {
                    Checked(end.receipt, remote, key) {
                        val invited = remember(group) { mutableStateListOf<WireTarget>() }
                        end.names.forEach { row ->
                            val target = row.target
                            Row {
                                Checkbox(target in invited, { if (it) invited.add(target) else invited.remove(target) })
                                Text("@" + row.name)
                            }
                        }
                        Action(R.string.peer_send, body.isNotBlank()) {
                            val request = WirePeerDraft.SendGroup(
                                key.room, group.revision, body, invited.toList()
                            )
                            change { sendAt(remote, request); body = ""; invited.clear() }
                        }
                    }
                }
            }
        }
    }
}
