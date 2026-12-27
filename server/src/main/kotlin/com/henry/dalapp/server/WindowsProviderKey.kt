package com.henry.dalapp.server

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.SecureRandom

/** Protect only the per-installation vault key. The SQLite ciphertext and associated data stay shared. */
internal class WindowsProviderKey(private val path: Path) : ProviderKeyFile {
    override fun createIfMissing() {
        if (!Files.notExists(path, NOFOLLOW_LINKS)) return
        val key = ByteArray(ProviderVault.KEY_BYTES).also(SecureRandom()::nextBytes)
        try {
            // Under the daemon lock. A newly published key must never replace another one.
            WindowsStorage.writeRecord(path, path.parent, WindowsUserProtection.protect(key), replace = false)
        } finally { key.fill(0) }
    }

    override fun read(): ByteArray {
        val bytes = WindowsUserProtection.unprotect(WindowsStorage.readKey(path))
        if (bytes.size == ProviderVault.KEY_BYTES) return bytes
        bytes.fill(0)
        throw ProviderStorageKeyUnavailable()
    }
}

/** DPAPI current-user scope. No machine flag, interactive prompt, or plaintext fallback. */
internal object WindowsUserProtection {
    private interface Crypt : StdCallLibrary {
        fun CryptProtectData(input: Pointer, description: Pointer?, entropy: Pointer?, reserved: Pointer?, prompt: Pointer?, flags: Int, out: Pointer): Boolean
        fun CryptUnprotectData(input: Pointer, description: Pointer?, entropy: Pointer?, reserved: Pointer?, prompt: Pointer?, flags: Int, out: Pointer): Boolean
    }
    private interface Allocator : StdCallLibrary { fun LocalFree(pointer: Pointer): Pointer? }
    private val crypt = Native.load("crypt32", Crypt::class.java)
    private val kernel = Native.load("kernel32", Allocator::class.java)
    private const val UI_FORBIDDEN = 1
    fun protect(plain: ByteArray) = transform(plain, crypt::CryptProtectData)
    fun unprotect(sealed: ByteArray) = transform(sealed, crypt::CryptUnprotectData)

    // DATA_BLOB on Win64: DWORD length, alignment padding, pointer to bytes.
    private fun transform(source: ByteArray, call: (Pointer, Pointer?, Pointer?, Pointer?, Pointer?, Int, Pointer) -> Boolean): ByteArray {
        if (source.isEmpty()) throw ProviderStorageKeyUnavailable()
        Memory(source.size.toLong()).use { data ->
            data.write(0, source, 0, source.size)
            try {
                Memory(16).use { input ->
                    input.setInt(0, source.size)
                    input.setPointer(8, data)
                    Memory(16).use { output ->
                        output.clear()
                        if (!call(input, null, null, null, null, UI_FORBIDDEN, output)) throw ProviderStorageKeyUnavailable()
                        val pointer = output.getPointer(8) ?: throw ProviderStorageKeyUnavailable()
                        val size = output.getInt(0)
                        try {
                            if (size <= 0) throw ProviderStorageKeyUnavailable()
                            return pointer.getByteArray(0, size)
                        } finally {
                            if (size > 0) pointer.clear(size.toLong())
                            kernel.LocalFree(pointer)
                        }
                    }
                }
            } finally { data.clear() }
        }
    }
}
