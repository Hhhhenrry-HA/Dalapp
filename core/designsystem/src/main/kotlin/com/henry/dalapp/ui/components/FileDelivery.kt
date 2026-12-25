package com.henry.dalapp.ui.components

import android.content.Context
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale

class DeliveredFile internal constructor(internal val file: File, val name: String, val mimeType: String) {
    /** A staged private copy may have been pruned since the thumbnail was decoded. */
    suspend fun matchesVersion(sizeBytes: Long, digest: String): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() != sizeBytes) return@withContext false
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(64 * 1024)
                var read = 0L
                while (read < sizeBytes) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count <= 0) return@withContext false
                    hash.update(buffer, 0, count)
                    read += count
                }
                read == sizeBytes && input.read() == -1 && java.util.Base64.getEncoder().encodeToString(hash.digest()) == digest
            }
        } catch (_: IOException) {
            false
        }
    }
}

class FileDeliveryLimit : IOException()

object FileDelivery {
    // Only successfully staged copies live in the FileProvider cache subtree.
    private const val DIRECTORY = "file-delivery"
    const val MAX_BYTES = com.henry.dalapp.model.WorkspacePath.MAX_DELIVERY_BYTES
    internal const val MAX_COPIES = 256
    internal const val MAX_CACHE_BYTES = 4 * MAX_BYTES
    internal const val RETENTION_MILLIS = 60 * 60 * 1000L
    private val lock = Mutex()

    fun name(value: String): String = value.substringAfterLast('/').substringAfterLast('\\')
        .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() || it in ":*?\"<>|" }
        .trim().trim('.').takeLast(80).trim().ifBlank { "文件" }

    /** A scheduling hint only. The filename never establishes that content is an image. */
    fun suggestedMimeType(name: String, mediaType: String? = null): String =
        mediaType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it != "application/octet-stream" && it.matches(MIME) }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
            ?: "application/octet-stream"

    suspend fun stage(
        context: Context,
        suggestedName: String,
        mediaType: String? = null,
        preview: Boolean = false,
        write: suspend (OutputStream) -> Unit,
    ): DeliveredFile = withContext(Dispatchers.IO) {
        lock.withLock {
            val name = name(suggestedName)
            val mime = suggestedMimeType(name, mediaType)
            stageInto(
                root = File(context.cacheDir, DIRECTORY),
                staging = File(context.cacheDir, "$DIRECTORY-staging"),
                name = name,
                mime = mime,
                // Scrolling through a conversation must not consume the last manual export slot.
                maxCopies = if (preview) MAX_COPIES - 1 else MAX_COPIES,
                maxCacheBytes = if (preview) MAX_CACHE_BYTES - MAX_BYTES else MAX_CACHE_BYTES,
                now = System.currentTimeMillis(),
                write = write,
            )
        }
    }

    internal suspend fun stageInto(
        root: File,
        staging: File,
        name: String,
        mime: String,
        now: Long = System.currentTimeMillis(),
        maxCopies: Int = MAX_COPIES,
        maxCacheBytes: Long = MAX_CACHE_BYTES,
        retentionMillis: Long = RETENTION_MILLIS,
        write: suspend (OutputStream) -> Unit,
    ): DeliveredFile {
        if (!root.mkdirs() && !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) throw IOException()
        if (!staging.mkdirs() && !Files.isDirectory(staging.toPath(), NOFOLLOW_LINKS)) throw IOException()
        val abandoned = staging.listFiles() ?: throw IOException()
        for (entry in abandoned) if (!entry.delete()) throw IOException()
        val expiry = now - retentionMillis
        val copies = root.listFiles()?.filter { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) && it.name.startsWith("copy-") }
            ?: throw IOException()
        for (copy in copies) if (copy.lastModified() < expiry) copy.deleteRecursively()
        val retained = copies.filter { it.exists() }
        // Use an unexposed sibling for partial files and publish by rename only when complete.
        val part = File.createTempFile("delivery-", ".part", staging)
        var publishedDir: File? = null
        var complete = false
        try {
            part.outputStream().use { output -> write(LimitedDeliveryOutput(output, MAX_BYTES)) }
            currentCoroutineContext().ensureActive()
            val matching = retained.asSequence().map { it to File(it, name) }.firstOrNull { (_, existing) ->
                Files.isRegularFile(existing.toPath(), NOFOLLOW_LINKS) && existing.length() == part.length() &&
                    existing.inputStream().buffered().use { a ->
                        part.inputStream().buffered().use { b -> streamsEqual(a, b) }
                    }
            }
            if (matching != null) {
                val (dir, existing) = matching
                dir.setLastModified(now)
                existing.setLastModified(now)
                return DeliveredFile(existing, name, mime)
            }
            val usedBytes = retained.sumOf { dir -> dir.listFiles().orEmpty().sumOf { it.length() } }
            if (retained.size >= maxCopies || part.length() > maxCacheBytes - usedBytes) throw FileDeliveryLimit()
            val copy = Files.createTempDirectory(root.toPath(), "copy-").toFile()
            publishedDir = copy
            val file = File(copy, name)
            if (!part.renameTo(file)) throw IOException()
            copy.setLastModified(now)
            file.setLastModified(now)
            complete = true
            return DeliveredFile(file, name, mime)
        } finally {
            part.delete()
            if (!complete) publishedDir?.deleteRecursively()
        }
    }

    private suspend fun streamsEqual(a: InputStream, b: InputStream): Boolean {
        val first = ByteArray(64 * 1024)
        val second = ByteArray(first.size)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = readBlock(a, first)
            if (count != readBlock(b, second)) return false
            if (count == 0) return true
            for (index in 0 until count) if (first[index] != second[index]) return false
        }
    }

    private fun readBlock(input: InputStream, buffer: ByteArray): Int {
        var size = 0
        while (size < buffer.size) {
            val count = input.read(buffer, size, buffer.size - size)
            if (count < 0) break
            if (count == 0) throw IOException()
            size += count
        }
        return size
    }

    suspend fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
        }
    }

    private val MIME = Regex("[a-z0-9][a-z0-9!#&^_.+\\-]*/[a-z0-9][a-z0-9!#&^_.+\\-]*")
}

internal class LimitedDeliveryOutput(private val output: OutputStream, private var remaining: Long) : OutputStream() {
    override fun write(value: Int) {
        if (remaining == 0L) throw FileDeliveryLimit()
        output.write(value)
        remaining--
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > remaining) throw FileDeliveryLimit()
        output.write(bytes, offset, length)
        remaining -= length
    }
}
