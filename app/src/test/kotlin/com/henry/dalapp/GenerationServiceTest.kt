package com.henry.dalapp

import android.Manifest
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.session.GenerationProgress
import com.henry.dalapp.session.GenerationUnavailable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowPowerManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = DalappApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class GenerationServiceTest {
    private val app get() = ApplicationProvider.getApplicationContext<DalappApplication>()
    private val host get() = app.graph.generationHost as GenerationServiceHost
    private var controller: ServiceController<GenerationService>? = null

    @Before fun setup() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun teardown() {
        controller?.destroy()
        Dispatchers.resetMain()
    }

    private fun start(work: GenerationServiceHost.Work, startId: Int = 1): GenerationService {
        val service = controller?.get() ?: Robolectric.buildService(GenerationService::class.java)
            .create().also { controller = it }.get()
        assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(
            Intent(app, GenerationService::class.java).putExtra(GenerationService.WORK_ID, work.id), 0, startId,
        ))
        return service
    }

    @Test fun requestsWaitForForegroundAndFinishRemovesService() = runTest {
        var requests = 0
        val finish = CompletableDeferred<Unit>()
        val job = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("chat-one")) { requests++; finish.await() }
        }
        assertEquals(0, requests)
        val service = start(checkNotNull(host.current))
        assertEquals(1, requests)
        val notice = shadowOf(service).lastForegroundNotification
        val click = shadowOf(notice.contentIntent).savedIntent
        assertEquals(TaskNotificationTarget.Local("chat-one"), (app.graph.taskAlerts as TaskNotifications).target(click))
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        finish.complete(Unit)
        job.join()
        runCurrent()
        assertNull(host.current)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test fun notificationStopCancelsOnceAndStillStopsTheLatestServiceStart() = runTest {
        var requests = 0
        var cleaned = false
        val job = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("chat-stop")) {
                try { requests++; awaitCancellation() } finally { cleaned = true }
            }
        }
        val work = checkNotNull(host.current)
        val service = start(work)
        val stop = shadowOf(shadowOf(service).lastForegroundNotification.actions.single().actionIntent).savedIntent
        service.onStartCommand(stop, 0, 2)
        job.join()
        runCurrent()
        assertTrue(job.isCancelled)
        assertTrue(cleaned)
        assertEquals(1, requests)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test fun localApprovalNoticesOpenOnlyTheirChatAndExpireWithTheWaitingRequest() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val alerts = app.graph.taskAlerts as TaskNotifications
        alerts.setEnabled(true)
        alerts.localApprovalRequested("chat", "first")
        val pending = manager.activeNotifications.single().notification
        assertEquals(TaskNotificationTarget.Local("chat"), alerts.target(shadowOf(pending.contentIntent).savedIntent))
        assertTrue(pending.actions.isNullOrEmpty())
        alerts.localApprovalResolved("chat", "first")
        assertTrue(manager.activeNotifications.isEmpty())
        alerts.localApprovalRequested("chat", "next")
        alerts.localCompleted("chat", "run")
        assertEquals(2, manager.activeNotifications.size)
        TaskNotifications(app) // New process: no approval deferred survived, but completion is still valid.
        assertEquals(1, manager.activeNotifications.size)
        alerts.localApprovalResolved("chat", "next")
        assertEquals(1, manager.activeNotifications.size)
        alerts.setEnabled(false)
    }

    @Test fun scheduledResultUsesItsOwnSignedTargetAndDoesNotDuplicate() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val alerts = app.graph.taskAlerts as TaskNotifications
        val run = TaskNotificationTarget.Local(com.henry.dalapp.ui.navigation.TASK_RUN_NOTIFICATION_PREFIX + "run-id")
        alerts.setEnabled(false)
        alerts.post(run, TaskNoticeKind.REMINDER, "run-id")
        assertTrue(manager.activeNotifications.isEmpty())
        alerts.setEnabled(true)
        val reminder = com.henry.dalapp.tasks.TaskRun("run-id", "plan", "My reminder", 1L,
            com.henry.dalapp.tasks.RunStatus.SUCCEEDED, detail = "Pick up parcel")
        repeat(2) { alerts.post(run, TaskNoticeKind.REMINDER, "run-id", reminder) }
        val note = manager.activeNotifications.single().notification
        assertEquals(reminder.detail, note.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
        assertNotEquals(reminder.detail, checkNotNull(note.publicVersion).extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
        val intent = shadowOf(note.contentIntent).savedIntent
        assertEquals(run, alerts.target(intent))
        alerts.setEnabled(false)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun approvalReleasesWakeLockAndResumeReacquiresIt() = runTest {
        backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("chat-approval")) { awaitCancellation() }
        }
        start(checkNotNull(host.current))
        host.update(GenerationProgress("chat-approval", GenerationPhase.APPROVAL))
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        host.update(GenerationProgress("chat-approval", GenerationPhase.GENERATING))
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test fun destroyingOldServiceDoesNotCancelTheNextTask() = runTest {
        val first = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("chat-first")) { awaitCancellation() }
        }
        start(checkNotNull(host.current))
        first.cancel()
        first.join()
        val second = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("chat-second")) { awaitCancellation() }
        }
        val next = checkNotNull(host.current)
        controller!!.destroy()
        controller = null
        assertTrue(second.isActive)
        val service = start(next, 2)
        second.cancel()
        second.join()
        runCurrent()
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun timeoutCancelsWithoutRestartAndNotificationDenialDoesNotBlockWork() = runTest {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        var requests = 0
        val job = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("chat-timeout")) { requests++; awaitCancellation() }
        }
        val service = start(checkNotNull(host.current))
        assertEquals(1, requests)
        service.onTimeout(1, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        job.join()
        assertTrue(job.isCancelled)
        assertNull(host.current)
        assertEquals(1, requests)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test fun failedForegroundStartPreservesUnsubmittedWork() = runTest {
        var requests = 0
        var failed = false
        val job = backgroundScope.launch(Dispatchers.Main) {
            try {
                host.run(GenerationProgress(null)) { requests++ }
            } catch (_: GenerationUnavailable) { failed = true }
        }
        checkNotNull(host.current).ready.completeExceptionally(GenerationUnavailable(IllegalStateException("not allowed")))
        job.join()
        assertTrue(failed)
        assertEquals(0, requests)
        assertNull(host.current)
    }

    @Test fun serviceStartWithoutAnInMemoryTaskDoesNotRestoreOrSubmitAnything() {
        val service = Robolectric.buildService(GenerationService::class.java).create()
            .also { controller = it }.get()
        assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertNull(host.current)
    }
}
