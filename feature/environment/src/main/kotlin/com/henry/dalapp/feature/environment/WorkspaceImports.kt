package com.henry.dalapp.feature.environment

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.model.WorkspacePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlinx.coroutines.withContext
import java.nio.channels.Channels
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes

private val importSlot = Semaphore(1)

data class ImportedWorkspaceFile(val path: String, val size: Long)

/** System-picker and incoming shares use the same bounded, non-replacing workspace import. */
suspend fun LocalDirectoryWorkspace.importWorkspaceFile(
    relativeDir: String,
    displayName: String,
    byteLimit: Long = MessageAttachment.MAX_BYTES,
    open: () -> InputStream?,
): ImportedWorkspaceFile = importSlot.withPermit {
    require(status.kind == EnvironmentKind.LOCAL_WORKSPACE)
    val name = safeFileName(displayName)?.takeIf {
        WorkspacePath.segments(it)?.size == 1 && it.encodeToByteArray().size <= 240
    } ?: throw IOException("Invalid file name")
    val parts = if (relativeDir.isEmpty()) emptyList() else
        WorkspacePath.segments(relativeDir) ?: throw IOException("Invalid destination")
    val root = File(status.rootPath).toPath()
    val expectedRoot = withContext(Dispatchers.IO) { Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
    check(expectedRoot.isDirectory && expectedRoot.fileKey() != null)
    // No workspace lock while calling an untrusted content provider or reading its stream.
    val limit = byteLimit.coerceIn(0, MessageAttachment.MAX_BYTES)
    val content = runInterruptible(Dispatchers.IO) {
        val input = open() ?: throw IOException("File not available")
        input.use { src ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = src.read(buffer, 0, minOf(buffer.size.toLong(), limit - output.size() + 1).toInt())
                if (count < 0) break
                if (count == 0 || output.size() + count > limit) throw IOException("Invalid or oversized file")
                output.write(buffer, 0, count)
            }
            output
        }
    }
    files.exclusive {
        Files.newDirectoryStream(root).use { stream ->
            val directory = stream as? SecureDirectoryStream<Path> ?: throw IOException("Secure imports unavailable")
            val current = directory.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes()
            check(current.fileKey() == expectedRoot.fileKey())
            directory.withDirectory(root, parts) { dir ->
                val dot = name.lastIndexOf('.').takeIf { it in 1 until name.lastIndex }
                val stem = if (dot != null) name.substring(0, dot) else name
                val extension = if (dot != null) name.substring(dot) else ""
                for (attempt in 1..100) {
                    val targetName = if (attempt == 1) name else "$stem ($attempt)$extension"
                    val target = root.fileSystem.getPath(targetName)
                    val channel = try { dir.newByteChannel(target, setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS)) }
                    catch (_: FileAlreadyExistsException) { continue }
                    val attrs = dir.getFileAttributeView(target, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                    var createdKey: Any? = null
                    try {
                        Channels.newOutputStream(channel).use { output ->
                            createdKey = attrs.readAttributes().fileKey()
                            content.writeTo(output)
                        }
                    } catch (error: IOException) {
                        try {
                            if (createdKey != null && attrs.readAttributes().fileKey() == createdKey) dir.deleteFile(target)
                        } catch (cleanup: IOException) { error.addSuppressed(cleanup) }
                        throw error
                    }
                    return@withDirectory ImportedWorkspaceFile(childPath(relativeDir, targetName), content.size().toLong())
                }
                throw IOException("No available file name")
            }
        }
    }
}

private fun <T> SecureDirectoryStream<Path>.withDirectory(
    root: Path, parts: List<String>, block: (SecureDirectoryStream<Path>) -> T,
): T = if (parts.isEmpty()) block(this) else
    newDirectoryStream(root.fileSystem.getPath(parts.first()), NOFOLLOW_LINKS).use { child ->
        child.withDirectory(root, parts.drop(1), block)
    }
