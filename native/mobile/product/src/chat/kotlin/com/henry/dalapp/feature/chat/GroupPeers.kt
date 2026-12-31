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
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.screens.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal data class RoomInvitation(val host: JsonObject, val members: List<JsonObject>)

/** Window state only. Rust owns membership, delivery receipts and the two journals. */
internal class GroupPeers(private val devices: DeviceList, private val scope: CoroutineScope) {
    private val local = Vps(devices, null, scope)
    private val gate = Mutex()
    private var link by mutableStateOf<JsonObject?>(null)
    private var selected by mutableStateOf<RoomInvitation?>(null)
    private var server: Vps? = null
    private var lastPost: Long? = null
    private var failure by mutableStateOf<String?>(null)
    val needsConfirmation get() = failure == "ROSTER"
    val problem get() = when {
        needsConfirmation -> R.string.remote_members_changed
        failure != null -> vpsIssue(failure)
        else -> 0
    }
    var wake by mutableIntStateOf(0)
        private set
    val linked get() = link?.on("direct") == true
    val memberCount get() = (link?.get("members") as? JsonArray)?.size ?: 0
    val waiting get() = link?.on("pending") == true
    val ongoing get() = linked && when (failure) {
        null, "busy", "BUSY", "connection", "UNCONFIRMED", "unconfirmed", "io" -> true
        else -> false
    }
    val host get() = link?.obj("host")
    val chosen get() = selected

    private fun unique(contact: JsonObject) =
        "vps:${link?.string("id")}:${contact.obj("target").string("assistant")}"

    val participants get() = selected?.let { selection ->
        selection.members.map { contact ->
            GroupMember(unique(contact), contact.string("name"), selection.host.string("id"))
        }
    }.orEmpty()

    suspend fun devices() = local.guest("list").jsonObject.rows("hosts")
    suspend fun choices(host: JsonObject) = Vps(devices, host, scope).pairedPeople(host).map { it.jsonObject }
    fun retry() { wake++ }

    private suspend fun binding(room: Long) {
        val result = local.peer("room_link") { put("room", room) } as? JsonObject
        if (link?.get("id") != result?.get("id") || host != result?.obj("host")) {
            selected = null
            server = null
            lastPost = null
        }
        link = result
    }

    /** Only the user's confirmation sends the roster; ordinary refresh is read/sync only. */
    suspend fun invite(shown: GroupHeader, invite: RoomInvitation) = gate.withLock {
        val connection = Vps(devices, invite.host, scope)
        val choices = connection.pairedPeople(invite.host)
        val targets = invite.members.map { it.obj("target") }
        if (!choices.map { it.jsonObject.obj("target") }.containsAll(targets)) throw HomeFailure("ROSTER")
        connection.peer("invite_room") {
            link?.let { put("id", it.string("id")) }
            put("room", shown.room)
            put("revision", shown.revision)
            put("members", JsonArray(targets))
        }
        retry()
    }

    suspend fun disconnect(room: Long, deleted: Boolean = false) = gate.withLock {
        if (deleted) binding(room)
        val bound = link ?: return@withLock
        local.peer("room_link") { put("room", room); put("forget", bound.string("id")) }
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
            val device = pair.obj("host")
            val connection = server ?: Vps(devices, device, scope).also { vps ->
                val ids = pair.getValue("members").jsonArray
                val people = vps.pairedPeople(device).map { it.jsonObject }
                    .filter { it.obj("target").getValue("assistant") in ids }
                if (people.size != ids.size) throw HomeFailure("ROSTER")
                selected = RoomInvitation(device, people)
                server = vps
            }
            if (pair.number("revision") != shown.revision) throw HomeFailure("ROSTER")
            val response = connection.peer("room") { put("id", pair.string("id")) }.jsonObject
            val newest = response.rows("posts").lastOrNull()?.number("id")
            val changed = newest != lastPost
            lastPost = newest
            if (waiting) binding(shown.room)
            failure = null
            changed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.bindingCode() ?: "UNCONFIRMED"
            server = null
            false
        }
    }

    suspend fun post(shown: GroupHeader, input: JsonObject, recipients: List<String>) = gate.withLock {
        val pair = link ?: throw HomeFailure("ROSTER")
        val connection = server ?: throw HomeFailure("ROSTER")
        val targets = recipients.map { id ->
            selected?.members?.singleOrNull { unique(it) == id }?.obj("target") ?: throw HomeFailure("ROSTER")
        }
        connection.peer("room_post") {
            put("id", pair.string("id"))
            put("room", shown.room)
            put("revision", shown.revision)
            put("input", input)
            put("mentions", JsonArray(targets))
        }
        link = JsonObject(pair + ("pending" to JsonPrimitive(true)))
    }
}

@Composable
internal fun rememberGroupPeers(resident: AndroidResident, room: Long?): GroupPeers {
    val devices = rememberDevices(resident, load = false)
    val scope = rememberCoroutineScope()
    return remember(devices, room) { GroupPeers(devices, scope) }
}

@Composable
internal fun InviteVpsFriends(
    peers: GroupPeers,
    enabled: Boolean,
    initial: RoomInvitation?,
    former: List<FormerMember> = emptyList(),
    confirm: (RoomInvitation) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    TextButton({ open = true }, enabled = enabled) {
        Text(stringResource(if (peers.linked) R.string.remote_members_edit else R.string.remote_members_invite))
    }
    if (!open) return
    var host by remember { mutableStateOf(initial?.host ?: peers.host) }
    val selected = remember { mutableStateListOf<JsonObject>().apply { addAll(initial?.members.orEmpty().map { it.obj("target") }) } }
    var choices by remember(host) { mutableStateOf<List<JsonObject>?>(null) }
    var issue by remember(host) { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    val chosenHost = host
    LaunchedEffect(chosenHost, refresh) {
        issue = 0
        try {
            choices = if (chosenHost == null) peers.devices() else peers.choices(chosenHost)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = vpsIssue(e.bindingCode())
        }
    }
    val people = if (chosenHost == null) emptyList() else choices.orEmpty().filter { it.obj("target") in selected }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.remote_members_invite)) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (chosenHost != null) {
                    Text(chosenHost.string("id"), style = MaterialTheme.typography.titleSmall)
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
                    choices.isNullOrEmpty() -> Text(stringResource(if (chosenHost == null) R.string.remote_no_hosts else R.string.remote_no_people))
                    chosenHost == null -> choices.orEmpty().forEach { item ->
                        OutlinedButton({ host = item }, modifier = Modifier.fillMaxWidth()) { Text(item.string("id")) }
                    }
                    else -> choices.orEmpty().forEach { person ->
                        val target = person.obj("target")
                        val previous = former.singleOrNull { entry ->
                            entry.server == target.string("home") && entry.assistant == target.string("assistant")
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(target in selected, onCheckedChange = {
                                if (it) selected.add(target) else selected.remove(target)
                            })
                            Column {
                                Text(person.summary())
                                if (previous != null) Text(
                                    stringResource(R.string.remote_members_original, previous.member.name, previous.member.device),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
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
