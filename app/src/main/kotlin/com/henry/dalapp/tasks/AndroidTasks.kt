package com.henry.dalapp.tasks

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.agent.TurnEffects
import com.henry.dalapp.agent.IncompleteToolWork
import com.henry.dalapp.TaskNoticeKind
import com.henry.dalapp.TaskNotificationTarget
import com.henry.dalapp.TaskNotifications
import com.henry.dalapp.session.GenerationState
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.ui.navigation.TASK_RUN_NOTIFICATION_PREFIX
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** WorkManager carries only identity. A calendar tick and each completed batch have distinct tickets. */
internal data class WakeTicket(
    val id: String, val revision: String, val due: Long, val runId: String? = null, val cursor: String? = null,
) {
    val name get() = "dalapp-task:$id:$revision:" + if (runId == null) "$due" else "$runId:$cursor"
    fun matches(plan: ScheduledTask, run: TaskRun? = null): Boolean {
        if (id != plan.id || revision != plan.revision) return false
        return if (runId == null) cursor == null && due == plan.dueAt
        else run != null && run.id == runId && run.taskId == id && run.status == RunStatus.CONTINUING &&
            cursor != null && cursor == run.cursor
    }
}

private fun ScheduledTask.ticket() = dueAt?.let { WakeTicket(id, revision, it) }

class ScheduledTaskWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // Leave time for an in-flight batch to finish; never interrupt a tool to cut a new window.
        val yieldAt = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(6)
        val ticket = WakeTicket(inputData.getString("id") ?: return Result.failure(),
            inputData.getString("revision") ?: return Result.failure(), inputData.getLong("due", -1),
            inputData.getString("run"), inputData.getString("cursor"))
        return try {
            val graph = (applicationContext as DalappApplication).graph
            graph.storage.openStorage()
            val done = (graph.taskController as AndroidTasks).wake(ticket) { SystemClock.elapsedRealtime() >= yieldAt }
            if (done) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Redelivering a consumed ticket can only repair queue registration, never replay the turn.
            android.util.Log.e("DalappTasks", "Could not settle scheduled work (${e.javaClass.simpleName})")
            Result.retry()
        }
    }
}

internal class AndroidTasks(
    private val app: Application,
    private val store: TaskStore,
    private val generation: GenerationState,
    private val scope: CoroutineScope,
    private val alerts: TaskNotifications,
    private val messages: UiMessages,
) : TaskController {
    override val notificationsEnabled get() = alerts.enabled.value && alerts.permitted()
    override val tasks = store.tasks
    override val runs = store.runs
    private val gate = Mutex()
    private val active = mutableMapOf<String, Job>()
    private val releases by lazy { ReleaseWatch() }

    fun reconcile() {
        scope.launch {
            try {
                recover()
                val waiting = runs.first().filter { it.status == RunStatus.CONTINUING }.associateBy { it.taskId }
                for (task in tasks.first()) {
                    try {
                        schedule(task, waiting[task.id])
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { reportQueueError(e) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { reportQueueError(e) }
        }
    }

    private fun reportQueueError(error: Exception) {
        android.util.Log.e("DalappTasks", "Schedule reconciliation failed", error)
        messages.toast("未能恢复全部定时任务，请重新打开应用核对。")
    }

    private val delivery = Mutex()

    private suspend fun recover() {
        store.recover(System.currentTimeMillis(), notificationsEnabled)
        deliverPending()
    }

    private suspend fun deliverPending() = delivery.withLock {
        for ((run, kind) in store.pendingNotices()) {
            try {
                val event = when {
                    run.status != RunStatus.SUCCEEDED -> TaskNoticeKind.FAILURE
                    kind == TaskKind.REMINDER -> TaskNoticeKind.REMINDER
                    kind == TaskKind.ASSISTANT -> TaskNoticeKind.COMPLETION
                    else -> TaskNoticeKind.CHANGE
                }
                alerts.post(TaskNotificationTarget.Local(TASK_RUN_NOTIFICATION_PREFIX + run.id), event, run.id,
                    run.takeIf { event == TaskNoticeKind.REMINDER })
                store.noticeHandled(run.id)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.e("DalappTasks", "Result notification pending", e)
            }
        }
    }

    private suspend fun register(task: ScheduledTask) {
        try { schedule(task) }
        catch (e: Exception) { throw TaskQueueUnavailable(e) }
    }

    override suspend fun save(original: ScheduledTask?, spec: TaskSpec) = change(original) {
        store.save(original, spec, System.currentTimeMillis(), ::register)
    }
    override suspend fun setEnabled(original: ScheduledTask, enabled: Boolean) = change(original) {
        store.setEnabled(original, enabled, System.currentTimeMillis(), ::register)
    }
    override suspend fun runNow(original: ScheduledTask) = change(original) {
        store.runNow(original, System.currentTimeMillis(), ::register)
    }
    override suspend fun delete(original: ScheduledTask) {
        change(original) { store.delete(original); null }
    }

    override fun stop(runId: String) {
        scope.launch {
            try {
                gate.withLock {
                    active[runId]?.cancel(StoppedByUser())
                    if (store.run(runId)?.status == RunStatus.CONTINUING) {
                        store.finish(runId, RunStatus.STOPPED, stopped.detail, System.currentTimeMillis())
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.e("DalappTasks", "Failed to stop task", e)
                messages.toast("未能停止任务，请查看执行记录。")
            }
        }
    }

    private suspend fun <T : ScheduledTask?> change(original: ScheduledTask?, apply: suspend () -> T): T =
        withContext(NonCancellable + Dispatchers.IO) {
            recover()
            val saved = apply()
            try {
                original?.ticket()?.let { WorkManager.getInstance(app).cancelUniqueWork(it.name).result.get() }
            } catch (e: Exception) {
                // The old ticket is harmless: the committed revision no longer matches it.
                android.util.Log.w("DalappTasks", "Could not remove obsolete wake-up", e)
            }
            saved
        }

    private suspend fun schedule(plan: ScheduledTask, parked: TaskRun? = null) = withContext(Dispatchers.IO) {
        val tickets = buildList {
            plan.ticket()?.let { add(it) }
            if (parked?.status == RunStatus.CONTINUING) {
                add(WakeTicket(plan.id, plan.revision, 0, parked.id, checkNotNull(parked.cursor)))
            }
        }
        for (ticket in tickets) {
            val request = OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
                .setInitialDelay((ticket.due - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .setInputData(workDataOf("id" to ticket.id, "revision" to ticket.revision, "due" to ticket.due,
                    "run" to ticket.runId, "cursor" to ticket.cursor))
            if (plan.spec.kind != TaskKind.REMINDER) {
                request.setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            }
            WorkManager.getInstance(app).enqueueUniqueWork(ticket.name, ExistingWorkPolicy.KEEP, request.build()).result.get()
        }
    }

    suspend fun wake(ticket: WakeTicket, windowEnding: () -> Boolean): Boolean {
        recover()
        val task = store.get(ticket.id) ?: return true
        if (!ticket.matches(task, ticket.runId?.let { store.run(it) })) {
            schedule(task, runs.first().find { it.taskId == task.id && it.status == RunStatus.CONTINUING })
            return true
        }
        if (ticket.due > System.currentTimeMillis()) return false
        val modelOwner = task.spec.assistantId?.takeIf(String::isNotBlank).takeIf { task.spec.usesModel }
        val release = modelOwner?.let { owner -> generation.tryAcquireChatOperation(owner) ?: return false }
        try {
            return supervisorScope {
                val effects = TurnEffects()
                val (run, work) = gate.withLock {
                    currentCoroutineContext().ensureActive()
                    val claimed = withContext(NonCancellable) {
                        if (ticket.runId == null) store.claim(task, System.currentTimeMillis())
                        else store.claimContinuation(task, ticket.runId, checkNotNull(ticket.cursor))
                    } ?: return@supervisorScope false
                    val work = async(start = CoroutineStart.LAZY) { execute(task, claimed, windowEnding, effects) }
                    active[claimed.id] = work
                    claimed to work
                }
                try {
                    val outcome = try {
                        work.await()
                    } catch (e: CancellationException) {
                        if (e is StoppedByUser) {
                            // await has observed completion of the child, including its non-cancellable receipts.
                            if (effects.unconfirmed) TaskResult(RunStatus.INTERRUPTED, IncompleteToolWork(true).detail) else stopped
                        } else {
                            withContext(NonCancellable) { work.join() }
                            settle(run.id, TaskResult(RunStatus.INTERRUPTED, "执行中断，未自动重试。请核对已执行的操作。"))
                            throw e
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("DalappTasks", "Scheduled execution failed", e)
                        TaskResult.failure("任务未完成，请核对执行记录和原工作区。")
                    }
                    if (outcome.status != RunStatus.CONTINUING) settle(run.id, outcome)
                } finally {
                    withContext(NonCancellable) {
                        gate.withLock { active.remove(run.id) }
                        store.get(task.id)?.let { schedule(it, store.run(run.id)) }
                    }
                }
                true
            }
        } finally {
            release?.invoke()
        }
    }

    private suspend fun execute(task: ScheduledTask, run: TaskRun, windowEnding: () -> Boolean, effects: TurnEffects) = when (task.spec.kind) {
        TaskKind.REMINDER -> TaskResult(RunStatus.SUCCEEDED, task.spec.instruction)
        TaskKind.RELEASE -> releases.check(task)
        TaskKind.ASSISTANT, TaskKind.CHECK -> withContext(Dispatchers.Main.immediate) {
            (app as DalappApplication).graph.localChat.executeScheduled(task, run, windowEnding, effects)
        }
    }

    private suspend fun settle(runId: String, result: TaskResult) = withContext(NonCancellable) {
        if (store.finish(runId, result.status, result.detail, System.currentTimeMillis(), result.baseline, notificationsEnabled)) {
            deliverPending()
        }
    }

    private val stopped = TaskResult(RunStatus.STOPPED, "已停止，已执行的操作不会撤销。")
    private class StoppedByUser : CancellationException()
}
