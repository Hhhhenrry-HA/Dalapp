package com.henry.dalapp.server

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/** Preserve the existing owner-only raw key on Linux; never replace the published file. */
internal class LinuxProviderKey(private val path: Path) : ProviderKeyFile {
    private val root = path.parent
    private val ownerOnly = PosixFilePermissions.fromString("rw-------")

    init {
        if (!posix(root)) throw ProviderStorageKeyUnavailable()
    }

    override fun createIfMissing() {
        // The daemon holds the process lock. Only an unpublished staging file may be discarded.
        val stage = root.resolve(".provider-key.pending")
        if (!Files.notExists(stage, NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(stage, NOFOLLOW_LINKS)) throw ProviderStorageKeyUnavailable()
            Files.delete(stage)
        }
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            Files.createFile(stage, mode("rw-------"))
            val bytes = ByteArray(ProviderVault.KEY_BYTES).also(SecureRandom()::nextBytes)
            try {
                FileChannel.open(stage, WRITE, NOFOLLOW_LINKS).use { channel ->
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                }
                // A hard-link publishes the complete key atomically and fails if the target exists.
                Files.createLink(path, stage)
            } finally {
                bytes.fill(0)
                Files.deleteIfExists(stage)
            }
        }
        FileChannel.open(root, READ).use { it.force(true) }
    }

    override fun read(): ByteArray {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.getPosixFilePermissions(path, NOFOLLOW_LINKS) != ownerOnly) {
            throw ProviderStorageKeyUnavailable()
        }
        return FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            if (channel.size() != ProviderVault.KEY_BYTES.toLong()) throw ProviderStorageKeyUnavailable()
            ByteArray(ProviderVault.KEY_BYTES).also { bytes ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw ProviderStorageKeyUnavailable()
            }
        }
    }
}
