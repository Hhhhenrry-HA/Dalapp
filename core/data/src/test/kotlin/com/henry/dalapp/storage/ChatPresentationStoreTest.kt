package com.henry.dalapp.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.host.HostedId
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatPresentationStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store by lazy { ChatPresentationStore.get(context) }

    @org.junit.Before @org.junit.After
    fun resetStore() = runBlocking { ChatPresentationStore.resetForTests() }

    @Test fun firstHistoryBaselineCanBeEmptyAndConcurrentUpdatesDoNotLoseOtherPreferences() = runBlocking {
        val key = "host:device:friend"
        assertSame(store, ChatPresentationStore.get(context))
        assertEquals(-1, store.state.value.forChat(key).seenIncoming)
        listOf(
            async { store.update(key) { it.copy(muted = true) } },
            async { store.update(key) { it.copy(pinned = true, markedUnread = true, hiddenUntilId = "last") } },
            async { store.seedReads(mapOf(key to (0 to null), "phone" to (4 to "old"))) },
        ).awaitAll()
        store.seedReads(mapOf(key to (7 to "new"), "phone" to (12 to "newer")))
        store.reload()
        assertTrue(store.isMuted(key))
        assertEquals(ChatPreferences(pinned = true, muted = true, markedUnread = true, hiddenUntilId = "last", seenIncoming = 0),
            store.state.value.forChat(key))
        assertEquals(ChatPreferences(seenIncoming = 4, seenId = "old"), store.state.value.forChat("phone"))
    }

    @Test fun restoreRebasesOnlyImportedHistoryWhileExplicitClearUsesKnownEmptyBaseline() = runBlocking {
        val imported = "group:old"
        val other = "phone-other"
        val changed = ChatPreferences(pinned = true, muted = true, markedUnread = true,
            hiddenUntilId = "hidden", seenIncoming = 5, seenId = "latest")
        for (key in listOf(imported, other)) store.update(key) { changed }
        store.setSelfNickname("  手机昵称  ")
        store.resetAfterRestore(setOf(imported))
        assertEquals(ChatPreferences(pinned = true, muted = true), store.state.value.forChat(imported))
        assertEquals(changed, store.state.value.forChat(other))
        store.clearHistory(other)
        assertEquals(ChatPreferences(pinned = true, muted = true, seenIncoming = 0), store.state.value.forChat(other))
        assertEquals("手机昵称", store.state.value.selfNickname)
    }

    @Test fun photoIsNormalizedOwnedAndDeletionRemovesLocalStateAndPhotoEvenForOpaqueKeys() = runBlocking {
        val key = "../opaque/chat"
        val photo = File.createTempFile("source", ".png", context.cacheDir)
        val original = Bitmap.createBitmap(1600, 900, Bitmap.Config.ARGB_8888)
        try { photo.outputStream().use { assertTrue(original.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { original.recycle() }
        try {
            store.update(key) { it.copy(muted = true) }
            store.setAvatar(key, Uri.fromFile(photo))
            val local = checkNotNull(store.state.value.avatars[key])
            assertTrue(local.canonicalFile.toPath().startsWith(context.noBackupFilesDir.canonicalFile.toPath()))
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            local.inputStream().use { BitmapFactory.decodeStream(it, null, size) }
            assertTrue(size.outWidth in 1..384)
            assertEquals(size.outWidth, size.outHeight)
            try {
                store.setAvatar(key, Uri.fromFile(File(photo.parentFile, "missing-avatar.jpg")))
                fail("An unreadable selection must not commit")
            } catch (_: IOException) { }
            assertEquals(local, store.state.value.avatars[key])
            store.remove(key)
            store.reload()
            assertFalse(local.exists())
            assertNull(store.state.value.avatars[key])
            assertEquals(ChatPreferences(), store.state.value.forChat(key))
        } finally { photo.delete() }
        Unit
    }

    @Test fun unpairDropsOnlyTheRemovedServersLocalPreferences() = runBlocking {
        val server = UUID.randomUUID().toString()
        val assistant = UUID.randomUUID().toString()
        val removed = HostedId(server, assistant).key
        val alsoRemoved = HostedId(server, UUID.randomUUID().toString()).key
        val kept = HostedId(UUID.randomUUID().toString(), assistant).key
        for (key in listOf(removed, alsoRemoved, kept)) store.update(key) { it.copy(muted = true) }
        store.removeHosted(server)
        store.reload()
        assertFalse(store.isMuted(removed))
        assertFalse(store.isMuted(alsoRemoved))
        assertTrue(store.isMuted(kept))
    }

    @Test fun validatesDimensionsBeforeAllocatingPixelBuffer() {
        assertTrue((65_535 + avatarSampleSize(65_535, 400) - 1) / avatarSampleSize(65_535, 400) <= 1536)
        assertThrows(IOException::class.java) { avatarSampleSize(1_000_000, 1) }
        assertThrows(IOException::class.java) { avatarSampleSize(0, 1) }
    }
}
