package com.henry.dalapp

import android.annotation.SuppressLint
import android.app.*
import android.app.job.*
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.widget.Toast
import com.henry.dalapp.integration.taskChannels
import com.henry.dalapp.mobile.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

/** No plan, prompt or model choice crosses the JobScheduler boundary. */
class TaskWakeJob : JobService() {
    private val tasks get() = (application as DalappApplication).tasks
    override fun onStartJob(params: JobParameters): Boolean {
        tasks.start(params) { retry -> jobFinished(params, retry) }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        tasks.stop(params)
        return true
    }
}

private const val JOB = 24601
private const val DUE = "due"
private const val OPEN_TASK = "dalapp-task"

internal fun taskLocation(link: JsonObject): Uri {
    val (type, value) = link.entries.single()
    return Uri.Builder().scheme(OPEN_TASK).authority("entry").appendPath(type).appendPath(value.jsonPrimitive.content).build()
}

internal fun Intent.taskLink(): JsonObject? {
    val location = data?.takeIf { it.scheme == OPEN_TASK && it.authority == "entry" } ?: return null
    val parts = location.pathSegments
    if (parts.size != 2 || parts[0] !in setOf("Run", "Clock")) return null
    val id = parts[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
    return buildJsonObject { put(parts[0], id) }
}

internal class TaskSystem(private val app: Application, private val resident: AndroidResident) {
    private val scheduler = checkNotNull(app.getSystemService(JobScheduler::class.java))
    private val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val refresh = Channel<Unit>(Channel.CONFLATED)
    private val chat = com.henry.dalapp.integration.ChatNotifications(app, resident)
    private var job: JobParameters? = null
    private var finish: ((Boolean) -> Unit)? = null
    private var clockWarning = false
    private val windows = mutableSetOf<Activity>()
    internal val visible get() = windows.isNotEmpty()

    init {
        scope.launch { resident.changes.collect { refresh.trySend(Unit) } }
        scope.launch { for (change in resident.workChanged) refresh.trySend(Unit) }
        scope.launch {
            while (isActive) {
                val wait = try {
                    sync()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    done(true)
                    if (visible) Toast.makeText(app, R.string.resident_task_clock, Toast.LENGTH_LONG).show()
                    60_000L
                }
                if (wait == null) refresh.receive() else withTimeoutOrNull(wait) { refresh.receive() }
            }
        }
    }

    fun foreground(window: Activity, value: Boolean) {
        if (value) windows.add(window) else if (windows.remove(window) && windows.isEmpty() && !window.isChangingConfigurations) {
            scope.launch {
                try { MaintenanceWorker.rearm(app, resident) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { Toast.makeText(app, R.string.maintenance_schedule_failed, Toast.LENGTH_LONG).show() }
            }
        }
        refresh.trySend(Unit)
    }

    fun refreshWork() { refresh.trySend(Unit) }

    suspend fun receiveReply(intent: Intent, received: Long) = chat.receiveReply(intent, received)

    fun start(params: JobParameters, complete: (Boolean) -> Unit) {
        job = params
        finish = complete
        refresh.trySend(Unit)
    }

    fun stop(params: JobParameters) {
        // The system may parcel a new JobParameters for the stop callback.
        val started = job ?: return
        if (started.jobId == params.jobId && started.extras.getLong(DUE) == params.extras.getLong(DUE)) {
            job = null
            finish = null
        }
    }

    private fun done(retry: Boolean) {
        val callback = finish
        job = null
        finish = null
        callback?.invoke(retry)
    }

    private fun arm(next: Long?) {
        val pending = scheduler.getPendingJob(JOB)
        if (next == null) {
            if (pending != null) scheduler.cancel(JOB)
            return
        }
        if (pending != null && pending.extras.getLong(DUE) == next) return
        val wait = (next - System.currentTimeMillis()).coerceAtLeast(0)
        val request = JobInfo.Builder(JOB, ComponentName(app, TaskWakeJob::class.java))
            .setMinimumLatency(wait).setOverrideDeadline(wait + 60_000)
            .setPersisted(true).setExtras(PersistableBundle().apply { putLong(DUE, next) }).build()
        check(scheduler.schedule(request) == JobScheduler.RESULT_SUCCESS)
    }

    // A rejected wake must not block a live answer's service, its stop
    // action, or a pending approval. Retry only the system registration.
    private fun schedule(next: Long?): Boolean = try {
        arm(next)
        clockWarning = false
        true
    } catch (_: Exception) {
        if (visible && !clockWarning) {
            Toast.makeText(app, R.string.resident_task_clock, Toast.LENGTH_LONG).show()
            clockWarning = true
        }
        false
    }

    private suspend fun sync(): Long? {
        val current = job
        val foreground = visible
        val (phone, state) = resident.read {
            if (current != null) wake()
            command("phone_signals") { put("foreground", foreground) }.jsonObject to
                command("task_signals") { put("foreground", foreground) }.jsonObject
        }
        if (current !== job || foreground != visible) return 1
        val next = state.getValue("next").jsonPrimitive.longOrNull
        val now = System.currentTimeMillis()
        val waiting = next != null && next <= now
        val running = state.flag("running") || waiting
        var armed = current != null || schedule(if (!foreground && running) 0 else next)

        val alerts = state.getValue("alerts").jsonArray
        if (alerts.isNotEmpty()) {
            if (foreground || phone.flag("alerts")) for (item in alerts) display(item.jsonObject, foreground)
            resident.read {
                command("shown_task_alerts") {
                    put("foreground", foreground)
                    put("shown", alerts)
                }
            }
            // The task receipt may consume an approval from the phone snapshot.
            return 1
        }
        val updating = chat.sync(phone, foreground)
        if (updating) return 1
        if (running) return 750
        if (current != null) {
            done(false)
            armed = schedule(next)
        }
        val delay = next?.let { (it - now).coerceAtLeast(1) }
        return when {
            phone.getValue("running").jsonArray.isNotEmpty() -> minOf(delay ?: 750L, 750L)
            !armed -> minOf(delay ?: 60_000L, 60_000L)
            else -> delay
        }
    }

    @SuppressLint("MissingPermission")
    private fun display(alert: JsonObject, foreground: Boolean) {
        val type = taskChannels.getValue(alert.string("kind"))
        val label = type.label
        val title = alert["title"]?.jsonPrimitive?.contentOrNull ?: app.getString(label)
        val body = alert["text"]?.jsonPrimitive?.contentOrNull
        if (foreground) {
            Toast.makeText(app, listOfNotNull(title, body).joinToString("\n"), Toast.LENGTH_LONG).show()
            return
        }
        if (!manager.areNotificationsEnabled()) return
        val channel = type.id
        manager.createNotificationChannel(type.channel(app))
        val link = taskLocation(alert.getValue("link").jsonObject)
        val launch = PendingIntent.getActivity(
            app,
            0,
            Intent(app, MainActivity::class.java).setData(link),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val icon = android.R.drawable.ic_popup_reminder
        val public = Notification.Builder(app, channel).setContentTitle(app.getString(label)).setSmallIcon(icon).build()
        val card = Notification.Builder(app, channel).setContentTitle(title)
            .setContentText(body ?: app.getString(R.string.task_notice_run_body))
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public)
            .setSmallIcon(icon).setContentIntent(launch).setAutoCancel(true).setOnlyAlertOnce(true)
        if (body != null) card.setStyle(Notification.BigTextStyle().bigText(body))
        manager.notify(link.toString(), 0, card.build())
    }
}
