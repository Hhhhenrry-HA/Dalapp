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

import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle

internal suspend fun Vps.peer(op: String, fields: JsonObjectBuilder.() -> Unit = {}) =
    call("collaborate", buildJsonObject { put("op", op); fields() })

internal suspend fun Vps.guest(method: String, token: String? = null, fields: JsonObjectBuilder.() -> Unit = {}) =
    peer("guest") { put("method", method); token?.let { put("id", it) }; fields() }

internal suspend fun Vps.readAt(remote: Boolean, action: String, fields: JsonObjectBuilder.() -> Unit = {}) =
    peer("read") {
        put("remote", remote)
        putJsonObject("input") { put("action", action); fields() }
    }

internal suspend fun Vps.people(remote: Boolean): JsonArray {
    val contacts = mutableListOf<JsonElement>()
    do {
        val after = contacts.lastOrNull()?.jsonObject?.obj("target")?.string("assistant")
        val page = readAt(remote, "contacts") { put("after", after); put("limit", 40) }.jsonArray
        contacts.addAll(page)
    } while (page.size == 40)
    return JsonArray(contacts)
}

@Composable
internal fun FamilyScreen(resident: AndroidResident, pair: () -> Unit, exit: () -> Unit) {
    val devices = rememberDevices(resident, load = false)
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<JsonObject?>(null) }
    val host = selected
    val ui = remember(host, devices) {
        val first = if (host == null) VpsPage(R.string.peer_title, { guest("list") }) { result ->
            val directory = result.jsonObject
            SectionCard(stringResource(R.string.peer_mine), stringResource(R.string.peer_pair_tip)) {
                directory.rows("hosts").forEach { item ->
                    OutlinedButton(onClick = { selected = item }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                        Text(item.string("id"))
                    }
                }
                directory.rows("computers").forEach { computer ->
                    val name = stringResource(R.string.pc_title, computer.string("id").takeLast(8))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { selected = computer }, enabled = ready, modifier = Modifier.weight(1f)) {
                            Text(name)
                        }
                        TextButton(enabled = ready, onClick = {
                            confirm(R.string.pc_forget, R.string.pc_forget_note, name) {
                                change { call("pc_forget", destination = computer) }
                            }
                        }) { Text(stringResource(R.string.pc_forget)) }
                    }
                }
                ScanCode(R.string.pc_scan, R.string.pc_rescan) { qr ->
                    val request = buildJsonObject { put("qr", qr) }
                    open(R.string.pc_scan, { call("pc_preview", request) }) { preview ->
                        val check = preview.jsonObject.string("check")
                        SectionCard(stringResource(R.string.peer_match, check), stringResource(R.string.pc_match)) {
                            Action(R.string.pc_pair) { launch { selected = call("pc_pair", request).jsonObject } }
                        }
                    }
                }
                Action(R.string.peer_pair, click = pair)
            }
            Invitations(directory.rows("guests"))
        } else VpsPage(R.string.peer_title, {
            val state = inspectHost()
            if (!state.on("authorized")) throw HomeFailure("AUTH")
            if (!state.on("active")) throw HomeFailure("INACTIVE")
            syncHome()
        }) {
            if (windows) {
                PreferenceBlock {
                    Menu(R.string.pc_assistants) { assistants() }
                    Menu(R.string.pc_approvals) { computerApprovals() }
                    Menu(R.string.vps_providers) { providers() }
                    Menu(R.string.vps_skills) { skills() }
                    Menu(R.string.vps_tasks) { tasks() }
                }
            }
            Collaboration(it.jsonObject)
            if (windows) Action(R.string.pc_unpair) {
                confirm(R.string.pc_unpair, R.string.pc_unpair_note) {
                    launch { call("revoke"); selected = null }
                }
            }
        }
        Vps(devices, host, scope, first)
    }
    key(ui) { VpsPages(ui) { if (host == null) exit() else selected = null } }
}

internal fun Vps.collaborate() {
    open(R.string.peer_title, { syncHome() }) { Collaboration(it.jsonObject) }
}

private suspend fun Vps.syncHome(): JsonElement = try {
    peer("sync")
} catch (failure: Exception) {
    if (failure is kotlinx.coroutines.CancellationException) throw failure
    buildJsonObject { put("issue", connectionIssue(failure.bindingCode())) }
}

@Composable
private fun Vps.Collaboration(sync: JsonObject) {
    SectionCard(stringResource(R.string.peer_messages), stringResource(R.string.peer_original)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action(remoteLabel) { contacts(true) }
            Action(R.string.peer_phone) { contacts(false) }
        }
        Menu(R.string.peer_rooms) { rooms() }
    }
    PreferenceBlock {
        Menu(R.string.peer_files) { transfer() }
        if (!windows) {
            Menu(R.string.peer_family) { members() }
            Menu(R.string.web_access) { webAccess() }
        }
        Menu(R.string.peer_sync) { syncSettings() }
    }
    if ("issue" in sync) {
        SectionCard(stringResource(R.string.peer_sync_failed)) {
            Text(stringResource(sync.number("issue").toInt()), color = MaterialTheme.colorScheme.error)
            Action(R.string.vps_recheck) { refresh() }
        }
    } else SyncResult(sync)
}

private fun Vps.contacts(remote: Boolean) {
    open(if (remote) remoteLabel else R.string.peer_phone, { people(remote) }) { result ->
        if (result.jsonArray.isEmpty()) Text(stringResource(R.string.vps_empty))
        result.jsonArray.forEach { entry ->
            val contact = entry.jsonObject
            SectionCard(contact.string("name"), contact.obj("target").string("assistant").takeLast(8)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.peer_dialog) { dialog(remote, contact) }
                    Action(R.string.peer_work) { work(remote, contact) }
                }
            }
        }
    }
}

@Composable
internal fun Vps.Reconnect() {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(page, owner) {
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            while (true) {
                delay(if (issue == 0) 12000L else 30000L)
                if (ready && prompt == null && issue in listOf(0, R.string.vps_busy, R.string.pc_offline, deviceMessage("connection"))) refresh()
            }
        }
    }
}

@Composable
internal fun PeerChoice(label: String, checked: Boolean, enabled: Boolean, select: () -> Unit) {
    OutlinedButton(enabled = enabled, onClick = select, modifier = Modifier.fillMaxWidth()) {
        RadioButton(selected = checked, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

internal fun JsonObject.summary() = string("name") + " · " + obj("target").string("assistant").takeLast(6)
