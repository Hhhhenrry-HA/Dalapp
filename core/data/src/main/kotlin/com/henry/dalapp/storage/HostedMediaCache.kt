package com.henry.dalapp.storage

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.copyTo
import com.henry.dalapp.host.hostedAttachmentExtension
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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

/** Private, disposable playback copies. A partial download is never published. */
internal class HostedMediaCache(private val root: File) {
    private class InFlight(val owner: HostedId, val done: CompletableDeferred<Unit> = CompletableDeferred())

    private val lock = Mutex()
    private val inFlightByTarget = mutableMapOf<String, InFlight>()
    private val activePartFiles = mutableSetOf<String>()
    private val evictingOwners = mutableMapOf<HostedId, CompletableDeferred<Unit>>()

    suspend fun evict(owner: HostedId) = withContext(Dispatchers.IO) {
        val marker = CompletableDeferred<Unit>()
        try {
            while (true) {
                val existing = lock.withLock {
                    val activeEvict = evictingOwners[owner]
                    if (activeEvict != null) {
                        activeEvict
                    } else {
                        evictingOwners[owner] = marker
                        null
                    }
                }
                if (existing == null) break
                existing.await()
            }
            // Wait for already-started downloads belonging to this owner so they cannot publish after eviction.
            while (true) {
                val ownerFlights = lock.withLock {
                    inFlightByTarget.values.filter { it.owner == owner }.map { it.done }
                }
                if (ownerFlights.isEmpty()) break
                ownerFlights.forEach { it.await() }
            }
            lock.withLock {
                if (!Files.notExists(root.toPath(), NOFOLLOW_LINKS)) {
                    val prefix = owner.filePrefix()
                    for (file in copies()) {
                        val isOrphanPart = file.name.endsWith(".part") && file.name !in activePartFiles
                        if (file.name.startsWith(prefix) || file.isLegacyCopy() || isOrphanPart) {
                            Files.deleteIfExists(file.toPath())
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                lock.withLock { evictingOwners.remove(owner, marker) }
                marker.complete(Unit)
            }
        }
    }

    suspend fun file(
        owner: HostedId,
        route: String,
        attachment: MessageAttachment,
        verifyLease: suspend () -> Unit,
        fetch: suspend (HostFileRequest) -> HostFileChunk,
    ): File = withContext(Dispatchers.IO) {
        val extension = requireNotNull(attachment.hostedAttachmentExtension())
        val key = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest("$route\u0000${attachment.id}\u0000${attachment.sizeBytes}".encodeToByteArray()))
        val target = File(root, "${owner.filePrefix()}$key.$extension")

        while (true) {
            currentCoroutineContext().ensureActive()
            var waitFor: CompletableDeferred<Unit>? = null
            var cachedHit = false
            var created: InFlight? = null
            var partFile: File? = null

            lock.withLock {
                val activeEvict = evictingOwners[owner]
                if (activeEvict != null) {
                    waitFor = activeEvict
                } else {
                    ensureRootDir()
                    pruneExpiredAndOrphanParts()
                    if (Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS) && target.length() == attachment.sizeBytes) {
                        cachedHit = true
                    } else {
                        val existing = inFlightByTarget[target.name]
                        if (existing != null) {
                            waitFor = existing.done
                        } else {
                            val part = File.createTempFile("media-", ".part", root)
                            activePartFiles.add(part.name)
                            partFile = part
                            created = InFlight(owner).also { inFlightByTarget[target.name] = it }
                        }
                    }
                }
            }

            if (waitFor != null) {
                waitFor!!.await()
                continue
            }

            if (cachedHit) {
                verifyLease()
                val stillPresent = lock.withLock {
                    if (Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS) && target.length() == attachment.sizeBytes) {
                        target.setLastModified(System.currentTimeMillis())
                        true
                    } else {
                        false
                    }
                }
                if (stillPresent) break
                continue
            }

            val flight = created!!
            val part = partFile!!
            try {
                part.outputStream().use { HostFileRequest(attachmentId = attachment.id).copyTo(it, attachment.sizeBytes, fetch) }
                verifyLease()
                currentCoroutineContext().ensureActive()
                lock.withLock {
                    ensureRootDir()
                    pruneExpiredAndOrphanParts()
                    makeRoomLocked(target, attachment.sizeBytes)
                    Files.move(part.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    target.setLastModified(System.currentTimeMillis())
                }
            } finally {
                withContext(NonCancellable) {
                    lock.withLock {
                        part.delete()
                        activePartFiles.remove(part.name)
                        inFlightByTarget.remove(target.name, flight)
                    }
                    flight.done.complete(Unit)
                }
            }
            break
        }
        target
    }

    private fun ensureRootDir() {
        if (!root.mkdirs() && !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) throw IOException("Media cache unavailable")
    }

    private fun pruneExpiredAndOrphanParts() {
        val expiry = System.currentTimeMillis() - RETENTION_MILLIS
        for (file in copies()) {
            if (file.isLegacyCopy()) Files.deleteIfExists(file.toPath())
            else if (file.name.endsWith(".part")) {
                if (file.name !in activePartFiles) file.delete()
            } else if (file.lastModified() < expiry) {
                file.delete()
            }
        }
    }

    private fun makeRoomLocked(target: File, incomingBytes: Long) {
        val retained = copies()
            .filter { it.exists() && it != target && !it.name.endsWith(".part") }
            .sortedBy { it.lastModified() }
        var bytes = retained.sumOf { it.length() }
        for (file in retained) {
            if (bytes <= MAX_CACHE_BYTES - incomingBytes) break
            val size = file.length()
            if (file.delete()) bytes -= size
        }
        if (bytes > MAX_CACHE_BYTES - incomingBytes) throw IOException("Media cache full")
    }

    private fun copies(): List<File> {
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) throw IOException("Media cache unavailable")
        return root.listFiles()?.filter { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
            ?: throw IOException("Media cache unavailable")
    }

    private fun HostedId.filePrefix() = "$server.$assistant."

    // The previous flat hash did not retain the owner. These disposable copies cannot be re-attributed.
    private fun File.isLegacyCopy() = LEGACY_NAME.matches(name)

    private companion object {
        val LEGACY_NAME = Regex("[A-Za-z0-9_-]{43}\\.[a-z0-9]+")
        const val MAX_CACHE_BYTES = 4 * MessageAttachment.MAX_BYTES
        const val RETENTION_MILLIS = 60 * 60 * 1000L
    }
}
