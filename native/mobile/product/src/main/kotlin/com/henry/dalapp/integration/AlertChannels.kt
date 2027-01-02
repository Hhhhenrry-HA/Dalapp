package com.henry.dalapp.integration

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireAlertType

/** Build the same channels for the settings picker and for actual delivery. */
internal class AlertChannel(val id: String, private val category: Int, val label: Int) {
    fun channel(context: Context) = NotificationChannel(id, context.getString(category),
        NotificationManager.IMPORTANCE_DEFAULT)
}

internal val taskChannels = mapOf(
    WireAlertType.Reminder to (R.string.task_notice_reminder to R.string.task_notice_reminder),
    WireAlertType.Change to (R.string.task_notifications_changes to R.string.task_notice_change),
    WireAlertType.Completed to (R.string.task_notifications_finished to R.string.task_notice_completed),
    WireAlertType.Failure to (R.string.task_notifications_failed to R.string.task_notice_failed),
    WireAlertType.Attention to (R.string.task_notifications_attention to R.string.task_notice_input),
).mapValues { (kind, resources) -> AlertChannel("tasks.${kind.key}", resources.first, resources.second) }
internal val chatReview = AlertChannel("chat.review", R.string.task_notifications_attention, R.string.task_notice_input)
internal val chatResult = AlertChannel("chat.result", R.string.task_notifications_finished, R.string.task_notice_completed)

internal fun NotificationManager.canPost(context: Context, id: String): Boolean {
    if (!areNotificationsEnabled()) return false
    if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
        android.content.pm.PackageManager.PERMISSION_GRANTED) return false
    val channel = getNotificationChannel(id) ?: return false
    if (channel.importance == NotificationManager.IMPORTANCE_NONE) return false
    val group = channel.group
    return Build.VERSION.SDK_INT < 28 || group == null || getNotificationChannelGroup(group)?.isBlocked == false
}
