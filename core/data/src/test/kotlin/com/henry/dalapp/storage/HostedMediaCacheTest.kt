package com.henry.dalapp.storage

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostFileChunk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

class HostedMediaCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val audio = byteArrayOf(1, 2, 3)
    private val media = MessageAttachment(name = "voice.mp3", mimeType = "audio/mpeg", localPath = "",
        sizeBytes = audio.size.toLong(), transcript = "Hello")
    private val encoder = Base64.getEncoder()
    private val chunk = HostFileChunk(0, media.sizeBytes, encoder.encodeToString(audio),
        encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(audio)))

    @Test fun verifiedCacheReuseAndPairingIsolation() = runBlocking {
        val cache = HostedMediaCache(folder.newFolder())
        var pulls = 0
        var valid = true
        suspend fun read(route: String) = cache.file(route, media, { if (!valid) throw IOException("Pairing retired") }) { request ->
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

    @Test fun badDigestWrongSizeOrRevokedLeaseNeverLeavesAPublishedFile() = runBlocking {
        val root = folder.newFolder()
        val cache = HostedMediaCache(root)
        assertTrue(runCatching { cache.file("route", media, {}) { chunk.copy(digest = "wrong") } }.isFailure)
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertTrue(runCatching { cache.file("route", media, {}) { chunk.copy(size = 1) } }.isFailure)
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertTrue(runCatching { cache.file("route", media, { throw IOException() }) { chunk } }.isFailure)
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertTrue(runCatching { cache.file("route", media.copy(localPath = "untrusted-path"), {}) { error("No fetch") } }
            .exceptionOrNull() is IllegalArgumentException)
    }
}
