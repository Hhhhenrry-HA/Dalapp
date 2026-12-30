package com.henry.dalapp.integration

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.SectionCard
import com.henry.dalapp.ui.screens.InboxRow
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@Composable
internal fun WorkspaceAccessSettings(resident: AndroidResident, rows: List<InboxRow>) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf<JsonObject?>(null) }
    var choices by remember { mutableStateOf<List<JsonObject>?>(null) }
    var ready by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }

    fun load(choose: Boolean = false) {
        if (busy) return
        busy = true
        error = 0
        scope.launch {
            try {
                val (active, roster) = resident.read {
                    val grant = activeWorkspaceGrant()
                    grant to if (grant == null && choose) systemDocuments("choices").jsonArray.map { it.jsonObject } else null
                }
                current = active
                choices = roster
                ready = true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                ready = false
                choices = null
                error = R.string.workspace_grant_load_failed
            } finally { busy = false }
        }
    }
    LifecycleResumeEffect(resident) {
        load(choices != null)
        onPauseOrDispose { }
    }

    fun change(choice: JsonObject?) {
        if (busy) return
        val grant = current
        busy = true
        error = 0
        scope.launch {
            try {
                val (next, refreshed) = resident.change {
                    val result = if (choice == null) {
                        systemDocuments("revoke") { put("token", checkNotNull(grant).string("token")) }
                        null
                    } else systemDocuments("grant") { put("space", choice.getValue("space")) }.jsonObject
                    result to context.notifyWorkspaceRoots(revoked = choice == null)
                }
                current = next
                if (!refreshed) error = R.string.workspace_roots_refresh_failed
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                error = if (choice == null) R.string.integration_workspace_revoke_failed else R.string.integration_workspace_share_failed
                ready = false
            } finally {
                choices = null
                busy = false
            }
        }
    }

    @Composable fun label(item: JsonObject, showProject: Boolean): String {
        val name = item.string("friend")
        val repeated = rows.count { !it.group && it.name == name } > 1
        val space = item.getValue("space").jsonObject
        val title = if (repeated) stringResource(R.string.integration_incoming_target_label,
            name, space.getValue("target").jsonObject.string("assistant")) else name
        val project = if (showProject) stringResource(R.string.integration_incoming_target_label,
            item.string("name"), space.string("project")) else item.string("name")
        return stringResource(R.string.integration_incoming_target_label, title, project)
    }

    SectionCard(stringResource(R.string.integration_workspace_access), stringResource(R.string.integration_workspace_access_hint)) {
        val grant = current
        when {
            busy -> Text(stringResource(if (ready) R.string.integration_workspace_working else R.string.integration_workspace_loading))
            !ready -> if (error != 0) TextButton({ load() }) { Text(stringResource(R.string.integration_capture_retry)) }
            grant == null -> {
                Text(stringResource(R.string.integration_workspace_not_shared))
                TextButton({ load(choose = true) }) { Text(stringResource(R.string.integration_workspace_choose_shared)) }
            }
            else -> {
                Text(stringResource(R.string.integration_workspace_shared, label(grant, showProject = true)))
                TextButton({ change(null) }) { Text(stringResource(R.string.integration_workspace_revoke)) }
            }
        }
        if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
    }

    val options = choices ?: return
    fun JsonObject.projectLabel() = getValue("space").jsonObject.getValue("target") to string("name").trim().lowercase()
    val counts = remember(options) { options.groupingBy { it.projectLabel() }.eachCount() }
    var selected by remember(options) { mutableStateOf<JsonObject?>(null) }
    fun dismiss() { if (!busy) choices = null }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(stringResource(R.string.integration_workspace_choose_shared)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.integration_workspace_share_confirm), style = MaterialTheme.typography.bodySmall)
                if (options.isEmpty()) Text(stringResource(R.string.integration_workspace_none))
                Column(Modifier.selectableGroup()) {
                    for (option in options) {
                        val chosen = option == selected
                        Row(Modifier.fillMaxWidth().selectable(chosen, enabled = !busy, role = Role.RadioButton) {
                            selected = option
                        }.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = chosen, onClick = null, enabled = !busy)
                            Text(label(option, showProject = counts.getValue(option.projectLabel()) > 1))
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(::dismiss, enabled = !busy) { Text(stringResource(android.R.string.cancel)) } },
        confirmButton = {
            Button({ selected?.let(::change) }, enabled = !busy && selected != null) {
                Text(stringResource(if (busy) R.string.integration_workspace_working else R.string.integration_workspace_allow))
            }
        },
    )
}
