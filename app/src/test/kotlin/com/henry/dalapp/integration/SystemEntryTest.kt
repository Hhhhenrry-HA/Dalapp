package com.henry.dalapp.integration

import com.henry.dalapp.feature.chat.SystemDestination
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SystemEntryTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val phone = SystemTarget("a", "A", "Phone")
    private val hosted = SystemTarget("b", "B", "Server", SystemDestination.HOST)
    private val group = SystemTarget("group:c", "C", "Group")

    @Test fun namedShortcutsKeepDistinctRecipientsWhenOnlyOneFitsTheShareSheet() {
        val targets = listOf(phone, phone.copy(id = "second"), group.copy(name = phone.name)).withTargetLabels()
        val pins = targets.mapTo(mutableSetOf()) { SystemShortcutSpec(it).id }
        val plan = systemShortcutPlan(targets, true, 4, pins, emptySet(), priorityIds = listOf("second"))
        val shortcuts = (plan.dynamic.filter { it.target != null } + plan.pinnedOnly).map { it.build(context) }
        assertEquals(targets.size, shortcuts.map { it.shortLabel.toString() }.distinct().size)
        assertEquals(targets.size, shortcuts.map { it.longLabel.toString() }.distinct().size)
        assertEquals(targets.map { it.id }.toSet(), shortcuts.map { directShareTarget(it.id) }.toSet())
        for (shortcut in shortcuts) {
            val entry = checkNotNull(readIncoming(context, checkNotNull(shortcut.intent)))
            assertTrue(entry.navigationOnly)
            assertEquals(directShareTarget(shortcut.id), entry.target)
        }
    }

    @Test fun stayingInChatKeepsTheOriginalNoticeAheadOfNewerLinksUntilExplicitRetry() {
        val links = PendingLinks()
        val first = com.henry.dalapp.TaskNotificationTarget.Local("group:team")
        val second = com.henry.dalapp.TaskNotificationTarget.Remote("device", "session")
        links.post(first)
        links.defer(first)
        links.post(second)
        assertNull(links.active)
        assertEquals(first, links.deferred)
        links.resume(first)
        assertEquals(first, links.active)
        links.consume(first)
        links.consume(first)
        assertNull(links.active)
        assertEquals(second, links.deferred)
        links.resume(second)
        assertEquals(second, links.active)
        links.requestDevices()
        links.deferDevices()
        assertTrue(links.devicesRequested && links.devicesDeferred)
        links.requestDevices()
        assertFalse(links.devicesDeferred)
    }

    @Test fun sharedTextCannotRequestRecordingOrDirectSending() {
        val intent = systemIntent(context, "a", "voice").setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "Hello")
        val item = checkNotNull(readIncoming(context, intent))
        assertEquals("Hello", item.text)
        assertEquals("compose", item.mode)
        assertNull(item.target)
        assertTrue(item.accepts(hosted))
        assertNull(readIncoming(context, Intent(Intent.ACTION_MAIN)))
        assertThrows(IllegalArgumentException::class.java) { readIncoming(context, systemIntent(context, "a", "send")) }
    }

    @Test fun rejectsPrivateAndNonContentStreamsEvenAlongsideOrdinaryText() {
        for (path in listOf("file:///data/local/secret", "content://${context.packageName}.fileprovider/secret",
            "content://${context.packageName}.workspace.documents/root", "content://0@private/test", "https://example.org")) {
            val input = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "Caption")
            input.clipData = ClipData.newRawUri("data", Uri.parse(path))
            assertThrows(IllegalArgumentException::class.java) { readIncoming(context, input) }
        }
        val many = Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM,
            ArrayList((1..11).map { Uri.parse("content://files/$it") }))
        assertThrows(IllegalArgumentException::class.java) { readIncoming(context, many) }
    }

    @Test fun targetHintsCannotBypassConfirmationForTextOrCapture() {
        val launch = systemIntent(context, phone.id)
        assertTrue(checkNotNull(readIncoming(context, launch)).navigationOnly)
        launch.putExtra(Intent.EXTRA_TEXT, "unconfirmed")
        assertFalse(checkNotNull(readIncoming(context, launch)).navigationOnly)
        assertFalse(checkNotNull(readIncoming(context, systemIntent(context, phone.id, "camera"))).navigationOnly)
    }

    @Test fun restoreRetainsDistinctEqualSharesButDoesNotRepeatCompletedItemsOrLaunchHardware() {
        val entries = SystemEntryCoordinator(androidx.lifecycle.SavedStateHandle())
        val text = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "same")
        entries.receive(context, text)
        val first = checkNotNull(entries.head)
        entries.receive(context, text)
        entries.receive(context, systemIntent(context, phone.id, "camera"))
        entries.finish(first.id)
        val second = checkNotNull(entries.head)
        assertNotEquals(first.id, second.id)
        val restored = SystemEntryCoordinator(androidx.lifecycle.SavedStateHandle())
        restored.restore(context, entries.snapshot())
        restored.finish(first.id)
        assertEquals(second, restored.head)
        restored.finish(second.id)
        assertNull(restored.head)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun confirmedWorkspaceImportIsNotRestoredOrAcknowledgedByClosingItsPartialReceipt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val granted = object : ContextWrapper(context) {
                override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int) =
                    PackageManager.PERMISSION_GRANTED
            }
            val files = (1..2).map { Uri.parse("content://files/$it") }
            val share = Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files))
            val entries = SystemEntryCoordinator(SavedStateHandle())
            entries.receive(granted, share)
            val first = checkNotNull(entries.head)
            entries.receive(granted, share)
            val result = WorkspaceImportResult(saved = 1, failed = 1)
            val completed = CompletableDeferred<WorkspaceImportResult>()
            var attempts = 0
            assertTrue(entries.submitWorkspaceImport(first.id) { uris ->
                assertEquals(files, uris)
                attempts++
                completed.await()
            })
            runCurrent()
            assertEquals(1, attempts)
            val second = checkNotNull(entries.head)
            assertNotEquals(first.id, second.id)
            val restored = SystemEntryCoordinator(SavedStateHandle())
            restored.restore(granted, entries.snapshot())
            assertEquals(second, restored.head)
            assertNull(restored.workspaceImport)
            assertFalse(entries.submitWorkspaceImport(first.id) { error("Replayed a confirmed import") })
            entries.dismissWorkspaceImport(first.id)
            assertEquals(first.id, entries.workspaceImport?.entryId)

            completed.complete(result)
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(result, entries.workspaceImport?.result)
            entries.dismissWorkspaceImport(first.id)
            assertNull(entries.workspaceImport)
            assertEquals(second, entries.head)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun routesHonorFileAndMicrophoneCapabilities() {
        val item = Incoming("", listOf(Uri.parse("content://files/one")), null)
        assertTrue(item.accepts(hosted))
        assertTrue(item.accepts(group))
        assertTrue(item.accepts(phone))
        val mic = checkNotNull(readIncoming(context, systemIntent(context, action = "voice")))
        assertTrue(mic.accepts(phone))
        assertFalse(mic.accepts(group))
        assertTrue(mic.accepts(hosted))
    }
}
