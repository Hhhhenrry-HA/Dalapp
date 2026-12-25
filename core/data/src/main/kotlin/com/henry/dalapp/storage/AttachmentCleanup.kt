package com.henry.dalapp.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import com.henry.dalapp.agent.AgentJson
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.util.logging.Logger

/** Unreferenced files released by a committed edit. Never part of a portable backup. */
@Entity(tableName = "pending_attachment_deletes")
internal data class PendingAttachmentDelete(@PrimaryKey val fileName: String)

// All private, group and task journals use messages. Versions, drafts and delegation
// cards own independent references. Keep single-file deletion and cold recovery in sync.
private const val FILE_REFERENCES = """
    SELECT attachmentsJson AS refs FROM messages WHERE attachmentsJson <> '[]'
    UNION ALL SELECT payload FROM reply_version_messages
    UNION ALL SELECT files FROM chat_drafts
    UNION ALL SELECT imagesJson FROM delegations
"""

// This namespace belongs exclusively to WorkspaceImageSnapshot, including partial writes.
private const val GENERATED_MEDIA_PREFIX = "media-"
private const val MEDIA_SUFFIX = "[a-zA-Z0-9]{1,12}"
private val generatedName = Regex("$GENERATED_MEDIA_PREFIX-?[0-9]+\\.$MEDIA_SUFFIX")
private val mediaSuffix = Regex(MEDIA_SUFFIX)

internal fun isGeneratedMediaPath(path: String): Boolean = generatedName.matches(File(path).name)

internal fun AttachmentStore.createGeneratedMedia(extension: String): File {
    val suffix = extension.takeIf(mediaSuffix::matches) ?: "bin"
    return File.createTempFile(GENERATED_MEDIA_PREFIX, ".$suffix", root)
}

@Dao
internal interface AttachmentCleanupDao {
    @Query("SELECT EXISTS(SELECT 1 FROM (" + FILE_REFERENCES + ") WHERE instr(refs, :encodedName) > 0)")
    suspend fun referenced(encodedName: String): Boolean

    @Query("SELECT refs FROM (" + FILE_REFERENCES + ") WHERE instr(refs, :prefix) > 0")
    fun referencesContaining(prefix: String): android.database.Cursor

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueue(rows: List<PendingAttachmentDelete>)

    @Query("SELECT fileName FROM pending_attachment_deletes")
    suspend fun pending(): List<String>

    @Query("DELETE FROM pending_attachment_deletes WHERE fileName = :name")
    suspend fun forget(name: String)
}

/** The caller holds the storage write lock throughout. */
internal class AttachmentCleanup(private val store: AttachmentStore, private val dao: AttachmentCleanupDao) {
    suspend fun referenced(fileName: String): Boolean = dao.referenced(
        AgentJson.encodeToString(fileName).removeSurrounding("\""),
    )

    /** Before any producer starts. A crash between writing media and committing its receipt
     * cannot enqueue a delete. Only generated basenames are ASCII and safe to match in raw JSON. */
    fun discardUnclaimedMedia() {
        val names = store.root.list() ?: return LOG.warning("Cannot list generated attachments")
        val candidates = names.filterTo(hashSetOf(), generatedName::matches)
        if (candidates.isEmpty()) return
        try {
            dao.referencesContaining(GENERATED_MEDIA_PREFIX).use { cursor ->
                while (candidates.isNotEmpty() && cursor.moveToNext()) {
                    for (match in generatedName.findAll(cursor.getString(0))) candidates.remove(match.value)
                }
            }
        } catch (failure: android.database.sqlite.SQLiteException) {
            LOG.warning("Cannot check generated attachment references (${failure.javaClass.simpleName}); keeping files")
            return
        }
        for (name in candidates) removeFile(name)
    }

    suspend fun enqueue(paths: List<String>) {
        val root = store.root.canonicalFile
        val candidates = paths.mapNotNull { path ->
            val file = File(path)
            // Resolve the directory but not the leaf: following a symlink here could enqueue another file.
            file.name.takeIf {
                it.isSafeAttachmentLeaf() && file.isAbsolute && file.parentFile?.canonicalFile == root
            }
        }.distinct().map(::PendingAttachmentDelete)
        if (candidates.isNotEmpty()) dao.enqueue(candidates)
    }

    /** A committed draft, send or restore must not be reported as failed if only cleanup failed.
     * Leave the durable queue intact for the next drain; startup still checks it strictly. */
    suspend fun drainAfterCommit() {
        try { drain() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            LOG.warning("Could not drain committed attachment cleanup (${e.javaClass.simpleName}); will retry")
        }
    }

    suspend fun drain() {
        for (name in dao.pending()) {
            if (!name.isSafeAttachmentLeaf() || referenced(name) || removeFile(name)) dao.forget(name)
        }
    }

    /** Missing is success (a previous attempt may have removed it); I/O failure leaves the row intact. */
    private fun removeFile(name: String): Boolean = try {
        val path = store.root.canonicalFile.toPath().resolve(name)
        if (!Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) {
            LOG.warning("Skipped an unexpected entry in the attachment directory")
            false
        } else {
            Files.deleteIfExists(path)
            true
        }
    } catch (_: NoSuchFileException) {
        true
    } catch (_: IOException) {
        LOG.warning("Could not finish removing a cleared attachment; will retry")
        false
    }

    private fun String.isSafeAttachmentLeaf() = isNotEmpty() && this != "." && this != ".." &&
        none { it == '/' || it == '\\' || it == '\u0000' }

    private companion object {
        val LOG: Logger = Logger.getLogger(AttachmentCleanup::class.java.name)
    }
}
