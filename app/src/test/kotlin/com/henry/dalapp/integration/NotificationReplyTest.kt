package com.henry.dalapp.integration

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.R
import com.henry.dalapp.TaskNoticeKind
import com.henry.dalapp.TaskNotificationTarget
import com.henry.dalapp.TaskNotifications
import com.henry.dalapp.ui.navigation.TASK_RUN_NOTIFICATION_PREFIX
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NotificationReplyTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private lateinit var notices: TaskNotifications

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notices = TaskNotifications(app).apply { setEnabled(true) }
    }

    @Test fun onlyOptedInBackgroundPhoneChatCompletionCanReply() {
        notices.localCompleted("default", "first")
        assertTrue(notification("default").replyActions().isEmpty())
        notices.setReplyEnabled(true)
        notices.localCompleted("phone", "second")
        notices.localFailed("failed", "third")
        notices.localApprovalRequested("approval", "fourth")
        notices.post(TaskNotificationTarget.Local(TASK_RUN_NOTIFICATION_PREFIX + "scheduled"),
            TaskNoticeKind.COMPLETION, "fifth")
        notices.post(TaskNotificationTarget.Remote("a".repeat(64), "web"), TaskNoticeKind.REMOTE_ENDED, "sixth")
        notices.setAppVisible(true)
        notices.localCompleted("foreground", "seventh")
        assertEquals(6, manager.activeNotifications.size)
        val action = notification("phone").replyActions().single()
        assertEquals(Notification.Action.SEMANTIC_ACTION_REPLY, action.semanticAction)
        assertTrue(action.isAuthenticationRequired)
        assertFalse(action.actionIntent.isImmutable)
        val pending = shadowOf(action.actionIntent)
        assertTrue(pending.flags and PendingIntent.FLAG_ONE_SHOT != 0)
        assertEquals(NotificationReplyReceiver::class.java.name, pending.savedIntent.component?.className)
        assertEquals(1, manager.activeNotifications.sumOf { it.notification.replyActions().size })
        notices.setReplyEnabled(false)
        assertTrue(notification("phone").replyActions().isEmpty())
    }

    @Test fun resultBelongsToThatExactNotificationAndCannotReplayWhileSending() = runTest {
        notices.setReplyEnabled(true)
        notices.localCompleted("first", "run-a")
        notices.localCompleted("second", "run-a")
        val first = reply("first", "send the original text")
        val second = reply("second", "unrelated")
        assertFalse(first.filterEquals(second))
        var sends = 0
        val status = notices.receiveReply(first.putExtra("target", "second")) { target, text, questionId ->
            sends++
            assertEquals("first", target)
            assertEquals("send the original text", text)
            assertTrue(questionId.isNotBlank())
            assertExpired(first)
            true
        }
        assertEquals(R.string.notification_reply_sent, status)
        assertEquals(1, sends)
        assertExpired(first)
        assertTrue(notification("first").replyActions().isEmpty())
        assertEquals(1, notification("second").replyActions().size)
    }

    @Test fun oldDismissedOrRestartedNotificationsCannotSend() = runTest {
        notices.setReplyEnabled(true)
        notices.localCompleted("phone", "old")
        val old = reply("phone", "old draft")
        notices.localCompleted("phone", "new")
        val fresh = reply("phone", "new draft")
        assertExpired(old)
        notices.localFailed("phone", "failure")
        assertExpired(fresh)
        notices.localCompleted("phone", "next")
        val removed = reply("phone", "dismissed draft")
        val posted = manager.activeNotifications.single()
        manager.cancel(posted.tag, posted.id)
        assertExpired(removed)
        notices.localCompleted("phone", "last")
        val restarted = reply("phone", "draft from before restart")
        notices = TaskNotifications(app)
        assertExpired(restarted)
    }

    @Test fun optingOutRevokesExistingTicketsEvenAfterOptingBackIn() = runTest {
        notices.setReplyEnabled(true)
        notices.localCompleted("phone", "old")
        val old = reply("phone", "draft")
        notices.setReplyEnabled(false)
        notices.setReplyEnabled(true)
        assertExpired(old)
        notices.localCompleted("phone", "new")
        val fresh = reply("phone", "draft")
        notices.setAppVisible(true)
        notices.chatOpened("phone")
        assertExpired(fresh)
    }

    @Test fun failureIsNotAcknowledgedAsSentOrWrittenOverTheNextCompletion() = runTest {
        notices.setReplyEnabled(true)
        notices.localCompleted("phone", "old")
        val old = reply("phone", "draft")
        assertEquals(R.string.notification_reply_not_saved, notices.receiveReply(old) { _, _, _ ->
            notices.localCompleted("phone", "new completion")
            false
        })
        assertExpired(old)
        val fresh = reply("phone", "new draft")
        assertEquals(R.string.notification_reply_not_saved, notices.receiveReply(fresh) { _, _, _ -> false })
        assertTrue(notification("phone").replyActions().isEmpty())
        assertExpired(fresh)
    }

    private suspend fun assertExpired(intent: Intent) {
        assertEquals(R.string.notification_reply_expired, notices.receiveReply(intent) { _, _, _ ->
            error("An expired notification must not send anything")
        })
    }

    private fun notification(target: String) = manager.activeNotifications.map { it.notification }.single {
        notices.target(shadowOf(it.contentIntent).savedIntent)?.sessionId == target
    }

    private fun reply(target: String, text: String): Intent {
        val action = notification(target).replyActions().single()
        val intent = Intent(shadowOf(action.actionIntent).savedIntent)
        RemoteInput.addResultsToIntent(action.remoteInputs, intent, Bundle().apply {
            putCharSequence(action.remoteInputs.single().resultKey, text)
        })
        return intent
    }

    private fun Notification.replyActions() = actions.orEmpty().filter { !it.remoteInputs.isNullOrEmpty() }
}
