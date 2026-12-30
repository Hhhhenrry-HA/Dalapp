package com.henry.dalapp.integration

import android.app.*
import android.content.*
import android.os.Build
import android.os.PowerManager
import android.widget.Toast
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private const val CHANNEL = "chat.execution"
internal const val EXECUTION_STATUS = 4729

/** Only holds Android's execution lease; the resident owns every run. */
class ChatExecutionService : Service() {
    private var runs = JsonArray(emptyList())
    private val manager by lazy { checkNotNull(getSystemService(NotificationManager::class.java)) }
    private val cpu by lazy {
        checkNotNull(getSystemService(PowerManager::class.java)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dalapp:conversation")
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        val visible = intent.getBooleanExtra("visible", false)
        runs = Json.parseToJsonElement(checkNotNull(intent.getStringExtra("runs"))).jsonArray
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.generation_channel),
            NotificationManager.IMPORTANCE_LOW))
        try {
            startForeground(EXECUTION_STATUS, card(runs.last().jsonObject, visible))
        } catch (_: IllegalStateException) {
            Toast.makeText(this, R.string.task_notifications_background, Toast.LENGTH_LONG).show()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!cpu.isHeld) cpu.acquire()
        syncSecondary(if (visible || !manager.areNotificationsEnabled()) emptyList()
            else runs.dropLast(1).map { it.jsonObject })
        return START_NOT_STICKY
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun syncSecondary(items: List<JsonObject>) {
        val byRun = items.associateBy { it.string("run") }
        for (posted in manager.activeNotifications) {
            val tag = posted.tag ?: continue
            if (posted.id == EXECUTION_STATUS && tag !in byRun) manager.cancel(tag, EXECUTION_STATUS)
        }
        for ((run, item) in byRun) manager.notify(run, EXECUTION_STATUS, card(item, false))
    }

    private fun card(item: JsonObject, visible: Boolean): Notification {
        val card = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setContentTitle(if (visible) getString(R.string.generation_title) else item.string("name"))
            .setContentText(getString(R.string.generation_in_app))
            .setContentIntent(openChat(item.location()))
        if (Build.VERSION.SDK_INT >= 31) card.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED)
        if (!visible) {
            val stop = Intent(this, ChatReplyReceiver::class.java).setAction(STOP_RUN)
                .setData(uriForRun(item)).putExtra("owner", item.string("owner"))
            card.addAction(Notification.Action.Builder(null, getString(R.string.family_chat_stop),
                PendingIntent.getBroadcast(this, 0, stop, PendingIntent.FLAG_IMMUTABLE)).build())
        }
        return card.build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val app = application as DalappApplication
        val timedOut = runs
        CoroutineScope(Dispatchers.Main).launch {
            for (run in timedOut) try { app.resident.chat.stop(run.jsonObject.string("owner"), run.jsonObject.number("run")) }
            catch (_: Exception) { Toast.makeText(app, R.string.task_notice_failed, Toast.LENGTH_LONG).show() }
            app.resident.workChanged.trySend(Unit)
        }
        stopSelf(startId)
    }

    override fun onDestroy() {
        if (cpu.isHeld) cpu.release()
        syncSecondary(emptyList())
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
