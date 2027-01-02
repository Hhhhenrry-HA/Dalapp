package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.WireFormerMember
import com.henry.dalapp.contract.resident.WireGroupInput
import com.henry.dalapp.contract.resident.WireContactRow
import com.henry.dalapp.contract.resident.WireRoomBinding
import com.henry.dalapp.contract.resident.WireRoomReceipt
import com.henry.dalapp.contract.resident.WireHostRecovery
import com.henry.dalapp.contract.resident.WireRoomPlan
import com.henry.dalapp.contract.resident.WireRoomParticipant
import com.henry.dalapp.contract.resident.WireRoomView
import com.henry.dalapp.contract.resident.WireServerRow
import com.henry.dalapp.contract.resident.WirePeerOperation
import com.henry.dalapp.contract.resident.WireTarget
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.screens.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal data class RoomInvitation(val host: WireServerRow, val members: List<WireContactRow>)

/** Window state only. Rust owns membership, delivery receipts and the two journals. */
internal class GroupPeers(private val devices: DeviceList, private val scope: CoroutineScope) {
    private val local = Vps(devices, null, scope)
    private val gate = Mutex()
    private var link by mutableStateOf<WireRoomBinding?>(null)
    private var roster by mutableStateOf<List<WireRoomParticipant>?>(null)
    private var server: Vps? = null
    private var lastPost: Long? = null
    private var failure by mutableStateOf<HomeFailure?>(null)
    val needsConfirmation get() = failure?.host?.recovery == WireHostRecovery.ConfirmRoster
    val problem get() = when {
        needsConfirmation -> R.string.remote_members_changed
        failure != null -> vpsIssue(failure?.code)
        else -> 0
    }
    var wake by mutableIntStateOf(0)
        private set
    val linked get() = link?.direct == true
    val memberCount get() = link?.members?.size ?: 0
    val waiting get() = link?.pending == true
    val ongoing get() = linked && (failure == null || failure?.host?.recovery == WireHostRecovery.Reconnect)
    val host get() = link?.host
    val chosen get() = host?.let { device -> roster?.let { rows -> RoomInvitation(device, rows.map { it.person }) } }
    val participants get() = host?.let { device ->
        roster?.map { GroupMember(it.key, it.person.name, device.id) }
    }.orEmpty()
    val ready get() = roster != null && failure == null && !waiting
    val bindingSnapshot get() = link
    suspend fun plan(query: WirePeerOperation.RoomPlan) = WireRoomPlan.read(local.peer(query))

    suspend fun devices() = local.directory().hosts
    suspend fun choices(host: WireServerRow) = Vps(devices, host.route(), scope).pairedPeople()
    fun retry() { wake++ }

    private suspend fun binding(room: Long) {
        val result = local.peer(WirePeerOperation.RoomLink(room)).takeUnless { it is JsonNull }?.let { WireRoomBinding.read(it) }
        if (link?.id != result?.id || host != result?.host || link?.revision != result?.revision || link?.server_revision != result?.server_revision || link?.members != result?.members) {
            roster = null
            server = null
            lastPost = null
        }
        link = result
    }

    /** Only the user's confirmation sends the roster; ordinary refresh is read/sync only. */
    suspend fun invite(shown: GroupHeader, invite: RoomInvitation) = gate.withLock {
        val connection = Vps(devices, invite.host.route(), scope)
        connection.inspectHost()
        val targets = invite.members.map { it.target }
        connection.peer(WirePeerOperation.InviteRoom(link?.id, shown.room, shown.revision, targets))
        retry()
    }

    suspend fun disconnect(room: Long, deleted: Boolean = false) = gate.withLock {
        if (deleted) binding(room)
        val bound = link ?: return@withLock
        local.peer(WirePeerOperation.RoomLink(room, bound.id))
        if (!deleted) {
            binding(room)
            failure = null
            retry()
        }
    }

    suspend fun sync(shown: GroupHeader): Boolean = gate.withLock {
        try {
            binding(shown.room)
            val pair = link
            if (pair == null || !linked) {
                failure = null
                return@withLock false
            }
            val device = pair.host
            val connection = server ?: Vps(devices, device.route(), scope).also { vps ->
                vps.inspectHost()
                roster = vps.peer(WirePeerOperation.RoomRoster(pair.id, shown.room, shown.revision))
                    .jsonArray.map(WireRoomParticipant::read)
                server = vps
            }
            val response = WireRoomView.read(connection.peer(WirePeerOperation.Room(pair.id)))
            val newest = response.posts.lastOrNull()?.id
            val changed = newest != lastPost
            lastPost = newest
            if (waiting) binding(shown.room)
            failure = null
            changed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e as? HomeFailure ?: HomeFailure(e.bindingCode() ?: "UNCONFIRMED")
            server = null
            false
        }
    }

    suspend fun post(shown: GroupHeader, input: WireGroupInput, plan: WireRoomPlan) = gate.withLock {
        val connection = server ?: throw HomeFailure("ROSTER")
        val receipt = WireRoomReceipt.read(connection.peer(
            WirePeerOperation.RoomPost(checkNotNull(plan.binding), shown.room, shown.revision,
                checkNotNull(plan.server_revision), input, plan.remote)
        ))
        link = link?.copy(pending = receipt.pending)
    }
}

@Composable
internal fun rememberGroupPeers(resident: AndroidResident, room: Long?): GroupPeers {
    val devices = rememberDevices(resident, load = false)
    val scope = rememberCoroutineScope()
    return remember(devices, room) { GroupPeers(devices, scope) }
}

/** First the owner picks a paired server, then assistants on it. */
private sealed interface HostChoices {
    val empty: Boolean
    class Servers(val rows: List<WireServerRow>) : HostChoices { override val empty get() = rows.isEmpty() }
    class People(val rows: List<WireContactRow>) : HostChoices { override val empty get() = rows.isEmpty() }
}

@Composable
internal fun InviteVpsFriends(
    peers: GroupPeers,
    enabled: Boolean,
    initial: RoomInvitation?,
    former: List<WireFormerMember> = emptyList(),
    confirm: (RoomInvitation) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    TextButton({ open = true }, enabled = enabled) {
        Text(stringResource(if (peers.linked) R.string.remote_members_edit else R.string.remote_members_invite))
    }
    if (!open) return
    var host by remember { mutableStateOf(initial?.host ?: peers.host) }
    val selected = remember { mutableStateListOf<WireTarget>().apply { addAll(initial?.members.orEmpty().map { it.target }) } }
    var choices by remember(host) { mutableStateOf<HostChoices?>(null) }
    var issue by remember(host) { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    val chosenHost = host
    LaunchedEffect(chosenHost, refresh) {
        issue = 0
        try {
            choices = if (chosenHost == null) HostChoices.Servers(peers.devices())
                else HostChoices.People(peers.choices(chosenHost))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = vpsIssue(e.bindingCode())
        }
    }
    val people = (choices as? HostChoices.People)?.rows.orEmpty().filter { it.target in selected }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.remote_members_invite)) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (chosenHost != null) {
                    Text(chosenHost.id, style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.remote_members_share))
                    if (peers.host == null) TextButton({ host = null; selected.clear() }) {
                        Text(stringResource(R.string.remote_members_choose))
                    }
                }
                when {
                    issue != 0 -> {
                        Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
                        TextButton({ refresh++ }) { Text(stringResource(R.string.vps_recheck)) }
                    }
                    choices == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    choices?.empty == true -> Text(stringResource(if (chosenHost == null) R.string.remote_no_hosts else R.string.remote_no_people))
                    else -> when (val list = choices) {
                    is HostChoices.Servers -> list.rows.forEach { item ->
                        OutlinedButton({ host = item }, modifier = Modifier.fillMaxWidth()) { Text(item.id) }
                    }
                    is HostChoices.People -> list.rows.forEach { person ->
                        val target = person.target
                        val previous = former.singleOrNull { entry ->
                            entry.server == target.home && entry.assistant == target.assistant
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(target in selected, onCheckedChange = {
                                if (it) selected.add(target) else selected.remove(target)
                            })
                            Column {
                                Text(person.summary())
                                if (previous != null) Text(
                                    stringResource(R.string.remote_members_original, previous.name, previous.device),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                    null -> Unit
                    }
                }
            }
        },
        confirmButton = {
            TextButton({
                if (chosenHost != null) {
                    open = false
                    confirm(RoomInvitation(chosenHost, people))
                }
            }, enabled = enabled && people.isNotEmpty()) { Text(stringResource(R.string.group_save)) }
        },
        dismissButton = { TextButton({ open = false }) { Text(stringResource(R.string.group_cancel)) } }
    )
}
