package com.henry.dalapp

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import com.henry.dalapp.session.TaskAlerts
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface TaskNotificationTarget {
    val sessionId: String
    data class Local(override val sessionId: String) : TaskNotificationTarget
    data class Remote(val deviceKey: String, override val sessionId: String) : TaskNotificationTarget
}

internal enum class TaskNoticeKind { COMPLETION, REMOTE_ENDED, REMOTE_ERROR, APPROVAL, INPUT, FAILURE, REMINDER, CHANGE }

internal class TaskNotifications(context: Context) : TaskAlerts {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("task_notifications", Context.MODE_PRIVATE)
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val _enabled = MutableStateFlow(prefs.getBoolean("enabled", false))
    val enabled = _enabled.asStateFlow()
    private val _permission = MutableStateFlow(permitted())
    val permission = _permission.asStateFlow()

    init {
        // Local approval only exists in the live chat run. A new process has no deferred request to answer.
        manager.activeNotifications.filter { it.tag?.startsWith(LOCAL_APPROVAL_TAG_PREFIX) == true }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    fun refreshPermission() { _permission.value = permitted() }
    private val seen = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>) = size > 1024
    }

    fun permitted(): Boolean = (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
        app, Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED) && manager.areNotificationsEnabled()

    @Synchronized fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean("enabled", value).apply()
        _enabled.value = value
        if (!value) manager.activeNotifications.filter { it.tag?.startsWith(TAG_PREFIX) == true }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    override fun localCompleted(sessionId: String, runId: String) =
        post(TaskNotificationTarget.Local(sessionId), TaskNoticeKind.COMPLETION, runId)
    override fun localFailed(sessionId: String, runId: String) =
        post(TaskNotificationTarget.Local(sessionId), TaskNoticeKind.FAILURE, runId)
    override fun localApprovalRequested(sessionId: String, requestId: String) =
        post(TaskNotificationTarget.Local(sessionId), TaskNoticeKind.APPROVAL, requestId)
    override fun localApprovalResolved(sessionId: String, requestId: String) =
        dismiss(TaskNotificationTarget.Local(sessionId), TaskNoticeKind.APPROVAL, requestId)

    @SuppressLint("MissingPermission")
    @Synchronized fun post(target: TaskNotificationTarget, kind: TaskNoticeKind, eventId: String,
                           reminder: com.henry.dalapp.tasks.TaskRun? = null) {
        if (!validTaskId(target.sessionId) || !validTaskId(eventId)) return
        val tag = noticeTag(target, kind, eventId)
        if (!enabled.value || !permitted() || tag in seen) return
        val channel = when (kind) {
            TaskNoticeKind.APPROVAL, TaskNoticeKind.INPUT -> ATTENTION
            TaskNoticeKind.FAILURE, TaskNoticeKind.REMOTE_ERROR -> FAILED
            TaskNoticeKind.REMINDER -> REMINDERS
            TaskNoticeKind.CHANGE -> CHANGES
            else -> FINISHED
        }
        if (target is TaskNotificationTarget.Remote && channel == ATTENTION) {
            // Remember an unresolved slot across document and process restarts.
            // Persist only bounded opaque tags. A confirmed clear re-arms the slot.
            val recent = pendingTags()
            if (tag in recent) return
            prefs.edit().putString(REMOTE_PENDING_SEEN, (recent + tag).takeLast(128).joinToString(",")).apply()
        }
        ensureChannels()
        val launch = launchIntent(target, tag)
        val localApproval = target is TaskNotificationTarget.Local && kind == TaskNoticeKind.APPROVAL
        val title = when (kind) {
            TaskNoticeKind.COMPLETION -> R.string.task_notice_completed
            TaskNoticeKind.FAILURE -> R.string.task_notice_failed
            TaskNoticeKind.CHANGE -> R.string.task_notice_change
            TaskNoticeKind.REMINDER -> R.string.task_notice_reminder
            TaskNoticeKind.REMOTE_ENDED -> R.string.task_notice_remote_ended
            TaskNoticeKind.REMOTE_ERROR -> R.string.task_notice_remote_error
            TaskNoticeKind.APPROVAL -> if (localApproval) R.string.generation_approval_title else R.string.task_notice_approval
            TaskNoticeKind.INPUT -> R.string.task_notice_input
        }
        val body = when {
            localApproval -> R.string.generation_approval_body
            target is TaskNotificationTarget.Local && target.sessionId.startsWith(com.henry.dalapp.ui.navigation.TASK_RUN_NOTIFICATION_PREFIX) -> R.string.task_notice_run_body
            target is TaskNotificationTarget.Local -> R.string.task_notice_local_body
            else -> R.string.task_notice_remote_body
        }
        val notice = Notification.Builder(app, channel)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(app.getString(title))
            .setContentText(app.getString(body))
            .setContentIntent(launch)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (kind == TaskNoticeKind.REMINDER && reminder != null) {
                    setPublicVersion(Notification.Builder(app, channel)
                        .setSmallIcon(android.R.drawable.ic_popup_reminder)
                        .setContentTitle(app.getString(title)).setContentText(app.getString(body)).build())
                    setContentTitle(reminder.title)
                    setContentText(reminder.detail)
                    setStyle(Notification.BigTextStyle().bigText(reminder.detail))
                }
            }
            .build()
        try {
            manager.notify(tag, 0, notice)
            seen[tag] = Unit
        } catch (_: SecurityException) {
            // Android may revoke permission after the check.
        }
    }

    @Synchronized fun dismiss(target: TaskNotificationTarget, kind: TaskNoticeKind, eventId: String) {
        val tag = noticeTag(target, kind, eventId)
        if (target is TaskNotificationTarget.Remote && (kind == TaskNoticeKind.APPROVAL || kind == TaskNoticeKind.INPUT)) {
            seen.remove(tag)
            val recent = pendingTags()
            if (tag in recent) prefs.edit().putString(REMOTE_PENDING_SEEN, (recent - tag).joinToString(",")).apply()
        }
        manager.cancel(tag, 0)
    }

    private fun pendingTags() = prefs.getString(REMOTE_PENDING_SEEN, "").orEmpty().split(',').filter { it.isNotEmpty() }

    internal fun localGenerationIntent(sessionId: String?): PendingIntent = if (sessionId == null) {
        PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    } else launchIntent(TaskNotificationTarget.Local(sessionId), "${TAG_PREFIX}generation:$sessionId")

    private fun launchIntent(target: TaskNotificationTarget, tag: String): PendingIntent {
        val intent = Intent(app, MainActivity::class.java).setAction(OPEN_TASK)
            .setData(Uri.fromParts(URI_SCHEME, tag, null))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(SESSION, target.sessionId)
        if (target is TaskNotificationTarget.Remote) intent.putExtra(DEVICE, target.deviceKey)
        intent.putExtra(SIGNATURE, taskClickSignature(clickKey, tag, target))
        return PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private val clickKey by lazy {
        readClickKey() ?: ByteArray(32).also { key ->
            SecureRandom().nextBytes(key)
            prefs.edit().putString(CLICK_KEY, Base64.getEncoder().encodeToString(key)).apply()
        }
    }

    private fun readClickKey(): ByteArray? = prefs.getString(CLICK_KEY, null)?.let {
        Base64.getDecoder().decode(it)
    }

    fun target(intent: Intent?): TaskNotificationTarget? {
        if (intent?.action != OPEN_TASK || intent.data?.scheme != URI_SCHEME) return null
        val tag = intent.data?.schemeSpecificPart?.takeIf { it.startsWith(TAG_PREFIX) } ?: return null
        val session = intent.getStringExtra(SESSION)?.takeIf(::validTaskId) ?: return null
        val device = intent.getStringExtra(DEVICE)
        val target = when {
            device == null -> TaskNotificationTarget.Local(session)
            device.length == 64 && device.all { it in '0'..'9' || it in 'a'..'f' } -> TaskNotificationTarget.Remote(device, session)
            else -> return null
        }
        val signature = intent.getStringExtra(SIGNATURE)?.takeIf { it.length == 43 } ?: return null
        val key = readClickKey() ?: return null
        val expected = taskClickSignature(key, tag, target)
        return target.takeIf { MessageDigest.isEqual(signature.encodeToByteArray(), expected.encodeToByteArray()) }
    }

    fun ensureChannels() {
        manager.createNotificationChannels(listOf(
            ATTENTION to R.string.task_notifications_attention,
            FINISHED to R.string.task_notifications_finished,
            FAILED to R.string.task_notifications_failed,
            REMINDERS to R.string.task_notice_reminder,
            CHANGES to R.string.task_notifications_changes,
        ).map { (id, label) -> NotificationChannel(id, app.getString(label), NotificationManager.IMPORTANCE_DEFAULT) })
    }

    companion object {
        private const val FAILED = "task_failure"
        private const val REMINDERS = "task_reminder"
        private const val CHANGES = "task_change"
        private const val CLICK_KEY = "notification_click_key"
        private const val SIGNATURE = "task.signature"
        private const val REMOTE_PENDING_SEEN = "remote_pending_seen"
        private const val OPEN_TASK = "com.henry.dalapp.OPEN_TASK_NOTIFICATION"
        private const val URI_SCHEME = "dalapp-task"
        private const val SESSION = "task.session"
        private const val DEVICE = "task.device"
        private const val FINISHED = "task_finished"
        private const val ATTENTION = "task_attention"
        private const val TAG_PREFIX = "task-notice:"
        private const val LOCAL_APPROVAL_TAG_PREFIX = "${TAG_PREFIX}local-approval:"

        private fun noticeTag(target: TaskNotificationTarget, kind: TaskNoticeKind, eventId: String): String {
            val owner = (target as? TaskNotificationTarget.Remote)?.deviceKey.orEmpty()
            val prefix = if (target is TaskNotificationTarget.Local && kind == TaskNoticeKind.APPROVAL) {
                LOCAL_APPROVAL_TAG_PREFIX
            } else TAG_PREFIX
            return prefix + taskDeviceKey("$owner\u0000${target.sessionId}\u0000${kind.name}\u0000$eventId")
        }
    }
}

internal fun taskClickSignature(key: ByteArray, tag: String, target: TaskNotificationTarget): String {
    val deviceKey = (target as? TaskNotificationTarget.Remote)?.deviceKey.orEmpty()
    val input = "$tag\u0000$deviceKey\u0000${target.sessionId}".encodeToByteArray()
    val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(input))
}

internal fun validTaskId(id: String): Boolean = id.length in 1..512 && id.none { it.isISOControl() || it.isWhitespace() }

internal fun taskDeviceKey(root: String): String = MessageDigest.getInstance("SHA-256")
    .digest(root.encodeToByteArray()).joinToString("") { "%02x".format(it) }
