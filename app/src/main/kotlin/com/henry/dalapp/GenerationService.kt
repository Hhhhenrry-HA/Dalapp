package com.henry.dalapp

import android.annotation.SuppressLint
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
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.session.GenerationPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class GenerationService : Service() {
    private val host get() = (application as DalappApplication).graph.generationHost as GenerationServiceHost
    private val notices get() = (application as DalappApplication).graph.taskAlerts as TaskNotifications
    private val manager get() = getSystemService(NotificationManager::class.java)
    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var latestStartId = 0
    private var primary: OperationNotice? = null
    private var secondary = emptyMap<String, OperationNotice>()

    private data class OperationNotice(val id: String, val conversationId: String, val phase: GenerationPhase?)

    // While the UI is visible, Android still requires the service notice. No per-phase updates.
    private fun noticeFor(work: GenerationServiceHost.Work) = OperationNotice(work.id, work.progress.conversationId,
        work.progress.phase.takeUnless { notices.appVisible.value })

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL, getString(R.string.generation_channel), NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        })
        serviceScope.launch { notices.appVisible.collect { operationsChanged() } }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:local-generation")
            .apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val id = intent?.getStringExtra(WORK_ID)
        if (intent?.action == STOP) {
            host.cancel(this, id)
        } else if (id != null && id == host.pendingStart) {
            val work = host.activeWork().first()
            val promoted = try {
                val operation = noticeFor(work)
                val notice = notification(operation)
                if (Build.VERSION.SDK_INT >= 29) startForeground(NOTICE_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else startForeground(NOTICE_ID, notice)
                primary = operation
                true
            } catch (e: RuntimeException) {
                host.rejectStart(id, e)
                false
            }
            if (promoted) host.attach(this, id)
        }
        // Stale intents must not stop a newer start still en route or cancel its work.
        if (!host.attachedTo(this) && host.pendingStart == null) stopSelfResult(latestStartId)
        return START_NOT_STICKY
    }

    /** Called on Main both for registration and progress; an attached service never needs a second start. */
    internal fun operationsChanged() {
        if (!host.attachedTo(this)) return
        val works = host.activeWork()
        if (works.isEmpty()) {
            host.detach(this, "Foreground operation finished")
            releaseProjection()
            stopSelfResult(latestStartId)
            return
        }
        // Waiting for a person must not keep the CPU awake, but another active operation can.
        setAwake(works.any { it.progress.keepsAwake })
        val first = noticeFor(works.first())
        if (primary != first) {
            primary = first
            post(first, tag = null)
        }
        val extra = if (notices.appVisible.value) emptyMap() else works.drop(1).map(::noticeFor).associateBy { it.id }
        (secondary.keys - extra.keys).forEach { manager.cancel(operationTag(it), NOTICE_ID) }
        for ((id, operation) in extra) if (secondary[id] != operation) post(operation, operationTag(id))
        secondary = extra
    }

    @SuppressLint("MissingPermission")
    private fun post(operation: OperationNotice, tag: String?) {
        try {
            manager.notify(tag, NOTICE_ID, notification(operation))
        } catch (_: SecurityException) {
            // Notification permission can be revoked without stopping foreground work.
        }
    }

    private fun notification(operation: OperationNotice): Notification {
        val text = when (operation.phase) {
            null -> R.string.generation_in_app
            GenerationPhase.PREPARING, GenerationPhase.GENERATING -> DesignR.string.status_replying
            GenerationPhase.COMPACTING -> DesignR.string.status_compacting
            GenerationPhase.APPROVAL -> R.string.generation_approval_body
        }
        val title = if (operation.phase == GenerationPhase.APPROVAL) DesignR.string.status_waiting_for_you else R.string.generation_title
        val stop = Intent(this, GenerationService::class.java).setAction(STOP)
            .setData(Uri.fromParts("dalapp-generation", operation.id, null)).putExtra(WORK_ID, operation.id)
        val stopAction = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle(getString(title))
            .setContentText(getString(text))
            .setContentIntent(notices.localGenerationIntent(operation.conversationId))
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED)
            }
            .addAction(Notification.Action.Builder(null, getString(if (operation.phase == GenerationPhase.COMPACTING) com.henry.dalapp.feature.chat.R.string.context_stop_compacting else DesignR.string.status_stop_replying), stopAction).build())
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

    private fun releaseProjection() {
        secondary.keys.forEach { manager.cancel(operationTag(it), NOTICE_ID) }
        secondary = emptyMap()
        if (primary != null) stopForeground(STOP_FOREGROUND_REMOVE)
        primary = null
        setAwake(false)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        releaseProjection()
        stopSelf()
        host.detach(this, "Android foreground execution limit")
    }

    override fun onDestroy() {
        serviceScope.cancel()
        releaseProjection()
        host.detach(this, "Foreground service stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        internal const val WORK_ID = "generation.work"
        internal const val STOP = "com.henry.dalapp.STOP_GENERATION"
        private const val CHANNEL = "local_generation"
        private const val NOTICE_ID = 1001
        private const val OPERATION_TAG_PREFIX = "dalapp-generation-work:"
        private fun operationTag(id: String) = OPERATION_TAG_PREFIX + id

        /** Only secondary operation notices can survive process death; Android owns the FGS notice. */
        internal fun clearOperationNotices(app: Context) {
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.activeNotifications.filter { it.tag?.startsWith(OPERATION_TAG_PREFIX) == true }
                .forEach { manager.cancel(it.tag, it.id) }
        }
    }
}
