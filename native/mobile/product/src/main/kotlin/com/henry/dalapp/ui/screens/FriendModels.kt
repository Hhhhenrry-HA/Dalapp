package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.WireBindingSource
import com.henry.dalapp.contract.resident.WireHostFailure
import com.henry.dalapp.contract.resident.WireModelChoices
import com.henry.dalapp.contract.resident.WirePeerOperation
import com.henry.dalapp.contract.resident.WirePublishChoices
import com.henry.dalapp.contract.resident.WireTarget
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** The destination is fixed by the conversation. Selecting a model already
 * on it never transfers a key. Publishing a phone service is a separate consent. */
@Composable
internal fun FriendModels(ui: Vps, row: InboxRow, close: () -> Unit) {
    val host = checkNotNull(row.host)
    val target = checkNotNull(row.target)
    val scope = rememberCoroutineScope()
    var view by remember { mutableStateOf<WireModelChoices?>(null) }
    var services by remember { mutableStateOf<Map<String, WireBindingSource>>(emptyMap()) }
    var ask by remember { mutableStateOf<Pair<String, WireBindingSource>?>(null) }
    var issue by remember { mutableIntStateOf(0) }
    var hostFailure by remember { mutableStateOf<WireHostFailure?>(null) }
    var working by remember { mutableStateOf(false) }
    fun runAction(action: suspend () -> Unit) {
        if (working) return
        working = true
        issue = 0
        hostFailure = null
        scope.launch {
            try { action() }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                hostFailure = (failure as? HomeFailure)?.host
                issue = ui.connectionIssue(failure.bindingCode())
            }
            finally { working = false }
        }
    }
    suspend fun reload() {
        services = emptyMap()
        ui.inspectHost()
        val data = WirePublishChoices.read(ui.peer(WirePeerOperation.ModelChoices(target)))
        view = data.view
        services = data.sources
        data.failure?.let {
            hostFailure = it
            issue = ui.connectionIssue(it.code)
        }
    }
    LaunchedEffect(ui) { runAction { reload() } }
    val consent = ask
    if (consent != null) {
        val (key, source) = consent
        AlertDialog(onDismissRequest = { ask = null },
            title = { Text(stringResource(R.string.friend_share_title, source.name)) },
            text = { Text(stringResource(R.string.friend_share_detail, host.name.ifBlank { ui.id })) },
            confirmButton = { TextButton({
                ask = null
                runAction {
                    services = emptyMap()
                    ui.peer(WirePeerOperation.Publish(key, source))
                    reload()
                }
            }) { Text(stringResource(R.string.peer_enable)) } },
            dismissButton = { TextButton({ ask = null }) { Text(stringResource(android.R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = { if (!working) close() },
        title = { Text(stringResource(R.string.vps_choose_model)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (issue != 0) {
                    HostIssue(issue, hostFailure)
                    TextButton({ runAction { reload() } }) { Text(stringResource(R.string.hosted_chat_refresh)) }
                }
                view?.let { data ->
                    val current = data.selected
                    for (service in data.available) {
                        val provider = service.id
                        Text(provider, style = MaterialTheme.typography.labelLarge)
                        for (model in service.models) {
                            val name = model.name
                            val chosen = current?.service == provider && current.model.name == name
                            TextButton({
                                runAction {
                                    ui.chooseRemoteModel(target, data, service, name)
                                    close()
                                }
                            }, enabled = !working && !chosen) {
                                Text(if (chosen) stringResource(R.string.vps_selected, name) else name)
                            }
                        }
                    }
                    for (fault in data.faults) Text(stringResource(R.string.vps_provider_failed, fault.service))
                    if (services.isNotEmpty()) {
                        Text(stringResource(R.string.friend_phone_models), style = MaterialTheme.typography.labelLarge)
                        for ((key, source) in services) {
                            OutlinedButton({ ask = key to source }, enabled = !working) {
                                Text(source.name)
                            }
                        }
                    } else if (!working && data.available.isEmpty()) Text(stringResource(R.string.vps_no_models))
                }
            }
        },
        confirmButton = { TextButton({ close(); ui.providers() }, enabled = !working && view != null) {
            Text(stringResource(R.string.hosted_chat_providers))
        } },
        dismissButton = { TextButton(close, enabled = !working) { Text(stringResource(android.R.string.cancel)) } })
}
