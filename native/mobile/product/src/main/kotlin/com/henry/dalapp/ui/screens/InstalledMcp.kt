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
import com.henry.dalapp.contract.resident.WireCallOutcome
import com.henry.dalapp.contract.resident.WireDeviceCommand
import com.henry.dalapp.contract.resident.WireMcpSource
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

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
internal fun DeviceServices(devices: DeviceList, inbox: Inbox, update: (McpInstall) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
        devices.Status()
        devices.services.forEach { row ->
            val item = row.item
            val id = item.id
            val plan = row.plan
            val tools = row.tools
            val grants = row.grant.toSet()
            val running = row.running
            val available = row.available
            val needsCheck = row.needs_check
            key(id, item.revision) {
                var dialog by remember { mutableStateOf<Action?>(null) }
                var selection by remember { mutableStateOf(grants) }
                val revision = item.revision
                fun execute(operation: WireDeviceCommand) {
                    dialog = null
                    devices.manageMcp(operation)
                }
                val status = if (available && needsCheck) stringResource(R.string.ext_ssh_verify_pending)
                    else toolStatus(row.status, row.authorized)
                SectionCard(item.name, status) {
                    if (plan != null) {
                        Text(plan.account, style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.ext_ssh_program, plan.`package`, plan.version, plan.entry))
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (running) TextButton(enabled = !devices.busy, onClick = { execute(WireDeviceCommand.Stop(id, revision)) }) {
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
                                Text(plan.account)
                                Text(stringResource(R.string.ext_ssh_program, plan.`package`, plan.version, plan.entry))
                            }
                            Text(stringResource(R.string.ext_ssh_location, id), style = MaterialTheme.typography.bodySmall)
                            when (active) {
                                Action.Verify -> {
                                    val details = checkNotNull(plan)
                                    Text(details.pin, style = MaterialTheme.typography.labelSmall)
                                    Text(stringResource(R.string.ext_ssh_parameters, details.arguments.text()))
                                    Text(stringResource(R.string.ext_ssh_verify_note))
                                }
                                Action.Start -> {
                                    Text(stringResource(R.string.ext_ssh_parameters, checkNotNull(plan).arguments.text()))
                                    Text(stringResource(R.string.ext_ssh_warning), color = MaterialTheme.colorScheme.error)
                                    Text(stringResource(R.string.ext_ssh_once))
                                }
                                Action.Access -> {
                                    Text(stringResource(R.string.ext_ssh_access))
                                    Text(stringResource(R.string.ext_ssh_tools, checkNotNull(tools).joinToString("、")))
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
                                    Text(details.pin, style = MaterialTheme.typography.labelSmall)
                                    Text(stringResource(R.string.ext_ssh_parameters, details.arguments.text()))
                                    if (available && !needsCheck) TextButton(onClick = {
                                        dialog = null
                                        update(McpInstall(
                                            WireMcpSource.Package(item.name, details.`package`, "latest", details.arguments),
                                            account = details.account, installed = InstalledMcp(id, details.version)))
                                    }) { Text(stringResource(R.string.ext_ssh_update)) }
                                    Text(stringResource(R.string.ext_ssh_record), style = MaterialTheme.typography.titleSmall)
                                    if (row.log.isEmpty()) Text(stringResource(R.string.ext_ssh_no_record))
                                    row.log.asReversed().forEach { record ->
                                        Text(record.tool + " · " + stringResource(when (record.outcome) {
                                            WireCallOutcome.Ok -> R.string.ext_ssh_ok
                                            WireCallOutcome.Unsent -> R.string.ext_ssh_unsent
                                            WireCallOutcome.Failed -> R.string.ext_ssh_failed_call
                                            WireCallOutcome.Unknown -> R.string.ext_ssh_unknown_call
                                        }))
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(enabled = !devices.busy, onClick = {
                            when (active) {
                                Action.Verify -> execute(WireDeviceCommand.Verify(id, revision))
                                Action.Start -> execute(WireDeviceCommand.Start(id, revision))
                                Action.Access -> execute(WireDeviceCommand.Grant(id, revision, selection.toList()))
                                Action.Info -> dialog = null
                                Action.Remove -> execute(WireDeviceCommand.Uninstall(id, revision))
                                Action.Forget -> execute(WireDeviceCommand.Forget(id, revision))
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

/** Arguments as the owner typed them: a JSON array of strings. */
internal fun List<String>.text() = JsonArray(map(::JsonPrimitive)).toString()
