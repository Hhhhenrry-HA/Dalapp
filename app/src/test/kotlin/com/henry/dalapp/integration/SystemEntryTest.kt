package com.henry.dalapp.integration

import com.henry.dalapp.feature.chat.SystemDestination
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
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

    @Test fun routesHonorFileAndMicrophoneCapabilities() {
        val item = Incoming("", listOf(Uri.parse("content://files/one")), null)
        assertFalse(item.accepts(hosted))
        assertTrue(item.accepts(group))
        assertTrue(item.accepts(phone))
        val mic = checkNotNull(readIncoming(context, systemIntent(context, action = "voice")))
        assertTrue(mic.accepts(phone))
        assertFalse(mic.accepts(group))
        assertFalse(mic.accepts(hosted))
    }
}
