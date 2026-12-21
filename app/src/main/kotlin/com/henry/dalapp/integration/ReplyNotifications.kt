package com.henry.dalapp.integration

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.annotation.StringRes
import com.henry.dalapp.R
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owned by TaskNotifications; all ticket reads and writes share its notification publication lock. */
internal class ReplyNotifications(
    private val app: Context,
    private val manager: NotificationManager,
    private val notificationId: Int,
) {
    private val preferences = app.getSharedPreferences("notification_reply", Context.MODE_PRIVATE)
    private val setting = MutableStateFlow(preferences.getBoolean(ENABLED, false))
    val enabled = setting.asStateFlow()

    internal class Ticket(val tag: String, val target: String, val token: String = UUID.randomUUID().toString()) {
        var claimed = false
    }

    // Only notifications from this process can send. Android handles the card's lifetime; the
    // registry also closes the race in which a replacement has not reached SystemUI yet.
    private val tickets = mutableMapOf<String, Ticket>()

    fun setEnabled(value: Boolean) {
        preferences.edit().putBoolean(ENABLED, value).apply()
        setting.value = value
        if (!value) removeActions()
    }

    fun decorate(builder: Notification.Builder, tag: String, target: String): Ticket? {
        if (!enabled.value) return null
        val ticket = Ticket(tag, target)
        val label = app.getString(R.string.notification_reply_action)
        val input = RemoteInput.Builder(INPUT).setLabel(label).build()
        val action = Notification.Action.Builder(null, label, pendingIntent(SEND, ticket, mutable = true))
            .addRemoteInput(input)
            .setAllowGeneratedReplies(false)
            .apply {
                if (Build.VERSION.SDK_INT >= 28) setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                if (Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true)
            }
            .build()
        builder.addExtras(Bundle().apply { putString(TOKEN, ticket.token) })
            .addAction(action)
            .setDeleteIntent(pendingIntent(DISMISS, ticket, mutable = false))
        return ticket
    }

    fun posted(tag: String, ticket: Ticket?) {
        if (ticket == null) tickets.remove(tag) else tickets[tag] = ticket
    }

    fun revoke(tag: String) { tickets.remove(tag) }
    fun revokeAll() { tickets.clear() }

    fun dismissed(intent: Intent) {
        val token = tokenOf(intent, DISMISS) ?: return
        tickets.values.removeAll { it.token == token }
    }

    fun claim(intent: Intent, canSend: Boolean): Ticket? {
        val token = tokenOf(intent, SEND) ?: return null
        val notice = active(token) ?: return null
        val tag = notice.tag ?: return null
        val ticket = tickets[tag] ?: return null
        if (!canSend || !enabled.value || ticket.claimed || ticket.token != token) return null
        ticket.claimed = true
        return ticket
    }

    fun finish(ticket: Ticket, @StringRes status: Int) {
        if (tickets[ticket.tag] !== ticket) return
        tickets.remove(ticket.tag)
        active(ticket.token)?.let { update(ticket.tag, it.notification, status) }
    }

    fun expire(intent: Intent) {
        val token = tokenOf(intent, SEND) ?: return
        val notice = active(token) ?: return
        val tag = notice.tag ?: return
        val ticket = tickets[tag] ?: return
        if (ticket.claimed || ticket.token != token) return
        tickets.remove(tag)
        update(tag, notice.notification, R.string.notification_reply_expired)
    }

    private fun removeActions() {
        for (ticket in tickets.values) {
            active(ticket.token)?.let { update(ticket.tag, it.notification, null) }
        }
        revokeAll()
    }

    private fun active(token: String) = manager.activeNotifications.firstOrNull {
        it.id == notificationId && it.notification.extras.getString(TOKEN) == token
    }

    @SuppressLint("MissingPermission")
    private fun update(tag: String, notice: Notification, @StringRes status: Int?) {
        val original = notice.clone().apply {
            actions = null
            extras.remove(TOKEN)
        }
        val updated = Notification.Builder.recoverBuilder(app, original).setDeleteIntent(null)
        if (status != null) updated.setContentText(app.getString(status))
        try {
            manager.notify(tag, notificationId, updated.build())
        } catch (_: SecurityException) {
            // Permission may be revoked while this card is being updated. The receiver still reports failures.
        }
    }

    private fun pendingIntent(action: String, ticket: Ticket, mutable: Boolean): PendingIntent {
        val intent = Intent(app, NotificationReplyReceiver::class.java)
            .setPackage(app.packageName)
            .setAction(action)
            .setData(Uri.fromParts(SCHEME, ticket.token, null))
        val mutability = if (mutable) {
            if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        } else PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(app, 0, intent, mutability or PendingIntent.FLAG_ONE_SHOT)
    }

    companion object {
        private const val ENABLED = "enabled"
        private const val INPUT = "com.henry.dalapp.reply.text"
        private const val TOKEN = "com.henry.dalapp.reply.ticket"
        private const val SCHEME = "dalapp-reply"
        const val SEND = "com.henry.dalapp.reply.SEND"
        const val DISMISS = "com.henry.dalapp.reply.DISMISS"

        fun text(intent: Intent): String? = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(INPUT)?.toString()?.takeUnless { it.isBlank() }

        private fun tokenOf(intent: Intent, action: String): String? = intent.data?.let { data ->
            data.schemeSpecificPart.takeIf { intent.action == action && data.scheme == SCHEME }
        }
    }
}
