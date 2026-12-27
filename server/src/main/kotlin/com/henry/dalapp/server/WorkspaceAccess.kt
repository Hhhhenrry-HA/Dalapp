package com.henry.dalapp.server

import com.henry.dalapp.env.WorkspaceFileLinks
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes

internal class WorkspaceConflict : IOException()

internal fun confirmUpload(source: Path, digest: String?) {
    if (digest != null && Files.newInputStream(source, READ, NOFOLLOW_LINKS).use(::uploadDigest) != digest)
        throw WorkspaceConflict()
}
internal fun revision(a: BasicFileAttributes) = "${a.fileKey()}:${a.creationTime()}:${a.lastModifiedTime()}:${a.size()}"

/** Operating-system boundary for assistant workspace directory operations. */
internal interface WorkspaceAccess {
    val fileLinks: WorkspaceFileLinks
    /** Entries are leaf names, valid only while the enclosing directory is open. */
    interface Directory : Iterable<Path> {
        val path: Path
        fun attributes(leaf: Path): BasicFileAttributes?
        fun checked(leaf: Path): BasicFileAttributes
        fun checkPath()
        fun createDirectory(leaf: Path)
        fun openNewFile(leaf: Path): WritableByteChannel
        fun openReadChannel(leaf: Path): SeekableByteChannel
        fun <T> childDirectory(leaf: Path, block: (Directory) -> T): T
        fun deleteFile(leaf: Path, expected: BasicFileAttributes? = null)
        fun deleteDirectory(leaf: Path, expected: BasicFileAttributes)
        fun replaceFile(staging: Path, leaf: Path, expected: BasicFileAttributes, stagedKey: Any,
                                 edit: com.henry.dalapp.host.HostWorkspaceRequest, journal: WorkspaceMoveJournal)
        /** A Windows same-volume rename can publish without a second name or a link journal. */
        fun moveExclusive(leaf: Path, target: Directory, targetLeaf: Path, expected: BasicFileAttributes)
        fun publish(leaf: Path, source: Path, sourceKey: Any, digest: String? = null)
        val keepsSource: Boolean
    }

    fun <T> atDirectory(root: Path, parts: List<String>, block: (Directory) -> T): T
    fun createStaging(path: Path): FileChannel
    fun syncDirectory(path: Path)
}

/** Linux implementation retaining SecureDirectoryStream, no-link, nlink and fsync protections. */
internal object LinuxWorkspaceAccess : WorkspaceAccess {
    override val fileLinks: WorkspaceFileLinks = WorkspaceFileLinks.Unix
    private class LinuxDirectory(
        private val fd: SecureDirectoryStream<Path>,
        override val path: Path,
    ) : WorkspaceAccess.Directory {
        override fun attributes(leaf: Path): BasicFileAttributes? = try {
            fd.getFileAttributeView(leaf, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
        } catch (_: NoSuchFileException) { null }

        override fun checked(leaf: Path): BasicFileAttributes {
            val a = attributes(leaf) ?: throw NoSuchFileException(leaf.toString())
            if (a.fileKey() == null || (!a.isRegularFile && !a.isDirectory)) throw IOException()
            if (a.isRegularFile) {
                checkPath()
                if (!LinuxWorkspaceAccess.fileLinks.isSingleLink(path.resolve(leaf)) ||
                    attributes(leaf)?.fileKey() != a.fileKey()) throw IOException()
            }
            return a
        }

        override fun checkPath() {
            val key = fd.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey()
            if (key == null || path.toRealPath() != path ||
                Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey() != key) throw IOException()
        }

        override fun createDirectory(leaf: Path) {
            checkPath()
            Files.createDirectory(path.resolve(leaf), mode("rwx------"))
        }

        override fun openNewFile(leaf: Path): WritableByteChannel =
            fd.newByteChannel(leaf, setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS), mode("rw-------"))

        override fun openReadChannel(leaf: Path): SeekableByteChannel = fd.newByteChannel(leaf, setOf(READ, NOFOLLOW_LINKS))

        override fun <T> childDirectory(leaf: Path, block: (WorkspaceAccess.Directory) -> T): T =
            fd.newDirectoryStream(leaf, NOFOLLOW_LINKS).use { block(LinuxDirectory(it, path.resolve(leaf))) }

        override fun iterator(): Iterator<Path> = fd.asSequence().map { it.fileName }.iterator()
        override fun deleteFile(leaf: Path, expected: BasicFileAttributes?) = fd.deleteFile(leaf)
        override fun deleteDirectory(leaf: Path, expected: BasicFileAttributes) = fd.deleteDirectory(leaf)
        override fun replaceFile(staging: Path, leaf: Path, expected: BasicFileAttributes, stagedKey: Any,
                                 edit: com.henry.dalapp.host.HostWorkspaceRequest, journal: WorkspaceMoveJournal) = fd.move(staging, fd, leaf)

        // Unlike replacement of an edited file, a directory move must not overwrite another entry.
        override val keepsSource = true
        override fun moveExclusive(leaf: Path, target: WorkspaceAccess.Directory, targetLeaf: Path, expected: BasicFileAttributes) {
            if (Files.getFileStore(path) != Files.getFileStore(target.path)) throw IOException()
            Files.move(path.resolve(leaf), target.path.resolve(targetLeaf))
        }

        override fun publish(leaf: Path, source: Path, sourceKey: Any, digest: String?) {
            if (fileLinks.attributes(source).fileKey() != sourceKey) throw WorkspaceConflict()
            confirmUpload(source, digest)
            Files.createLink(path.resolve(leaf), source)
        }
    }

    override fun <T> atDirectory(root: Path, parts: List<String>, block: (WorkspaceAccess.Directory) -> T): T {
        val path = root.toAbsolutePath().normalize()
        if (!Files.isDirectory(path, NOFOLLOW_LINKS) || path.toRealPath() != path) throw IOException()
        fun visit(dir: WorkspaceAccess.Directory, index: Int): T {
            if (index == parts.size) return block(dir)
            return dir.childDirectory(Path.of(parts[index])) { next -> visit(next, index + 1) }
        }
        return Files.newDirectoryStream(path).use { stream ->
            val dir = stream as? SecureDirectoryStream<Path> ?: throw IOException()
            visit(LinuxDirectory(dir, path), 0)
        }
    }

    override fun createStaging(path: Path): FileChannel =
        FileChannel.open(path, setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS), mode("rw-------"))

    override fun syncDirectory(path: Path) {
        FileChannel.open(path, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }
}
