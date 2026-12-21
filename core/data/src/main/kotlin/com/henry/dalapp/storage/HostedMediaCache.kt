package com.henry.dalapp.storage

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.copyTo
import com.henry.dalapp.host.hostedMediaExtension
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** Private, disposable playback copies. A partial download is never published. */
internal class HostedMediaCache(private val root: File) {
    private val lock = Mutex()

    suspend fun file(
        route: String,
        attachment: MessageAttachment,
        verifyLease: suspend () -> Unit,
        fetch: suspend (HostFileRequest) -> HostFileChunk,
    ): File = withContext(Dispatchers.IO) {
        val extension = requireNotNull(attachment.hostedMediaExtension())
        require(attachment.localPath.isEmpty() && attachment.sizeBytes in 1..MessageAttachment.MAX_BYTES)
        require(UUID.fromString(attachment.id).toString() == attachment.id)
        val key = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest("$route\u0000${attachment.id}\u0000${attachment.sizeBytes}".encodeToByteArray()))
        val target = File(root, "$key.$extension")
        lock.withLock {
            if (!root.mkdirs() && !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) throw IOException("Media cache unavailable")
            val expiry = System.currentTimeMillis() - RETENTION_MILLIS
            val cached = root.listFiles()?.filter { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
                ?: throw IOException("Media cache unavailable")
            for (file in cached) if (file.lastModified() < expiry || file.name.endsWith(".part")) file.delete()
            if (Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS) && target.length() == attachment.sizeBytes) {
                verifyLease()
                target.setLastModified(System.currentTimeMillis())
                return@withLock target
            }
            val retained = cached.filter { it.exists() && it != target }.sortedBy { it.lastModified() }
            var bytes = retained.sumOf { it.length() }
            for (file in retained) {
                if (bytes <= MAX_CACHE_BYTES - attachment.sizeBytes) break
                val size = file.length()
                if (file.delete()) bytes -= size
            }
            if (bytes > MAX_CACHE_BYTES - attachment.sizeBytes) throw IOException("Media cache full")
            val part = File.createTempFile("media-", ".part", root)
            try {
                part.outputStream().use { HostFileRequest(attachmentId = attachment.id).copyTo(it, attachment.sizeBytes, fetch) }
                verifyLease()
                currentCoroutineContext().ensureActive()
                Files.move(part.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                target
            } finally {
                part.delete()
            }
        }
    }

    private companion object {
        const val MAX_CACHE_BYTES = 4 * MessageAttachment.MAX_BYTES
        const val RETENTION_MILLIS = 60 * 60 * 1000L
    }
}
