package com.henry.dalapp.env

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.model.WorkspacePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView

internal const val TXN_PREFIX = WorkspacePath.STAGING_PREFIX
fun isFileStagingPath(path: String): Boolean = path.split('/', '\\').any { it.startsWith(TXN_PREFIX) }
internal data class FileEntry(
    val path: String, val directory: Boolean, val size: Long,
    val revision: String = "", val blocked: Boolean = false, val identity: String = "",
)

/** Paths are relative to a single root. Only lookups can address the root itself. */
internal fun relativePath(raw: String, allowRoot: Boolean = false): String {
    val path = raw.trimEnd('/')
    if (allowRoot && (raw.isEmpty() || path == ".")) return ""
    if (WorkspacePath.segments(path) == null) throw SecurityException("Invalid path: $raw")
    return path
}

internal interface FileAccess {
    suspend fun stat(path: String): FileEntry?
    suspend fun list(path: String): List<FileEntry>
    suspend fun read(path: String, expectedSize: Long? = null): ByteArray
    fun path(raw: String, allowRoot: Boolean = false): String = relativePath(raw, allowRoot)
}

/** Only the coordinator may mutate files. Backends reject occupied destinations under the space lock.
 * As with lstat checks, this is not an inter-process lock on a remote host. */
internal interface FileBackend : FileAccess {
    suspend fun digest(path: String): String = read(path).fingerprint()
    suspend fun mkdir(path: String)
    suspend fun put(path: String, bytes: ByteArray)
    suspend fun rename(from: String, to: String)
    suspend fun remove(path: String, directory: Boolean)
    suspend fun copyMode(from: String, to: String) {}
}

internal fun checkReadSize(size: Long, limit: Long = MessageAttachment.MAX_BYTES) {
    if (size !in 0..limit) throw IOException("File exceeds $limit bytes")
}

internal fun checkReadSnapshot(size: Long, expectedSize: Long?, limit: Long = MessageAttachment.MAX_BYTES) {
    checkReadSize(size, limit)
    if (expectedSize != null && size != expectedSize) throw IOException("File size changed during lookup")
}

internal fun InputStream.readFileBytes(expectedSize: Long? = null): ByteArray {
    if (expectedSize != null) {
        checkReadSize(expectedSize)
        return readExactBytes(expectedSize.toInt())
    }
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count == -1) return out.toByteArray()
        checkReadSize(out.size().toLong() + count)
        out.write(buffer, 0, count)
    }
}

private fun InputStream.readExactBytes(size: Int): ByteArray {
    val bytes = ByteArray(size)
    var offset = 0
    while (offset < bytes.size) {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        val count = read(bytes, offset, minOf(16 * 1024, bytes.size - offset))
        if (count < 0) break
        offset += count
    }
    // Check EOF without buffering bytes beyond the reservation, including when the size was zero.
    if (offset != bytes.size || read() != -1) throw IOException("File size changed during lookup")
    return bytes
}

internal fun ByteArray.fileText(): String {
    require(0.toByte() !in this) { "Binary file" }
    return try {
        decodeToString(throwOnInvalidSequence = true)
    } catch (e: java.nio.charset.CharacterCodingException) {
        throw IllegalArgumentException("Expected UTF-8 text", e)
    }
}

class UnsafeWorkspaceEntry : IOException("Unsupported filesystem entry")

/** A hosted work product must not also name a file outside the workspace. Unknown counts are unsafe. */
fun interface WorkspaceFileLinks {
    fun prepareRoot(root: Path) { Files.createDirectories(root) }
    fun isSingleLink(path: Path): Boolean
    fun checkName(part: String) {}
    fun attributes(path: Path): BasicFileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    /** Hold the parent chain for the whole operation, not just the preflight check. */
    fun <T> withDirectory(path: Path, use: () -> T): T = use()
    fun <T> withFile(path: Path, use: () -> T): T = use()
    /** Like [withFile], but [use] may write the same file; the name still cannot be replaced. */
    fun <T> withWritableFile(path: Path, use: () -> T): T = withFile(path, use)
    fun moveNew(source: Path, destination: Path, directory: Boolean, local: Boolean, verify: () -> Unit) {
        if (directory || local) {
            // Android's private roots have a single writer under FileSpace.exclusive.
            if (!Files.notExists(destination, NOFOLLOW_LINKS)) throw java.nio.file.FileAlreadyExistsException(destination.toString())
            Files.move(source, destination, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } else {
            Files.createLink(destination, source)
            Files.delete(source)
        }
    }

    companion object {
        val Unix = WorkspaceFileLinks { path ->
            (Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) as? Number)?.toLong() == 1L
        }
    }
}

internal class LocalFiles(
    rootDir: Path,
    private val kind: EnvironmentKind = EnvironmentKind.LOCAL_WORKSPACE,
    private val links: WorkspaceFileLinks = WorkspaceFileLinks.Unix,
) : FileBackend {
    private val root: Path
    private val rootKey: Any?
    init {
        require(!Files.isSymbolicLink(rootDir)) { "Workspace root cannot be a link" }
        links.prepareRoot(rootDir)
        val prepared = links.withDirectory(rootDir.toAbsolutePath()) {
            val path = rootDir.toRealPath()
            path to links.attributes(path).fileKey()
        }
        root = prepared.first
        rootKey = prepared.second
    }

    private fun <T> at(path: String, block: (Path) -> T): T {
        var target = root
        for (part in path.split('/')) {
            if (part.isEmpty() && path.isEmpty()) break
            if (part == ".." || part == "." || part.isEmpty() || '\\' in part) throw SecurityException("Invalid path: $path")
            links.checkName(part)
            target = target.resolve(part)
            if (!target.startsWith(root) || Files.isSymbolicLink(target)) throw SecurityException("Unsafe path: $path")
        }
        return links.withDirectory(if (target == root) root else target.parent) {
            val attrs = links.attributes(root)
            if (!attrs.isDirectory || attrs.fileKey() != rootKey) throw SecurityException("Workspace root changed")
            block(target)
        }
    }

    private fun entry(path: String, target: Path): FileEntry {
        val attr = links.attributes(target)
        val mode = if (Files.getFileAttributeView(target, PosixFileAttributeView::class.java, NOFOLLOW_LINKS) != null)
            Files.getPosixFilePermissions(target, NOFOLLOW_LINKS).fold(0) { bits, permission -> bits or (1 shl permission.ordinal) } else 0
        return FileEntry(path, attr.isDirectory, attr.size(), attr.lastModifiedTime().toString(),
            !attr.isDirectory && !attr.isRegularFile || '\\' in path, "${attr.fileKey()}:$mode")
    }

    override suspend fun stat(path: String): FileEntry? = try {
        at(path) { entry(path, it) }.also { require(!it.blocked) { "Unsupported file: $path" } }
    } catch (_: NoSuchFileException) { null }

    override suspend fun list(path: String): List<FileEntry> = at(path) { dir ->
        links.withDirectory(dir) {
            Files.newDirectoryStream(dir).use { children ->
                children.map { child ->
                    val name = root.relativize(child).joinToString("/")
                    try { entry(name, child) }
                    catch (_: UnsafeWorkspaceEntry) { FileEntry(name, false, 0L, blocked = true) }
                }
            }
        }
    }

    internal fun checkProductSource(path: String) {
        if (kind != EnvironmentKind.SERVER_WORKSPACE) return
        if (!at(path, links::isSingleLink)) throw SecurityException("Expected a single workspace file.")
    }

    override suspend fun read(path: String, expectedSize: Long?): ByteArray =
        readLocal(path, expectedSize, MessageAttachment.MAX_BYTES)

    internal suspend fun readDelivery(path: String, size: Long): ByteArray =
        readLocal(path, size, WorkspacePath.MAX_DELIVERY_BYTES)

    private fun <T> readFile(path: String, block: (FileEntry, InputStream) -> T): T = at(path) { file ->
        links.withFile(file) {
            val attr = entry(path, file)
            require(!attr.directory && !attr.blocked) { "Not a regular file: $path" }
            Files.newInputStream(file, NOFOLLOW_LINKS).use { block(attr, it) }
        }
    }

    private suspend fun readLocal(path: String, expectedSize: Long?, limit: Long): ByteArray = kotlinx.coroutines.runInterruptible {
        readFile(path) { attr, input ->
            checkReadSnapshot(attr.size, expectedSize, limit)
            if (expectedSize == null) input.readFileBytes() else input.readExactBytes(expectedSize.toInt())
        }
    }

    override suspend fun digest(path: String): String = kotlinx.coroutines.runInterruptible {
        readFile(path) { _, input -> input.fingerprint() }
    }

    override suspend fun mkdir(path: String) { at(path) { Files.createDirectory(it) } }
    override suspend fun put(path: String, bytes: ByteArray) { at(path) { Files.write(it, bytes, CREATE_NEW) } }

    /** One bounded slice of a regular file, with the entry it was read from. */
    internal suspend fun readRange(path: String, offset: Long, length: Int): Pair<FileEntry, ByteArray> =
        kotlinx.coroutines.runInterruptible {
            readFile(path) { attr, input ->
                checkReadSize(attr.size)
                require(offset in 0..attr.size && length >= 0) { "Invalid range: $path" }
                var skipped = 0L
                while (skipped < offset) {
                    val count = input.skip(offset - skipped)
                    if (count <= 0) throw IOException("File size changed during lookup")
                    skipped += count
                }
                val bytes = ByteArray(minOf(length.toLong(), attr.size - offset).toInt())
                var filled = 0
                while (filled < bytes.size) {
                    val count = input.read(bytes, filled, bytes.size - filled)
                    if (count < 0) throw IOException("File size changed during lookup")
                    filled += count
                }
                attr to bytes
            }
        }

    /** Continues a file this backend created with [put]. The current size must equal [offset]. */
    internal suspend fun append(path: String, offset: Long, bytes: ByteArray) = at(path) { file ->
        links.withWritableFile(file) {
            val attr = entry(path, file)
            require(!attr.directory && !attr.blocked) { "Not a regular file: $path" }
            if (attr.size != offset) throw WorkspaceConflict(listOf(path))
            checkReadSize(offset + bytes.size)
            Files.write(file, bytes, java.nio.file.StandardOpenOption.APPEND, NOFOLLOW_LINKS)
        }
        Unit
    }
    override suspend fun rename(from: String, to: String) = moveChecked(from, to, null, emptyMap())
    internal fun moveChecked(from: String, to: String, version: FileVersion?, observed: Map<String, FileVersion>) =
        at(from) { source ->
            at(to) { destination ->
                links.moveNew(source, destination, entry(from, source).directory, kind == EnvironmentKind.LOCAL_WORKSPACE) {
                    for (parent in listOf(from.parent(), to.parent()).distinct()) {
                        val expected = observed[parent] ?: continue
                        if (!expected.matches(FileVersion(entry(parent, root.resolve(parent))))) throw WorkspaceConflict(listOf(parent))
                    }
                    if (version != null) {
                        val item = entry(from, source)
                        if (item != version.entry || version.digest != null &&
                            Files.newInputStream(source, NOFOLLOW_LINKS).use { it.fingerprint() } != version.digest)
                            throw WorkspaceConflict(listOf(from))
                    }
                }
            }
        }
    override suspend fun remove(path: String, directory: Boolean) = at(path) { file ->
        check(entry(path, file).directory == directory)
        Files.delete(file)
    }
    override suspend fun copyMode(from: String, to: String) {
        at(from) { source ->
            if (Files.getFileAttributeView(source, PosixFileAttributeView::class.java, NOFOLLOW_LINKS) != null) {
                at(to) { target -> Files.setPosixFilePermissions(target, Files.getPosixFilePermissions(source, NOFOLLOW_LINKS)) }
            }
        }
    }
}

/** Shared by the editor and model runs. Each run owns its own version observations, never this lock. */
class FileSpace internal constructor(
    internal val backend: FileBackend,
    private val mutex: Mutex = Mutex(),
    internal val updateIndex: (suspend (Map<String, String?>) -> Unit)? = null,
) {
    private val admission = Mutex()
    private val readersLock = Any()
    private var readers = 0

    suspend fun <T> exclusive(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        admission.withLock { mutex.lock() }
        try { block() } finally { mutex.unlock() }
    }

    internal suspend fun <T> readShared(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        admission.withLock {
            // The first reader takes the same mutex as writers. Others can join until a writer
            // reaches admission. Releases never wait on admission or require a live coroutine.
            val joined = synchronized(readersLock) {
                if (readers == 0) false else { readers++; true }
            }
            if (!joined) {
                mutex.lock()
                synchronized(readersLock) { readers = 1 }
            }
        }
        try { block() } finally {
            synchronized(readersLock) { if (--readers == 0) mutex.unlock() }
        }
    }

    internal val markdownOnly get() = updateIndex != null
    internal fun checkFile(path: String) {
        require(!markdownOnly || path.endsWith(".md", ignoreCase = true)) { "Memory files require a .md extension: $path" }
    }

    // Never expose staging directories or non-document files from the memory root to a lookup.
    internal val view = object : FileAccess by backend {
        override suspend fun list(path: String): List<FileEntry> = backend.list(path).filter {
            !it.path.substringAfterLast('/').startsWith(TXN_PREFIX) &&
                (!markdownOnly || it.directory || it.path.endsWith(".md", true))
        }
        override suspend fun stat(path: String) = backend.stat(path)?.also { if (!it.directory) checkFile(path) }
        override suspend fun read(path: String, expectedSize: Long?): ByteArray {
            checkFile(path)
            return backend.read(path, expectedSize)
        }
    }

    /** Text editors must never turn an undecodable file into a draft with replacement characters. */
    suspend fun readDocument(path: String, limit: Long = MessageAttachment.MAX_BYTES): String? = exclusive {
        val document = textPath(path)
        val entry = view.stat(document) ?: return@exclusive null
        require(!entry.directory && entry.size <= limit)
        val bytes = view.read(document)
        require(bytes.size <= limit)
        bytes.fileText()
    }

    /** Check the editor's original and publish the replacement under the same lock used by model tools. */
    suspend fun editDocument(path: String, content: String?, limit: Long = MessageAttachment.MAX_BYTES,
                             accept: suspend (String?) -> Boolean): Boolean = exclusive {
        val document = textPath(path)
        require((view.stat(document)?.size ?: 0) <= limit)
        val batch = FileBatch(RunFiles(this))
        val before = batch.capture(document, text = true)?.also { require(it.size <= limit) }?.fileText()
        if (!accept(before)) return@exclusive false
        if (content == null) {
            if (before == null) {
                updateIndex?.invoke(mapOf(document to null))
                return@exclusive true
            }
            batch.remove(document)
        } else {
            batch.save(document, content.textBytes(), if (before != null) document else null)
        }
        batch.commit()?.let { java.util.logging.Logger.getLogger(FileSpace::class.java.name).warning(it) }
        true
    }

    /** Snapshot and transform a Markdown collection under its single mutation lock. */
    suspend fun transformDocuments(transform: (Map<String, String>, Set<String>) -> Map<String, String>): Map<String, String> = exclusive {
        check(markdownOnly)
        val before = linkedMapOf<String, String>()
        val directories = linkedSetOf<String>()
        val pending = ArrayDeque<String>()
        pending.addLast("")
        while (pending.isNotEmpty()) {
            for (entry in view.list(pending.removeLast())) {
                require(!entry.blocked && backend.path(entry.path) == entry.path)
                if (entry.directory) {
                    directories += entry.path
                    pending.addLast(entry.path)
                } else before[entry.path] = view.read(entry.path).fileText()
            }
        }
        val after = transform(before.toMap(), directories.toSet())
        val batch = FileBatch(RunFiles(this))
        for (path in after.keys) require(textPath(path) == path)
        for (path in (before.keys + after.keys).sorted()) {
            if (before[path] == after[path]) continue
            val previous = batch.capture(path, text = true)?.fileText()
            check(previous == before[path]) { "Memory changed during synchronization" }
            val next = after[path]
            if (next == null) batch.remove(path)
            else batch.save(path, next.textBytes(), if (previous != null) path else null)
        }
        batch.commit()?.let { java.util.logging.Logger.getLogger(FileSpace::class.java.name).warning(it) }
        after.toMap()
    }

    companion object {
        fun markdown(
            root: File,
            kind: EnvironmentKind = EnvironmentKind.LOCAL_WORKSPACE,
            links: WorkspaceFileLinks = WorkspaceFileLinks.Unix,
            updateIndex: suspend (Map<String, String?>) -> Unit,
        ): FileSpace = FileSpace(LocalFiles(root.toPath(), kind, links), updateIndex = updateIndex)
    }
}
