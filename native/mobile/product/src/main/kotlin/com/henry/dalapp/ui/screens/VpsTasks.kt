package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.HostMethod
import com.henry.dalapp.contract.resident.WirePlanEdit
import com.henry.dalapp.contract.resident.WirePlanRow
import com.henry.dalapp.contract.resident.WirePlanState
import com.henry.dalapp.contract.resident.WirePlanToggle
import com.henry.dalapp.contract.resident.WireRunRow
import com.henry.dalapp.contract.resident.WireServiceEvent
import com.henry.dalapp.contract.resident.WireServiceEventKind
import com.henry.dalapp.contract.resident.WireTaskOutcome
import com.henry.dalapp.contract.resident.WireTarget
import com.henry.dalapp.contract.resident.WireTaskChoices
import com.henry.dalapp.feature.chat.TaskEditorScreen
import com.henry.dalapp.feature.chat.TaskOptions
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*
import java.text.DateFormat
import java.util.Date

private fun timestamp(time: Long) = DateFormat.getDateTimeInstance().format(Date(time))

internal fun Vps.tasks(after: Long? = null) {
    open(R.string.vps_tasks, {
        intent(Command.Plans(after, PLAN_PAGE))
    }) { result ->
        val rows = result.jsonArray.map(WirePlanRow::read)
        Action(R.string.local_tasks_add) { createRemoteTask() }
        if (rows.isEmpty()) Text(stringResource(R.string.vps_empty))
        rows.forEach { plan ->
            val state = when (val s = plan.state) {
                WirePlanState.Review -> stringResource(R.string.vps_needs_review)
                WirePlanState.Paused -> stringResource(R.string.vps_paused)
                is WirePlanState.Due -> stringResource(R.string.vps_due, timestamp(s.at))
                WirePlanState.Ended -> stringResource(R.string.vps_ended)
            }
            SectionCard(plan.title, state) {
                Text(plan.instruction)
                Text(plan.service + " · " + plan.model, style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.vps_history) { runs(plan.id) }
                    Action(R.string.local_tasks_delete) {
                        confirm(R.string.local_tasks_delete, R.string.remote_task_delete, plan.title) {
                            change { intent(Command.DeletePlan(plan.id, plan.revision)) }
                        }
                    }
                    plan.toggle?.let { toggle ->
                        val resume = toggle == WirePlanToggle.Resume
                        val label = if (resume) R.string.vps_resume else R.string.vps_pause
                        Action(label) {
                            confirm(label, if (resume) R.string.vps_resume_info else R.string.vps_pause_info, plan.title) {
                                change {
                                    intent(if (resume) Command.ResumePlan(plan.id, plan.revision)
                                        else Command.Pause(plan.id, plan.revision))
                                }
                            }
                        }
                    }
                }
            }
        }
        if (rows.size == PLAN_PAGE) Action(R.string.vps_next) { tasks(rows.last().id) }
    }
}

private fun Vps.createRemoteTask() {
    open(R.string.local_tasks_add, { intent(Command.TaskOptions) }, fullScreen = true) { result ->
        var options by remember(result) { mutableStateOf(TaskOptions(WireTaskChoices.read(result))) }
        TaskEditorScreen(
            original = null, options = options, assistant = options.choices.people.singleOrNull()?.target?.assistant,
            saving = !ready, failed = issue.takeIf { it != 0 },
            remoteDevice = label, onBack = { backToParent() },
            onCreateWorkspace = { target, name ->
                launch {
                    intent(Command.Project(target, name))
                    try {
                        options = TaskOptions(WireTaskChoices.read(intent(Command.TaskOptions)))
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        throw HomeFailure("SPACE_SAVED")
                    }
                }
            }
        ) { edit ->
            change(up = true) { intent(Command.SavePlan(edit)) }
        }
    }
}

private const val PLAN_PAGE = 24
private const val RUN_PAGE = 5

private fun Vps.runs(id: Long, before: Long? = null) {
    open(R.string.vps_history, {
        intent(Command.PlanRuns(id, before, RUN_PAGE))
    }) { result ->
        val runs = result.jsonArray.map(WireRunRow::read)
        if (runs.isEmpty()) Text(stringResource(R.string.vps_empty))
        runs.forEach { run ->
            val outcome = when (run.outcome) {
                WireTaskOutcome.Active -> R.string.vps_running
                WireTaskOutcome.Baseline -> R.string.resident_release_first
                WireTaskOutcome.Approval -> R.string.vps_approval
                WireTaskOutcome.Suspended -> R.string.vps_paused
                WireTaskOutcome.Completed -> R.string.vps_completed
                WireTaskOutcome.Matched -> R.string.vps_matched
                WireTaskOutcome.Clear -> R.string.vps_clear
                WireTaskOutcome.Repeated -> R.string.vps_repeated
                WireTaskOutcome.Failed -> R.string.vps_run_failed
                WireTaskOutcome.Denied -> R.string.vps_denied
                WireTaskOutcome.Stopped -> R.string.vps_stopped
                WireTaskOutcome.Interrupted -> R.string.vps_interrupted
                WireTaskOutcome.Unknown -> R.string.vps_unknown
            }
            SectionCard(stringResource(outcome), stringResource(R.string.vps_run, run.run)) {
                run.batches.forEach { batch ->
                    Text(stringResource(R.string.vps_batch, batch.number, batch.confirmed, batch.failed, batch.unknown))
                }
                run.answer?.let { Text(it) }
            }
        }
        if (runs.size == RUN_PAGE) Action(R.string.vps_next) { runs(id, runs.last().run) }
    }
}

internal fun Vps.logs() {
    open(R.string.vps_logs, { call(HostMethod.Logs) }) { result ->
        val events = result.jsonArray.map(WireServiceEvent::read)
        if (events.isEmpty()) Text(stringResource(R.string.vps_empty))
        events.forEach { event ->
            val label = when (event.kind) {
                WireServiceEventKind.Start -> R.string.vps_start
                WireServiceEventKind.Stop -> R.string.vps_stop
                WireServiceEventKind.Restart -> R.string.vps_restart
                WireServiceEventKind.Exit -> R.string.vps_exit
                WireServiceEventKind.Event -> R.string.vps_event
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(timestamp(event.time.toLong()), Modifier.weight(1f))
                Text(stringResource(label))
                if (event.error) Text(stringResource(R.string.vps_failed), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
