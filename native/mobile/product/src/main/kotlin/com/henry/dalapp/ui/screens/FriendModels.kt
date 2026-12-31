package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
    var view by remember { mutableStateOf<JsonObject?>(null) }
    var services by remember { mutableStateOf<Map<String, JsonElement>>(emptyMap()) }
    var ask by remember { mutableStateOf<Pair<String, JsonObject>?>(null) }
    var issue by remember { mutableIntStateOf(0) }
    var working by remember { mutableStateOf(false) }
    fun runAction(action: suspend () -> Unit) {
        if (working) return
        working = true
        issue = 0
        scope.launch {
            try { action() }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { issue = ui.connectionIssue(failure.bindingCode()) }
            finally { working = false }
        }
    }
    suspend fun reload() {
        services = emptyMap()
        ui.checkPairedHost(host)
        val data = ui.intent("models") { put("target", target) }.jsonObject
        view = data
        val sources = ui.peer("sources").jsonObject
        val existing = data.rows("available").map { it.string("id") } + data.rows("faults").map { it.string("service") }
        services = sources.obj("active").filter { (key, source) ->
            source.jsonObject.on("model") && key !in sources.obj("published") && source.jsonObject.text("name") !in existing
        }
    }
    LaunchedEffect(ui) { runAction { reload() } }
    val consent = ask
    if (consent != null) {
        val (key, source) = consent
        AlertDialog(onDismissRequest = { ask = null },
            title = { Text(stringResource(R.string.friend_share_title, source.string("name"))) },
            text = { Text(stringResource(R.string.friend_share_detail, host.text("name").ifBlank { ui.id })) },
            confirmButton = { TextButton({
                ask = null
                runAction {
                    services = emptyMap()
                    ui.peer("publish") { put("key", key); put("seen", source) }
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
                    Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
                    TextButton({ runAction { reload() } }) { Text(stringResource(R.string.hosted_chat_refresh)) }
                }
                view?.let { data ->
                    val current = data["selected"] as? JsonObject
                    for (service in data.rows("available")) {
                        val provider = service.string("id")
                        Text(provider, style = MaterialTheme.typography.labelLarge)
                        for (model in service.rows("models")) {
                            val name = model.string("name")
                            val chosen = current?.string("service") == provider && current.obj("model").string("name") == name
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
                    for (fault in data.rows("faults")) Text(stringResource(R.string.vps_provider_failed, fault.string("service")))
                    if (services.isNotEmpty()) {
                        Text(stringResource(R.string.friend_phone_models), style = MaterialTheme.typography.labelLarge)
                        for ((key, source) in services) {
                            OutlinedButton({ ask = key to source.jsonObject }, enabled = !working) {
                                Text(source.jsonObject.string("name"))
                            }
                        }
                    } else if (!working && data.rows("available").isEmpty()) Text(stringResource(R.string.vps_no_models))
                }
            }
        },
        confirmButton = { TextButton({ close(); ui.providers() }, enabled = !working && view != null) {
            Text(stringResource(R.string.hosted_chat_providers))
        } },
        dismissButton = { TextButton(close, enabled = !working) { Text(stringResource(android.R.string.cancel)) } })
}
