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
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Base64

/** Daemon-private staging. A stage is not a chat attachment and cannot be downloaded. */
internal class ServerUploads(private val root: Path, private val now: () -> Long = System::currentTimeMillis) {
    private var lastSweep: Long? = null
    private val activeGroupFiles = mutableSetOf<Path>()

    /** Unlike a pending send, a live on-demand file may be reopened after a long approval wait. */
    @Synchronized fun retainGroupFile(owner: String, transfer: String, ref: HostAttachmentRef): Boolean =
        withCompleted(owner, transfer, listOf(ref)) {
            activeGroupFiles.add(checkNotNull(runDirectory(owner, transfer)))
        } == true

    private fun runDirectory(owner: String, run: String): Path? = if (validUuid(owner) && validUuid(run))
        root.resolve(owner).resolve(run) else null

    @Synchronized fun receive(owner: String, run: String, request: HostUpload): HostUploadReceipt? {
        val directory = runDirectory(owner, run) ?: return null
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
        val partial = directory.resolve("${ref.id}.part")
        val complete = directory.resolve("${ref.id}.complete")
        val existing = descriptor(meta)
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
            Files.writeString(meta, HostWire.json.encodeToString(ref), CREATE_NEW, WRITE, NOFOLLOW_LINKS)
            restrict(meta, "rw-------")
        }
        Files.setLastModifiedTime(directory, FileTime.fromMillis(now()))
        val done = Files.isRegularFile(complete, NOFOLLOW_LINKS)
        val file = if (done) complete else partial
        if (!Files.exists(file, NOFOLLOW_LINKS)) {
            if (probe) return HostUploadReceipt(0, false)
            if (request.offset != 0L) return null
            Files.createFile(file)
            restrict(file, "rw-------")
            Files.setLastModifiedTime(directory, FileTime.fromMillis(now()))
        }
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val observed = Files.size(file)
        if (done && observed != ref.size) return null
        // A daemon crash may leave a short tail; it cannot acknowledge a partial write.
        val next = if (!done && observed < ref.size) observed - observed % HostUpload.BYTES else observed
        if (next > ref.size || request.offset > next) return null
        if (probe) return if (next == ref.size && !done) complete(ref, partial, complete, meta) else HostUploadReceipt(next, done)
        if (request.offset < next) {
            val old = ByteArray(block.size)
            FileChannel.open(file, READ, NOFOLLOW_LINKS).use { channel ->
                channel.position(request.offset)
                val buffer = ByteBuffer.wrap(old)
                while (buffer.hasRemaining()) if (channel.read(buffer) < 0) return null
            }
            if (!old.contentEquals(block)) return null
            return if (next == ref.size && !done) complete(ref, partial, complete, meta) else HostUploadReceipt(next, done)
        }
        if (done) return null
        FileChannel.open(partial, WRITE, NOFOLLOW_LINKS).use { channel ->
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
        val digest = Files.newInputStream(partial, READ, NOFOLLOW_LINKS).use(::uploadDigest)
        if (digest != ref.sha256) {
            Files.deleteIfExists(partial)
            Files.deleteIfExists(meta)
            deleteEmpty(meta.parent)
            deleteEmpty(meta.parent.parent)
            return null
        }
        Files.move(partial, complete, ATOMIC_MOVE)
        Files.setLastModifiedTime(meta.parent, FileTime.fromMillis(now()))
        return HostUploadReceipt(ref.size, true)
    }

    @Synchronized fun resolve(owner: String, run: String, refs: List<HostAttachmentRef>): List<MessageAttachment>? {
        if (refs.isEmpty()) return emptyList()
        val directory = runDirectory(owner, run) ?: return null
        if (!HostUpload.acceptsRefs(refs)) return null
        if (!Files.isDirectory(root, NOFOLLOW_LINKS) || !Files.isDirectory(directory.parent, NOFOLLOW_LINKS) ||
            !Files.isDirectory(directory, NOFOLLOW_LINKS)) return null
        val result = refs.map { ref ->
            val path = directory.resolve("${ref.id}.complete")
            if (descriptor(directory.resolve("${ref.id}.json")) != ref || !Files.isRegularFile(path, NOFOLLOW_LINKS) ||
                Files.size(path) != ref.size) return null
            ref.attachment(path.toString())
        }
        Files.setLastModifiedTime(directory, FileTime.fromMillis(now()))
        return result
    }

    @Synchronized fun <T> withCompleted(owner: String, run: String, refs: List<HostAttachmentRef>, block: (List<MessageAttachment>) -> T): T? =
        resolve(owner, run, refs)?.let(block)

    @Synchronized fun discard(owner: String, run: String) {
        val directory = runDirectory(owner, run) ?: return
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
        try { Files.deleteIfExists(path) } catch (_: java.nio.file.DirectoryNotEmptyException) { }
    }

    private fun directories(path: Path): List<Path> = if (!Files.isDirectory(path, NOFOLLOW_LINKS)) emptyList() else
        Files.newDirectoryStream(path).use { children -> children.filter { validUuid(it.fileName.toString()) && Files.isDirectory(it, NOFOLLOW_LINKS) } }

    private data class Reservations(val runFiles: Int, val runBytes: Long, val entries: Int, val bytes: Long)

    private fun stagedReservations(run: Path): Reservations {
        var count = 0
        var local = 0L
        var entries = 0
        var total = 0L
        for (home in directories(root)) for (directory in directories(home)) {
            // Include corrupt manifests and abandoned empty run directories in the entry budget.
            entries++
            Files.newDirectoryStream(directory, "*.json").use { paths ->
                for (path in paths) {
                    entries++
                    val ref = descriptor(path) ?: continue
                    total += ref.size
                    if (directory == run) { count++; local += ref.size }
                }
            }
        }
        return Reservations(count, local, entries, total)
    }

    private fun descriptor(path: Path): HostAttachmentRef? = if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > 2048) null
        else runCatching { HostWire.json.decodeFromString<HostAttachmentRef>(Files.readString(path)).takeIf { it.valid() } }.getOrNull()

    private fun removeTree(path: Path) {
        if (Files.exists(path, NOFOLLOW_LINKS)) Files.walk(path).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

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
