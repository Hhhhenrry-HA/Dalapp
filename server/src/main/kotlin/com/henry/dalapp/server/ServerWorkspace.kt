package com.henry.dalapp.server

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.*
import com.henry.dalapp.model.WorkspacePath
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

internal fun ServerStore.workspace(owner: String, req: HostRequest): HostReply {
    val command = req.workspace ?: return ServerEngine.error("INVALID")
    if (command.op.writes != (req.action == HOST_WORKSPACE_WRITE)) return ServerEngine.error("INVALID")
    val isImport = command.op == WorkspaceAction.IMPORT
    val hasUpload = req.runId.isNotEmpty() || req.attachments.isNotEmpty()
    if (hasUpload && (!isImport || !validUuid(req.runId) || req.attachments.size != 1 || command.target.isNotEmpty())) {
        return ServerEngine.error("INVALID")
    }
    if (isImport && !hasUpload && command.target.isBlank()) return ServerEngine.error("INVALID")
    val root = try { files.directory(owner, "workspace") }
    catch (_: IOException) { return ServerEngine.error("FILE_UNAVAILABLE") }
    catch (_: IllegalStateException) { return ServerEngine.error("FILE_UNAVAILABLE") }
    val workspace = ServerWorkspace(root)
    if (!hasUpload) return workspace.execute(command)
    // Hold the upload lease until its validated private file has been copied, then consume it.
    return uploads.withCompleted(owner, req.runId, req.attachments) { completed ->
        workspace.execute(command, completed.single()).also { reply ->
            if (reply.ok) try { uploads.discard(owner, req.runId) }
            catch (e: IOException) { System.err.println("Workspace upload cleanup failed (${e.javaClass.simpleName}).") }
        }
    } ?: ServerEngine.error("FILE_UNAVAILABLE")
}

/** Only called while the assistant lane is held and no turn owns the workspace. */
internal class ServerWorkspace(private val root: Path) {
    fun execute(request: HostWorkspaceRequest, upload: MessageAttachment? = null): HostReply = try {
        val parts = parts(request.path, request.op == WorkspaceAction.LIST || request.op == WorkspaceAction.SEARCH || request.op == WorkspaceAction.IMPORT)
        when (request.op) {
            WorkspaceAction.LIST -> atDirectory(parts) { list(it, request.path, null) }
            WorkspaceAction.SEARCH -> {
                require(request.path.isEmpty() && request.query.length in 1..256)
                atDirectory(emptyList()) { list(it, "", request.query) }
            }
            WorkspaceAction.TEXT -> atParent(parts) { dir, leaf -> result(text = loadText(dir, leaf)) }
            WorkspaceAction.DOWNLOAD -> atParent(parts) { dir, leaf -> download(dir, leaf, request.offset, request.revision) }
            WorkspaceAction.SAVE -> save(parts, request)
            WorkspaceAction.MKDIR -> atParent(parts) { dir, leaf -> dir.createDirectory(leaf); result() }
            WorkspaceAction.MOVE -> move(parts, parts(request.target, false), request.revision)
            WorkspaceAction.DELETE -> atParent(parts) { dir, leaf ->
                val attr = dir.checked(leaf)
                requireRevision(attr, request.revision)
                if (attr.isDirectory) dir.fd.deleteDirectory(leaf) else dir.fd.deleteFile(leaf)
                result()
            }
            WorkspaceAction.IMPORT -> {
                require(upload != null || request.target.isNotBlank())
                atDirectory(parts) { dir -> import(dir, request.path, upload?.name ?: request.target, upload) }
            }
        }
    } catch (_: IllegalArgumentException) { ServerEngine.error("INVALID") }
      catch (_: WorkspaceConflict) { ServerEngine.error("WORKSPACE_CHANGED") }
      catch (_: IOException) { ServerEngine.error("FILE_UNAVAILABLE") }
      catch (_: java.nio.file.DirectoryIteratorException) { ServerEngine.error("FILE_UNAVAILABLE") }
      catch (_: UnsupportedOperationException) { ServerEngine.error("FILE_UNAVAILABLE") }

    private class WorkspaceConflict : IOException()

    private class Directory(val fd: SecureDirectoryStream<Path>, val path: Path) {
        fun attributes(leaf: Path): BasicFileAttributes? = try {
            fd.getFileAttributeView(leaf, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
        } catch (_: NoSuchFileException) { null }

        fun checked(leaf: Path): BasicFileAttributes {
            val a = attributes(leaf) ?: throw NoSuchFileException(leaf.toString())
            if (a.fileKey() == null || (!a.isRegularFile && !a.isDirectory)) throw IOException()
            if (a.isRegularFile) {
                checkPath()
                if ((Files.getAttribute(path.resolve(leaf), "unix:nlink", NOFOLLOW_LINKS) as? Number)?.toLong() != 1L ||
                    attributes(leaf)?.fileKey() != a.fileKey()) throw IOException()
            }
            return a
        }

        // JDK does not expose mkdirat or renameat2(NOREPLACE). Serialize the two path APIs with
        // turns/other writes, and check the path still names the open directory before using it.
        fun checkPath() {
            val key = fd.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey()
            if (key == null || path.toRealPath() != path ||
                Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey() != key) throw IOException()
        }

        fun createDirectory(leaf: Path) {
            checkPath()
            Files.createDirectory(path.resolve(leaf), mode("rwx------"))
        }
    }

    private fun parts(path: String, rootAllowed: Boolean): List<String> {
        if (rootAllowed && path.isEmpty()) return emptyList()
        require(path.length in 1..4096 && path.none(Char::isISOControl))
        return requireNotNull(WorkspacePath.segments(path)).also { segments ->
            require(segments.size <= 64 && segments.all { it.encodeToByteArray().size <= 255 })
        }
    }

    private fun <T> atDirectory(parts: List<String>, block: (Directory) -> T): T {
        val path = root.toAbsolutePath().normalize()
        if (!Files.isDirectory(path, NOFOLLOW_LINKS) || path.toRealPath() != path) throw IOException()
        fun visit(dir: Directory, index: Int): T {
            if (index == parts.size) return block(dir)
            val segment = Path.of(parts[index])
            return dir.fd.newDirectoryStream(segment, NOFOLLOW_LINKS).use { next ->
                visit(Directory(next, dir.path.resolve(segment)), index + 1)
            }
        }
        return Files.newDirectoryStream(path).use { stream ->
            val dir = stream as? SecureDirectoryStream<Path> ?: throw IOException()
            visit(Directory(dir, path), 0)
        }
    }

    private fun <T> atParent(parts: List<String>, block: (Directory, Path) -> T) =
        atDirectory(parts.dropLast(1)) { dir -> block(dir, Path.of(parts.last())) }

    private fun list(root: Directory, initialPath: String, query: String?): HostReply {
        val entries = mutableListOf<HostWorkspaceEntry>()
        var scanned = 0
        var encodedPaths = 0
        var truncated = false
        fun visit(dir: Directory, prefix: String, level: Int) {
            for (entry in dir.fd) {
                if (++scanned > 8_192 || entries.size >= (if (query == null) 1_000 else 100)) { truncated = true; return }
                val leaf = entry.fileName
                val path = if (prefix.isEmpty()) leaf.toString() else "$prefix/$leaf"
                if (runCatching { parts(path, false) }.isFailure) continue
                val a = try { dir.checked(leaf) } catch (_: IOException) { continue }
                if (query != null && a.isDirectory) {
                    if (level < 32) dir.fd.newDirectoryStream(leaf, NOFOLLOW_LINKS).use {
                        visit(Directory(it, dir.path.resolve(leaf)), path, level + 1)
                    }
                    if (truncated) return
                } else if (query == null || path.contains(query, ignoreCase = true)) {
                    encodedPaths += path.encodeToByteArray().size
                    if (encodedPaths > 256 * 1024) { truncated = true; return }
                    val deletable = !a.isDirectory || dir.fd.newDirectoryStream(leaf, NOFOLLOW_LINKS).use { !it.iterator().hasNext() }
                    entries += HostWorkspaceEntry(path, a.isDirectory, a.size(), revision(a), deletable)
                }
            }
        }
        visit(root, initialPath, 0)
        return HostReply(true, workspace = HostWorkspaceReply(
            entries = entries.sortedWith(compareBy<HostWorkspaceEntry> { !it.directory }.thenBy { it.path.lowercase() }), truncated = truncated))
    }

    private fun revision(a: BasicFileAttributes) = "${a.fileKey()}:${a.creationTime()}:${a.lastModifiedTime()}:${a.size()}"
    private fun requireRevision(a: BasicFileAttributes, expected: String) {
        if (revision(a) != expected) throw WorkspaceConflict()
    }

    private fun loadText(dir: Directory, leaf: Path): String {
        val before = dir.checked(leaf)
        if (!before.isRegularFile || before.size() > MAX_TEXT) throw IOException()
        val bytes = dir.fd.newByteChannel(leaf, setOf(READ, NOFOLLOW_LINKS)).use {
            Channels.newInputStream(it).readNBytes(MAX_TEXT + 1)
        }
        requireRevision(dir.checked(leaf), revision(before))
        if (bytes.size > MAX_TEXT || 0.toByte() in bytes) throw IOException()
        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    }

    private fun save(parts: List<String>, req: HostWorkspaceRequest): HostReply {
        val bytes = req.text.encodeToByteArray()
        require(bytes.size <= MAX_TEXT && 0.toByte() !in bytes && WorkspacePath.isUtf8(req.text))
        return atParent(parts) { dir, leaf ->
            if (req.original == null) {
                writeNew(dir, leaf) { it.write(bytes) }
            } else {
                val before = dir.checked(leaf)
                if (loadText(dir, leaf) != req.original) throw WorkspaceConflict()
                val tmp = Path.of(WorkspacePath.STAGING_PREFIX + UUID.randomUUID())
                writeNew(dir, tmp) { it.write(bytes) }
                try {
                    requireRevision(dir.checked(leaf), revision(before))
                    dir.fd.move(tmp, dir.fd, leaf)
                } finally { try { dir.fd.deleteFile(tmp) } catch (_: NoSuchFileException) { } }
            }
            result()
        }
    }

    private fun move(parts: List<String>, target: List<String>, expected: String): HostReply = atParent(parts) { src, leaf ->
        val attr = src.checked(leaf)
        requireRevision(attr, expected)
        atParent(target) { dst, next ->
            src.checkPath()
            dst.checkPath()
            if (dst.attributes(next) != null) throw WorkspaceConflict()
            // Do not move a directory into itself or its children.
            if (dst.path.startsWith(src.path.resolve(leaf))) throw IOException()
            if (attr.isRegularFile) {
                // An exclusive hard link guarantees a concurrent file at the target is not replaced.
                Files.createLink(dst.path.resolve(next), src.path.resolve(leaf))
                val linked = dst.attributes(next)
                try {
                    if (linked == null || linked.fileKey() != attr.fileKey() || !linked.isRegularFile) throw WorkspaceConflict()
                    requireRevision(src.attributes(leaf) ?: throw WorkspaceConflict(), expected)
                    src.fd.deleteFile(leaf)
                } catch (e: IOException) {
                    try {
                        if (linked != null && dst.attributes(next)?.fileKey() == linked.fileKey()) dst.fd.deleteFile(next)
                    } catch (cleanup: IOException) { e.addSuppressed(cleanup) }
                    throw e
                }
            } else {
                if (Files.getFileStore(src.path) != Files.getFileStore(dst.path)) throw IOException()
                Files.move(src.path.resolve(leaf), dst.path.resolve(next))
            }
            result()
        }
    }

    private fun import(dir: Directory, parent: String, displayName: String, upload: MessageAttachment?): HostReply {
        val safe = displayName.substringAfterLast('/').substringAfterLast('\\').trim().take(80)
        val name = safe.takeIf { runCatching { parts(it, false).size == 1 }.getOrDefault(false) } ?: "附件"
        val dot = name.lastIndexOf('.').takeIf { it in 1 until name.lastIndex }
        val stem = if (dot == null) name else name.substring(0, dot)
        val extension = if (dot == null) "" else name.substring(dot)
        if (upload != null) require(upload.sizeBytes in 1..MessageAttachment.MAX_BYTES)
        for (n in 1..100) {
            val leaf = Path.of(if (n == 1) name else "$stem ($n)$extension")
            try {
                writeNew(dir, leaf) { out ->
                    if (upload == null) return@writeNew // Empty picker file: no upload required.
                    Files.newInputStream(Path.of(upload.localPath), READ, NOFOLLOW_LINKS).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var left = upload.sizeBytes
                        while (left > 0) {
                            val read = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (read <= 0) throw IOException()
                            out.write(buffer, 0, read)
                            left -= read
                        }
                        if (input.read() != -1) throw IOException()
                    }
                }
                return HostReply(true, workspace = HostWorkspaceReply(imported = listOf(parent, leaf.toString()).filter(String::isNotEmpty).joinToString("/")))
            } catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        throw WorkspaceConflict()
    }

    private fun writeNew(dir: Directory, leaf: Path, write: (java.io.OutputStream) -> Unit) {
        val channel = dir.fd.newByteChannel(leaf, setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS), mode("rw-------"))
        val created = dir.attributes(leaf)?.fileKey()
        try { Channels.newOutputStream(channel).use(write) }
        catch (error: IOException) {
            try { if (created != null && dir.attributes(leaf)?.fileKey() == created) dir.fd.deleteFile(leaf) }
            catch (cleanup: IOException) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    private fun download(dir: Directory, leaf: Path, offset: Long, expected: String): HostReply {
        val before = dir.checked(leaf)
        if (!before.isRegularFile) throw IOException()
        if (expected.isNotEmpty()) requireRevision(before, expected)
        val size = before.size()
        if (size > WorkspacePath.MAX_DELIVERY_BYTES) return ServerEngine.error("FILE_LIMIT")
        require(offset >= 0 && offset <= size && (offset < size || offset == 0L) && offset % HostFileChunk.BYTES == 0L)
        val bytes = ByteArray(minOf(HostFileChunk.BYTES.toLong(), size - offset).toInt())
        val digest = if (offset == 0L) MessageDigest.getInstance("SHA-256") else null
        dir.fd.newByteChannel(leaf, setOf(READ, NOFOLLOW_LINKS)).use { channel ->
            if (channel.size() != size) throw WorkspaceConflict()
            channel.position(offset)
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) if (channel.read(buffer) <= 0) throw IOException()
            if (digest != null) {
                digest.update(bytes)
                val tail = ByteBuffer.allocate(64 * 1024)
                while (channel.position() < size) {
                    tail.clear().limit(minOf(tail.capacity().toLong(), size - channel.position()).toInt())
                    if (channel.read(tail) <= 0) throw IOException()
                    digest.update(tail.flip())
                }
            }
        }
        requireRevision(dir.checked(leaf), revision(before))
        val b64 = Base64.getEncoder()
        return HostReply(true, file = HostFileChunk(offset, size, b64.encodeToString(bytes), digest?.digest()?.let(b64::encodeToString)))
    }

    private fun result(text: String? = null) = HostReply(true, workspace = HostWorkspaceReply(text = text))
    private companion object { const val MAX_TEXT = 128 * 1024 }
}
