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

class DeliveredFile internal constructor(internal val file: File, val name: String, val mimeType: String)

class FileDeliveryLimit : IOException()

object FileDelivery {
    // Only successfully staged copies live in the FileProvider subtree.
    private const val DIRECTORY = "file-delivery"
    const val MAX_BYTES = com.henry.dalapp.model.WorkspacePath.MAX_DELIVERY_BYTES
    private const val MAX_COPIES = 8
    private const val MAX_CACHE_BYTES = 4 * MAX_BYTES
    private const val RETENTION_MILLIS = 60 * 60 * 1000L
    private val lock = Mutex()

    fun name(value: String): String = value.substringAfterLast('/').substringAfterLast('\\')
        .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() || it in ":*?\"<>|" }
        .trim().trim('.').takeLast(80).trim().ifBlank { "文件" }

    suspend fun stage(
        context: Context,
        suggestedName: String,
        mediaType: String? = null,
        write: suspend (OutputStream) -> Unit,
    ): DeliveredFile = withContext(Dispatchers.IO) {
        lock.withLock {
            val name = name(suggestedName)
            val mime = mediaType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it != "application/octet-stream" && it.matches(MIME) }
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
                ?: "application/octet-stream"
            val root = File(context.cacheDir, DIRECTORY)
            if (!root.mkdirs() && !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) throw IOException()
            val staging = File(context.cacheDir, "$DIRECTORY-staging")
            if (!staging.mkdirs() && !Files.isDirectory(staging.toPath(), NOFOLLOW_LINKS)) throw IOException()
            val abandoned = staging.listFiles() ?: throw IOException()
            for (entry in abandoned) if (!entry.delete()) throw IOException()
            val expiry = System.currentTimeMillis() - RETENTION_MILLIS
            val copies = root.listFiles()?.filter { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) && it.name.startsWith("copy-") }
                ?: throw IOException()
            for (copy in copies) if (copy.lastModified() < expiry) copy.deleteRecursively()
            val retained = copies.filter { it.exists() }
            if (retained.size >= MAX_COPIES || retained.sumOf { dir -> dir.listFiles().orEmpty().sumOf { it.length() } } > MAX_CACHE_BYTES - MAX_BYTES) {
                throw FileDeliveryLimit()
            }
            // Use an unexposed sibling for partial files and publish by rename only when complete.
            val part = File.createTempFile("delivery-", ".part", staging)
            var publishedDir: File? = null
            var complete = false
            try {
                part.outputStream().use { output -> write(LimitedDeliveryOutput(output, MAX_BYTES)) }
                currentCoroutineContext().ensureActive()
                val copy = Files.createTempDirectory(root.toPath(), "copy-").toFile()
                publishedDir = copy
                val file = File(copy, name)
                if (!part.renameTo(file)) throw IOException()
                complete = true
                DeliveredFile(file, name, mime)
            } finally {
                part.delete()
                if (!complete) publishedDir?.deleteRecursively()
            }
        }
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
