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
            PhoneGuestEntry(resident)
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
                    Menu(R.string.pc_relay) { remoteConnection() }
                    Menu(R.string.pc_jobs) { jobLinks() }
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

private suspend fun Vps.jobs(op: String, account: JsonObject? = null, fields: JsonObjectBuilder.() -> Unit = {}) =
    call("pc_jobs", buildJsonObject {
        put("op", op)
        if (account != null) {
            put("account", account.string("id"))
            put("pin", account.string("pin"))
            put("server", account.string("server"))
        }
        fields()
    })

private fun Vps.jobLinks() {
    open(R.string.pc_jobs, {
        buildJsonObject {
            put("links", jobs("list"))
            put("servers", guest("list").jsonObject.getValue("hosts"))
            put("senders", people(true))
        }
    }) { page ->
        val list = page.jsonObject
        val servers = list.rows("servers")
        val senders = list.rows("senders")
        var from by remember { mutableStateOf<JsonObject?>(null) }
        list.rows("links").forEach { link ->
            val server = servers.firstOrNull { it.string("server") == link.string("server") }
            val title = link.string("title")
            val who = senders.firstOrNull { it.obj("target").string("assistant") == link.string("sender") }
            SectionCard(title, who?.summary() ?: link.string("sender")) {
                Action(R.string.peer_withdraw, server != null) {
                    confirm(R.string.peer_withdraw, R.string.pc_job_drop, title) {
                        change { jobs("remove", server) { put("id", link.string("id")) } }
                    }
                }
            }
        }
        SectionCard(stringResource(R.string.pc_job_send), stringResource(R.string.pc_job_note)) {
            senders.forEach { row -> PeerChoice(row.summary(), from == row, ready) { from = row } }
            val sender = from
            if (servers.isEmpty()) Text(stringResource(R.string.pc_relay_choose))
            if (sender != null) servers.forEach { server ->
                OutlinedButton(enabled = ready, onClick = { linkTo(sender, server) }) { Text(server.string("id")) }
            }
        }
    }
}

private fun Vps.linkTo(sender: JsonObject, server: JsonObject) {
    open(R.string.pc_job_take, { jobs("contacts", server) }) { result ->
        var selected by remember { mutableStateOf<JsonObject?>(null) }
        SectionCard(server.string("id"), stringResource(R.string.pc_job_note)) {
            result.jsonArray.map { it.jsonObject }.forEach { row ->
                PeerChoice(row.summary(), selected == row, ready) { selected = row }
            }
            val receiver = selected
            if (receiver != null) Action(R.string.pc_job_allow) {
                confirm(R.string.pc_job_allow, R.string.pc_job_note, sender.summary() + " → " + receiver.summary()) {
                    change(up = true) {
                        jobs("link", server) {
                            put("name", sender.summary())
                            put("sender", sender.obj("target").string("assistant"))
                            put("target", receiver.obj("target"))
                            put("title", receiver.summary())
                        }
                    }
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

private fun Vps.remoteConnection() {
    open(R.string.pc_relay, {
        val current = inspectHost()
        val relay = current["relay"] as? JsonObject
        val saved = current.on("relay_saved")
        val live = current.on("relayed") || (relay != null && saved && try {
            call("pc_check").jsonObject.on("relayed")
        } catch (_: HomeFailure) { false })
        buildJsonObject {
            put("current", current)
            put("live", live)
            if (relay == null && !saved) put("hosts", guest("list").jsonObject.getValue("hosts"))
        }
    }) { value ->
        val state = value.jsonObject
        val current = state.getValue("current").jsonObject
        val relayed = current.on("relayed")
        val configured = current["relay"] is JsonObject
        SectionCard(stringResource(R.string.pc_relay),
            stringResource(if (relayed) R.string.pc_relay_home else R.string.pc_relay_direct)) {
            if (configured || current.on("relay_saved")) {
                Text(stringResource(when {
                    !configured -> R.string.pc_relay_finish
                    state.on("live") -> R.string.pc_relay_live
                    else -> R.string.pc_relay_down
                }))
                Action(R.string.pc_relay_off, !relayed) {
                    confirm(R.string.pc_relay_off, R.string.pc_relay_stop) {
                        change { call("pc_relay", buildJsonObject { put("op", "off") }) }
                    }
                }
            } else {
                Text(stringResource(R.string.pc_relay_choose))
                state.rows("hosts").forEach { device ->
                    val account = device.string("id")
                    OutlinedButton(enabled = ready && !relayed, modifier = Modifier.fillMaxWidth(), onClick = {
                        confirm(R.string.pc_relay_start, R.string.pc_relay_note, account) {
                            change {
                                call("pc_relay", buildJsonObject {
                                    put("op", "on")
                                    put("account", account)
                                    put("pin", device.string("pin"))
                                })
                            }
                        }
                    }) { Text(account) }
                }
            }
        }
    }
}
