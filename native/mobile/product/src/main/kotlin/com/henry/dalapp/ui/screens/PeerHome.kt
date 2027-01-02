package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.contract.resident.HostMethod
import com.henry.dalapp.contract.resident.WireHostRecovery
import com.henry.dalapp.contract.resident.WireGuestOperation
import com.henry.dalapp.contract.resident.WirePcAction
import com.henry.dalapp.contract.resident.WirePcJob
import com.henry.dalapp.contract.resident.WireJobServer
import com.henry.dalapp.contract.resident.WirePcRelay
import com.henry.dalapp.contract.resident.WireTarget
import com.henry.dalapp.contract.resident.WirePeerOperation
import com.henry.dalapp.contract.resident.WireSyncState
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

import kotlinx.coroutines.delay
import androidx.lifecycle.repeatOnLifecycle


internal suspend fun Vps.guest(operation: WireGuestOperation) = peer(WirePeerOperation.Guest(operation))

internal suspend fun Vps.readAt(remote: Boolean, command: Command) =
    peer(WirePeerOperation.Read(remote, command))

internal suspend fun Vps.people(remote: Boolean): List<WireContactRow> =
    peer(WirePeerOperation.People(remote)).jsonArray.map(WireContactRow::read)

/** The assistant a peer page is about, whichever list it was chosen from. */
internal data class Peer(val target: WireTarget, val name: String)

internal fun WireContactRow.peer() = Peer(target, name)
internal fun Peer.summary() = name + " · " + target.assistant.takeLast(6)
internal fun WireContactRow.summary() = peer().summary()

@Composable
internal fun FamilyScreen(resident: AndroidResident, pair: () -> Unit, exit: () -> Unit) {
    val devices = rememberDevices(resident, load = false)
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<WireDeviceRoute?>(null) }
    val host = selected
    val ui = remember(host, devices) {
        val first = if (host == null) VpsPage(R.string.peer_title, { directory() }) { directory ->
            PhoneGuestEntry(resident)
            SectionCard(stringResource(R.string.peer_mine), stringResource(R.string.peer_pair_tip)) {
                directory.hosts.forEach { item ->
                    OutlinedButton(onClick = { selected = item.route() }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                        Text(item.id)
                    }
                }
                directory.computers.forEach { computer ->
                    val name = stringResource(R.string.pc_title, computer.id.takeLast(8))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { selected = computer.route() }, enabled = ready, modifier = Modifier.weight(1f)) {
                            Text(name)
                        }
                        TextButton(enabled = ready, onClick = {
                            confirm(R.string.pc_forget, R.string.pc_forget_note, name) {
                                change { this.computer(WirePcAction.Forget, destination = computer.route()) }
                            }
                        }) { Text(stringResource(R.string.pc_forget)) }
                    }
                }
                ScanCode(R.string.pc_scan, R.string.pc_rescan) { qr ->
                    open(R.string.pc_scan, { WirePairingCheck.read(computer(WirePcAction.Preview(qr))) }) { preview ->
                        SectionCard(stringResource(R.string.peer_match, preview.check), stringResource(R.string.pc_match)) {
                            Action(R.string.pc_pair) {
                                launch { selected = WireComputerRow.read(computer(WirePcAction.Pair(qr))).route() }
                            }
                        }
                    }
                }
                Action(R.string.peer_pair, click = pair)
            }
            Invitations(directory.guests)
        } else VpsPage(R.string.peer_title, {
            inspectHost()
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
            Collaboration(it)
            if (windows) Action(R.string.pc_unpair) {
                confirm(R.string.pc_unpair, R.string.pc_unpair_note) {
                    launch { call(HostMethod.Revoke); selected = null }
                }
            }
        }
        Vps(devices, host, scope, first)
    }
    key(ui) { VpsPages(ui) { if (host == null) exit() else selected = null } }
}

internal fun Vps.collaborate() {
    open(R.string.peer_title, { syncHome() }) { Collaboration(it) }
}

/** The collaboration page still opens when the first sync fails; the failure is shown in place. */
private class SyncHome(val state: WireSyncState?, val issue: Int?)

private suspend fun Vps.syncHome(): SyncHome = try {
    SyncHome(WireSyncState.read(peer(WirePeerOperation.Sync)), null)
} catch (failure: Exception) {
    if (failure is kotlinx.coroutines.CancellationException) throw failure
    SyncHome(null, connectionIssue(failure.bindingCode()))
}

@Composable
private fun Vps.Collaboration(sync: SyncHome) {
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
    sync.issue?.let { issue ->
        SectionCard(stringResource(R.string.peer_sync_failed)) {
            Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
            Action(R.string.vps_recheck) { refresh() }
        }
    }
    sync.state?.let { SyncResult(it) }
}

private fun Vps.contacts(remote: Boolean) {
    open(if (remote) remoteLabel else R.string.peer_phone, { people(remote) }) { result ->
        if (result.isEmpty()) Text(stringResource(R.string.vps_empty))
        result.forEach { row ->
            val contact = row.peer()
            SectionCard(contact.name, contact.target.assistant.takeLast(8)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.peer_dialog) { dialog(remote, contact) }
                    Action(R.string.peer_work) { work(remote, contact) }
                }
            }
        }
    }
}

internal suspend fun Vps.directory() = WireFamilyDirectory.read(guest(WireGuestOperation.List))

private fun WireServerRow.jobServer() = WireJobServer(id, pin, server)

private suspend fun Vps.jobs(input: WirePcJob) = computer(WirePcAction.Jobs(input))

private class JobPage(val links: List<WireJobLink>, val servers: List<WireServerRow>, val senders: List<WireContactRow>)

private fun Vps.jobLinks() {
    open(R.string.pc_jobs, {
        JobPage(jobs(WirePcJob.List).jsonArray.map { WireJobLink.read(it) }, directory().hosts, people(true))
    }) { list ->
        val servers = list.servers
        val senders = list.senders
        var from by remember { mutableStateOf<WireContactRow?>(null) }
        list.links.forEach { link ->
            val server = servers.firstOrNull { it.server == link.server }
            val title = link.title
            val who = senders.firstOrNull { it.target.assistant == link.sender }
            SectionCard(title, who?.summary() ?: link.sender) {
                Action(R.string.peer_withdraw, server != null) {
                    confirm(R.string.peer_withdraw, R.string.pc_job_drop, title) {
                        change { jobs(WirePcJob.Remove(checkNotNull(server).jobServer(), link.id)) }
                    }
                }
            }
        }
        SectionCard(stringResource(R.string.pc_job_send), stringResource(R.string.pc_job_note)) {
            senders.forEach { row -> PeerChoice(row.summary(), from == row, ready) { from = row } }
            val sender = from
            val available = servers.withMemberLogin()
            if (sender != null) available.forEach { server ->
                OutlinedButton(enabled = ready, onClick = { linkTo(sender, server) }) { Text(server.id) }
            }
        }
    }
}

private fun Vps.linkTo(sender: WireContactRow, server: WireServerRow) {
    open(R.string.pc_job_take, {
        jobs(WirePcJob.Contacts(server.jobServer())).jsonArray.map { WireContactRow.read(it) }
    }) { result ->
        var selected by remember { mutableStateOf<WireContactRow?>(null) }
        SectionCard(server.id, stringResource(R.string.pc_job_note)) {
            result.forEach { row ->
                PeerChoice(row.summary(), selected == row, ready) { selected = row }
            }
            val receiver = selected
            if (receiver != null) Action(R.string.pc_job_allow) {
                confirm(R.string.pc_job_allow, R.string.pc_job_note, sender.summary() + " → " + receiver.summary()) {
                    change(up = true) {
                        jobs(WirePcJob.Link(server.jobServer(), sender.summary(),
                            sender.target.assistant, receiver.target, receiver.summary()))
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
                if (ready && prompt == null && (issue == 0 || recovery == WireHostRecovery.Reconnect)) refresh()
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

@Composable
private fun List<WireServerRow>.withMemberLogin(): List<WireServerRow> {
    val available = filter { it.member_login }
    if (isEmpty()) Text(stringResource(R.string.pc_relay_choose))
    else if (available.isEmpty()) Text(stringResource(R.string.peer_login_required))
    return available
}

private data class RelayView(val relayed: Boolean, val configured: Boolean, val saved: Boolean,
    val live: Boolean, val hosts: List<WireServerRow>)

private fun Vps.remoteConnection() {
    open(R.string.pc_relay, {
        val current = inspectHost()
        val relayed = current.seen.relayed == true
        val live = relayed || (current.relay_configured && current.relay_saved && try {
            WirePcLinkView.read(computer(WirePcAction.Check)).relayed
        } catch (_: HomeFailure) { false })
        val hosts = if (current.relay_configured || current.relay_saved) emptyList()
            else directory().hosts
        RelayView(relayed, current.relay_configured, current.relay_saved, live, hosts)
    }) { state ->
        val relayed = state.relayed
        val configured = state.configured
        SectionCard(stringResource(R.string.pc_relay),
            stringResource(if (relayed) R.string.pc_relay_home else R.string.pc_relay_direct)) {
            if (configured || state.saved) {
                Text(stringResource(when {
                    !configured -> R.string.pc_relay_finish
                    state.live -> R.string.pc_relay_live
                    else -> R.string.pc_relay_down
                }))
                Action(R.string.pc_relay_off, !relayed) {
                    confirm(R.string.pc_relay_off, R.string.pc_relay_stop) {
                        change { computer(WirePcAction.Relay(WirePcRelay.Off)) }
                    }
                }
            } else {
                val hosts = state.hosts.withMemberLogin()
                if (hosts.isNotEmpty()) Text(stringResource(R.string.pc_relay_choose))
                hosts.forEach { device ->
                    val account = device.id
                    OutlinedButton(enabled = ready && !relayed, modifier = Modifier.fillMaxWidth(), onClick = {
                        confirm(R.string.pc_relay_start, R.string.pc_relay_note, account) {
                            change {
                                computer(WirePcAction.Relay(WirePcRelay.On(account, device.pin)))
                            }
                        }
                    }) { Text(account) }
                }
            }
        }
    }
}
