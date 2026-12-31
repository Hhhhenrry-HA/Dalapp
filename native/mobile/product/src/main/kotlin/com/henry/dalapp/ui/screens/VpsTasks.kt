package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.feature.chat.TaskEditorScreen
import com.henry.dalapp.feature.chat.taskOptions
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*
import java.text.DateFormat
import java.util.Date

private fun timestamp(time: Long) = DateFormat.getDateTimeInstance().format(Date(time))

internal fun Vps.tasks(after: Long? = null) {
    open(R.string.vps_tasks, {
        intent("plans") { put("after", after); put("limit", PLAN_PAGE) }
    }) { result ->
        val rows = result.jsonArray.map { it.jsonObject }
        Action(R.string.local_tasks_add) { createRemoteTask() }
        if (rows.isEmpty()) Text(stringResource(R.string.vps_empty))
        rows.forEach { plan ->
            val paused = plan.on("paused")
            val due = plan["due"]?.jsonPrimitive?.longOrNull
            val state = when {
                plan.on("needs_confirmation") -> stringResource(R.string.vps_needs_review)
                paused -> stringResource(R.string.vps_paused)
                due != null -> stringResource(R.string.vps_due, timestamp(due))
                else -> stringResource(R.string.vps_ended)
            }
            SectionCard(plan.string("title"), state) {
                Text(plan.string("instruction"))
                Text(plan.string("service") + " · " + plan.string("model"), style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.vps_history) { runs(plan.number("id")) }
                    Action(R.string.local_tasks_delete) {
                        confirm(R.string.local_tasks_delete, R.string.remote_task_delete, plan.string("title")) {
                            change {
                                requirePhoneActions()
                                intent("delete_plan") {
                                    put("id", plan.number("id"))
                                    put("revision", plan.number("revision"))
                                }
                            }
                        }
                    }
                    if (paused || due != null) {
                        val label = if (paused) R.string.vps_resume else R.string.vps_pause
                        Action(label) {
                            confirm(label, if (paused) R.string.vps_resume_info else R.string.vps_pause_info,
                                plan.string("title")) {
                                change {
                                    intent(if (paused) "resume_plan" else "pause") {
                                        put("id", plan.number("id")); put("revision", plan.number("revision"))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (rows.size == PLAN_PAGE) Action(R.string.vps_next) { tasks(rows.last().number("id")) }
    }
}

private fun Vps.createRemoteTask() {
    open(R.string.local_tasks_add, { requirePhoneActions(); intent("task_options") }, fullScreen = true) { result ->
        var options by remember(result) { mutableStateOf(result.jsonObject.taskOptions()) }
        TaskEditorScreen(
            original = null, options = options, assistant = options.people.singleOrNull()?.id,
            saving = !ready, failed = issue.takeIf { it != 0 },
            remoteDevice = label, onBack = { if (!busy) back {} },
            onCreateWorkspace = { target, name ->
                launch {
                    intent("project") { put("target", target); put("name", name) }
                    try {
                        options = intent("task_options").jsonObject.taskOptions()
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        throw HomeFailure("SPACE_SAVED")
                    }
                }
            }
        ) { edit ->
            change(up = true) { intent("save_plan") { put("edit", edit) } }
        }
    }
}

private const val PLAN_PAGE = 24
private const val RUN_PAGE = 5

private fun Vps.runs(id: Long, before: Long? = null) {
    open(R.string.vps_history, {
        intent("plan_runs") { put("id", id); put("before", before); put("limit", RUN_PAGE) }
    }) { result ->
        val runs = result.jsonArray.map { it.jsonObject }
        if (runs.isEmpty()) Text(stringResource(R.string.vps_empty))
        runs.forEach { run ->
            val outcome = when (run.string("outcome")) {
                "Active" -> R.string.vps_running
                "Approval" -> R.string.vps_approval
                "Suspended" -> R.string.vps_paused
                "Completed" -> R.string.vps_completed
                "Matched" -> R.string.vps_matched
                "Clear" -> R.string.vps_clear
                "Repeated" -> R.string.vps_repeated
                "Failed" -> R.string.vps_run_failed
                "Denied" -> R.string.vps_denied
                "Stopped" -> R.string.vps_stopped
                "Interrupted" -> R.string.vps_interrupted
                else -> R.string.vps_unknown
            }
            SectionCard(stringResource(outcome), stringResource(R.string.vps_run, run.number("run"))) {
                run.rows("batches").forEach { batch ->
                    val receipts = batch.rows("receipts")
                    val ok = receipts.count { (it["effect"] as? JsonObject)?.containsKey("Confirmed") == true }
                    val failed = receipts.count { (it["effect"] as? JsonObject)?.containsKey("Failed") == true }
                    Text(stringResource(R.string.vps_batch, batch.number("number"), ok, failed,
                        batch.rows("calls").size - ok - failed))
                }
                run.text("answer").takeIf { it.isNotEmpty() }?.let { Text(it) }
            }
        }
        if (runs.size == RUN_PAGE) Action(R.string.vps_next) { runs(id, runs.last().number("run")) }
    }
}

internal fun Vps.logs() {
    open(R.string.vps_logs, { call("logs") }) { result ->
        val events = result.jsonArray.map { it.jsonObject }
        if (events.isEmpty()) Text(stringResource(R.string.vps_empty))
        events.forEach { event ->
            val label = when (event.string("kind")) {
                "start" -> R.string.vps_start
                "stop" -> R.string.vps_stop
                "restart" -> R.string.vps_restart
                "exit" -> R.string.vps_exit
                else -> R.string.vps_event
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(timestamp(event.number("time")), Modifier.weight(1f))
                Text(stringResource(label))
                if (event.on("error")) Text(stringResource(R.string.vps_failed), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
