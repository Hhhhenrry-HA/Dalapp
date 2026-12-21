package com.henry.dalapp.integration

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.henry.dalapp.model.WorkspacePath
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.Locale

internal data class WorkspaceDiskKey(val device: Long, val inode: Long) {
    constructor(stat: StructStat) : this(stat.st_dev, stat.st_ino)
}

internal data class WorkspaceDocument(val parts: List<String>, val stat: StructStat) {
    val directory get() = OsConstants.S_ISDIR(stat.st_mode)
}

internal fun workspaceDocumentParts(relative: String): List<String>? = when {
    relative.isEmpty() -> emptyList()
    relative.length > 2048 -> null
    else -> WorkspacePath.segments(relative)?.takeIf { parts ->
        parts.size <= 24 && parts.all { part ->
            val name = part.lowercase(Locale.ROOT)
            !name.startsWith('.') && name.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() } &&
                name.substringBeforeLast('.') !in privateNames && name.substringAfterLast('.', "") !in privateExtensions
        }
    }
}

private val privateNames = setOf("credentials", "secrets", "passwords", "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519")
private val privateExtensions = setOf("pem", "key", "jks", "keystore", "p12", "pfx", "kdbx")

/** Descriptor-relative traversal: a concurrently replaced ancestor cannot redirect a subsequent lookup. */
internal class WorkspaceDisk(private val appFiles: File, private val placement: List<String>) {
    fun <T> atRoot(block: (Root) -> T): T =
        withDirectory(appFiles.canonicalPath, placement, 0) { root -> block(Root(root)) }

    class Root(private val root: ParcelFileDescriptor) {
        val key get() = WorkspaceDiskKey(Os.fstat(root.fileDescriptor))

        fun lookup(parts: List<String>): WorkspaceDocument = if (parts.isEmpty()) {
            WorkspaceDocument(parts, Os.fstat(root.fileDescriptor))
        } else withParent(parts) { parent, name ->
            val stat = Os.lstat("${fdPath(parent)}/$name")
            if (!shareable(stat)) missingDocument()
            WorkspaceDocument(parts, stat)
        }

        fun list(parts: List<String>): Pair<List<WorkspaceDocument>, Boolean> =
            inDirectory(parts) { dir ->
                Files.newDirectoryStream(File(fdPath(dir)).toPath()).use { stream ->
                    val entries = ArrayList<WorkspaceDocument>()
                    var scanned = 0
                    for (entry in stream) {
                        if (++scanned > MAX_SCAN || entries.size >= MAX_ROWS) return@use entries to true
                        val name = entry.fileName.toString()
                        val child = parts + name
                        if (workspaceDocumentParts(child.joinToString("/")) != child) continue
                        val stat = try { Os.lstat("${fdPath(dir)}/$name") }
                        catch (error: ErrnoException) {
                            if (error.errno == OsConstants.ENOENT) continue
                            throw error
                        }
                        if (shareable(stat)) entries.add(WorkspaceDocument(child, stat))
                    }
                    entries to false
                }
            }

        fun <T> withFile(parts: List<String>, block: (ParcelFileDescriptor, StructStat) -> T): T {
            if (parts.isEmpty()) missingDocument()
            return withParent(parts) { parent, name ->
                val path = "${fdPath(parent)}/$name"
                val before = Os.lstat(path)
                if (!regularUnlinked(before)) missingDocument()
                openDescriptor(path, OsConstants.O_NONBLOCK).use { fd ->
                    val stat = Os.fstat(fd.fileDescriptor)
                    if (!regularUnlinked(stat) || WorkspaceDiskKey(before) != WorkspaceDiskKey(stat)) missingDocument()
                    block(fd, stat)
                }
            }
        }

        private fun <T> withParent(parts: List<String>, block: (ParcelFileDescriptor, String) -> T): T =
            inDirectory(parts.dropLast(1)) { block(it, parts.last()) }

        private fun <T> inDirectory(parts: List<String>, block: (ParcelFileDescriptor) -> T): T =
            if (parts.isEmpty()) block(root) else withDirectory("${fdPath(root)}/${parts.first()}", parts, 1, block)
    }

    companion object {
        private const val MAX_SCAN = 4096
        private const val MAX_ROWS = 512

        private fun shareable(stat: StructStat) = OsConstants.S_ISDIR(stat.st_mode) || regularUnlinked(stat)
        private fun regularUnlinked(stat: StructStat) = OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L
        private fun fdPath(fd: ParcelFileDescriptor) = "/proc/self/fd/${fd.fd}"

        private fun openDescriptor(path: String, flags: Int): ParcelFileDescriptor {
            val fd = Os.open(path, flags or OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            return try { ParcelFileDescriptor.dup(fd) } finally { Os.close(fd) }
        }

        private fun <T> withDirectory(
            path: String, remaining: List<String>, next: Int, block: (ParcelFileDescriptor) -> T,
        ): T = openDescriptor(path, OsConstants.O_NONBLOCK).use { dir ->
            if (!OsConstants.S_ISDIR(Os.fstat(dir.fileDescriptor).st_mode)) {
                throw ErrnoException("workspace directory", OsConstants.ENOTDIR)
            }
            if (next == remaining.size) block(dir)
            else withDirectory("${fdPath(dir)}/${remaining[next]}", remaining, next + 1, block)
        }
    }
}

internal fun missingDocument(): Nothing = throw FileNotFoundException("Document unavailable")
