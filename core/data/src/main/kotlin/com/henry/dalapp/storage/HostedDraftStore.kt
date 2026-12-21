package com.henry.dalapp.storage

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.media.AttachmentImporter
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Device-local outbox only. No credentials, remote history or temporary URI permissions. */
@Serializable
data class HostedDraft(
    val text: String = "",
    val files: List<MessageAttachment> = emptyList(),
    val sending: String? = null,
    val completedShares: Set<String> = emptySet(),
) {
    fun appendShare(id: String, incomingText: String, copied: List<MessageAttachment>): HostedDraft =
        if (id in completedShares) this else copy(
            text = listOf(text, incomingText).filter(String::isNotBlank).joinToString("\n"),
            files = files + copied,
            // Only the bounded in-process hand-off FIFO can replay a recent completion.
            completedShares = (completedShares.toList() + id).takeLast(MAX_SHARE_RECEIPTS).toSet(),
        )

    fun clearContent() = HostedDraft(completedShares = completedShares)
}

/** Only the immutable address needed to look up a clear receipt after process death. */
@Serializable
data class HostedClearReceipt(val operation: String, val epoch: String, val tail: String)

private const val MAX_SHARE_RECEIPTS = 16

class HostedShareCapacityException : IOException()

class HostedDraftStore(context: Context, owner: HostedId) {
    private val dir = context.noBackupFilesDir.resolve("hosted-drafts/${owner.server}/${owner.assistant}")
    private val root = dir.resolve("files")
    private val state = AtomicFile(dir.resolve("draft.json"))
    private val clear = AtomicFile(dir.resolve("pending-clear.json"))
    private val lock = Mutex()
    private val resolver = context.applicationContext.contentResolver
    val importer by lazy { AttachmentImporter(resolver, AttachmentStore(root)) }

    suspend fun load(): HostedDraft = withContext(Dispatchers.IO) {
        lock.withLock {
            val draft = readDraft()
            check(draft.files.all { File(it.localPath).canonicalFile.parentFile == root.canonicalFile })
            val keep = draft.files.mapTo(hashSetOf()) { it.localPath }
            root.listFiles()?.filter { it.isFile && it.absolutePath !in keep }?.forEach { it.delete() }
            dir.listFiles()?.filter { it.name.startsWith(SHARE_STAGE_PREFIX) }?.forEach(File::deleteRecursively)
            draft
        }
    }

    private fun readDraft(): HostedDraft = try { Json.decodeFromString<HostedDraft>(state.readFully().decodeToString()) }
    catch (e: java.io.FileNotFoundException) { if (state.baseFile.exists()) throw e else HostedDraft() }

    suspend fun committedShare(id: String): HostedDraft? = withContext(Dispatchers.IO) {
        lock.withLock { readDraft().takeIf { id in it.completedShares } }
    }

    /** Each attempt owns a private directory, including copies whose result cancellation discards. */
    suspend fun <T> withShareFiles(uris: List<Uri>, block: suspend (List<MessageAttachment>) -> T): T {
        if (uris.isEmpty()) return block(emptyList())
        var staging: File? = null
        try {
            val area = withContext(Dispatchers.IO) {
                check(dir.isDirectory || dir.mkdirs())
                Files.createTempDirectory(dir.toPath(), SHARE_STAGE_PREFIX).toFile().also { staging = it }
            }
            val copy = AttachmentImporter(resolver, AttachmentStore(area))
            var size = 0L
            val copies = uris.map { uri ->
                val file = copy.import(uri)
                size += file.sizeBytes
                if (file.sizeBytes <= 0 || size > HostUpload.MAX_BATCH_BYTES) throw HostedShareCapacityException()
                file
            }
            return block(copies)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { staging?.deleteRecursively() }
        }
    }

    /** The controller calls this in a non-cancellable commit section after all copies succeed. */
    suspend fun commitShare(draft: HostedDraft, id: String, text: String, staged: List<MessageAttachment>): HostedDraft =
        withContext(Dispatchers.IO) {
            lock.withLock {
                readDraft().takeIf { id in it.completedShares }?.let { return@withLock it }
                val promoted = mutableListOf<MessageAttachment>()
                try {
                    check(root.isDirectory || root.mkdirs())
                    for (copy in staged) {
                        val old = File(copy.localPath).canonicalFile
                        require(old.parentFile?.let { it.parentFile == dir.canonicalFile && it.name.startsWith(SHARE_STAGE_PREFIX) } == true)
                        val target = root.resolve(old.name)
                        Files.move(old.toPath(), target.toPath())
                        promoted += copy.copy(localPath = target.absolutePath)
                    }
                    draft.appendShare(id, text, promoted).also(::write)
                } catch (e: Throwable) {
                    // If readback itself failed after rename, leave the copies for load() to reconcile.
                    if (e !is CommitUnverified) promoted.forEach { File(it.localPath).delete() }
                    throw e
                }
            }
        }

    suspend fun save(draft: HostedDraft) = withContext(Dispatchers.IO) { lock.withLock { write(draft) } }

    suspend fun pendingClear(): HostedClearReceipt? = withContext(Dispatchers.IO) {
        lock.withLock { readClear() }
    }

    suspend fun markClear(receipt: HostedClearReceipt) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(readClear() == null && readDraft().sending == null)
            write(clear, Json.encodeToString<HostedClearReceipt?>(receipt).encodeToByteArray())
        }
    }

    suspend fun resolveClear(operation: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val receipt = readClear() ?: return@withLock
            check(receipt.operation == operation)
            // Write a null marker atomically; AtomicFile.delete() does not report partial failure.
            write(clear, Json.encodeToString<HostedClearReceipt?>(null).encodeToByteArray())
        }
    }

    private fun readClear(): HostedClearReceipt? = try { Json.decodeFromString<HostedClearReceipt?>(clear.readFully().decodeToString()) }
    catch (e: java.io.FileNotFoundException) { if (clear.baseFile.exists()) throw e else null }

    private fun write(draft: HostedDraft) = write(state, Json.encodeToString<HostedDraft>(draft).encodeToByteArray())

    private fun write(file: AtomicFile, data: ByteArray) {
        check(dir.isDirectory || dir.mkdirs())
        val out = file.startWrite()
        try {
            out.write(data)
            out.fd.sync()
            file.finishWrite(out)
        } catch (e: Throwable) { file.failWrite(out); throw e }
        val saved = try { file.readFully() } catch (e: IOException) { throw CommitUnverified(e) }
        if (!saved.contentEquals(data)) throw IOException("Cannot commit hosted outbox")
    }

    private class CommitUnverified(cause: IOException) : IOException("Cannot verify hosted draft", cause)

    private companion object { const val SHARE_STAGE_PREFIX = "share-stage-" }
}
