package com.henry.dalapp.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.util.logging.Logger

/** Local-only work left by a committed private-history clear. Never part of a portable backup. */
@Entity(tableName = "pending_attachment_deletes")
internal data class PendingAttachmentDelete(@PrimaryKey val fileName: String)

@Dao
internal interface AttachmentCleanupDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueue(rows: List<PendingAttachmentDelete>)

    @Query("SELECT fileName FROM pending_attachment_deletes")
    suspend fun pending(): List<String>

    @Query("DELETE FROM pending_attachment_deletes WHERE fileName = :name")
    suspend fun forget(name: String)
}

/** Only visit transaction-recorded candidates. The caller holds the storage write lock throughout. */
internal class AttachmentCleanup(private val store: AttachmentStore, private val dao: AttachmentCleanupDao) {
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

    suspend fun drain(stillReferenced: suspend (String) -> Boolean) {
        for (name in dao.pending()) {
            if (!name.isSafeAttachmentLeaf() || stillReferenced(name) || removeFile(name)) dao.forget(name)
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
