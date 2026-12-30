package com.henry.dalapp.integration

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.henry.dalapp.R

/** Build the same channels for the settings picker and for actual delivery. */
internal class AlertChannel(val id: String, private val category: Int, val label: Int) {
    fun channel(context: Context) = NotificationChannel(id, context.getString(category),
        NotificationManager.IMPORTANCE_DEFAULT)
}

internal val taskChannels = mapOf(
    "Reminder" to (R.string.task_notice_reminder to R.string.task_notice_reminder),
    "Change" to (R.string.task_notifications_changes to R.string.task_notice_change),
    "Completed" to (R.string.task_notifications_finished to R.string.task_notice_completed),
    "Failure" to (R.string.task_notifications_failed to R.string.task_notice_failed),
    "Attention" to (R.string.task_notifications_attention to R.string.task_notice_input),
).mapValues { (kind, resources) -> AlertChannel("tasks.$kind", resources.first, resources.second) }
internal val chatReview = AlertChannel("chat.review", R.string.task_notifications_attention, R.string.task_notice_input)
internal val chatResult = AlertChannel("chat.result", R.string.task_notifications_finished, R.string.task_notice_completed)
