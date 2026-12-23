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
import com.henry.dalapp.integration.ReplyNotifications
import com.henry.dalapp.integration.SYSTEM_DRAFT_TEXT_LIMIT
import com.henry.dalapp.session.TaskAlerts
import com.henry.dalapp.ui.navigation.TASK_RUN_NOTIFICATION_PREFIX
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface TaskNotificationTarget {
    val sessionId: String
    data class Local(override val sessionId: String) : TaskNotificationTarget {
        val taskRunId = sessionId.takeIf { it.startsWith(TASK_RUN_NOTIFICATION_PREFIX) }?.removePrefix(TASK_RUN_NOTIFICATION_PREFIX)
    }
    data class Remote(val deviceKey: String, override val sessionId: String) : TaskNotificationTarget
}

internal enum class TaskNoticeKind { COMPLETION, REMOTE_ENDED, REMOTE_ERROR, APPROVAL, INPUT, FAILURE, REMINDER, CHANGE }

internal class TaskNotifications(
    context: Context,
    private val canQuickReply: (String) -> Boolean = { target ->
        (context.applicationContext as? DalappApplication)?.graph?.localChat?.canQuickReply(target) == true
    },
) : TaskAlerts {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("task_notifications", Context.MODE_PRIVATE)
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val _enabled = MutableStateFlow(prefs.getBoolean("enabled", false))
    val enabled = _enabled.asStateFlow()
    private val _permission = MutableStateFlow(permitted())
    val permission = _permission.asStateFlow()
    private val _appVisible = MutableStateFlow(false)
    val appVisible = _appVisible.asStateFlow()

    private val replies = ReplyNotifications(app, manager, NOTICE_ID)
    val replyEnabled = replies.enabled
    @Synchronized fun setReplyEnabled(value: Boolean) = replies.setEnabled(value)
    @Synchronized fun dismissReply(intent: Intent) = replies.dismissed(intent)
    @Synchronized fun beginReply(intent: Intent, unlocked: Boolean) = replies.begin(intent, unlocked && enabled.value && permitted())
    @Synchronized fun stillAuthorizedToReply(intent: Intent) = enabled.value && permitted() && replies.stillAuthorized(intent)
    @Synchronized fun finishReply(ticket: ReplyNotifications.Ticket, status: Int) = replies.finish(ticket, status)
    @Synchronized fun expireReply(intent: Intent, status: Int) = replies.expire(intent, status)

    // Process-only: no reply text belongs in a notification, PendingIntent, or preferences.
    private val replyDrafts = mutableMapOf<String, String>()
    private val _replyDraftTargets = MutableStateFlow(emptySet<String>())
    val replyDraftTargets = _replyDraftTargets.asStateFlow()

    @Synchronized fun retainReplyDraft(target: String, text: String): Boolean {
        val old = replyDrafts[target]
        val separator = if (old == null) 0 else 1
        if (text.isBlank() || text.length > SYSTEM_DRAFT_TEXT_LIMIT - (old?.length ?: 0) - separator ||
            (old == null && replyDrafts.size >= 12)) return false
        replyDrafts[target] = if (old == null) text else "$old\n$text"
        _replyDraftTargets.value = replyDrafts.keys.toSet()
        return true
    }

    /** A failed hand-off retains the original text; a different target cannot retrieve it. */
    @Synchronized fun takeReplyDraft(target: String, accept: (String) -> Boolean): Boolean {
        val draft = replyDrafts[target] ?: return false
        if (!accept(draft)) return false
        replyDrafts.remove(target)
        _replyDraftTargets.value = replyDrafts.keys.toSet()
        return true
    }

    // Only unanswered requests can outlive a foreground session. Never queue completed turns.
    private data class Waiting(val target: TaskNotificationTarget, val kind: TaskNoticeKind, val eventId: String)
    private val waiting = mutableMapOf<String, Waiting>()
    data class InAppReminder(val target: TaskNotificationTarget.Local, val title: String)
    private val _reminders = MutableStateFlow<List<InAppReminder>>(emptyList())
    val reminders = _reminders.asStateFlow()

    @Synchronized fun setAppVisible(visible: Boolean) {
        if (_appVisible.value == visible) return
        _appVisible.value = visible
        if (!visible) {
            val outstanding = waiting.values.toList()
            waiting.clear()
            for (request in outstanding) post(request.target, request.kind, request.eventId)
        }
    }

    @Synchronized fun dismissReminder(item: InAppReminder) { _reminders.value -= item }

    @Synchronized fun forgetPendingDevice(deviceKey: String, sessionId: String? = null) {
        // Losing observation is not evidence of resolution. Retain deduplication for already posted alerts.
        waiting.values.removeAll {
            val remote = it.target as? TaskNotificationTarget.Remote
            remote != null && remote.deviceKey == deviceKey && (sessionId == null || remote.sessionId == sessionId)
        }
    }

    // Do not clear other assistants' unread results, scheduled reminders or unresolved requests.
    @Synchronized fun chatOpened(sessionId: String) {
        if (appVisible.value) {
            val tag = chatResultTag(sessionId)
            replies.revoke(tag)
            manager.cancel(tag, NOTICE_ID)
        }
    }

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
        if (!value) {
            replies.revokeAll()
            waiting.clear()
            _reminders.value = emptyList()
            manager.activeNotifications.filter { it.tag?.startsWith(TAG_PREFIX) == true }
                .forEach { manager.cancel(it.tag, it.id) }
        }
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
        if (!enabled.value || !validTaskId(target.sessionId) || !validTaskId(eventId)) return
        if (target is TaskNotificationTarget.Local && target.taskRunId == null &&
            (kind == TaskNoticeKind.COMPLETION || kind == TaskNoticeKind.FAILURE) &&
            com.henry.dalapp.storage.ChatPresentationStore.get(app).isMuted(target.sessionId)) return
        val tag = noticeTag(target, kind, eventId)
        if (tag in seen || !permitted()) return
        val channel = when (kind) {
            TaskNoticeKind.APPROVAL, TaskNoticeKind.INPUT -> ATTENTION
            TaskNoticeKind.FAILURE, TaskNoticeKind.REMOTE_ERROR -> FAILED
            TaskNoticeKind.REMINDER -> REMINDERS
            TaskNoticeKind.CHANGE -> CHANGES
            else -> FINISHED
        }
        if (appVisible.value) {
            if (channel == ATTENTION) {
                // A port can report the same slot many times. Only an outstanding request can
                // notify on departure, and only once until the explicit dismissal re-arms it.
                waiting[tag] = Waiting(target, kind, eventId)
            } else {
                seen[tag] = Unit
                if (target is TaskNotificationTarget.Local && target.taskRunId != null) {
                    _reminders.value += InAppReminder(target, reminder?.title ?: app.getString(titleFor(target, kind)))
                }
            }
            return
        }
        val remotePending = target is TaskNotificationTarget.Remote && channel == ATTENTION
        if (remotePending && tag in pendingTags()) return
        ensureChannels()
        val chatResult = target is TaskNotificationTarget.Local && target.taskRunId == null &&
            (kind == TaskNoticeKind.COMPLETION || kind == TaskNoticeKind.FAILURE)
        val slot = if (chatResult) chatResultTag(target.sessionId) else tag
        val launch = launchIntent(target, slot)
        val title = titleFor(target, kind)
        val body = when {
            target is TaskNotificationTarget.Local && kind == TaskNoticeKind.APPROVAL -> R.string.generation_approval_body
            target is TaskNotificationTarget.Local && target.taskRunId != null -> R.string.task_notice_run_body
            target is TaskNotificationTarget.Local -> R.string.task_notice_local_body
            else -> R.string.task_notice_remote_body
        }
        val builder = Notification.Builder(app, channel)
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
        val ticket = if (chatResult && kind == TaskNoticeKind.COMPLETION && replyEnabled.value) {
            if (canQuickReply(target.sessionId)) replies.decorate(builder, slot, target.sessionId)
            else {
                builder.addAction(Notification.Action.Builder(null, app.getString(R.string.notification_reply_open), launch).build())
                null
            }
        } else null
        try {
            manager.notify(slot, NOTICE_ID, builder.build())
            if (chatResult) replies.posted(slot, ticket)
            seen[tag] = Unit
            // Persist only opaque tags for outstanding remote requests. A confirmed clear re-arms the slot.
            if (remotePending) prefs.edit().putString(REMOTE_PENDING_SEEN,
                (pendingTags() + tag).takeLast(128).joinToString(",")).apply()
        } catch (_: SecurityException) {
            // Android may revoke permission after the check.
        }
    }

    private fun titleFor(target: TaskNotificationTarget, kind: TaskNoticeKind) = when (kind) {
        TaskNoticeKind.COMPLETION -> R.string.task_notice_completed
        TaskNoticeKind.FAILURE -> R.string.task_notice_failed
        TaskNoticeKind.CHANGE -> R.string.task_notice_change
        TaskNoticeKind.REMINDER -> R.string.task_notice_reminder
        TaskNoticeKind.REMOTE_ENDED -> R.string.task_notice_remote_ended
        TaskNoticeKind.REMOTE_ERROR -> R.string.task_notice_remote_error
        TaskNoticeKind.APPROVAL -> if (target is TaskNotificationTarget.Local) R.string.generation_approval_title else R.string.task_notice_approval
        TaskNoticeKind.INPUT -> R.string.task_notice_input
    }

    @Synchronized fun dismiss(target: TaskNotificationTarget, kind: TaskNoticeKind, eventId: String) {
        val tag = noticeTag(target, kind, eventId)
        waiting.remove(tag)
        if (target is TaskNotificationTarget.Remote && (kind == TaskNoticeKind.APPROVAL || kind == TaskNoticeKind.INPUT)) {
            seen.remove(tag)
            val recent = pendingTags()
            if (tag in recent) prefs.edit().putString(REMOTE_PENDING_SEEN, (recent - tag).joinToString(",")).apply()
        }
        manager.cancel(tag, NOTICE_ID)
    }

    private fun pendingTags() = prefs.getString(REMOTE_PENDING_SEEN, "").orEmpty().split(',').filter { it.isNotEmpty() }

    internal fun localGenerationIntent(sessionId: String): PendingIntent =
        launchIntent(TaskNotificationTarget.Local(sessionId), "${TAG_PREFIX}generation:$sessionId")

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
        private const val NOTICE_ID = 0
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

        private fun chatResultTag(sessionId: String) = "${TAG_PREFIX}chat:${taskDeviceKey(sessionId)}"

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
