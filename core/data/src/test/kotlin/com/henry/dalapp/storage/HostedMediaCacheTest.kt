package com.henry.dalapp.storage

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostedId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class HostedMediaCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val audio = byteArrayOf(1, 2, 3)
    private val owner = HostedId("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002")
    private val media = MessageAttachment(name = "voice.mp3", mimeType = "audio/mpeg", localPath = "",
        sizeBytes = audio.size.toLong(), transcript = "Hello")
    private val encoder = Base64.getEncoder()
    private val chunk = HostFileChunk(0, media.sizeBytes, encoder.encodeToString(audio),
        encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(audio)))

    @Test fun verifiedCacheReuseAndPairingIsolation() = runBlocking {
        val cache = HostedMediaCache(folder.newFolder())
        var pulls = 0
        var valid = true
        suspend fun read(route: String) = cache.file(owner, route, media, { if (!valid) throw IOException("Pairing retired") }) { request ->
            assertEquals(media.id, request.attachmentId)
            assertEquals(0L, request.offset)
            pulls++
            chunk
        }
        val first = read("binding A")
        assertArrayEquals(audio, first.readBytes())
        assertEquals(first, read("binding A"))
        assertEquals(1, pulls)
        val different = read("binding B")
        assertNotEquals(first, different)
        assertArrayEquals(audio, different.readBytes())
        assertEquals(2, pulls)
        valid = false
        assertTrue(runCatching { read("binding A") }.exceptionOrNull() is IOException)
        assertEquals(2, pulls)
    }

    @Test fun evictionSurvivesReopeningAndClearsOnlyTheAssistantAcrossBindings() = runBlocking {
        val root = folder.newFolder()
        val cache = HostedMediaCache(root)
        val other = owner.copy(assistant = "00000000-0000-0000-0000-000000000003")
        val oldBinding = cache.file(owner, "old lease", media, {}) { chunk }
        val newBinding = cache.file(owner, "new lease", media, {}) { chunk }
        val unaffected = cache.file(other, "other lease", media, {}) { chunk }
        // A previous version could leave hash-only copies and interrupted downloads.
        val legacy = root.resolve("${"A".repeat(43)}.mp3").apply { writeBytes(audio) }
        val partial = root.resolve("media-old.part").apply { writeBytes(audio) }

        val reopened = HostedMediaCache(root)
        reopened.evict(owner)
        assertFalse(oldBinding.exists())
        assertFalse(newBinding.exists())
        assertFalse(legacy.exists())
        assertFalse(partial.exists())
        assertEquals(unaffected, reopened.file(other, "other lease", media, {}) { error("Cache should be preserved") })
    }

    @Test fun evictionDoesNotLeaveAnAlreadyStartedDownloadOnDisk() = runBlocking {
        val cache = HostedMediaCache(folder.newFolder())
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val pull = async {
            cache.file(owner, "lease", media, {}) {
                started.complete(Unit)
                finish.await()
                chunk
            }
        }
        started.await()
        val purge = async { cache.evict(owner) }
        finish.complete(Unit)
        val file = pull.await()
        purge.await()
        assertFalse(file.exists())
    }

    @Test fun badDigestWrongSizeOrRevokedLeaseNeverLeavesAPublishedFile() = runBlocking {
        val root = folder.newFolder()
        val cache = HostedMediaCache(root)
        assertTrue(runCatching { cache.file(owner, "route", media, {}) { chunk.copy(digest = "wrong") } }.isFailure)
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertTrue(runCatching { cache.file(owner, "route", media, {}) { chunk.copy(size = 1) } }.isFailure)
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertTrue(runCatching { cache.file(owner, "route", media, { throw IOException() }) { chunk } }.isFailure)
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertTrue(runCatching { cache.file(owner, "route", media.copy(localPath = "untrusted-path"), {}) { error("No fetch") } }
            .exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun slowDownloadDoesNotBlockCachedReadOrConcurrentDifferentDownload() = runBlocking {
        val cache = HostedMediaCache(folder.newFolder())
        val cachedMedia = media.copy(id = "00000000-0000-0000-0000-000000000101", name = "cached.mp3")
        val otherMedia = media.copy(id = "00000000-0000-0000-0000-000000000102", name = "other.mp3")
        val cachedFile = cache.file(owner, "route", cachedMedia, {}) { chunk }

        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val slow = async {
            cache.file(owner, "route", media, {}) {
                started.complete(Unit)
                finish.await()
                chunk
            }
        }
        started.await()

        // While slow download is in flight, a cached read and a different file download must both proceed immediately.
        assertEquals(cachedFile, cache.file(owner, "route", cachedMedia, {}) { error("Should reuse cache") })
        val concurrentOther = cache.file(owner, "route", otherMedia, {}) { chunk }
        assertTrue(concurrentOther.isFile)

        finish.complete(Unit)
        assertTrue(slow.await().isFile)
    }

    @Test fun concurrentRequestsForSameFileDeduplicateSingleFetch() = runBlocking {
        val cache = HostedMediaCache(folder.newFolder())
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val fetches = AtomicInteger(0)
        val first = async {
            cache.file(owner, "route", media, {}) {
                fetches.incrementAndGet()
                started.complete(Unit)
                finish.await()
                chunk
            }
        }
        started.await()
        val second = async {
            cache.file(owner, "route", media, {}) {
                fetches.incrementAndGet()
                chunk
            }
        }
        delay(20)
        assertFalse(second.isCompleted)
        finish.complete(Unit)
        assertEquals(first.await(), second.await())
        assertEquals(1, fetches.get())
    }
}
