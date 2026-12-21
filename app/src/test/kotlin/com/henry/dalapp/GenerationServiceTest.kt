package com.henry.dalapp

import android.Manifest
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.session.GenerationPhase
import com.henry.dalapp.session.GenerationProgress
import com.henry.dalapp.session.GenerationStopped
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

    private val manager get() = app.getSystemService(android.app.NotificationManager::class.java)
    private val alerts get() = app.graph.taskAlerts as TaskNotifications

    private fun start(ticket: String = checkNotNull(host.pendingStart), startId: Int = 1): GenerationService {
        val service = controller?.get() ?: Robolectric.buildService(GenerationService::class.java)
            .create().also { controller = it }.get()
        assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(
            Intent(app, GenerationService::class.java).putExtra(GenerationService.WORK_ID, ticket), 0, startId,
        ))
        return service
    }

    private fun androidNotices(): List<android.app.Notification> = manager.activeNotifications
        .filter { it.notification.channelId == "local_generation" }.map { it.notification }

    private fun ownerOf(notice: android.app.Notification) =
        (alerts.target(shadowOf(notice.contentIntent).savedIntent) as? TaskNotificationTarget.Local)?.sessionId

    private fun stopIntent(notice: android.app.Notification): Intent =
        shadowOf(notice.actions.single().actionIntent).savedIntent

    @Test fun requestsWaitForForegroundAndFinishRemovesService() = runTest {
        var requests = 0
        val finish = CompletableDeferred<Unit>()
        val job = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("chat-one")) { requests++; finish.await() }
        }
        assertEquals(0, requests)
        val service = start()
        assertEquals(1, requests)
        val notice = shadowOf(service).lastForegroundNotification
        val click = shadowOf(notice.contentIntent).savedIntent
        assertEquals(TaskNotificationTarget.Local("chat-one"), (app.graph.taskAlerts as TaskNotifications).target(click))
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        finish.complete(Unit)
        job.join()
        runCurrent()
        assertTrue(host.activeWork().isEmpty())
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
        val service = start()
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

    @Test fun groupNoticeStopsAnsweringButKeepsForegroundUntilRemoteStopIsConfirmed() = runTest {
        val owner = "group:remote-stop"
        val answer = CompletableDeferred<Unit>()
        val stopRecorded = CompletableDeferred<Unit>()
        val confirmed = CompletableDeferred<Unit>()
        val job = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress(owner), requestStop = {
                host.update(GenerationProgress(owner))
                answer.complete(Unit)
            }) {
                answer.await()
                stopRecorded.complete(Unit)
                confirmed.await()
            }
        }
        val service = start()
        host.update(GenerationProgress(owner, GenerationPhase.APPROVAL))
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        service.onStartCommand(stopIntent(shadowOf(service).lastForegroundNotification), 0, 2)
        runCurrent()
        assertTrue(stopRecorded.isCompleted)
        assertTrue(job.isActive)
        assertTrue(host.attachedTo(service))
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        confirmed.complete(Unit)
        job.join()
        runCurrent()
        assertFalse(job.isCancelled)
        assertFalse(host.attachedTo(service))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test fun foregroundResultsAreNotReplayedAndReturningClearsOnlyTheOpenedChat() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        alerts.setEnabled(true)
        val remote = TaskNotificationTarget.Remote("a".repeat(64), "web")
        fun results() {
            alerts.localCompleted("chat", "run")
            alerts.localFailed("other", "failed")
            alerts.post(remote, TaskNoticeKind.REMOTE_ENDED, "1")
            alerts.post(remote, TaskNoticeKind.REMOTE_ERROR, "2")
        }
        alerts.setAppVisible(true)
        results()
        assertTrue(manager.activeNotifications.isEmpty())
        alerts.setAppVisible(false)
        results()
        assertTrue(manager.activeNotifications.isEmpty())
        repeat(2) { alerts.localCompleted("chat", "next") }
        alerts.localFailed("other", "next")
        alerts.post(remote, TaskNoticeKind.REMOTE_ENDED, "3")
        alerts.chatOpened("chat") // A paused screen cannot consume a result from the background.
        assertEquals(3, manager.activeNotifications.size)
        alerts.setAppVisible(true)
        alerts.chatOpened("chat")
        val targets = manager.activeNotifications.map { alerts.target(shadowOf(it.notification.contentIntent).savedIntent) }
        assertEquals(setOf(TaskNotificationTarget.Local("other"), remote), targets.toSet())
        alerts.setEnabled(false)
    }

    @Test fun onlyOutstandingApprovalsAndInputCanAlertOnDeparture() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        alerts.setEnabled(true)
        val remote = TaskNotificationTarget.Remote("a".repeat(64), "web")
        val disconnected = remote.copy(deviceKey = "b".repeat(64))
        alerts.setAppVisible(true)
        alerts.localApprovalRequested("chat", "answered")
        alerts.localApprovalResolved("chat", "answered")
        alerts.localApprovalRequested("chat", "waiting")
        alerts.post(disconnected, TaskNoticeKind.INPUT, "current")
        alerts.forgetPendingDevice(disconnected.deviceKey)
        repeat(2) { alerts.post(remote, TaskNoticeKind.INPUT, "current") }
        alerts.post(remote, TaskNoticeKind.APPROVAL, "current")
        alerts.dismiss(remote, TaskNoticeKind.APPROVAL, "current")
        assertTrue(manager.activeNotifications.isEmpty())
        alerts.setAppVisible(false)
        assertEquals(2, manager.activeNotifications.size)
        alerts.localApprovalResolved("chat", "waiting")
        val input = manager.activeNotifications.single()
        assertEquals(remote, alerts.target(shadowOf(input.notification.contentIntent).savedIntent))
        manager.cancel(input.tag, input.id) // User swiped away a still-pending input request.
        alerts.setAppVisible(true)
        alerts.post(remote, TaskNoticeKind.INPUT, "current")
        alerts.setAppVisible(false)
        assertTrue(manager.activeNotifications.isEmpty())
        alerts.dismiss(remote, TaskNoticeKind.INPUT, "current")
        alerts.post(remote, TaskNoticeKind.INPUT, "current")
        assertEquals(1, manager.activeNotifications.size)
        alerts.setAppVisible(true)
        alerts.localApprovalRequested("chat", "disabled")
        alerts.setEnabled(false)
        alerts.setEnabled(true)
        alerts.setAppVisible(false)
        assertTrue(manager.activeNotifications.isEmpty())
        alerts.setEnabled(false)
    }

    @Test fun interruptedObservationNeedsAFreshSnapshotButDoesNotRearmAnAlreadyPostedRequest() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        alerts.setEnabled(true)
        val a = TaskNotificationTarget.Remote("a".repeat(64), "first")
        val b = a.copy(sessionId = "second")
        alerts.setAppVisible(true)
        alerts.post(a, TaskNoticeKind.INPUT, "current")
        alerts.post(b, TaskNoticeKind.INPUT, "current")
        alerts.forgetPendingDevice(a.deviceKey, a.sessionId)
        alerts.setAppVisible(false)
        val remaining = manager.activeNotifications.single()
        assertEquals(b, alerts.target(shadowOf(remaining.notification.contentIntent).savedIntent))
        // A fresh snapshot is eligible for first delivery, but losing it again is not resolution.
        alerts.post(a, TaskNoticeKind.INPUT, "current")
        assertEquals(2, manager.activeNotifications.size)
        alerts.forgetPendingDevice(a.deviceKey)
        manager.cancelAll()
        alerts.setAppVisible(true)
        alerts.post(a, TaskNoticeKind.INPUT, "current")
        alerts.setAppVisible(false)
        assertTrue(manager.activeNotifications.isEmpty())
        alerts.dismiss(a, TaskNoticeKind.INPUT, "current")
        alerts.post(a, TaskNoticeKind.INPUT, "current")
        assertEquals(1, manager.activeNotifications.size)
        alerts.setEnabled(false)
    }

    @Test fun foregroundScheduleHasAnActionableInAppResultAndNoDelayedSystemCopy() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        alerts.setEnabled(true)
        alerts.setAppVisible(true)
        val target = TaskNotificationTarget.Local(com.henry.dalapp.ui.navigation.TASK_RUN_NOTIFICATION_PREFIX + "run-id")
        repeat(2) { alerts.post(target, TaskNoticeKind.REMINDER, "run-id") }
        val item = alerts.reminders.value.single()
        assertEquals(target, item.target)
        alerts.dismissReminder(item)
        assertTrue(alerts.reminders.value.isEmpty())
        alerts.setAppVisible(false)
        assertTrue(manager.activeNotifications.isEmpty())
        alerts.post(target, TaskNoticeKind.CHANGE, "change")
        assertEquals(1, manager.activeNotifications.size)
        alerts.setEnabled(false)
    }

    @Test fun visibleAppKeepsOneQuietServiceNoticeWithoutStoppingParallelWork() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        alerts.setAppVisible(true)
        for (owner in listOf("first", "second")) backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress(owner)) { awaitCancellation() }
        }
        start()
        val notice = androidNotices().single()
        assertEquals("first", ownerOf(notice))
        assertTrue(notice.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(notice.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
        val channel = checkNotNull(manager.getNotificationChannel(notice.channelId))
        assertEquals(android.app.NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        assertFalse(channel.canShowBadge())
        host.update(GenerationProgress("second", GenerationPhase.APPROVAL))
        alerts.setAppVisible(false)
        runCurrent()
        assertEquals(setOf("first", "second"), androidNotices().map(::ownerOf).toSet())
        alerts.setAppVisible(true)
        runCurrent()
        assertEquals("first", ownerOf(androidNotices().single()))
        assertEquals(2, host.activeWork().size)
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
        start()
        host.update(GenerationProgress("chat-approval", GenerationPhase.APPROVAL))
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        host.update(GenerationProgress("chat-approval", GenerationPhase.GENERATING))
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test fun destroyingOldServiceDoesNotCancelTheNextTask() = runTest {
        val first = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("chat-first")) { awaitCancellation() }
        }
        start()
        first.cancel()
        first.join()
        val second = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("chat-second")) { awaitCancellation() }
        }
        val next = checkNotNull(host.pendingStart)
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
        val service = start()
        assertEquals(1, requests)
        service.onTimeout(1, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(host.activeWork().isEmpty())
        assertEquals(1, requests)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test fun failedForegroundStartPreservesUnsubmittedWork() = runTest {
        var requests = 0
        var failed = false
        val job = backgroundScope.launch(Dispatchers.Main) {
            try {
                host.run(GenerationProgress("rejected")) { requests++ }
            } catch (_: GenerationUnavailable) { failed = true }
        }
        host.rejectStart(checkNotNull(host.pendingStart), IllegalStateException("not allowed"))
        job.join()
        assertTrue(failed)
        assertEquals(0, requests)
        assertTrue(host.activeWork().isEmpty())
    }

    @Test fun bothRecipientsOutliveDispatchAndTheIssuerCanFinishAnotherTurnWhileTheyWork() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val entered = mutableSetOf<String>()
        val recipients = mapOf("research" to GenerationPhase.GENERATING, "design" to GenerationPhase.APPROVAL)
        val caller = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("delegator")) {
                for ((id, phase) in recipients) {
                    backgroundScope.launch(Dispatchers.Main, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        host.run(GenerationProgress(id, phase)) {
                            entered += id
                            awaitCancellation()
                        }
                    }
                }
            }
        }
        assertTrue(entered.isEmpty())
        assertNotNull(shadowOf(app).nextStartedService)
        val service = start()
        caller.join()
        assertEquals(recipients.keys, entered)
        var visibleDuringFollowUp = emptySet<String>()
        val followUp = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("delegator", GenerationPhase.GENERATING)) {
                visibleDuringFollowUp = host.activeWork().map { it.progress.conversationId }.toSet()
            }
        }
        followUp.join()
        assertEquals(recipients.keys + "delegator", visibleDuringFollowUp)
        assertEquals(recipients.keys, androidNotices().map(::ownerOf).toSet())
        assertNull(shadowOf(app).nextStartedService)
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        service.onStartCommand(stopIntent(androidNotices().single { ownerOf(it) == "research" }), 0, 2)
        runCurrent()
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        val remaining = androidNotices().single()
        assertEquals("design", ownerOf(remaining))
        service.onStartCommand(stopIntent(remaining), 0, 3)
        runCurrent()
        assertTrue(host.activeWork().isEmpty())
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun overlappingStartSharesPromotionAndStopTargetsOnlySelectedOwner() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        var calls = 0
        val asking = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("asking", GenerationPhase.APPROVAL)) { calls++; awaitCancellation() }
        }
        val running = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("running", GenerationPhase.GENERATING)) { calls++; awaitCancellation() }
        }
        assertEquals(0, calls)
        assertNotNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(app).nextStartedService)
        val service = start()
        assertEquals(2, calls)
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        var stopped: Throwable? = null
        var timedOut: Throwable? = null
        running.invokeOnCompletion { stopped = it }
        asking.invokeOnCompletion { timedOut = it }
        val stopRunning = stopIntent(androidNotices().single { ownerOf(it) == "running" })
        service.onStartCommand(stopRunning, 0, 2)
        running.join()
        assertTrue(running.isCancelled)
        assertTrue(stopped is GenerationStopped)
        assertTrue(asking.isActive)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertEquals(listOf("asking"), androidNotices().map(::ownerOf))
        service.onStartCommand(stopRunning, 0, 3)
        assertTrue(asking.isActive)
        host.update(GenerationProgress("asking", GenerationPhase.GENERATING))
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        service.onTimeout(3, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        asking.join()
        assertTrue(asking.isCancelled)
        assertFalse(timedOut is GenerationStopped)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertTrue(androidNotices().isEmpty())
    }

    @Test fun pendingGroupApprovalDoesNotReleaseWakeLockUntilOtherMemberFinishes() = runTest {
        val owner = "group:example"
        val operation = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress(owner)) { awaitCancellation() }
        }
        start()
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        host.update(GenerationProgress(owner, GenerationPhase.APPROVAL, keepsAwake = true))
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        host.update(GenerationProgress(owner, GenerationPhase.APPROVAL, keepsAwake = false))
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertTrue(operation.isActive)
    }

    @Test fun duplicateOwnerCannotEnterOrReplaceAnExistingForegroundOperation() = runTest {
        val existing = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("existing")) { awaitCancellation() }
        }
        start()
        var duplicateEntered = false
        val failure = runCatching { host.run(GenerationProgress("existing")) { duplicateEntered = true } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse(duplicateEntered)
        assertTrue(existing.isActive)
        assertEquals("existing", host.activeWork().single().progress.conversationId)
    }
    @Test fun destroyingServiceCancelsEachOwnersWorkWithoutRestart() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val owners = mapOf("working" to GenerationPhase.GENERATING, "approval" to GenerationPhase.APPROVAL)
        val cleaned = mutableSetOf<String>()
        val operations = owners.map { (owner, phase) ->
            backgroundScope.launch(Dispatchers.Main) {
                host.run(GenerationProgress(owner, phase)) {
                    try { awaitCancellation() } finally { cleaned += owner }
                }
            }
        }
        start()
        controller!!.destroy()
        controller = null
        operations.forEach { it.join(); assertTrue(it.isCancelled) }
        assertEquals(owners.keys, cleaned)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertTrue(androidNotices().isEmpty())
        assertTrue(host.activeWork().isEmpty())
        assertNull(host.pendingStart)
    }

    @Test fun cancellingFirstWaiterDoesNotStrandAnotherOperationOnItsStartupTicket() = runTest {
        val first = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("first")) { fail("Cancelled operation started") }
        }
        val started = CompletableDeferred<Unit>()
        val second = backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("second")) { started.complete(Unit) }
        }
        first.cancel()
        first.join()
        assertFalse(started.isCompleted)
        start()
        second.join()
        assertTrue(started.isCompleted)
        assertTrue(host.activeWork().isEmpty())
    }

    @Test fun coldHostClearsOnlyStaleAuxiliaryNoticesWithoutRestoringWork() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("primary")) { awaitCancellation() }
        }
        backgroundScope.launch(Dispatchers.Main) {
            host.run(GenerationProgress("secondary")) { awaitCancellation() }
        }
        start()
        assertEquals(setOf("primary", "secondary"), androidNotices().map(::ownerOf).toSet())
        // A replacement process has no operations; Android separately owns the live FGS notice.
        val restarted = GenerationServiceHost(app)
        assertTrue(restarted.activeWork().isEmpty())
        assertNull(restarted.pendingStart)
        assertEquals(listOf("primary"), androidNotices().map(::ownerOf))
    }

    @Test fun serviceStartWithoutAnInMemoryTaskDoesNotRestoreOrSubmitAnything() {
        val service = Robolectric.buildService(GenerationService::class.java).create()
            .also { controller = it }.get()
        assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(host.activeWork().isEmpty())
    }
}
