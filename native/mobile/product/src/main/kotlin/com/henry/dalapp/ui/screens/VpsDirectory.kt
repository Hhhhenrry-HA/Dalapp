package com.henry.dalapp.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.ChatAvatar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.*

private class ServerContacts(val host: JsonObject, val ui: Vps) {
    val name = host.text("name").ifBlank { ui.id }
    var issue by mutableIntStateOf(0)
    var people by mutableStateOf<List<JsonObject>?>(null)
}

/** Only read paired homes. An SSH login by itself grants no access to conversations. */
@Composable
internal fun vpsDirectory(
    devices: DeviceList, scope: CoroutineScope, open: (Vps) -> Unit, ssh: () -> Unit,
): LazyListScope.() -> Unit {
    var servers by remember(devices) { mutableStateOf<List<ServerContacts>?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var issue by remember { mutableIntStateOf(0) }
    LaunchedEffect(devices, retry) {
        servers = null
        issue = 0
        val entries = try {
            val list = checkNotNull(devices.connect("vps_directory", buildJsonObject {}))
            list.rows("accounts").map { ServerContacts(it, Vps(devices, it, scope)) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            issue = deviceMessage(failure.bindingCode())
            return@LaunchedEffect
        }
        servers = entries
        val loaded = mutableSetOf<String>()
        for (entry in entries) {
            val host = entry.host
            val home = host.text("server")
            if (!host.on("ready") || home.isBlank()) continue
            if (home in loaded) {
                servers = servers.orEmpty() - entry
                continue
            }
            try {
                entry.ui.checkPairedHost(host)
                entry.people = entry.ui.people(true).map { it.jsonObject }
                loaded.add(home)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                entry.issue = entry.ui.connectionIssue(failure.bindingCode())
            }
        }
    }
    return {
        item("vps:status") {
            if (issue != 0) Column(Modifier.padding(horizontal = 16.dp)) {
                Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
                TextButton({ retry++ }) { Text(stringResource(R.string.ext_ssh_refresh)) }
            }
            if (servers?.isEmpty() == true) LinkRow(Icons.Rounded.Dns, R.string.vps_contacts_connect, onClick = ssh)
        }
        servers.orEmpty().forEach { server ->
            val host = server.host
            val ui = server.ui
            val key = "vps:${ui.id}"
            val people = server.people
            val previous = host["handover"] as? JsonArray
            item(key) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.vps_contacts, server.name), Modifier.weight(1f),
                            style = MaterialTheme.typography.titleSmall)
                        if (host.on("ready")) TextButton({ open(ui) }) {
                            Text(stringResource(when {
                                previous != null -> R.string.vps_contacts_upgrade
                                host.text("server").isBlank() -> R.string.vps_contacts_connect
                                else -> R.string.vps_manage
                            }))
                        }
                        else TextButton(ssh) { Text(stringResource(R.string.ext_ssh_check_host)) }
                    }
                    when {
                        !host.on("ready") -> Text(stringResource(R.string.vps_contacts_setup))
                        previous != null -> Text(stringResource(R.string.vps_contacts_update))
                        server.issue != 0 -> {
                            Text(stringResource(server.issue), color = MaterialTheme.colorScheme.error)
                            TextButton({ retry++ }) { Text(stringResource(R.string.vps_recheck)) }
                        }
                        people?.isEmpty() == true -> Text(stringResource(R.string.remote_no_people))
                        host.text("server").isNotBlank() && people == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
            if (previous != null) {
                items(previous.size, key = { "$key:old:$it" }) { index ->
                    ServerFriend("$key:old:$index", previous[index].jsonPrimitive.content) {
                        if (host.on("ready")) open(ui) else ssh()
                    }
                }
            } else {
                items(people.orEmpty(), key = { "$key:${it.obj("target").string("assistant")}" }) { friend ->
                    val avatar = "vps:${host.text("server")}:${friend.obj("target").string("assistant")}"
                    ServerFriend(avatar, friend.string("name")) {
                        ui.dialog(true, friend)
                        open(ui)
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerFriend(avatar: String, name: String, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = click)
        .heightIn(min = 68.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        ChatAvatar(avatar, name, Modifier.size(46.dp))
        PrimaryName(name, Modifier.weight(1f).padding(horizontal = 14.dp))
    }
}
