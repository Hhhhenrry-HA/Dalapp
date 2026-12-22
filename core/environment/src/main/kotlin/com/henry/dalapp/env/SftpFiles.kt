package com.henry.dalapp.env

import com.henry.dalapp.model.WorkspacePath
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException

internal interface SftpConnection {
    suspend fun <T> withChannel(block: (ChannelSftp) -> T): T
}

internal class SftpRenameUnconfirmed(cause: Exception) : IOException("SFTP rename outcome is unknown", cause)

internal class SftpFiles(
    private val connection: SftpConnection,
    private val configuredRoot: (ChannelSftp) -> String,
) : FileBackend {
    // Accessed under the connection's SFTP lock. An explicitly configured alias can resolve
    // once, but a later change cannot redirect this workspace to a different tree.
    private var pinnedRoot: String? = null

    private data class Target(val absolute: String, val attrs: SftpATTRS?)

    private fun root(channel: ChannelSftp): Target {
        val root = requireUtf8FilePath(configuredRoot(channel))
        val canonical = requireUtf8FilePath(channel.realpath(root))
        check(canonical.startsWith('/'))
        val resolved = canonical.trimEnd('/').ifEmpty { "/" }
        check('\u0000' !in resolved &&
            (resolved == "/" || resolved.substring(1).split('/').all { it.isNotEmpty() && it != "." && it != ".." }))
        if (pinnedRoot != null && pinnedRoot != resolved) throw SecurityException("SSH workspace root changed")
        val attrs = channel.lstat(literal(resolved))
        if (!attrs.isDir) throw NotDirectoryException(".")
        pinnedRoot = resolved
        return Target(resolved, attrs)
    }

    private suspend fun <T> withPaths(path: String, second: String? = null, block: (ChannelSftp) -> T): T {
        requireUtf8FilePath(path)
        second?.let(::requireUtf8FilePath)
        return connection.withChannel(block)
    }

    /** These primitives also receive private transaction paths, which the public path parser rejects. */
    private fun resolve(channel: ChannelSftp, path: String, allowRoot: Boolean = false): Target? {
        val components = if (path.isEmpty() && allowRoot) emptyList() else path.split('/')
        if (components.any { it.isBlank() || it == "." || it == ".." || '\\' in it || '\u0000' in it } ||
            WorkspacePath.hasDrivePrefix(path)) {
            throw SecurityException("Expected a relative path: $path")
        }
        val root = root(channel)
        var absolute = root.absolute
        if (components.isEmpty()) return root
        for ((index, component) in components.withIndex()) {
            absolute = if (absolute == "/") "/$component" else "$absolute/$component"
            val attrs = try {
                channel.lstat(literal(absolute))
            } catch (error: SftpException) {
                if (error.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw error
            }
            if (attrs != null && !attrs.isDir && !attrs.isReg) throw SecurityException("Unsupported file: $path")
            if (index == components.lastIndex) return Target(absolute, attrs)
            if (attrs == null) return null
            if (!attrs.isDir) throw NotDirectoryException(components.take(index + 1).joinToString("/"))
        }
        error("Unreachable path resolution")
    }

    private fun existing(channel: ChannelSftp, path: String, allowRoot: Boolean = false): Target =
        resolve(channel, path, allowRoot)?.takeIf { it.attrs != null } ?: throw NoSuchFileException(path)

    /** Agent commands and file tools share the pinned root, including across reconnects. */
    suspend fun commandDirectory(relative: String): String = withPaths(relative) { channel ->
        val directory = existing(channel, relative, allowRoot = true)
        if (directory.attrs?.isDir != true) throw NotDirectoryException(relative)
        directory.absolute
    }

    private fun vacant(channel: ChannelSftp, path: String): String {
        val target = resolve(channel, path) ?: throw NoSuchFileException(path.substringBeforeLast('/'))
        if (target.attrs != null) throw FileAlreadyExistsException(path)
        return target.absolute
    }

    private fun entry(path: String, attrs: SftpATTRS, blocked: Boolean = false) =
        FileEntry(path, attrs.isDir, attrs.size, "${attrs.mTime}:${attrs.permissions}", blocked,
            "${attrs.getUId()}:${attrs.getGId()}:${attrs.permissions}")

    override suspend fun stat(path: String): FileEntry? = withPaths(path) { channel ->
        resolve(channel, path, allowRoot = true)?.attrs?.let { entry(path, it) }
    }

    override suspend fun list(path: String): List<FileEntry> = withPaths(path) { channel ->
        val target = existing(channel, path, allowRoot = true)
        if (target.attrs?.isDir != true) throw NotDirectoryException(path)
        // '/.' makes JSch open the checked directory, not list a single file by basename.
        channel.ls(literal(target.absolute.trimEnd('/') + "/.")).filter { it.filename != "." && it.filename != ".." }.map { child ->
            val name = child.filename
            check('/' !in name && '\u0000' !in name && name.isNotEmpty())
            val childPath = if (path.isEmpty()) name else "$path/$name"
            val blocked = !child.attrs.isDir && !child.attrs.isReg || name.isBlank() || '\\' in name ||
                (path.isEmpty() && WorkspacePath.hasDrivePrefix(name))
            entry(childPath, child.attrs, blocked)
        }
    }

    override suspend fun read(path: String, expectedSize: Long?): ByteArray = withPaths(path) { channel ->
        val target = existing(channel, path)
        val attrs = checkNotNull(target.attrs)
        require(attrs.isReg) { "Not a regular file: $path" }
        checkReadSnapshot(attrs.size, expectedSize)
        channel.get(literal(target.absolute)).use { it.readFileBytes(expectedSize) }
    }

    override suspend fun digest(path: String): String = withPaths(path) { channel ->
        val target = existing(channel, path)
        require(target.attrs?.isReg == true) { "Not a regular file: $path" }
        channel.get(literal(target.absolute)).use { it.fingerprint() }
    }

    override suspend fun mkdir(path: String): Unit = withPaths(path) { channel ->
        val target = vacant(channel, path)
        // mkdir is raw, unlike JSch's glob-aware file operations.
        channel.mkdir(target)
        if ('/' !in path && path.startsWith(TXN_PREFIX)) {
            try {
                channel.chmod(ownerOnly, literal(target))
            } catch (error: Exception) {
                try {
                    channel.rmdir(literal(target))
                } catch (cleanup: Exception) {
                    error.addSuppressed(cleanup)
                }
                throw error
            }
        }
    }

    override suspend fun put(path: String, bytes: ByteArray) = withPaths(path) { channel ->
        // JSch lacks SSH_FXF_EXCL; uploads are restricted to direct children of staging.
        require('/' !in path.substringAfter('/'))
        requirePrivateStage(channel, path)
        val target = vacant(channel, path)
        bytes.inputStream().use { channel.put(it, literal(target), ChannelSftp.OVERWRITE) }
    }

    private fun requirePrivateStage(channel: ChannelSftp, path: String) {
        val directory = path.substringBefore('/')
        require('/' in path && directory.startsWith(TXN_PREFIX)) { "SFTP operation requires a transaction directory" }
        val attrs = existing(channel, directory).attrs
        check(attrs?.let { it.isDir && (it.permissions and rwxMask) == ownerOnly } == true)
    }

    suspend fun usesPosixRename(): Boolean = connection.withChannel { it.usesPosixRename() }

    override suspend fun rename(from: String, to: String) {
        changeName(from, to) { channel ->
            val source = existing(channel, from)
            if (source.attrs?.isReg == true && channel.usesPosixRename()) {
                // A POSIX rename can overwrite a late arrival, so only use it to
                // withdraw a file into our private transaction, never to publish it.
                requirePrivateStage(channel, to)
                channel.requireHardlink() // Withdrawal must remain reversible.
            }
            val destination = vacant(channel, to)
            return@changeName { channel.rename(literal(source.absolute), literal(destination)) }
        }
    }

    /** Publish exclusively and keep the private link for transaction cleanup, not a second public mutation. */
    suspend fun tryPublish(from: String, to: String): Boolean = changeName(from, to) { channel ->
        if (!channel.usesPosixRename()) return@changeName null
        val source = existing(channel, from)
        if (source.attrs?.isReg != true) return@changeName null
        requirePrivateStage(channel, from)
        channel.requireHardlink()
        val destination = vacant(channel, to)
        return@changeName { channel.hardlink(literal(source.absolute), literal(destination)) }
    }

    private suspend fun changeName(from: String, to: String, prepare: (ChannelSftp) -> (() -> Unit)?): Boolean {
        var requested = false
        try {
            return withPaths(from, to) { channel ->
                val request = prepare(channel) ?: return@withPaths false
                requested = true
                request()
                true
            }
        } catch (error: Exception) {
            if (!requested || error is FileAlreadyExistsException || error is SftpException && error.isRejection()) {
                throw error
            }
            throw SftpRenameUnconfirmed(error)
        }
    }

    private fun SftpException.isRejection(): Boolean = cause == null && when (id) {
        ChannelSftp.SSH_FX_PERMISSION_DENIED, ChannelSftp.SSH_FX_NO_SUCH_FILE, ChannelSftp.SSH_FX_OP_UNSUPPORTED -> true
        // OpenSSH reports EEXIST and some other rejections as SSH_FX_FAILURE.
        // JSch also uses this code for a non-STATUS reply (no cause and an empty message).
        ChannelSftp.SSH_FX_FAILURE -> !message.isNullOrEmpty()
        else -> false
    }

    private fun ChannelSftp.usesPosixRename(): Boolean = getExtension("posix-rename@openssh.com") == "1"

    private fun ChannelSftp.requireHardlink() {
        check(getExtension("hardlink@openssh.com") == "1") { "Safe file publication requires SFTP hardlink support" }
    }

    override suspend fun remove(path: String, directory: Boolean) = withPaths(path) { channel ->
        val target = existing(channel, path)
        check(target.attrs?.isDir == directory) { "File type changed: $path" }
        if (directory) channel.rmdir(literal(target.absolute)) else channel.rm(literal(target.absolute))
    }

    override suspend fun copyMode(from: String, to: String) = withPaths(from, to) { channel ->
        val source = existing(channel, from)
        val target = existing(channel, to)
        val attrs = requireNotNull(source.attrs)
        require(attrs.isReg && target.attrs?.isReg == true) { "Mode copy requires regular files" }
        channel.chmod(attrs.permissions and rwxMask, literal(target.absolute))
    }

    private companion object {
        fun requireUtf8FilePath(path: String): String {
            if (!WorkspacePath.isUtf8(path)) throw SecurityException("Path is not valid UTF-8")
            return path
        }

        const val rwxMask = 0x1FF // 0777
        const val ownerOnly = 0x1C0 // 0700

        fun literal(absolute: String): String = buildString {
            for (char in absolute) {
                if (char == '*' || char == '?' || char == '\\') append('\\')
                append(char)
            }
        }
    }
}
