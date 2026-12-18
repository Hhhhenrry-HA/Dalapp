package com.henry.dalapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.henry.dalapp.session.GenerationHost
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.session.GenerationProgress
import com.henry.dalapp.session.GenerationUnavailable
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** One user-submitted operation, including pre-send compression and final database writes. */
internal class GenerationServiceHost(context: Context) : GenerationHost {
    private val app = context.applicationContext
    var current: Work? = null
        private set

    class Work(progress: GenerationProgress, val job: Job) {
        val id = UUID.randomUUID().toString()
        val progress = MutableStateFlow(progress)
        val ready = CompletableDeferred<Unit>()
    }

    override suspend fun <T> run(progress: GenerationProgress, block: suspend () -> T): T = coroutineScope {
        val work = Work(progress, currentCoroutineContext().job)
        current = work
        try {
            try {
                ContextCompat.startForegroundService(app, Intent(app, GenerationService::class.java)
                    .putExtra(GenerationService.WORK_ID, work.id))
            } catch (e: RuntimeException) {
                throw GenerationUnavailable(e)
            }
            // No model request or question write precedes Android's foreground promotion.
            work.ready.await()
            block()
        } finally {
            if (current === work) current = null
        }
    }

    override fun update(progress: GenerationProgress) { current?.progress?.value = progress }
}

class GenerationService : Service() {
    private val host get() = (application as DalappApplication).graph.generationHost as GenerationServiceHost
    private val notices get() = (application as DalappApplication).graph.taskAlerts as TaskNotifications
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var attached: GenerationServiceHost.Work? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var latestStartId = 0

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(
            CHANNEL, getString(R.string.generation_channel), NotificationManager.IMPORTANCE_LOW,
        ))
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:local-generation")
            .apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val work = host.current?.takeIf { it.id == intent?.getStringExtra(WORK_ID) }
        if (intent?.action == STOP) {
            work?.job?.cancel(CancellationException("Stopped from notification"))
            if (work == null && attached?.job?.isCompleted != false) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (work == null) {
            if (attached?.job?.isCompleted != false) stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val notice = notification(work, work.progress.value)
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTICE_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(NOTICE_ID, notice)
        } catch (e: RuntimeException) {
            work.ready.completeExceptionally(GenerationUnavailable(e))
            stopSelf(startId)
            return START_NOT_STICKY
        }
        attached = work
        work.ready.complete(Unit)
        scope.launch {
            val updates = launch {
                work.progress.collect { progress ->
                    if (attached === work) {
                        // Waiting for a person must not keep the CPU awake.
                        setAwake(progress.phase != GenerationPhase.APPROVAL)
                        getSystemService(NotificationManager::class.java).notify(NOTICE_ID, notification(work, progress))
                    }
                }
            }
            work.job.join()
            updates.cancel()
            // A preceding operation finishing must not stop a newer service start.
            if (attached === work && (host.current == null || host.current === work) && stopSelfResult(latestStartId)) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                setAwake(false)
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(work: GenerationServiceHost.Work, progress: GenerationProgress): Notification {
        val text = when (progress.phase) {
            GenerationPhase.PREPARING -> R.string.generation_preparing
            GenerationPhase.GENERATING -> R.string.generation_running
            GenerationPhase.COMPACTING -> R.string.generation_compacting
            GenerationPhase.APPROVAL -> R.string.generation_approval_body
        }
        val title = if (progress.phase == GenerationPhase.APPROVAL) R.string.generation_approval_title else R.string.generation_title
        val stop = Intent(this, GenerationService::class.java).setAction(STOP)
            .setData(Uri.fromParts("dalapp-generation", work.id, null)).putExtra(WORK_ID, work.id)
        val stopAction = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle(getString(title))
            .setContentText(getString(text))
            .setContentIntent(notices.localGenerationIntent(progress.conversationId))
            .addAction(Notification.Action.Builder(null, getString(R.string.generation_stop), stopAction).build())
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    @Suppress("WakelockTimeout")
    private fun setAwake(awake: Boolean) {
        wakeLock?.let { lock ->
            if (awake && !lock.isHeld) lock.acquire()
            else if (!awake && lock.isHeld) lock.release()
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        attached?.job?.cancel(CancellationException("Android foreground execution limit"))
        stopForeground(STOP_FOREGROUND_REMOVE)
        setAwake(false)
        stopSelf()
    }

    override fun onDestroy() {
        attached?.job?.cancel(CancellationException("Foreground service stopped"))
        scope.cancel()
        setAwake(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        internal const val WORK_ID = "generation.work"
        internal const val STOP = "com.henry.dalapp.STOP_GENERATION"
        private const val CHANNEL = "local_generation"
        private const val NOTICE_ID = 1001
    }
}
