package com.henry.dalapp.server

import com.henry.dalapp.env.UnsafeWorkspaceEntry
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary
import com.sun.security.auth.module.NTSystem
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Instant

/** Win32 does not expose junctions as Java symbolic links. Inspect the object itself and keep its
 * name pinned (no FILE_SHARE_DELETE) while opening the next component or using a path API. */
internal object WindowsPaths {
    private interface FilesApi : StdCallLibrary {
        fun CreateFileW(name: WString, access: Int, share: Int, security: Pointer?, disposition: Int, flags: Int, template: Pointer?): Pointer?
        fun GetFileInformationByHandle(handle: Pointer, info: Pointer): Boolean
        fun GetFinalPathNameByHandleW(handle: Pointer, name: CharArray, length: Int, flags: Int): Int
        fun SetFileInformationByHandle(handle: Pointer, type: Int, info: Pointer, size: Int): Boolean
        fun GetFileAttributesW(name: WString): Int
        fun MoveFileExW(source: WString, destination: WString, flags: Int): Boolean
        fun CloseHandle(handle: Pointer): Boolean
    }

    private val api = Native.load("kernel32", FilesApi::class.java)
    val userSid: String by lazy { checkNotNull(NTSystem().userSID).also { check(it.matches(Regex("S-1(-[0-9]+)+"))) } }
    private const val READ_ATTRIBUTES = 0x80
    private const val OPEN_EXISTING = 3
    private const val BACKUP_SEMANTICS = 0x02000000
    private const val OPEN_REPARSE_POINT = 0x00200000
    private const val DIRECTORY = 0x10
    private const val REPARSE_POINT = 0x400
    private const val WRITE_THROUGH = 8
    private const val REPLACE_EXISTING = 1
    private val device = Regex("(?i)(CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9¹²³])")

    fun literal(part: String) {
        if (part.isEmpty() || part.last() in ". " || part.any { it in ":/\\" || it.isISOControl() } ||
            device.matches(part.substringBefore('.').trimEnd())) throw IOException("Expected a literal Windows file name")
    }

    private fun native(path: Path): WString {
        if (!path.isAbsolute || path.root.toString().length != 3 || path.normalize() != path) throw IOException("Expected a local path")
        path.fileName?.let { literal(it.toString()) }
        return WString("\\\\?\\$path")
    }

    private fun failure(path: Path): IOException = when (val code = Native.getLastError()) {
        2, 3 -> NoSuchFileException(path.toString())
        80, 183 -> FileAlreadyExistsException(path.toString())
        else -> IOException("Windows file operation failed ($code)")
    }

    // BY_HANDLE_FILE_INFORMATION supplies the file ID and link count even on JDKs whose path
    // attributes leave fileKey null. Fields here are DWORDs, including the two halves of FILETIME.
    internal class Attributes(info: Pointer) : BasicFileAttributes {
        private val flags = info.getInt(0)
        val links = info.getInt(40)
        private val key = "${info.getInt(28)}:${info.getInt(44)}:${info.getInt(48)}"
        private val created = time(info.getLong(4))
        private val accessed = time(info.getLong(12))
        private val modified = time(info.getLong(20))
        private val bytes = (info.getInt(32).toLong() shl 32) or (info.getInt(36).toLong() and 0xffffffffL)
        init {
            if (flags and REPARSE_POINT != 0 || links < 1 || (info.getInt(44) == 0 && info.getInt(48) == 0))
                throw UnsafeWorkspaceEntry()
        }
        private fun time(ticks: Long) = FileTime.from(Instant.ofEpochSecond(ticks / 10_000_000 - 11_644_473_600L, ticks % 10_000_000 * 100))
        override fun creationTime() = created
        override fun lastAccessTime() = accessed
        override fun lastModifiedTime() = modified
        override fun size() = bytes
        override fun isDirectory() = flags and DIRECTORY != 0
        override fun isRegularFile() = !isDirectory
        override fun isSymbolicLink() = false
        override fun isOther() = false
        override fun fileKey() = key
        fun requireSingleFile() {
            if (!isRegularFile || links != 1) throw UnsafeWorkspaceEntry()
        }
    }

    /** The caller holds the parent. Opening with OPEN_REPARSE_POINT avoids following the leaf. */
    fun <T> pin(path: Path, access: Int = 0, allowWrite: Boolean = false, block: (Pointer, Attributes) -> T): T {
        val name = native(path)
        // Attribute-only opens do not participate in Win32 share checks. A guard must actually
        // request FILE_LIST_DIRECTORY (same bit as FILE_READ_DATA); probes coexist with writers.
        val guard = if (allowWrite) 0 else 1
        val handle = api.CreateFileW(name, READ_ATTRIBUTES or access or guard, if (allowWrite) 3 else 1, null,
            OPEN_EXISTING, BACKUP_SEMANTICS or OPEN_REPARSE_POINT, null)
        if (handle == null || Pointer.nativeValue(handle) == -1L) throw failure(path)
        try {
            val attrs = Memory(52).use { info ->
                if (!api.GetFileInformationByHandle(handle, info)) throw failure(path)
                Attributes(info)
            }
            // Also reject short-name aliases, which could name a reserved transaction path.
            val normalized = CharArray(name.length + 1)
            val length = api.GetFinalPathNameByHandleW(handle, normalized, normalized.size, 0)
            if (length != name.length || !name.toString().equals(String(normalized, 0, length), ignoreCase = true))
                throw UnsafeWorkspaceEntry()
            return block(handle, attrs)
        } finally { api.CloseHandle(handle) }
    }

    /** Hold DELETE access, but do not share it. Only this handle can remove or rename the checked
     * object until the operation is over. Parent guards are held by the caller. */
    fun <T> change(path: Path, block: (Pointer, Attributes) -> T): T =
        pin(path, access = 0x10000, block = block)

    fun rename(handle: Pointer, destination: Path) {
        // FILE_RENAME_INFO: ReplaceIfExists=FALSE, aligned null RootDirectory, byte length, UTF-16.
        val name = native(destination).toString().toByteArray(Charsets.UTF_16LE)
        Memory(24L + name.size).use { info ->
            info.clear()
            info.setInt(16, name.size)
            info.write(20, name, 0, name.size)
            if (!api.SetFileInformationByHandle(handle, 3, info, info.size().toInt())) throw failure(destination)
        }
    }

    fun unlink(handle: Pointer, path: Path) {
        Memory(4).use { info ->
            info.setInt(0, 1) // FILE_DISPOSITION_INFO.DeleteFile
            if (!api.SetFileInformationByHandle(handle, 4, info, 4)) throw failure(path)
        }
    }

    fun plainDirectory(path: Path): Boolean {
        val flags = api.GetFileAttributesW(native(path))
        if (flags == -1) throw failure(path)
        return flags and (DIRECTORY or REPARSE_POINT) == DIRECTORY
    }

    fun attributes(path: Path): Attributes = pin(path, allowWrite = true) { _, attrs -> attrs }

    fun <T> withDirectory(path: Path, block: () -> T): T = directories(path, null, block)

    fun <T> directories(path: Path, create: ((Path) -> Unit)?, block: () -> T): T {
        native(path)
        fun visit(current: Path, index: Int): T {
            if (index == path.nameCount) return block()
            val child = current.resolve(path.getName(index))
            if (create != null && java.nio.file.Files.notExists(child, java.nio.file.LinkOption.NOFOLLOW_LINKS)) create(child)
            // Renaming a child needs write sharing on its destination directory. DELETE sharing
            // remains off, so the directory itself cannot be renamed out from under us.
            return pin(child, access = 1, allowWrite = true) { _, info ->
                if (!info.isDirectory) throw IOException("Expected a directory")
                visit(child, index + 1)
            }
        }
        return visit(path.root, 0)
    }

    /** A same-volume name operation. No COPY_ALLOWED, no implicit replacement, no directory fsync
     * emulation: Windows commits the move with MOVEFILE_WRITE_THROUGH before returning success. */
    fun move(source: Path, target: Path, replace: Boolean = false) {
        if (!api.MoveFileExW(native(source), native(target), WRITE_THROUGH or if (replace) REPLACE_EXISTING else 0))
            throw failure(target)
    }
}
