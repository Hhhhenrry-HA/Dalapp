package com.henry.dalapp.server

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions

internal fun mode(value: String) = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(value))

internal fun posix(path: Path): Boolean = Files.getFileStore(path).supportsFileAttributeView("posix")

internal fun restrict(path: Path, permissions: String) {
    if (posix(path.parent)) Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
}

internal object LinuxStorage : PrivateStorage {
    override fun directory(path: Path): Path {
        path.parent?.let { Files.createDirectories(it) }
        if (!Files.exists(path, NOFOLLOW_LINKS)) {
            try {
                if (posix(path.parent)) Files.createDirectory(path, mode("rwx------")) else Files.createDirectory(path)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // A concurrent creator must pass the same no-links check below.
            }
        }
        check(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Invalid private directory" }
        restrict(path, "rwx------")
        return path
    }

    override fun removeTree(path: Path) {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return
        Files.walk(path).use { entries -> entries.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

    override fun restrictFile(path: Path) = restrict(path, "rw-------")

    override fun openPartial(path: Path): FileChannel = FileChannel.open(path, WRITE, NOFOLLOW_LINKS)

    override fun finishUpload(partial: Path, complete: Path, expected: String): Boolean {
        if (Files.newInputStream(partial, READ, NOFOLLOW_LINKS).use(::uploadDigest) != expected) {
            Files.deleteIfExists(partial)
            return false
        }
        Files.move(partial, complete, ATOMIC_MOVE)
        return true
    }

    override fun writeRecord(path: Path, staging: Path, bytes: ByteArray, replace: Boolean) {
        val tmp = Files.createTempFile(directory(staging), ".receipt-", ".part", mode("rw-------"))
        try {
            FileChannel.open(tmp, WRITE, NOFOLLOW_LINKS).use { channel ->
                val data = ByteBuffer.wrap(bytes)
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
            }
            if (replace) Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING)
            else Files.createLink(path, tmp)
            sync(path.parent)
            // It may be the first record in this assistant's operation directory.
            sync(path.parent.parent)
        } finally { Files.deleteIfExists(tmp) }
    }

    override fun deleteRecord(path: Path) {
        Files.delete(path)
        sync(path.parent)
    }

    private fun sync(path: Path) = FileChannel.open(path, READ).use { it.force(true) }
}
