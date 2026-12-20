package com.henry.dalapp.server

import com.henry.dalapp.env.serverWorkspaceOutputs
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.model.WorkspacePath
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributeView
import java.security.MessageDigest
import java.util.Base64

/** Serve the current workspace file, not a historical snapshot. Called under the idle owner's lock. */
internal fun ServerStore.download(owner: String, request: HostFileRequest): HostReply {
    val missing = ServerEngine.error("FILE_UNAVAILABLE")
    if (request.taskRunId.isNotEmpty() && !validUuid(request.taskRunId)) return missing
    val receipt = message(owner, request.receiptId, request.taskRunId) ?: return missing
    val path = serverWorkspaceOutputs(receipt).getOrNull(request.index) ?: return missing
    val parts = WorkspacePath.segments(path)?.takeIf { it.size <= 64 } ?: return missing
    if (path.length > 4096 || path.any(Char::isISOControl)) return missing
    return try {
        val root = files.directory(owner, "workspace")
        // Enter each parent relative to an open directory. Never follow a substituted link.
        fun load(dir: SecureDirectoryStream<Path>, parent: Path, depth: Int): HostReply {
            val part = Path.of(parts[depth])
            val target = parent.resolve(part)
            if (depth != parts.lastIndex) return dir.newDirectoryStream(part, NOFOLLOW_LINKS).use {
                load(it, target, depth + 1)
            }
            val view = dir.getFileAttributeView(part, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
            val before = view.readAttributes()
            fun singleLink() = (Files.getAttribute(target, "unix:nlink", NOFOLLOW_LINKS) as? Number)?.toLong() == 1L
            if (!before.isRegularFile || before.fileKey() == null || !singleLink()) return missing
            val size = before.size()
            if (size > WorkspacePath.MAX_DELIVERY_BYTES) return ServerEngine.error("FILE_LIMIT")
            val offset = request.offset
            if (offset < 0 || offset > size || offset != 0L && offset == size || offset % HostFileChunk.BYTES != 0L) return missing
            val data = ByteArray(minOf(HostFileChunk.BYTES, (size - offset).toInt()))
            val hash = if (offset == 0L) MessageDigest.getInstance("SHA-256") else null
            dir.newByteChannel(part, setOf(READ, NOFOLLOW_LINKS)).use { channel ->
                if (channel.size() != size) return missing
                channel.position(offset)
                val block = ByteBuffer.wrap(data)
                while (block.hasRemaining()) if (channel.read(block) <= 0) return missing
                if (hash != null) {
                    hash.update(data)
                    val buffer = ByteBuffer.allocate(64 * 1024)
                    while (channel.position() < size) {
                        buffer.clear().limit(minOf(buffer.capacity(), (size - channel.position()).toInt()))
                        if (channel.read(buffer) <= 0) return missing
                        hash.update(buffer.flip())
                    }
                }
            }
            val after = view.readAttributes()
            if (!singleLink() || before.fileKey() != after.fileKey() || before.lastModifiedTime() != after.lastModifiedTime() || after.size() != size) return missing
            val encoder = Base64.getEncoder()
            return HostReply(true, file = HostFileChunk(offset, size, encoder.encodeToString(data), hash?.let { encoder.encodeToString(it.digest()) }))
        }
        Files.newDirectoryStream(root).use { dir ->
            if (dir is SecureDirectoryStream<Path>) load(dir, root, 0) else missing
        }
    } catch (_: IOException) { missing }
    catch (_: UnsupportedOperationException) { missing }
}
