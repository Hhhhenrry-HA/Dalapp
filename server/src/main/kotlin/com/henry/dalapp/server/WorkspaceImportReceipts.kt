package com.henry.dalapp.server

import com.henry.dalapp.host.*
import kotlinx.serialization.Serializable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

/** Separate from assistant-visible files. Entries live for the lifetime of the owning assistant. */
internal class WorkspaceImportReceipts(private val directory: Path, private val storage: PrivateStorage = serverPlatform.storage) {
    @Serializable
    internal data class Receipt(
        val command: HostWorkspaceRequest,
        val refs: List<HostAttachmentRef>,
        val state: WorkspaceImportState = WorkspaceImportState.UNCONFIRMED,
        val path: String? = null,
    ) {
        fun reply() = HostReply(true, workspace = HostWorkspaceReply(imported = path, importState = state))
    }

    fun read(run: String): Receipt? = readRecord<Receipt>(path(run))

    /** Fsync the intent before executing. A crash after intent is never permission to import again. */
    fun record(run: String, receipt: Receipt, replace: Boolean = false) = writeRecord(path(run), receipt, replace, storage)

    fun stage(run: String): Path {
        require(validUuid(run))
        return privateDirectory(stagingDirectory(directory)).resolve("$run.part")
    }

    fun clearStage(run: String) {
        require(validUuid(run))
        val staging = stagingDirectory(directory)
        if (Files.isDirectory(staging, NOFOLLOW_LINKS)) serverPlatform.workspace.fileLinks.withDirectory(staging) {
            Files.deleteIfExists(staging.resolve("$run.part"))
        }
    }

    fun clearAbandonedStages() {
        val staging = stagingDirectory(directory)
        if (!Files.isDirectory(staging, NOFOLLOW_LINKS)) return
        serverPlatform.workspace.fileLinks.withDirectory(staging) {
            Files.newDirectoryStream(staging, "*.part").use { entries ->
                for (entry in entries) Files.deleteIfExists(entry)
            }
        }
    }

    private fun path(run: String): Path {
        require(validUuid(run))
        return directory.resolve("$run.json")
    }
}

/** Only one regular-file move per assistant can execute under its lane. */
internal class WorkspaceMoveJournal(private val path: Path) {
    @Serializable
    data class Entry(val source: String, val target: String, val key: String, val created: String,
                     val replacementKey: String? = null)

    fun read(): Entry? = readRecord<Entry>(path)
    fun start(entry: Entry) = writeRecord(path, entry, replace = false)
    fun finish() = serverPlatform.storage.deleteRecord(path)
}

private const val MAX_RECORD_BYTES = 32 * 1024
private fun stagingDirectory(directory: Path) = directory.resolve("staging")

private inline fun <reified T> readRecord(path: Path): T? {
    return try {
        val links = serverPlatform.workspace.fileLinks
        val bytes = links.withDirectory(path.parent) {
            links.withFile(path) {
                Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readNBytes(MAX_RECORD_BYTES + 1) }
            }
        }
        if (bytes.size > MAX_RECORD_BYTES) throw IOException("Invalid workspace record")
        HostWire.json.decodeFromString<T>(bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: NoSuchFileException) { null }
    catch (error: IllegalArgumentException) { throw IOException("Invalid workspace record", error) }
}

private inline fun <reified T> writeRecord(path: Path, record: T, replace: Boolean,
                                           storage: PrivateStorage = serverPlatform.storage) {
    if (!replace && !Files.notExists(path, NOFOLLOW_LINKS)) throw IOException("Workspace operation already recorded")
    val bytes = HostWire.json.encodeToString(record).encodeToByteArray()
    if (bytes.size > MAX_RECORD_BYTES) throw IOException("Workspace record too large")
    storage.writeRecord(path, stagingDirectory(path.parent), bytes, replace)
}
