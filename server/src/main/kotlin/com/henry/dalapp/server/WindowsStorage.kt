package com.henry.dalapp.server

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*

/** A protected inheritable DACL also covers SQLite sidecars and files created by third-party libraries.
 * Never change access on an object owned by a different account or aliased elsewhere. */
internal object WindowsStorage : PrivateStorage {
    private interface AccessApi : StdCallLibrary {
        fun ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl: WString, revision: Int, descriptor: PointerByReference, size: Pointer?): Boolean
        fun SetKernelObjectSecurity(handle: Pointer, information: Int, descriptor: Pointer): Boolean
        fun GetSecurityInfo(handle: Pointer, type: Int, information: Int, owner: PointerByReference, group: Pointer?,
                            dacl: PointerByReference, sacl: Pointer?, descriptor: PointerByReference): Int
        fun ConvertSidToStringSidW(sid: Pointer, text: PointerByReference): Boolean
        fun EqualSid(first: Pointer, second: Pointer): Boolean
        fun GetAce(acl: Pointer, index: Int, result: PointerByReference): Boolean
    }
    private interface KernelApi : StdCallLibrary {
        fun CreateDirectoryW(path: WString, security: Pointer): Boolean
        fun LocalFree(pointer: Pointer): Pointer?
    }
    private val security = Native.load("advapi32", AccessApi::class.java)
    private val kernel = Native.load("kernel32", KernelApi::class.java)
    private const val READ_CONTROL = 0x20000
    private const val WRITE_DAC = 0x40000
    private const val PROTECTED_DACL = Int.MIN_VALUE or 4
    private const val FULL_ACCESS = 0x1f01ff

    private fun <T> descriptor(directory: Boolean, block: (Pointer) -> T): T {
        val sid = WindowsPaths.userSid
        val inheritance = if (directory) "OICI" else ""
        val sddl = WString("O:${sid}D:P(A;$inheritance;FA;;;$sid)")
        val out = PointerByReference()
        if (!security.ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl, 1, out, null)) throw IOException("Invalid private ACL")
        return try { block(out.value) } finally { kernel.LocalFree(out.value) }
    }

    private fun createDirectory(path: Path) = descriptor(true) { sd ->
        Memory(24).use { attributes ->
            attributes.clear()
            attributes.setInt(0, 24)
            attributes.setPointer(8, sd)
            if (!kernel.CreateDirectoryW(WString("\\\\?\\$path"), attributes) && Native.getLastError() != 183)
                throw IOException("Cannot create private directory (${Native.getLastError()})")
        }
    }

    fun requirePrivatePipe(handle: Pointer) {
        if (!privateAccess(handle, directory = false, objectType = 6)) throw IOException("Unexpected Dalapp pipe permissions")
    }

    /** Inspect the opened object, not a fresh lookup of its name. Accept only one full-control ACE. */
    private fun privateAccess(handle: Pointer, directory: Boolean, objectType: Int = 1): Boolean {
        val owner = PointerByReference()
        val acl = PointerByReference()
        val sd = PointerByReference()
        val result = security.GetSecurityInfo(handle, objectType, 1 or 4, owner, null, acl, null, sd)
        if (result != 0) throw IOException("Cannot inspect private ACL ($result)")
        try {
            val name = PointerByReference()
            if (!security.ConvertSidToStringSidW(owner.value, name)) throw IOException("Cannot identify owner")
            try {
                if (name.value.getWideString(0) != WindowsPaths.userSid) throw IOException("Unexpected private storage owner")
            } finally { kernel.LocalFree(name.value) }
            val dacl = acl.value ?: return false
            if (dacl.getShort(4).toInt() != 1) return false
            val first = PointerByReference()
            if (!security.GetAce(dacl, 0, first)) throw IOException("Cannot inspect private grant")
            val ace = first.value
            val flags = ace.getByte(1).toInt()
            return ace.getByte(0).toInt() == 0 && flags and 8 == 0 && (!directory || flags and 7 == 3) &&
                ace.getInt(4) == FULL_ACCESS && security.EqualSid(owner.value, ace.share(8))
        } finally { kernel.LocalFree(sd.value) }
    }

    private fun restrict(path: Path, directory: Boolean) {
        WindowsPaths.pin(path, READ_CONTROL or WRITE_DAC, allowWrite = true) { handle, info ->
            if (directory != info.isDirectory) throw IOException("Unexpected storage object")
            if (!directory) info.requireSingleFile()
            if (!privateAccess(handle, directory)) descriptor(directory) { sd ->
                if (!security.SetKernelObjectSecurity(handle, PROTECTED_DACL, sd) || !privateAccess(handle, directory))
                    throw IOException("Cannot restrict private storage")
            }
        }
    }

    override fun directory(path: Path): Path {
        val absolute = path.toAbsolutePath()
        WindowsPaths.directories(absolute, ::createDirectory) { restrict(absolute, true) }
        return path
    }

    override fun restrictFile(path: Path) = WindowsPaths.withDirectory(path.parent) { restrict(path, false) }

    override fun checkDatabaseFile(path: Path) = restrictFile(path)

    override fun removeTree(path: Path) {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return
        WindowsPaths.withDirectory(path.parent) { removeEntry(path) }
    }

    private fun removeEntry(path: Path) {
        // Do not let a directory junction turn assistant retirement into a recursive deletion outside the home.
        if (WindowsPaths.plainDirectory(path)) WindowsPaths.pin(path) { _, info ->
            if (!info.isDirectory) throw IOException("Directory changed while cleaning up")
            Files.newDirectoryStream(path).use { entries -> entries.forEach(::removeEntry) }
        }
        Files.delete(path)
    }

    fun readKey(path: Path): ByteArray = WindowsPaths.withDirectory(path.parent) {
        WindowsPaths.pin(path, READ_CONTROL) { handle, info ->
            info.requireSingleFile()
            if (info.size() !in 1..MAX_KEY_SIZE.toLong() || !privateAccess(handle, false)) throw ProviderStorageKeyUnavailable()
            Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readNBytes(MAX_KEY_SIZE + 1) }
        }
    }
    private const val MAX_KEY_SIZE = 16 * 1024

    override fun openPartial(path: Path): FileChannel {
        val channel = FileChannel.open(path, WRITE, NOFOLLOW_LINKS, com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE,
            com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)
        try {
            // No truncate or write before verifying the object held by the exclusive writer.
            WindowsPaths.attributes(path).requireSingleFile()
            return channel
        } catch (failure: Throwable) {
            channel.close()
            throw failure
        }
    }

    override fun finishUpload(partial: Path, complete: Path, expected: String): Boolean =
        WindowsPaths.change(partial) { handle, info ->
            info.requireSingleFile()
            val valid = Files.newInputStream(partial, READ, NOFOLLOW_LINKS).use(::uploadDigest) == expected
            if (valid) WindowsPaths.rename(handle, complete) else WindowsPaths.unlink(handle, partial)
            valid
        }

    override fun writeRecord(path: Path, staging: Path, bytes: ByteArray, replace: Boolean) {
        directory(staging)
        WindowsPaths.withDirectory(path.parent) {
            WindowsPaths.withDirectory(staging) {
                val temp = Files.createTempFile(staging, ".receipt-", ".part")
                try {
                    FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { file ->
                        val buffer = ByteBuffer.wrap(bytes)
                        while (buffer.hasRemaining()) file.write(buffer)
                        file.force(true)
                    }
                    WindowsPaths.move(temp, path, replace)
                } finally { Files.deleteIfExists(temp) }
            }
        }
    }

    override fun deleteRecord(path: Path) = WindowsPaths.withDirectory(path.parent) {
        WindowsPaths.attributes(path).requireSingleFile()
        Files.delete(path)
    }
}
