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
import com.henry.dalapp.contract.resident.WireGuestRow
import com.henry.dalapp.contract.resident.WirePhoneReply
import com.henry.dalapp.contract.resident.WireVisitPage
import com.henry.dalapp.contract.resident.WireVisitReply
import com.henry.dalapp.contract.resident.WireDeviceCommand
import com.henry.dalapp.contract.resident.WirePhoneAction
import com.henry.dalapp.contract.resident.WirePhoneProblem
import com.henry.dalapp.contract.resident.WirePhoneRecovery
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import java.net.Inet4Address
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    var hosting by mutableStateOf<WirePhoneReply.Hosting?>(null)
    var clients by mutableStateOf<List<WireGuestRow>>(emptyList())
    var letter by mutableStateOf("")
    var login by mutableStateOf<String?>(null)
    var chat by mutableStateOf<WireVisitPage?>(null)
    var draft by mutableStateOf("")
    var invitation by mutableStateOf("")
    var pending by mutableStateOf<String?>(null)
        private set
    private var received by mutableStateOf(false)

    private suspend fun request(input: WirePhoneAction, interactive: Boolean = true) =
        connection.withLock { devices.phone(WireDeviceCommand.PhoneLink(input), interactive) }

    private fun display(method: WirePhoneAction, result: WirePhoneReply) {
        when (result) {
            is WirePhoneReply.Permission -> error = R.string.share_lan_permission
            is WirePhoneReply.Failed -> {
                error = result.problem.label
                result.pending?.let { pending = it }
                when (result.recovery) {
                    WirePhoneRecovery.CloseDialog -> chat = null
                    WirePhoneRecovery.ClearDraft -> draft = ""
                    WirePhoneRecovery.StopHosting -> { hosting = null; letter = "" }
                    WirePhoneRecovery.Keep -> Unit
                }
            }
            is WirePhoneReply.Reopen -> {
                clients = result.clients
                received = result.received
                if (received) draft = ""
                pending = null
                chat = null
            }
            is WirePhoneReply.Hosting -> {
                hosting = result
                if (!result.offered) letter = ""
                result.letter?.let { letter = it }
                error = if (result.lan_changed) R.string.share_lan_changed else 0
            }
            is WirePhoneReply.Guests -> {
                clients = result.clients
                error = 0
                when (method) {
                    is WirePhoneAction.Join -> invitation = ""
                    is WirePhoneAction.ForgetVisit -> if (login == method.id) {
                        login = null; chat = null; draft = ""; pending = null
                    }
                    is WirePhoneAction.Visit -> {
                        val page = requireNotNull(result.page)
                        if (login != method.id) draft = ""
                        login = method.id
                        pending = page.pending
                        chat = page
                        received = false
                    }
                    else -> Unit
                }
            }
        }
    }

    fun call(method: WirePhoneAction) {
        if (busy) return
        busy = true
        error = 0
        received = false
        scope.launch {
            try {
                val result = request(method)
                display(method, result)
                if (result !is WirePhoneReply.Reopen) return@launch
                // A failed page read cannot undo the confirmed result.
                val refresh = WirePhoneAction.Visit(result.id)
                display(refresh, request(refresh, interactive = false))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (!received && method is WirePhoneAction.Send) {
                    chat = null
                    error = R.string.share_lan_reopen
                } else error = R.string.share_lan_failed
            } finally { busy = false }
        }
    }

    // Only the foreground dialog may poll. A page turn, dismissal or explicit
    // operation takes precedence over a read that was already on the wire.
    suspend fun follow(id: String) {
        val read = WirePhoneAction.Visit(id)
        while (true) {
            delay(if (error == 0) 3500L else 12000L)
            val page = chat ?: return
            if (busy || pending != null || !page.waiting || login != id) return
            try {
                val result = request(read, interactive = false)
                if (busy || chat !== page || login != id) return
                display(read, result)
                if (result is WirePhoneReply.Permission) return
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (busy || chat !== page || login != id) return
                error = R.string.share_lan_failed
            }
        }
    }

    @Composable fun Feedback() {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error != 0) {
            if (received) Text(stringResource(R.string.share_lan_received))
            Text(stringResource(error), color = MaterialTheme.colorScheme.error)
        }
    }
}

private val WirePhoneProblem.label get() = when (this) {
    WirePhoneProblem.Offline -> R.string.share_lan_offline
    WirePhoneProblem.Identity -> R.string.share_lan_identity
    WirePhoneProblem.Denied -> R.string.share_lan_denied
    WirePhoneProblem.Busy -> R.string.share_lan_busy
    WirePhoneProblem.Stale -> R.string.share_lan_stale
    WirePhoneProblem.InvalidInvite -> R.string.share_lan_invalid
    WirePhoneProblem.InvalidMessage -> R.string.share_lan_invalid_message
    WirePhoneProblem.NotSent -> R.string.share_lan_not_sent
    WirePhoneProblem.Pending -> R.string.share_lan_unknown
    WirePhoneProblem.SaveReceipt -> R.string.share_lan_save_receipt
    WirePhoneProblem.ClearReceipt -> R.string.share_lan_clear_receipt
    WirePhoneProblem.SaveAccess -> R.string.share_lan_save_access
    WirePhoneProblem.Other -> R.string.share_lan_failed
}

private val WireVisitReply.label get() = when (this) {
    WireVisitReply.Waiting -> R.string.peer_wait
    WireVisitReply.Approval -> R.string.peer_approval
    WireVisitReply.Stopped -> R.string.peer_stopped
    WireVisitReply.Unknown -> R.string.peer_receipt_issue
}

@Composable
private fun rememberSharing(resident: AndroidResident, host: Boolean): PhoneSharing {
    val devices = rememberDevices(resident, load = false)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember(devices) { PhoneSharing(context, devices, scope) }
    LaunchedEffect(state) { state.call(if (host) WirePhoneAction.Status(context.localAddress()) else WirePhoneAction.Clients) }
    return state
}

@Composable
internal fun PhoneHostEntry(resident: AndroidResident, inbox: Inbox) {
    val state = rememberSharing(resident, host = true)
    val active = state.hosting?.active == true
    var confirm by remember { mutableStateOf<InboxRow?>(null) }
    SectionCard(stringResource(R.string.share_lan_title), stringResource(R.string.share_lan_intro)) {
        state.Feedback()
        Row {
            FilledTonalButton(onClick = { state.call(if (active) WirePhoneAction.Close else WirePhoneAction.Open(state.context.localAddress())) }, enabled = !state.busy) {
                Text(stringResource(if (active) R.string.share_lan_close else R.string.share_lan_open))
            }
            TextButton(onClick = { state.call(WirePhoneAction.Status(state.context.localAddress())) }, enabled = !state.busy) { Text(stringResource(R.string.share_lan_refresh)) }
        }
        if (active) {
            for (friend in inbox.friends) {
                TextButton(onClick = { confirm = friend }, enabled = !state.busy) {
                    Text(stringResource(R.string.share_lan_invite, friend.name))
                }
            }
            if (state.hosting?.offered == true) {
                LaunchedEffect(state) {
                    while (state.hosting?.offered == true) {
                        delay(5000)
                        if (!state.busy && state.error == 0) state.call(WirePhoneAction.Status(state.context.localAddress()))
                    }
                }
                Text(stringResource(if (state.letter.isNotEmpty()) R.string.share_lan_letter
                    else R.string.share_lan_pending_invite))
                if (state.letter.isNotEmpty()) SelectionContainer { Text(state.letter) }
                TextButton(onClick = { state.call(WirePhoneAction.CancelInvite) }, enabled = !state.busy) {
                    Text(stringResource(R.string.share_lan_withdraw))
                }
            }
        }
        for (v in state.hosting?.visitors.orEmpty()) {
            val assistant = v.assistant
            val label = inbox.friends.find { it.key == assistant }?.name ?: assistant.takeLast(6)
            Text(stringResource(R.string.share_lan_client, label, v.peer.takeLast(8)))
            Row {
                val send = v.send
                TextButton(enabled = !state.busy, onClick = { state.call(WirePhoneAction.Rights(v.id, !send)) }) {
                    Text(stringResource(if (send) R.string.share_lan_limit else R.string.share_lan_allow))
                }
                TextButton(enabled = !state.busy, onClick = { state.call(WirePhoneAction.Revoke(v.id)) }) {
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
                state.call(WirePhoneAction.Invite(state.context.localAddress(), friend.key))
            }) { Text(stringResource(R.string.share_lan_create)) } },
            dismissButton = { TextButton({ confirm = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
}

@Composable
internal fun PhoneGuestEntry(resident: AndroidResident) {
    val state = rememberSharing(resident, host = false)
    var removing by remember { mutableStateOf<WireGuestRow?>(null) }
    removing?.let { item ->
        AlertDialog(onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.share_lan_forget)) },
            text = { Text(stringResource(R.string.share_lan_forget_pending, requireNotNull(item.pending))) },
            confirmButton = { TextButton(onClick = {
                removing = null
                state.call(WirePhoneAction.ForgetVisit(item.id, item.pending))
            }) { Text(stringResource(R.string.share_lan_forget)) } },
            dismissButton = { TextButton({ removing = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
    SectionCard(stringResource(R.string.share_lan_guest), stringResource(R.string.share_lan_receive)) {
        state.Feedback()
        OutlinedTextField(state.invitation, { if (it.length <= 4096) state.invitation = it },
            enabled = !state.busy, modifier = Modifier.fillMaxWidth(), maxLines = 3,
            label = { Text(stringResource(R.string.share_lan_paste)) })
        Row {
            FilledTonalButton(enabled = !state.busy && state.invitation.isNotBlank(),
                onClick = { state.call(WirePhoneAction.Join(state.invitation.trim())) }) {
                Text(stringResource(R.string.share_lan_join))
            }
            TextButton(onClick = { state.call(WirePhoneAction.Clients) }, enabled = !state.busy) {
                Text(stringResource(R.string.share_lan_refresh))
            }
        }
        for (item in state.clients) {
            val id = item.id
            Text(stringResource(R.string.share_lan_client, item.assistant.takeLast(6), item.home.takeLast(8)))
            item.pending?.let { Text(stringResource(R.string.share_lan_request, it)) }
            Row {
                TextButton(onClick = { state.call(WirePhoneAction.Visit(id)) }, enabled = !state.busy) {
                    Text(stringResource(if (item.joined) R.string.share_lan_chat else R.string.share_lan_refresh))
                }
                TextButton(onClick = {
                    if (item.pending == null) state.call(WirePhoneAction.ForgetVisit(id)) else removing = item
                }, enabled = !state.busy) {
                    Text(stringResource(R.string.share_lan_forget))
                }
            }
        }
    }
    val page = state.chat ?: return
    val id = state.login ?: return
    val pending = state.pending
    val send = page.send
    val following = page.waiting && pending == null && state.context.localDevicesAllowed()
    if (!state.busy && following) {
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
                    TextButton(onClick = { state.call(WirePhoneAction.Visit(id)) }, enabled = !state.busy) {
                        Text(stringResource(if (page.latest) R.string.share_lan_refresh else R.string.remote_search_latest))
                    }
                    page.next?.let { next ->
                        TextButton(onClick = { state.call(WirePhoneAction.Visit(id, next)) }, enabled = !state.busy) {
                            Text(stringResource(R.string.peer_older))
                        }
                    }
                }
                for (turn in page.records) {
                    for (line in turn.lines) {
                        Text(stringResource(if (line.user) R.string.share_lan_question
                            else R.string.share_lan_answer), style = MaterialTheme.typography.labelMedium)
                        SelectionContainer { Text(line.text, Modifier.padding(bottom = 8.dp)) }
                    }
                    turn.reply?.let { reply ->
                        Text(stringResource(if (reply == WireVisitReply.Waiting && !following)
                            R.string.peer_active else reply.label), color = MaterialTheme.colorScheme.primary)
                    }
                }
                if (!page.latest) {
                    TextButton(onClick = { state.call(WirePhoneAction.Visit(id)) }, enabled = !state.busy) {
                        Text(stringResource(R.string.remote_search_latest))
                    }
                } else if (pending != null) {
                    if (state.error == 0) Text(stringResource(R.string.share_lan_unknown))
                    SelectionContainer { Text(stringResource(R.string.share_lan_request, pending)) }
                    TextButton(onClick = { state.call(WirePhoneAction.Receipt(id, pending)) }, enabled = !state.busy) {
                        Text(stringResource(R.string.share_lan_receipt))
                    }
                    TextButton(onClick = { state.call(WirePhoneAction.Dismiss(id, pending)) }, enabled = !state.busy) {
                        Text(stringResource(R.string.share_lan_checked))
                    }
                } else if (send != null) {
                    OutlinedTextField(state.draft, { state.draft = it }, enabled = !state.busy,
                        label = { Text(stringResource(R.string.peer_message)) })
                    Button(onClick = {
                        state.call(WirePhoneAction.Send(id, state.draft, send))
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
