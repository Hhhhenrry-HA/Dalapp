package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private enum class Action(val label: Int, val title: Int = label) {
    Verify(R.string.ext_ssh_verify, R.string.ext_ssh_verify_title),
    Start(R.string.ext_ssh_start, R.string.ext_ssh_start_title),
    Access(R.string.ext_grant),
    Remove(R.string.ext_ssh_uninstall, R.string.ext_ssh_uninstall_title),
    Forget(R.string.ext_ssh_forget),
    Info(R.string.ext_ssh_detail)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeviceServices(devices: DeviceList, inbox: Inbox, update: (JsonObject) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
        devices.Status()
        devices.services.forEach { row ->
            val item = row.getValue("item").jsonObject
            val id = item.string("id")
            val plan = row["plan"] as? JsonObject
            val tools = row["tools"] as? JsonArray
            val grants = row.getValue("grant").jsonArray.map { it.jsonPrimitive.content }.toSet()
            val running = row.flag("running")
            val available = row.flag("available")
            val needsCheck = row.flag("needs_check")
            key(id, item.number("revision")) {
                var dialog by remember { mutableStateOf<Action?>(null) }
                var selection by remember { mutableStateOf(grants) }
                fun execute(operation: String) {
                    val selected = selection
                    dialog = null
                    devices.request(operation, {
                        put("id", id)
                        put("revision", item.number("revision"))
                        if (operation == "grant") putJsonArray("grant") { selected.forEach { add(it) } }
                    })
                }
                val status = if (available && needsCheck) stringResource(R.string.ext_ssh_verify_pending) else row.toolStatus()
                SectionCard(item.string("name"), status) {
                    if (plan != null) {
                        Text(plan.string("account"), style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.ext_ssh_program, plan.string("package"), plan.string("version"), plan.string("entry")))
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (running) TextButton(enabled = !devices.busy, onClick = { execute("stop") }) {
                            Text(stringResource(R.string.ext_ssh_stop))
                        }
                        val actions = buildList {
                            if (!running) add(if (available) Action.Remove else Action.Forget)
                            if (plan != null) add(Action.Info)
                            if (available) add(when {
                                needsCheck -> Action.Verify
                                running -> Action.Access
                                else -> Action.Start
                            })
                        }
                        actions.forEach { action ->
                            TextButton(enabled = !devices.busy, onClick = { dialog = action; selection = grants }) {
                                Text(stringResource(action.label))
                            }
                        }
                    }
                }
                val active = dialog
                if (active != null) AlertDialog(onDismissRequest = { dialog = null },
                    title = { Text(stringResource(active.title)) },
                    text = {
                        DalappDialogBody {
                            if (plan != null) {
                                Text(plan.string("account"))
                                Text(stringResource(R.string.ext_ssh_program, plan.string("package"), plan.string("version"), plan.string("entry")))
                            }
                            Text(stringResource(R.string.ext_ssh_location, id), style = MaterialTheme.typography.bodySmall)
                            when (active) {
                                Action.Verify -> {
                                    val details = checkNotNull(plan)
                                    Text(details.string("pin"), style = MaterialTheme.typography.labelSmall)
                                    Text(stringResource(R.string.ext_ssh_parameters, details.getValue("arguments").toString()))
                                    Text(stringResource(R.string.ext_ssh_verify_note))
                                }
                                Action.Start -> {
                                    Text(stringResource(R.string.ext_ssh_parameters, checkNotNull(plan).getValue("arguments").toString()))
                                    Text(stringResource(R.string.ext_ssh_warning), color = MaterialTheme.colorScheme.error)
                                    Text(stringResource(R.string.ext_ssh_once))
                                }
                                Action.Access -> {
                                    Text(stringResource(R.string.ext_ssh_access))
                                    Text(stringResource(R.string.ext_ssh_tools, checkNotNull(tools).joinToString("、") { it.jsonPrimitive.content }))
                                    if (inbox.friends.isEmpty()) Text(stringResource(R.string.ext_ssh_empty_contacts))
                                    inbox.friends.forEach { friend ->
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(friend.name + " · " + friend.key.takeLast(6), Modifier.weight(1f))
                                            Checkbox(friend.key in selection, { allow ->
                                                selection = if (allow) selection + friend.key else selection - friend.key
                                            })
                                        }
                                    }
                                }
                                Action.Remove -> {
                                    Text(stringResource(R.string.ext_ssh_delete))
                                    TextButton(onClick = { dialog = Action.Forget }) { Text(stringResource(R.string.ext_ssh_forget)) }
                                }
                                Action.Forget -> Text(stringResource(R.string.ext_ssh_forget_note))
                                Action.Info -> {
                                    val details = checkNotNull(plan)
                                    Text(details.string("pin"), style = MaterialTheme.typography.labelSmall)
                                    Text(stringResource(R.string.ext_ssh_parameters, details.getValue("arguments").toString()))
                                    if (available && !needsCheck) TextButton(onClick = {
                                        dialog = null
                                        update(buildJsonObject {
                                            put("package", details.string("package"))
                                            put("account", details.string("account"))
                                            put("installed", details.string("version"))
                                            put("version", "latest")
                                            put("arguments", details.getValue("arguments"))
                                        })
                                    }) { Text(stringResource(R.string.ext_ssh_update)) }
                                    Text(stringResource(R.string.ext_ssh_record), style = MaterialTheme.typography.titleSmall)
                                    val log = (row["log"] as? JsonArray).orEmpty()
                                    if (log.isEmpty()) Text(stringResource(R.string.ext_ssh_no_record))
                                    log.asReversed().forEach {
                                        val record = it.jsonObject
                                        Text(record.string("tool") + " · " + stringResource(when (record.string("outcome")) {
                                            "ok" -> R.string.ext_ssh_ok
                                            "unsent" -> R.string.ext_ssh_unsent
                                            "failed" -> R.string.ext_ssh_failed_call
                                            else -> R.string.ext_ssh_unknown_call
                                        }))
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(enabled = !devices.busy, onClick = {
                            when (active) {
                                Action.Verify -> execute("verify")
                                Action.Start -> execute("start")
                                Action.Access -> execute("grant")
                                Action.Info -> dialog = null
                                Action.Remove -> execute("uninstall")
                                Action.Forget -> execute("forget")
                            }
                        }) {
                            Text(stringResource(when (active) {
                                Action.Info -> android.R.string.ok
                                Action.Access -> R.string.ext_save
                                else -> active.label
                            }))
                        }
                    },
                    dismissButton = { if (active != Action.Info) TextButton(onClick = { dialog = null }) {
                        Text(stringResource(android.R.string.cancel))
                    } }
                )
            }
        }
    }
}
