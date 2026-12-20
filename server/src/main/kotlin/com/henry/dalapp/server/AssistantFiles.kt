package com.henry.dalapp.server

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** The daemon owns this tree. Paths are selected by installation-local assistant IDs, never names. */
internal class AssistantFiles(private val root: Path) {
    private fun home(id: String): Path {
        require(validUuid(id))
        return privateDirectory(root.resolve("assistants")).resolve(id)
    }

    fun directory(id: String, scope: String): Path {
        require(scope == "workspace" || scope == "memory")
        return privateDirectory(privateDirectory(home(id)).resolve(scope))
    }

    // Called only after the deletion tombstone commits. Never follow links out of a home.
    fun remove(id: String) {
        val path = home(id)
        if (Files.notExists(path, NOFOLLOW_LINKS)) return
        Files.walk(path).use { entries -> entries.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}

internal fun privateDirectory(path: Path): Path {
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

internal fun mode(value: String) = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(value))
private fun posix(path: Path): Boolean = Files.getFileStore(path).supportsFileAttributeView("posix")
internal fun restrict(path: Path, permissions: String) {
    if (posix(path.parent)) Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
}

internal fun validUuid(value: String): Boolean = try {
    UUID.fromString(value).toString() == value
} catch (_: IllegalArgumentException) { false }
