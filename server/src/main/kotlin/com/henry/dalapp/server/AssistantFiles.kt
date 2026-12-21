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

    private fun workspaceImportRoot(id: String) = privateDirectory(home(id)).resolve("workspace-imports")
    fun workspaceImportReceipts(id: String) = privateDirectory(workspaceImportRoot(id))
    fun workspaceMoveJournal(id: String) = WorkspaceMoveJournal(workspaceImportReceipts(id).resolve("current-move.json"))
    fun reclaimWorkspaceImportStages(id: String) {
        val path = workspaceImportRoot(id)
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) WorkspaceImportReceipts(path).clearAbandonedStages()
    }

    private val memories = java.util.concurrent.ConcurrentHashMap<String, com.henry.dalapp.env.FileSpace>()

    /** The model tools and the paired editor serialize their CAS against the same file space. */
    fun memory(id: String): Pair<Path, com.henry.dalapp.env.FileSpace> {
        val path = directory(id, "memory")
        val space = memories.computeIfAbsent(id) {
            com.henry.dalapp.env.FileSpace.markdown(path.toFile(), com.henry.dalapp.env.EnvironmentKind.SERVER_WORKSPACE) {}
        }
        return path to space
    }

    // Called only after the deletion tombstone commits. Never follow links out of a home.
    fun remove(id: String) {
        memories.remove(id)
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
