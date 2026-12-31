package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.SectionCard
import kotlinx.serialization.json.*
import java.text.DateFormat
import java.util.Date

/** Never send a local search to an entire fleet or to an invited guest. */
@Composable
internal fun RemoteSearch(resident: AndroidResident, initial: String, close: () -> Unit) {
    val devices = rememberDevices(resident, load = false)
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<JsonObject?>(null) }
    val host = selected
    val ui = remember(devices, host) {
        val page = if (host == null) VpsPage(R.string.remote_search_choose, { guest("list") }) { result ->
            val hosts = result.jsonObject.rows("hosts")
            if (hosts.isEmpty()) Text(stringResource(R.string.remote_no_hosts))
            hosts.forEach { target ->
                OutlinedButton({ selected = target }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                    Text(target.string("id"))
                }
            }
        } else VpsPage(R.string.remote_search_choose, {
            pairedPeople(host)
        }) { result ->
            if (result.jsonArray.isEmpty()) Text(stringResource(R.string.remote_no_people))
            result.jsonArray.forEach { row ->
                val contact = row.jsonObject
                OutlinedButton({ searchPeer(contact, initial) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                    Text(contact.summary())
                }
            }
        }
        Vps(devices, host, scope, page)
    }
    key(ui) { VpsPages(ui) { if (host == null) close() else selected = null } }
}

internal suspend fun Vps.checkPairedHost(host: JsonObject) {
    val view = inspectHost()
    if (!view.on("authorized") || view.text("home") != host.text("server")) throw HomeFailure("AUTH")
    if (!view.on("active")) throw HomeFailure("INACTIVE")
}

internal suspend fun Vps.pairedPeople(host: JsonObject): JsonArray {
    checkPairedHost(host)
    requirePhoneActions()
    return people(true)
}

internal fun Vps.searchPeer(contact: JsonObject, initial: String = "") {
    var input by mutableStateOf(initial)
    open(R.string.remote_search, { requirePhoneActions(); JsonNull }) {
        SectionCard(contact.summary(), stringResource(R.string.remote_search_scope)) {
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(R.string.inbox_search_title)) })
            Action(R.string.remote_search_send, input.isNotBlank()) {
                searchPage(contact, input.trim(), null)
            }
        }
    }
}

private fun Vps.searchPage(contact: JsonObject, query: String, cursor: JsonObject?) {
    open(R.string.remote_search, {
        readAt(true, "find_messages") {
            putJsonObject("scope") { put("kind", "private"); put("target", contact.obj("target")) }
            put("query", query); put("limit", 20)
            cursor?.let { put("after", it) }
        }
    }) { result ->
        SectionCard(contact.summary(), query) {
            val hits = result.jsonObject.rows("hits")
            if (hits.isEmpty()) Text(stringResource(R.string.remote_search_empty))
            hits.forEach { hit ->
                val sender = hit.text("sender").ifEmpty { stringResource(R.string.peer_you) }
                val time = DateFormat.getDateTimeInstance().format(Date(hit.number("at")))
                OutlinedCard(onClick = { dialog(true, contact, focus = hit) }, enabled = ready,
                    modifier = Modifier.fillMaxWidth()) {
                    ListItem(
                        headlineContent = { Text(hit.string("text")) },
                        overlineContent = { Text("$sender · $time") }
                    )
                }
            }
            (result.jsonObject["next"] as? JsonObject)?.let { next ->
                Action(R.string.vps_next) { searchPage(contact, query, next) }
            }
        }
    }
}
