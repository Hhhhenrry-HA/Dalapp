package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireContactRow
import com.henry.dalapp.contract.resident.WireDeviceRoute
import com.henry.dalapp.contract.resident.WireJournalCursor
import com.henry.dalapp.contract.resident.WireJournalPage
import com.henry.dalapp.contract.resident.WireJournalScope
import com.henry.dalapp.contract.resident.WireTarget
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
    var selected by remember { mutableStateOf<WireDeviceRoute?>(null) }
    val host = selected
    val ui = remember(devices, host) {
        val page = if (host == null) VpsPage(R.string.remote_search_choose, { directory().hosts }) { hosts ->
            if (hosts.isEmpty()) Text(stringResource(R.string.remote_no_hosts))
            hosts.forEach { target ->
                OutlinedButton({ selected = target.route() }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                    Text(target.id)
                }
            }
        } else VpsPage(R.string.remote_search_choose, {
            pairedPeople()
        }) { result ->
            if (result.isEmpty()) Text(stringResource(R.string.remote_no_people))
            result.forEach { row ->
                val contact = row.peer()
                OutlinedButton({ searchPeer(contact, initial) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                    Text(contact.summary())
                }
            }
        }
        Vps(devices, host, scope, page)
    }
    key(ui) { VpsPages(ui) { if (host == null) close() else selected = null } }
}

internal suspend fun Vps.pairedPeople(): List<WireContactRow> {
    inspectHost()
    return people(true)
}

internal fun Vps.searchPeer(contact: Peer, initial: String = "") {
    var input by mutableStateOf(initial)
    open(R.string.remote_search, { JsonNull }) {
        SectionCard(contact.summary(), stringResource(R.string.remote_search_scope)) {
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(R.string.inbox_search_title)) })
            Action(R.string.remote_search_send, input.isNotBlank()) {
                searchPage(contact, input.trim(), null)
            }
        }
    }
}

private fun Vps.searchPage(contact: Peer, query: String, cursor: WireJournalCursor?) {
    open(R.string.remote_search, {
        val scope = WireJournalScope.Private(contact.target)
        readAt(true, Command.FindMessages(scope, query, cursor, 20))
    }) { result ->
        SectionCard(contact.summary(), query) {
            val page = WireJournalPage.read(result)
            if (page.hits.isEmpty()) Text(stringResource(R.string.remote_search_empty))
            page.hits.forEach { hit ->
                val sender = hit.sender?.ifEmpty { null } ?: stringResource(R.string.peer_you)
                val time = DateFormat.getDateTimeInstance().format(Date(hit.at))
                OutlinedCard(onClick = { dialog(true, contact, focus = hit) }, enabled = ready,
                    modifier = Modifier.fillMaxWidth()) {
                    ListItem(
                        headlineContent = { Text(hit.text) },
                        overlineContent = { Text("$sender · $time") }
                    )
                }
            }
            page.next?.let { next ->
                Action(R.string.vps_next) { searchPage(contact, query, next) }
            }
        }
    }
}
