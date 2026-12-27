package com.henry.dalapp.server

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostAttachmentRef
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.host.HostUploadReceipt
import com.henry.dalapp.host.HostWire
import kotlinx.serialization.encodeToString
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import com.henry.dalapp.env.UnsafeWorkspaceEntry
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Base64

/** Daemon-private staging. A stage is not a chat attachment and cannot be downloaded. */
internal class ServerUploads(private val root: Path, private val now: () -> Long = System::currentTimeMillis) {
    private val links get() = serverPlatform.workspace.fileLinks

    private fun <T> inDirectory(directory: Path, block: () -> T): T? = try {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) null else links.withDirectory(directory, block)
    } catch (_: UnsafeWorkspaceEntry) { null }
      catch (_: NoSuchFileException) { null }

    private var lastSweep: Long? = null
    private val activeGroupFiles = mutableSetOf<Path>()

    /** Unlike a pending send, a live on-demand file may be reopened after a long approval wait. */
    @Synchronized fun retainGroupFile(owner: String, transfer: String, ref: HostAttachmentRef): Boolean =
        withCompleted(owner, transfer, listOf(ref)) {
            activeGroupFiles.add(checkNotNull(runDirectory(owner, transfer)))
        } == true

    // A run id is visible to other readers. It cannot convey authority over an unsent file.
    private fun runDirectory(owner: String, run: String, client: String? = null): Path? {
        if (!validUuid(owner) || !validUuid(run) || client != null && !validUuid(client)) return null
        return root.resolve(owner).resolve(if (client == null) run else "$run.$client")
    }

    @Synchronized fun receive(owner: String, run: String, request: HostUpload, client: String? = null): HostUploadReceipt? {
        val directory = runDirectory(owner, run, client) ?: return null
        val ref = request.ref
        if (!ref.valid() || request.offset < 0 || request.offset >= ref.size || request.offset % HostUpload.BYTES != 0L ||
            request.data.length > (HostUpload.BYTES + 2) / 3 * 4) return null
        val probe = request.data.isEmpty()
        if (probe && request.offset != 0L) return null
        val block = if (probe) ByteArray(0) else runCatching { Base64.getDecoder().decode(request.data) }.getOrNull() ?: return null
        if (!probe && block.size != minOf(HostUpload.BYTES.toLong(), ref.size - request.offset).toInt()) return null
        sweepIfDue()
        if (listOf(root, directory.parent, directory).any {
                Files.exists(it, NOFOLLOW_LINKS) && !Files.isDirectory(it, NOFOLLOW_LINKS)
            }) return null
        val meta = directory.resolve("${ref.id}.json")
        val existing = inDirectory(directory) { descriptor(meta) }
        if (existing != null && existing != ref) return null
        if (existing == null) {
            if (probe) return HostUploadReceipt(0, false)
            if (request.offset != 0L || Files.exists(meta, NOFOLLOW_LINKS)) return null
            val totals = stagedReservations(directory)
            if (!HostUpload.fitsBatch(totals.runFiles + 1, totals.runBytes + ref.size) ||
                totals.entries >= MAX_STAGED_ENTRIES || totals.bytes + ref.size > STAGING_BYTES) return null
            privateDirectory(root)
            privateDirectory(directory.parent)
            privateDirectory(directory)
        }
        val result = inDirectory(directory) {
            if (existing == null) {
                Files.writeString(meta, HostWire.json.encodeToString(ref), CREATE_NEW, WRITE, NOFOLLOW_LINKS)
                serverPlatform.storage.restrictFile(meta)
            } else if (descriptor(meta) != ref) return@inDirectory null
            acceptBlock(request, block, meta)
        }
        if (result == null && Files.notExists(meta, NOFOLLOW_LINKS)) {
            deleteEmpty(directory)
            deleteEmpty(directory.parent)
        }
        return result
    }

    private fun acceptBlock(request: HostUpload, block: ByteArray, meta: Path): HostUploadReceipt? {
        val directory = meta.parent
        val ref = request.ref
        val probe = block.isEmpty()
        val partial = directory.resolve("${ref.id}.part")
        val complete = directory.resolve("${ref.id}.complete")
        Files.setLastModifiedTime(directory, FileTime.fromMillis(now()))
        val done = Files.isRegularFile(complete, NOFOLLOW_LINKS)
        val file = if (done) complete else partial
        if (!Files.exists(file, NOFOLLOW_LINKS)) {
            if (probe) return HostUploadReceipt(0, false)
            if (request.offset != 0L) return null
            Files.createFile(file)
            serverPlatform.storage.restrictFile(file)
            Files.setLastModifiedTime(directory, FileTime.fromMillis(now()))
        }
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val observed = links.attributes(file).size()
        if (done && observed != ref.size) return null
        // A daemon crash may leave a short tail; it cannot acknowledge a partial write.
        val next = if (!done && observed < ref.size) observed - observed % HostUpload.BYTES else observed
        if (next > ref.size || request.offset > next) return null
        if (probe) return if (next == ref.size && !done) complete(ref, partial, complete, meta) else HostUploadReceipt(next, done)
        if (request.offset < next) {
            val old = ByteArray(block.size)
            val same = links.withFile(file) {
                FileChannel.open(file, READ, NOFOLLOW_LINKS).use { channel ->
                    channel.position(request.offset)
                    val buffer = ByteBuffer.wrap(old)
                    while (buffer.hasRemaining()) if (channel.read(buffer) < 0) return@use false
                    old.contentEquals(block)
                }
            }
            if (!same) return null
            return if (next == ref.size && !done) complete(ref, partial, complete, meta) else HostUploadReceipt(next, done)
        }
        if (done) return null
        serverPlatform.storage.openPartial(partial).use { channel ->
            if (channel.size() != observed) return null
            channel.truncate(next)
            channel.position(next)
            val buffer = ByteBuffer.wrap(block)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(false)
        }
        val end = next + block.size
        return if (end == ref.size) complete(ref, partial, complete, meta) else HostUploadReceipt(end, false)
    }

    private fun complete(ref: HostAttachmentRef, partial: Path, complete: Path, meta: Path): HostUploadReceipt? {
        if (!serverPlatform.storage.finishUpload(partial, complete, ref.sha256)) {
            Files.deleteIfExists(meta)
            return null
        }
        Files.setLastModifiedTime(meta.parent, FileTime.fromMillis(now()))
        return HostUploadReceipt(ref.size, true)
    }

    @Synchronized fun resolve(owner: String, run: String, refs: List<HostAttachmentRef>, client: String? = null): List<MessageAttachment>? {
        if (refs.isEmpty()) return emptyList()
        val directory = runDirectory(owner, run, client) ?: return null
        if (!HostUpload.acceptsRefs(refs)) return null
        if (!Files.isDirectory(root, NOFOLLOW_LINKS) || !Files.isDirectory(directory.parent, NOFOLLOW_LINKS) ||
            !Files.isDirectory(directory, NOFOLLOW_LINKS)) return null
        return inDirectory(directory) {
            val result = refs.map { ref ->
                val path = directory.resolve("${ref.id}.complete")
                if (descriptor(directory.resolve("${ref.id}.json")) != ref || !Files.isRegularFile(path, NOFOLLOW_LINKS) ||
                    links.attributes(path).size() != ref.size) return@inDirectory null
                ref.attachment(path.toString())
            }
            Files.setLastModifiedTime(directory, FileTime.fromMillis(now()))
            result
        }
    }

    @Synchronized fun <T> withCompleted(owner: String, run: String, refs: List<HostAttachmentRef>, client: String? = null,
        block: (List<MessageAttachment>) -> T): T? {
        val files = resolve(owner, run, refs, client) ?: return null
        if (files.isEmpty()) return block(files)
        fun use(index: Int): T = if (index == files.size) block(files)
            else links.withFile(Path.of(files[index].localPath)) { use(index + 1) }
        return links.withDirectory(checkNotNull(runDirectory(owner, run, client))) { use(0) }
    }

    @Synchronized fun discard(owner: String, run: String, client: String? = null) {
        val directory = runDirectory(owner, run, client) ?: return
        activeGroupFiles.remove(directory)
        if (Files.isDirectory(root, NOFOLLOW_LINKS) && Files.isDirectory(directory.parent, NOFOLLOW_LINKS)) {
            removeTree(directory)
            deleteEmpty(directory.parent)
        }
    }

    @Synchronized fun discardOwner(owner: String) {
        if (validUuid(owner) && Files.isDirectory(root, NOFOLLOW_LINKS)) removeTree(root.resolve(owner))
    }

    @Synchronized fun sweepIfDue() {
        val mark = now()
        if (lastSweep?.let { mark >= it && mark - it < SWEEP_INTERVAL } == true) return
        sweep()
        lastSweep = mark
    }

    private fun sweep() {
        val expiry = now() - TTL
        for (home in directories(root)) {
            for (run in directories(home)) if (run !in activeGroupFiles && Files.getLastModifiedTime(run, NOFOLLOW_LINKS).toMillis() <= expiry) removeTree(run)
            deleteEmpty(home)
        }
    }

    private fun deleteEmpty(path: Path) {
        inDirectory(path.parent) {
            try {
                if (links.attributes(path).isDirectory) Files.deleteIfExists(path)
            } catch (_: java.nio.file.DirectoryNotEmptyException) { /* Another upload still uses this directory. */ }
        }
    }

    private fun directories(path: Path): List<Path> = inDirectory(path) {
        Files.newDirectoryStream(path).use { children ->
            children.filter { child ->
                val name = child.fileName.toString()
                val scoped = path != root && validUuid(name.substringBefore('.')) && validUuid(name.substringAfter('.', ""))
                (validUuid(name) || scoped) && try { links.attributes(child).isDirectory }
                catch (_: UnsafeWorkspaceEntry) { false }
            }
        }
    }.orEmpty()

    private data class Reservations(val runFiles: Int, val runBytes: Long, val entries: Int, val bytes: Long)

    private fun stagedReservations(run: Path): Reservations {
        var count = 0
        var local = 0L
        var entries = 0
        var total = 0L
        for (home in directories(root)) for (directory in directories(home)) {
            // Include corrupt manifests and abandoned empty run directories in the entry budget.
            entries++
            inDirectory(directory) {
                Files.newDirectoryStream(directory, "*.json").use { paths ->
                    for (path in paths) {
                        entries++
                        val ref = descriptor(path) ?: continue
                        total += ref.size
                        if (directory == run) { count++; local += ref.size }
                    }
                }
            }
        }
        return Reservations(count, local, entries, total)
    }

    private fun descriptor(path: Path): HostAttachmentRef? {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        return try {
            links.withFile(path) {
                val bytes = Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readNBytes(2049) }
                if (bytes.size > 2048) null else HostWire.json.decodeFromString<HostAttachmentRef>(
                    bytes.decodeToString(throwOnInvalidSequence = true)).takeIf { it.valid() }
            }
        } catch (_: IllegalArgumentException) { null }
          catch (_: java.nio.charset.CharacterCodingException) { null }
          catch (_: UnsafeWorkspaceEntry) { null }
    }

    private fun removeTree(path: Path) = serverPlatform.storage.removeTree(path)

    private companion object {
        const val SWEEP_INTERVAL = 60L * 1000
        const val MAX_STAGED_ENTRIES = 512
        const val TTL = 60L * 60 * 1000
        const val STAGING_BYTES = 256L * 1024 * 1024
    }
}

internal fun uploadDigest(input: java.io.InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) throw IOException("Invalid upload stream")
        digest.update(buffer, 0, read)
    }
    return Base64.getEncoder().encodeToString(digest.digest())
}
