package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

private class Parcel(val name: String, val data: WireTransferSource)

internal fun Vps.transfer() {
    open(R.string.peer_files, { JsonNull }) {
        Text(stringResource(R.string.peer_files_tip))
        Menu(R.string.peer_out) { selectDevice(false, null) }
        Menu(R.string.peer_in) { selectDevice(true, null) }
    }
}

internal fun Vps.delivery(remote: Boolean, target: WireTarget, run: Long, audience: WireAudience) {
    open(R.string.peer_output, {
        WireReply.read(readAt(remote, Command.Released(target, run, audience)))
    }) { reply ->
        val parts = reply.parts
        if (parts.none { it is WirePart.File }) Text(stringResource(R.string.peer_no_files))
        parts.forEachIndexed { index, item ->
            val file = (item as? WirePart.File)?.value ?: return@forEachIndexed
            val name = file.path.substringAfterLast('/')
            SectionCard(name, file.path) {
                Action(if (remote) R.string.peer_in else R.string.peer_out) {
                    selectDevice(!remote, Parcel(name, WireTransferSource.Released(
                        target, reply, index
                    )))
                }
            }
        }
    }
}

private fun Vps.selectDevice(remote: Boolean, parcel: Parcel?) {
    open(if (parcel == null) R.string.peer_source else R.string.peer_destination, { people(remote) }) { result ->
        Text(stringResource(if (remote) remoteLabel else R.string.peer_phone))
        if (result.isEmpty()) Text(stringResource(R.string.vps_empty))
        result.forEach { row ->
            OutlinedButton(onClick = { selectSpace(remote, row, parcel) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                Text(row.summary())
            }
        }
    }
}

private fun Vps.selectSpace(remote: Boolean, row: WireContactRow, parcel: Parcel?) {
    val target = row.target
    open(R.string.vps_spaces, {
        projectPermissions(target, readAt(remote, Command.ProjectPermissions(target, destination = parcel != null)))
    }) { spaces ->
        Text(row.summary())
        if (spaces.isEmpty()) Text(stringResource(R.string.peer_no_space))
        spaces.forEach { permission ->
            OutlinedButton(enabled = ready, modifier = Modifier.fillMaxWidth(), onClick = {
                pick(remote, permission.space, row.name + " · " + permission.name, parcel)
            }) { Text(permission.name) }
        }
    }
}

private fun Vps.pick(remote: Boolean, space: WireWorkspace, label: String, parcel: Parcel?,
    path: String = "", offset: Int = 0) {
    open(if (parcel == null) R.string.peer_source else R.string.peer_destination, {
        readAt(remote, Command.Workspace(space, WireWorkspaceAction.List(path, "", offset)))
    }) { result ->
        val listing = WireFolderListing.read(result)
        val entries = listing.entries
        SectionCard(label, path.ifEmpty { "/" }) {
            Text(stringResource(if (remote) remoteLabel else R.string.peer_phone))
            if (parcel != null) {
                var name by remember { mutableStateOf(parcel.name) }
                var delivered by remember { mutableStateOf<String?>(null) }
                if (delivered == null) {
                    PlainField(stringResource(R.string.vps_filename), name) { name = it }
                    val previewName = workspaceNames.checkedName(WireWorkspaceNaming.Child(listing.directory.path), name)
                    previewName.Feedback()
                    val checked = previewName.value
                    Action(R.string.peer_copy, checked != null) {
                        val file = checkNotNull(checked)
                        confirm(R.string.peer_copy, R.string.peer_copy_tip, listOf(label, path, file).joinToString(" / ")) {
                            launch {
                                val receipt = peer(WirePeerOperation.Transfer(
                                    !remote, parcel.data, space, listing.directory, file
                                ))
                                delivered = WireFileVersion.read(receipt).path
                            }
                        }
                    }
                }
                delivered?.let { Text(stringResource(R.string.peer_delivered, it)) }
            }
            if (entries.isEmpty()) Text(stringResource(R.string.vps_empty))
        }
        entries.forEach { entry ->
            val key = entry.key
            val full = entry.path
            val name = entry.name
            if (entry.directory) {
                OutlinedButton(onClick = { pick(remote, space, label, parcel, full) }, enabled = ready) {
                    Text(name + "/")
                }
            } else if (parcel == null) {
                OutlinedButton(onClick = {
                    selectDevice(!remote, Parcel(name, WireTransferSource.Workspace(space, key)))
                }, enabled = ready) { Text(name) }
            } else Text(name)
        }
        val next = listing.next
        if (next != null) Action(R.string.vps_next) { pick(remote, space, label, parcel, path, next) }
    }
}
