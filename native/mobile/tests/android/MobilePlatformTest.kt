package com.henry.dalapp.mobile

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** Uses a disposable Android framework sandbox, never a real device, keystore or account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MobileApplication::class)
class MobilePlatformTest {
    private val app get() = ApplicationProvider.getApplicationContext<MobileApplication>()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val lock get() = app.getSystemService(KeyguardManager::class.java)

    @Before fun unlocked() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(lock).setKeyguardLocked(false)
        shadowOf(lock).setIsDeviceLocked(false)
    }

    private fun post(): NotificationReply.Card {
        assertTrue(MobileWakeJob.canNotify(app))
        val builder = MobileWakeJob.notification(app)
        val notice = JSONObject().put("kind", JSONObject().put("Answer", JSONObject()
            .put("name", "小林").put("target", JSONObject().put("home", "private-home").put("assistant", "private-id"))))
        val card = NotificationReply.Card(app, notice, builder)
        MobileWakeJob.post(app, builder)
        return card
    }

    @Test fun notificationIsPrivateAndOnlyReplyUsesOneShotMutableInput() {
        val card = post()
        val item = manager.activeNotifications.single().notification
        assertEquals(Notification.VISIBILITY_SECRET, item.visibility)
        assertTrue(item.contentIntent.isImmutable)
        assertEquals(PanelActivity::class.java.name, shadowOf(item.contentIntent).savedIntent.component!!.className)
        val action = item.actions.single()
        assertTrue(action.isAuthenticationRequired)
        assertFalse(action.allowGeneratedReplies)
        assertEquals(Notification.Action.SEMANTIC_ACTION_REPLY, action.semanticAction)
        assertTrue(action.remoteInputs.single().allowFreeFormInput)
        assertFalse(action.actionIntent.isImmutable)
        val sender = shadowOf(action.actionIntent)
        assertTrue(sender.flags and PendingIntent.FLAG_ONE_SHOT != 0)
        assertEquals(ComponentName(app, NotificationReply::class.java), sender.savedIntent.component)
        assertNull(sender.savedIntent.extras)
        assertEquals(card.token, sender.savedIntent.data!!.schemeSpecificPart)
        assertFalse(app.packageManager.getReceiverInfo(sender.savedIntent.component!!, 0).exported)
        assertFalse(item.extras.toString().contains("private-home"))
        assertFalse(item.extras.toString().contains("private-id"))
    }

    @Test fun replacedDismissedAndProcessLostCardsDoNotOpenOrCreateAHome() {
        val old = post()
        val fresh = post()
        assertFalse(NotificationReply.active(app, old.token))
        app.reply(old.token, "不会发送", SystemClock.elapsedRealtime() + 7000).get(3, TimeUnit.SECONDS)
        assertTrue(NotificationReply.active(app, fresh.token))
        // The system card survives; no process-local capability was supplied to MobileApplication.
        app.reply(fresh.token, "不会发送", SystemClock.elapsedRealtime() + 7000).get(3, TimeUnit.SECONDS)
        assertFalse(NotificationReply.active(app, fresh.token))
        assertTrue(manager.activeNotifications.single().notification.actions.isNullOrEmpty())
        val dismissed = post()
        MobileWakeJob.clearNotification(app)
        app.reply(dismissed.token, "不会发送", SystemClock.elapsedRealtime() + 7000).get(3, TimeUnit.SECONDS)
        assertEquals(0, manager.activeNotifications.size)
        assertTrue(app.needsCreation().get(3, TimeUnit.SECONDS))
        assertFalse(app.quickRepliesEnabled().get(3, TimeUnit.SECONDS))
        assertThrows(ExecutionException::class.java) { app.enableQuickReplies(true) { true }.get(3, TimeUnit.SECONDS) }
    }

    @Test fun permissionRevocationAndLockAreRechecked() {
        assertTrue(MobileWakeJob.canNotify(app))
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(MobileWakeJob.canNotify(app))
        assertTrue(NotificationReply.unlocked(app))
        shadowOf(lock).setIsDeviceLocked(true)
        assertFalse(NotificationReply.unlocked(app))
        shadowOf(lock).setIsDeviceLocked(false)
        shadowOf(lock).setKeyguardLocked(true)
        assertFalse(NotificationReply.unlocked(app))
        assertThrows(ExecutionException::class.java) { app.openFromPanel(true) { true }.get(3, TimeUnit.SECONDS) }
        assertTrue(app.needsCreation().get(3, TimeUnit.SECONDS))
    }

    @Test fun launcherIgnoresCallerDataAndWindowDoesNotSurvivePause() {
        val intent = Intent(app, PanelActivity::class.java).setData(Uri.parse("content://foreign/other"))
            .putExtra("intent", "create").putExtra("home", "forged")
        val controller = Robolectric.buildActivity(PanelActivity::class.java, intent).create().start().resume()
        val activity = controller.get()
        val ticket = activity.ticket()
        assertTrue(ticket.get())
        assertNull(activity.intent.data)
        assertNull(activity.intent.extras)
        val picker = PickLocalDocument()
        assertTrue(picker.createIntent(activity, arrayOf("*/*")).getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
        assertNull(picker.parseResult(android.app.Activity.RESULT_OK, intent))
        assertFalse(granted(activity, Uri.parse("file:///foreign")))
        assertFalse(granted(activity, intent.data!!))
        controller.pause()
        assertFalse(ticket.get())
        assertThrows(ExecutionException::class.java) { app.openFromPanel(true, ticket::get).get(3, TimeUnit.SECONDS) }
        controller.stop().destroy()
        assertTrue(app.needsCreation().get(3, TimeUnit.SECONDS))
    }

    @Test fun documentSaveDistinguishesCancellationFromMissingWriteAccess() {
        val save = SaveLocalDocument("text/plain")
        val create = save.createIntent(app, "纪要.txt")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, create.action)
        assertTrue(create.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
        val uri = Uri.parse("content://local/document/report")
        val result = Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val cancelled = save.parseResult(android.app.Activity.RESULT_CANCELED, result)
        val denied = save.parseResult(android.app.Activity.RESULT_OK, result)
        assertNull(cancelled)
        assertThrows(SecurityException::class.java) { requireNotNull(denied).getOrThrow() }
        assertTrue(requireNotNull(save.parseResult(android.app.Activity.RESULT_OK, null)).isFailure)
        result.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertNull(save.parseResult(android.app.Activity.RESULT_CANCELED, result))
        assertEquals(uri, save.parseResult(android.app.Activity.RESULT_OK, result)?.getOrThrow())
    }

    @Test fun uniqueWakeHasOneIdentityUntilCancelledAndCannotReclaimAfterReenable() {
        // This sandbox runs without the startup content provider. Use WorkManager's own
        // initializer rather than substituting the scheduler or faking its work rows.
        if (!androidx.work.WorkManager.isInitialized()) androidx.work.WorkManagerInitializer().create(app)
        runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            val work = androidx.work.WorkManager.getInstance(app)
            fun id() = work.getWorkInfosByTag(MobileWakeJob::class.java.name).get(5, TimeUnit.SECONDS)
                .single { !it.state.isFinished }.id
            assertFalse(MobileWakeJob.registered(app, null))
            try {
                MobileWakeJob.enable(app)
                val first = id()
                MobileWakeJob.enable(app)
                assertEquals(first, id())
                assertTrue(MobileWakeJob.registered(app, first))
                MobileWakeJob.disable(app)
                assertFalse(MobileWakeJob.registered(app, null))
                MobileWakeJob.enable(app)
                assertNotEquals(first, id())
                assertFalse(MobileWakeJob.registered(app, first))
            } finally { MobileWakeJob.disable(app) }
            assertTrue(app.needsCreation().get(3, TimeUnit.SECONDS))
        }
    }

    @Test fun cameraOutputEndsOnCancellationFailureOrReturnAndCannotBeOpenedLocked() {
        val provider = app.packageManager.getProviderInfo(ComponentName(app, CameraOutputProvider::class.java), 0)
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
        val controller = Robolectric.buildActivity(PanelActivity::class.java).create().start().resume()
        val page = controller.get()
        val resolver = page.contentResolver
        fun denied(uri: Uri) = assertThrows(java.io.FileNotFoundException::class.java) { resolver.openFileDescriptor(uri, "w") }
        try {
            lateinit var old: Uri
            assertThrows(android.content.ActivityNotFoundException::class.java) {
                runBlocking {
                    CameraOutputProvider.capture(page, { old = it; throw android.content.ActivityNotFoundException() }) {
                        error("launch failed")
                    }
                }
            }
            denied(old)
            runBlocking {
                CameraOutputProvider.capture(page, { uri ->
                    old = uri
                    shadowOf(lock).setIsDeviceLocked(true)
                    denied(uri)
                    shadowOf(lock).setIsDeviceLocked(false)
                    false
                }) { error("cancelled") }
            }
            denied(old)
            val data = byteArrayOf(1, 3, 5, 7)
            val snapshot = runBlocking {
                CameraOutputProvider.capture(page, { uri ->
                    android.os.ParcelFileDescriptor.AutoCloseOutputStream(requireNotNull(resolver.openFileDescriptor(uri, "w")))
                        .use { it.write(data) }
                    true
                }) { file ->
                    assertArrayEquals(data, file.readBytes())
                    file
                }
            }
            assertFalse(requireNotNull(snapshot).exists())
            assertTrue(app.needsCreation().get(3, TimeUnit.SECONDS))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun readingChecksEachBlockAndTheFinalGrantAndRejectsOverBudget() {
        val bytes = ByteArray(96 * 1024) { it.toByte() }
        assertArrayEquals(bytes, runBlocking { selectedBytes(bytes.inputStream()) { true } })
        val copy = java.io.ByteArrayOutputStream()
        runBlocking { copyAttachment(bytes, copy) { true } }
        assertArrayEquals(bytes, copy.toByteArray())
        copy.reset()
        assertThrows(AccessExpired::class.java) {
            runBlocking { copyAttachment(bytes, copy) { copy.size() == 0 } }
        }
        assertTrue(copy.size() in 1 until bytes.size)
        val revoked = ByteArrayInputStream(bytes)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { selectedBytes(revoked) { revoked.available() == bytes.size } }
        }
        assertTrue(revoked.available() > 0)
        val revokedAtEof = object : ByteArrayInputStream(bytes) {
            var eof = false
            override fun read(buffer: ByteArray, off: Int, len: Int): Int = super.read(buffer, off, len).also { eof = it < 0 }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { selectedBytes(revokedAtEof) { !revokedAtEof.eof } }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { selectedBytes(ByteArray((8 shl 20) + 1).inputStream()) { true } }
        }
    }
}
