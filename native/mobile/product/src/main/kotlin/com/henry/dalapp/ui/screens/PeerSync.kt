package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.WireBindingState
import com.henry.dalapp.contract.resident.WireContactRow
import com.henry.dalapp.contract.resident.WirePeerOperation
import com.henry.dalapp.contract.resident.WireSyncCopy
import com.henry.dalapp.contract.resident.WireSyncKind
import com.henry.dalapp.contract.resident.WireSyncState
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*

import androidx.compose.foundation.text.selection.SelectionContainer

private val scopes = mapOf(
    WireSyncKind.Memory to R.string.peer_memory,
    WireSyncKind.Profile to R.string.peer_profile,
    WireSyncKind.Skills to R.string.vps_skills,
    WireSyncKind.Compression to R.string.peer_compression,
)

internal fun Vps.syncSettings() {
    open(R.string.peer_sync, { peer(WirePeerOperation.Settings) }) { result ->
        val config = WireSyncState.read(result)
        SectionCard(stringResource(R.string.peer_auto), stringResource(R.string.peer_scope_tip)) {
            scopes.forEach { (kind, label) ->
                val included = kind in config.scope
                val title = stringResource(label)
                Row {
                    Switch(included, { next ->
                        confirm(if (next) R.string.peer_enable else R.string.peer_disable,
                            if (next) R.string.peer_scope_tip else R.string.peer_disable_tip, title) {
                            change { peer(WirePeerOperation.Scope(kind, next)) }
                        }
                    }, enabled = ready)
                    Text(title, Modifier.padding(12.dp))
                }
            }
        }
        Menu(R.string.peer_bindings) { sources() }
        Menu(R.string.peer_now) {
            open(R.string.peer_now, { WireSyncState.read(peer(WirePeerOperation.Sync)) }) { SyncResult(it) }
        }
    }
}

@Composable
internal fun Vps.SyncResult(state: WireSyncState) {
    val count = state.changed
    if (count > 0 || page.title == R.string.peer_now) Text(stringResource(R.string.peer_count, count))
    state.binding_failure?.let { problem ->
        SectionCard(stringResource(R.string.peer_bindings)) {
            HostIssue(connectionIssue(problem.code), problem)
            Action(R.string.vps_recheck) { sources() }
        }
    }
    state.conflicts.forEach { item ->
        val kind = item.kind
        val title = if (kind in listOf(WireSyncKind.Profile, WireSyncKind.Compression)) stringResource(scopes.getValue(kind)) else item.name
        SectionCard(title, stringResource(R.string.peer_conflict)) {
            for (phone in listOf(true, false)) {
                val value = if (phone) item.phone else item.server
                Text(stringResource(if (phone) R.string.peer_phone else remoteLabel),
                    style = MaterialTheme.typography.labelLarge)
                val preview = when (value) {
                    WireSyncCopy.Absent -> stringResource(R.string.peer_absent)
                    is WireSyncCopy.Compression -> stringResource(R.string.peer_percent, value.percent, value.record.orEmpty())
                    is WireSyncCopy.Text -> value.text
                }
                SelectionContainer { Text(preview) }
                if (phone || item.server_choice) {
                    val label = if (phone) R.string.peer_use_phone else R.string.peer_use_server
                    Action(label) {
                        confirm(label, if (value == WireSyncCopy.Absent) R.string.peer_delete_tip else R.string.peer_resolve_tip, title) {
                            change {
                                peer(WirePeerOperation.Resolve(kind, item.version, phone))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun Vps.sources() {
    open(R.string.peer_bindings, {
        val state = WireBindingState.read(peer(WirePeerOperation.Sources))
        state to people(true)
    }) { (state, targets) ->
        val publishTip = if (windows) R.string.pc_publish else R.string.peer_publish_tip
        Text(stringResource(publishTip))
        state.published.forEach { (key, binding) ->
            val name = binding.source.name
            val assistant = binding.target?.let { target -> targets.find { it.target == target } }
            SectionCard(name, assistant?.summary() ?: stringResource(R.string.peer_published)) {
                Action(R.string.peer_recall) {
                    confirm(R.string.peer_recall, R.string.peer_recall_tip, name) {
                        change { peer(WirePeerOperation.Withdraw(key, binding)) }
                    }
                }
            }
        }
        state.available.forEach { (key, source) ->
            val name = source.name
            val model = source.model
            var target by remember(key) { mutableStateOf<WireContactRow?>(null) }
            SectionCard(name, stringResource(if (model) R.string.vps_providers else R.string.peer_pick)) {
                if (!model) targets.forEach { row ->
                    PeerChoice(row.summary(), target == row, ready) { target = row }
                }
                Action(R.string.peer_enable, model || target != null) {
                    confirm(R.string.peer_enable, publishTip, name) {
                        change {
                            peer(WirePeerOperation.Publish(key, source,
                                target?.target))
                        }
                    }
                }
            }
        }
    }
}
