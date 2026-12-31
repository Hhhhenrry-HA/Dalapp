package com.henry.dalapp

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.mobile.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@Composable
internal fun UpgradeGate(app: DalappApplication, content: @Composable () -> Unit) {
    val gate = app.handover
    var finished by remember { mutableStateOf(false) }
    var migrating by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var failure by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<JsonObject?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(attempt) {
        failure = 0
        result = null
        try {
            if (withContext(Dispatchers.IO) { gate.pending() }) {
                migrating = true
                app.resident.settings()
                result = withContext(Dispatchers.IO) { gate.result() }
                if (result == null && !gate.repairFailed) finished = true
            } else finished = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = when (e.bindingCode()) {
                "content", "missing", "invalid" -> R.string.upgrade37_invalid
                else -> R.string.upgrade37_retry
            }
        }
    }
    if (finished) {
        content()
        return
    }
    val data = result
    val problem = failure != 0
    if (!migrating && !problem) return
    val title = when {
        problem -> R.string.upgrade37_error
        gate.repairFailed -> R.string.upgrade39_incomplete
        data != null -> R.string.upgrade37_done
        else -> R.string.upgrade37_title
    }
    AlertDialog(onDismissRequest = {}, title = { Text(stringResource(title)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            when {
                problem -> Text(stringResource(failure))
                gate.repairFailed -> {
                    data?.forEach { (key, cause) ->
                        val section = when (key) {
                            "history" -> R.string.upgrade_part_history
                            "groups" -> R.string.upgrade_part_groups
                            "display" -> R.string.upgrade_part_display
                            "preferences" -> R.string.upgrade_part_preferences
                            "avatar" -> R.string.upgrade_part_avatar
                            "nickname" -> R.string.upgrade_part_nickname
                            "services" -> R.string.upgrade_part_services
                            "ssh" -> R.string.upgrade_part_ssh
                            "vps" -> R.string.upgrade_part_vps
                            "mcp" -> R.string.upgrade_part_mcp
                            "installations" -> R.string.upgrade_part_installations
                            "speech" -> R.string.upgrade_part_speech
                            "image" -> R.string.upgrade_part_image
                            "web" -> R.string.upgrade_part_web
                            else -> R.string.upgrade_part_other
                        }
                        val reason = when (cause.jsonPrimitive.content) {
                            "content" -> R.string.upgrade_cannot_read
                            "locked" -> R.string.upgrade_locked
                            else -> R.string.upgrade_storage
                        }
                        Text(stringResource(reason, stringResource(section)))
                    }
                    Text(stringResource(R.string.upgrade39_retry))
                }
                data != null -> {
                    data["summary"]?.jsonObject?.let { summary ->
                        Text(stringResource(R.string.upgrade37_count, summary.number("assistants"),
                            summary.number("questions"), summary.number("attachments"), summary.number("files")))
                        Text(stringResource(R.string.upgrade37_threads, summary.number("groups"), summary.number("drafts")))
                        val tasks = summary.number("tasks")
                        if (tasks > 0) Text(stringResource(R.string.upgrade37_tasks, tasks))
                        val unassigned = summary.number("tasks_without_owner")
                        if (unassigned > 0) Text(stringResource(R.string.upgrade37_unassigned, unassigned))
                    }
                    Text(stringResource(R.string.upgrade37_check))
                    val services = data.getValue("services").jsonArray
                    if (services.isNotEmpty()) Text(stringResource(R.string.upgrade37_keys,
                        services.joinToString("、") { it.jsonPrimitive.content }))
                }
                else -> {
                    LinearProgressIndicator()
                    Text(stringResource(R.string.upgrade37_work))
                }
            }
        }
    }, confirmButton = {
        if (problem) TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.upgrade37_again)) }
        else if (data != null || gate.repairFailed) TextButton(onClick = {
            scope.launch {
                try {
                    if (!gate.repairFailed) withContext(Dispatchers.IO) { gate.accept() }
                    finished = true
                } catch (_: java.io.IOException) {
                    failure = R.string.upgrade37_retry
                }
            }
        }) { Text(stringResource(R.string.upgrade37_continue)) }
    })
}
