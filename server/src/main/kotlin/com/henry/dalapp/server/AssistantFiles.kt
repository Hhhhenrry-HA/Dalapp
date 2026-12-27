package com.henry.dalapp.server

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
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
            com.henry.dalapp.env.FileSpace.markdown(path.toFile(), com.henry.dalapp.env.EnvironmentKind.SERVER_WORKSPACE,
                serverPlatform.workspace.fileLinks) {}
        }
        return path to space
    }

    // Called only after the deletion tombstone commits. Never follow links out of a home.
    fun remove(id: String) {
        memories.remove(id)
        serverPlatform.storage.removeTree(home(id))
    }
}

internal fun validUuid(value: String): Boolean = try {
    UUID.fromString(value).toString() == value
} catch (_: IllegalArgumentException) { false }
