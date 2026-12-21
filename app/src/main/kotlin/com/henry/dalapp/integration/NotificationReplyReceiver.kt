package com.henry.dalapp.integration

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.annotation.StringRes
import com.henry.dalapp.DalappApplication
import com.henry.dalapp.R
import com.henry.dalapp.TaskNotifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Non-exported. Android delivers only the explicit, one-shot PendingIntents on the card. */
class NotificationReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as DalappApplication
        val notifications = app.graph.taskAlerts as TaskNotifications
        when (intent.action) {
            ReplyNotifications.DISMISS -> notifications.dismissReply(intent)
            ReplyNotifications.SEND -> {
                val broadcast = goAsync()
                CoroutineScope(Dispatchers.Main.immediate).launch {
                    // Preparing a turn can compact history in the foreground service. Release
                    // the Android broadcast before its deadline without timing out that save.
                    var broadcastOpen = true
                    fun finishBroadcast() {
                        if (broadcastOpen) {
                            broadcastOpen = false
                            broadcast.finish()
                        }
                    }
                    val release = launch {
                        delay(BROADCAST_BUDGET_MILLIS)
                        finishBroadcast()
                        Toast.makeText(app, R.string.notification_reply_unknown, Toast.LENGTH_LONG).show()
                    }
                    try {
                        val status = notifications.receiveReply(intent) { target, text, questionId ->
                            sendQuick(app, target, text, questionId = questionId)
                        }
                        if (status != R.string.notification_reply_sent) {
                            Toast.makeText(app, status, Toast.LENGTH_LONG).show()
                        }
                    } finally {
                        release.cancel()
                        finishBroadcast()
                    }
                }
            }
        }
    }

    private companion object {
        const val BROADCAST_BUDGET_MILLIS = 7_000L
    }
}

@StringRes
internal suspend fun TaskNotifications.receiveReply(
    intent: Intent,
    send: suspend (target: String, text: String, questionId: String) -> Boolean,
): Int {
    val text = ReplyNotifications.text(intent)
    val ticket = if (text == null) null else claimReply(intent)
    if (text == null || ticket == null) {
        expireReply(intent)
        return R.string.notification_reply_expired
    }
    var status = R.string.notification_reply_unknown
    try {
        status = if (send(ticket.target, text, ticket.token)) R.string.notification_reply_sent
        else R.string.notification_reply_not_saved
        return status
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return status
    } finally {
        finishReply(ticket, status)
    }
}
