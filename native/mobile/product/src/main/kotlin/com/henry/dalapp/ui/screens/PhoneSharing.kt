package com.henry.dalapp.ui.screens

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import java.net.Inet4Address
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

@Suppress("DEPRECATION")
private fun Context.localAddress(): String? {
    val networks = getSystemService(ConnectivityManager::class.java) ?: return null
    for (network in networks.allNetworks) {
        val capabilities = networks.getNetworkCapabilities(network) ?: continue
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
        val props = networks.getLinkProperties(network) ?: continue
        for (link in props.linkAddresses) {
            val ip = link.address
            if (ip is Inet4Address && ip.isSiteLocalAddress) return ip.hostAddress
        }
    }
    return null
}

private class PhoneSharing(val context: Context, val devices: DeviceList, val scope: CoroutineScope) {
    private val connection = Mutex()
    var busy by mutableStateOf(false)
    var error by mutableIntStateOf(0)
    var book by mutableStateOf<JsonObject?>(null)
    var letter by mutableStateOf("")
    var login by mutableStateOf<String?>(null)
    var chat by mutableStateOf<JsonObject?>(null)
    var latest by mutableStateOf(true)
        private set
    var draft by mutableStateOf("")
    var invitation by mutableStateOf("")
    var uncertain by mutableStateOf(false)

    private suspend fun request(method: String, id: String?, fields: JsonObjectBuilder.() -> Unit): JsonObject? {
        val data = buildJsonObject {
            put("method", method)
            if (method == "open" || method == "invite" || method == "status") put("ip", context.localAddress())
            if (id != null) put("id", id)
            fields()
        }
        val reply = connection.withLock { devices.connect("phone_link", data) } ?: return null
        val status = reply.string("status")
        if (status != "ok") throw ShareProblem(status)
        return reply
    }

    fun call(method: String, id: String? = null, after: JsonElement? = null, fields: JsonObjectBuilder.() -> Unit = {}) {
        if (busy) return
        busy = true
        error = 0
        scope.launch {
            var step = method
            try {
                val result = request(method, id) {
                    if (after != null) put("after", after)
                    fields()
                } ?: return@launch
                book = result
                if (result["offered"] == JsonPrimitive(false)) letter = ""
                if (result["lan_changed"] == JsonPrimitive(true)) {
                    letter = ""
                    error = R.string.share_lan_changed
                    return@launch
                }
                if (method == "invite") letter = result.string("letter")
                if (method == "join") invitation = ""
                if (method == "forget_visit" && login == id) { login = null; chat = null; draft = "" }
                if (method in setOf("send", "receipt", "dismiss")) {
                    uncertain = false
                    if (method != "dismiss") draft = ""
                    step = "visit"
                    val current = request("visit", id) {} ?: return@launch
                    latest = true
                    chat = current.getValue("page").jsonObject
                    login = id
                }
                if (method == "visit") {
                    if (id != login) draft = ""
                    login = id
                    latest = after == null
                    chat = result.getValue("page").jsonObject
                    uncertain = result.rows("clients").any { it.string("id") == id && it.flag("pending") }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                report(e, step)
            } finally { busy = false }
        }
    }

    private fun report(e: Exception, method: String) {
        val status = (e as? ShareProblem)?.reason ?: e.bindingCode()
        if (method == "send" && status !in setOf("offline", "denied", "stale", "busy", "invalid")) uncertain = true
        if (status == "denied") chat = null
        error = when (status) {
            "offline", "no_lan" -> R.string.share_lan_offline
            "denied" -> R.string.share_lan_denied
            "busy" -> R.string.share_lan_busy
            "stale" -> R.string.share_lan_stale
            "invalid" -> if (method == "join") R.string.share_lan_invalid else R.string.share_lan_failed
            "unconfirmed", "missing" -> if (method == "send" || method == "receipt") R.string.share_lan_unknown
                else R.string.share_lan_failed
            else -> R.string.share_lan_failed
        }
    }

    // Only the foreground dialog may poll. A page turn, dismissal or explicit
    // operation takes precedence over a read that was already on the wire.
    suspend fun follow(id: String) {
        while (true) {
            delay(if (error == 0) 3500L else 12000L)
            val page = chat ?: return
            if (busy || uncertain || !latest || login != id) return
            if (!context.localDevicesAllowed()) {
                error = R.string.share_lan_failed
                return
            }
            try {
                val result = request("visit", id) {} ?: return
                if (busy || chat !== page || !latest || login != id) return
                chat = result.getValue("page").jsonObject
                error = 0
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (busy || chat !== page || !latest || login != id) return
                report(e, "visit")
            }
        }
    }

    @Composable fun Feedback() {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
    }
}

private class ShareProblem(val reason: String) : Exception()

private enum class VisitorReply(val label: Int, val pending: Boolean = false) {
    Waiting(R.string.peer_wait, true),
    Approval(R.string.peer_approval, true),
    Stopped(R.string.peer_stopped),
    Unknown(R.string.peer_receipt_issue),
}

private fun JsonObject.visitorReply() = when (text("phase")) {
    "Accepted", "Requesting", "Writing", "Stopping" -> VisitorReply.Waiting
    "AwaitingApproval" -> VisitorReply.Approval
    "Failed", "Stopped", "Rejected", "Interrupted", "Suspended", "Changed" -> VisitorReply.Stopped
    "Unconfirmed" -> VisitorReply.Unknown
    else -> null
}

@Composable
private fun rememberSharing(resident: AndroidResident, initial: String): PhoneSharing {
    val devices = rememberDevices(resident, load = false)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember(devices) { PhoneSharing(context, devices, scope) }
    LaunchedEffect(state) { state.call(initial) }
    return state
}

@Composable
internal fun PhoneHostEntry(resident: AndroidResident, inbox: Inbox) {
    val state = rememberSharing(resident, "status")
    val active = state.book?.flag("active") == true
    var confirm by remember { mutableStateOf<InboxRow?>(null) }
    SectionCard(stringResource(R.string.share_lan_title), stringResource(R.string.share_lan_intro)) {
        state.Feedback()
        Row {
            FilledTonalButton(onClick = { state.call(if (active) "close" else "open") }, enabled = !state.busy) {
                Text(stringResource(if (active) R.string.share_lan_close else R.string.share_lan_open))
            }
            TextButton(onClick = { state.call("status") }, enabled = !state.busy) { Text(stringResource(R.string.share_lan_refresh)) }
        }
        if (active) {
            for (friend in inbox.friends) {
                TextButton(onClick = { confirm = friend }, enabled = !state.busy) {
                    Text(stringResource(R.string.share_lan_invite, friend.name))
                }
            }
            if (state.book?.flag("offered") == true) {
                LaunchedEffect(state) {
                    while (state.book?.flag("offered") == true) {
                        delay(5000)
                        if (!state.busy && state.error == 0) state.call("status")
                    }
                }
                Text(stringResource(if (state.letter.isNotEmpty()) R.string.share_lan_letter
                    else R.string.share_lan_pending_invite))
                if (state.letter.isNotEmpty()) SelectionContainer { Text(state.letter) }
                TextButton(onClick = { state.call("cancel_invite") }, enabled = !state.busy) {
                    Text(stringResource(R.string.share_lan_withdraw))
                }
            }
        }
        for (v in state.book?.rows("visitors").orEmpty()) {
            val assistant = v.string("assistant")
            val label = inbox.friends.find { it.key == assistant }?.name ?: assistant.takeLast(6)
            Text(stringResource(R.string.share_lan_client, label, v.string("peer").takeLast(8)))
            Row {
                val send = v.flag("send")
                TextButton(enabled = !state.busy, onClick = { state.call("rights", v.string("id")) { put("send", !send) } }) {
                    Text(stringResource(if (send) R.string.share_lan_limit else R.string.share_lan_allow))
                }
                TextButton(enabled = !state.busy, onClick = { state.call("rights", v.string("id")) { put("revoke", true) } }) {
                    Text(stringResource(R.string.share_lan_revoke))
                }
            }
        }
    }
    confirm?.let { friend ->
        AlertDialog(onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.share_lan_invite, friend.name)) },
            text = { Text(stringResource(R.string.share_lan_disclosure)) },
            confirmButton = { TextButton(onClick = {
                confirm = null
                state.call("invite") { put("assistant", friend.key) }
            }) { Text(stringResource(R.string.share_lan_create)) } },
            dismissButton = { TextButton({ confirm = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
}

@Composable
internal fun PhoneGuestEntry(resident: AndroidResident) {
    val state = rememberSharing(resident, "clients")
    SectionCard(stringResource(R.string.share_lan_guest), stringResource(R.string.share_lan_receive)) {
        state.Feedback()
        OutlinedTextField(state.invitation, { if (it.length <= 4096) state.invitation = it },
            enabled = !state.busy, modifier = Modifier.fillMaxWidth(), maxLines = 3,
            label = { Text(stringResource(R.string.share_lan_paste)) })
        Row {
            FilledTonalButton(enabled = !state.busy && state.invitation.isNotBlank(),
                onClick = { state.call("join") { put("letter", state.invitation.trim()) } }) {
                Text(stringResource(R.string.share_lan_join))
            }
            TextButton(onClick = { state.call("clients") }, enabled = !state.busy) {
                Text(stringResource(R.string.share_lan_refresh))
            }
        }
        for (item in state.book?.rows("clients").orEmpty()) {
            val id = item.string("id")
            Text(stringResource(R.string.share_lan_client, item.string("assistant").takeLast(6),
                item.string("home").takeLast(8)))
            Row {
                TextButton(onClick = { state.call("visit", id) }, enabled = !state.busy) {
                    Text(stringResource(if (item.flag("joined")) R.string.share_lan_chat else R.string.share_lan_refresh))
                }
                TextButton(onClick = { state.call("forget_visit", id) }, enabled = !state.busy) {
                    Text(stringResource(R.string.share_lan_forget))
                }
            }
        }
    }
    val page = state.chat ?: return
    val id = state.login ?: return
    val records = page.rows("records")
    if (state.latest && !state.busy && !state.uncertain && records.any { it.visitorReply()?.pending == true }) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(state, lifecycle, id, page) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { state.follow(id) }
        }
    }
    Dialog(onDismissRequest = { if (!state.busy) state.chat = null }) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
                state.Feedback()
                Row {
                    TextButton(onClick = { state.call("visit", id) }, enabled = !state.busy) {
                        Text(stringResource(if (state.latest) R.string.share_lan_refresh else R.string.remote_search_latest))
                    }
                    if (page["next"] != null && page["next"] != JsonNull) TextButton(onClick = {
                        state.call("visit", id, after = page.getValue("next"))
                    }, enabled = !state.busy) { Text(stringResource(R.string.peer_older)) }
                }
                for (turn in records) {
                    for (line in turn.rows("lines")) {
                        Text(stringResource(if (line["user"] == JsonPrimitive(true)) R.string.share_lan_question
                            else R.string.share_lan_answer), style = MaterialTheme.typography.labelMedium)
                        SelectionContainer { Text(line.string("text"), Modifier.padding(bottom = 8.dp)) }
                    }
                    turn.visitorReply()?.let { reply ->
                        Text(stringResource(if (reply == VisitorReply.Waiting && (!state.latest || state.uncertain))
                            R.string.peer_active else reply.label), color = MaterialTheme.colorScheme.primary)
                    }
                }
                if (!state.latest) {
                    TextButton(onClick = { state.call("visit", id) }, enabled = !state.busy) {
                        Text(stringResource(R.string.remote_search_latest))
                    }
                } else if (state.uncertain) {
                    Text(stringResource(R.string.share_lan_unknown))
                    TextButton(onClick = { state.call("receipt", id) }, enabled = !state.busy) {
                        Text(stringResource(R.string.share_lan_receipt))
                    }
                    TextButton(onClick = { state.call("dismiss", id) }, enabled = !state.busy) {
                        Text(stringResource(R.string.share_lan_checked))
                    }
                } else if (page.flag("send") && page.flag("ready")) {
                    OutlinedTextField(state.draft, { state.draft = it }, enabled = !state.busy,
                        label = { Text(stringResource(R.string.peer_message)) })
                    Button(onClick = {
                        state.call("send", id) {
                            put("text", state.draft)
                            for (name in listOf("selection", "policy", "history")) put(name, page.getValue(name))
                        }
                    }, enabled = !state.busy && state.draft.isNotBlank()) {
                        Text(stringResource(R.string.peer_send))
                    }
                } else Text(stringResource(R.string.share_lan_read_only))
                TextButton(onClick = { state.chat = null }, enabled = !state.busy) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        }
    }
}
