package com.henry.dalapp.server

import com.henry.dalapp.env.WorkspaceFileLinks
import com.henry.dalapp.model.WorkspacePath
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributes

/** Pin all traversed directories. A file read additionally pins the actual single-link object until
 * the channel has acquired its own no-write/no-delete sharing mode. No path check grants later use. */
internal object WindowsWorkspaceAccess : WorkspaceAccess, WorkspaceFileLinks {
    override val fileLinks get() = this
    override fun prepareRoot(root: Path) { /* Server roots are created by WindowsStorage, never by a path walk here. */ }
    override fun isSingleLink(path: Path) = WindowsPaths.attributes(path).let { it.isRegularFile && it.links == 1 }
    override fun checkName(part: String) {
        WindowsPaths.literal(part)
        // FileSpace generates lower-case staging names itself. A case-folded alias is never one.
        if (part.startsWith(WorkspacePath.STAGING_PREFIX, true) && !part.startsWith(WorkspacePath.STAGING_PREFIX))
            throw IOException("Reserved workspace path")
    }
    override fun attributes(path: Path): BasicFileAttributes = WindowsPaths.attributes(path).also {
        if (it.isRegularFile) it.requireSingleFile()
    }
    override fun <T> withDirectory(path: Path, use: () -> T) = WindowsPaths.withDirectory(path, use)
    override fun <T> withFile(path: Path, use: () -> T): T = WindowsPaths.pin(path) { _, info ->
        info.requireSingleFile()
        use()
    }
    override fun <T> withWritableFile(path: Path, use: () -> T): T = WindowsPaths.pin(path, allowWrite = true) { _, info ->
        info.requireSingleFile()
        use()
    }
    override fun moveNew(source: Path, destination: Path, directory: Boolean, local: Boolean, verify: () -> Unit) {
        WindowsPaths.change(source) { handle, info ->
            if (info.isDirectory != directory) throw WorkspaceConflict()
            if (!directory) info.requireSingleFile()
            verify()
            WindowsPaths.rename(handle, destination)
        }
    }

    override fun <T> atDirectory(root: Path, parts: List<String>, block: (WorkspaceAccess.Directory) -> T): T {
        val path = parts.fold(root.toAbsolutePath()) { parent, part -> checkName(part); parent.resolve(part) }
        return withDirectory(path) { OpenDirectory(path).use(block) }
    }

    override fun createStaging(path: Path): FileChannel = withDirectory(path.parent) {
        FileChannel.open(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS, NOSHARE_DELETE, NOSHARE_WRITE)
    }

    override fun syncDirectory(path: Path) {
        // Win32 has no POSIX-style directory FileChannel.force operation. The file was flushed
        // before publication; fail confirmation if the parent can no longer be identified.
        if (!WindowsPaths.attributes(path).isDirectory) throw IOException("Workspace directory changed")
    }

    private class OpenDirectory(override val path: Path) : WorkspaceAccess.Directory, AutoCloseable {
        private val entries = lazy { Files.newDirectoryStream(path) }
        override fun iterator(): Iterator<Path> = entries.value.asSequence().map { it.fileName }.iterator()
        override fun close() { if (entries.isInitialized()) entries.value.close() }
        private fun target(leaf: Path): Path {
            checkName(leaf.toString())
            return path.resolve(leaf)
        }
        override fun attributes(leaf: Path): BasicFileAttributes? = try {
            WindowsPaths.attributes(target(leaf))
        } catch (_: NoSuchFileException) { null }
        override fun checked(leaf: Path) = WindowsWorkspaceAccess.attributes(target(leaf))
        override fun checkPath() { /* Parent handles stay pinned throughout the caller's operation. */ }
        override fun createDirectory(leaf: Path) { Files.createDirectory(target(leaf)) }
        override fun openNewFile(leaf: Path): FileChannel =
            FileChannel.open(target(leaf), CREATE_NEW, WRITE, NOFOLLOW_LINKS, NOSHARE_DELETE, NOSHARE_WRITE)
        override fun openReadChannel(leaf: Path): FileChannel {
            val file = target(leaf)
            return withFile(file) { FileChannel.open(file, READ, NOFOLLOW_LINKS, NOSHARE_DELETE, NOSHARE_WRITE) }
        }
        override fun <T> childDirectory(leaf: Path, block: (WorkspaceAccess.Directory) -> T): T {
            val child = target(leaf)
            return WindowsPaths.pin(child, access = 1, allowWrite = true) { _, info ->
                if (!info.isDirectory) throw IOException("Not a workspace directory")
                OpenDirectory(child).use(block)
            }
        }
        private fun checkedChange(leaf: Path, expected: BasicFileAttributes?, directory: Boolean,
                                  block: (com.sun.jna.Pointer, Path) -> Unit) {
            val source = target(leaf)
            WindowsPaths.change(source) { handle, info ->
                if (info.isDirectory != directory || expected != null && revision(info) != revision(expected))
                    throw WorkspaceConflict()
                if (!directory && expected != null) info.requireSingleFile()
                block(handle, source)
            }
        }
        override fun deleteFile(leaf: Path, expected: BasicFileAttributes?) =
            checkedChange(leaf, expected, false, WindowsPaths::unlink)
        override fun deleteDirectory(leaf: Path, expected: BasicFileAttributes) =
            checkedChange(leaf, expected, true, WindowsPaths::unlink)
        override fun replaceFile(staging: Path, leaf: Path, expected: BasicFileAttributes, stagedKey: Any,
                                 edit: com.henry.dalapp.host.HostWorkspaceRequest, journal: WorkspaceMoveJournal) {
            val destination = target(leaf)
            fun confirm(file: Path, text: String) {
                val bytes = text.encodeToByteArray()
                val read = Files.newInputStream(file, READ, NOFOLLOW_LINKS).use { it.readNBytes(bytes.size + 1) }
                if (!bytes.contentEquals(read)) throw WorkspaceConflict()
            }
            val backupId = java.util.UUID.randomUUID().toString()
            val backup = path.resolve(WorkspacePath.STAGING_PREFIX + backupId)
            WindowsPaths.change(target(staging)) { next, staged ->
                staged.requireSingleFile()
                if (staged.fileKey() != stagedKey) throw WorkspaceConflict()
                checkedChange(leaf, expected, false) { previous, _ ->
                    confirm(destination, checkNotNull(edit.original))
                    confirm(target(staging), edit.text)
                    journal.start(WorkspaceMoveJournal.Entry(edit.path, backupId, expected.fileKey().toString(),
                        expected.creationTime().toString(), staged.fileKey()))
                    WindowsPaths.rename(previous, backup)
                    try { WindowsPaths.rename(next, destination) }
                    catch (failure: IOException) {
                        // Never displace a third writer. A failed restore retains both evidence and journal.
                        try { WindowsPaths.rename(previous, destination); journal.finish() }
                        catch (restore: IOException) { failure.addSuppressed(restore) }
                        throw failure
                    }
                    WindowsPaths.unlink(previous, backup)
                }
            }
            journal.finish()
        }
        override fun moveExclusive(leaf: Path, target: WorkspaceAccess.Directory, targetLeaf: Path, expected: BasicFileAttributes) {
            checkName(targetLeaf.toString())
            checkedChange(leaf, expected, expected.isDirectory) { handle, _ ->
                WindowsPaths.rename(handle, target.path.resolve(targetLeaf))
            }
        }
        override val keepsSource = false
        override fun publish(leaf: Path, source: Path, sourceKey: Any, digest: String?) = withDirectory(source.parent) {
            WindowsPaths.change(source) { handle, staged ->
                staged.requireSingleFile()
                if (staged.fileKey() != sourceKey) throw WorkspaceConflict()
                confirmUpload(source, digest)
                WindowsPaths.rename(handle, target(leaf))
            }
        }
    }
}
