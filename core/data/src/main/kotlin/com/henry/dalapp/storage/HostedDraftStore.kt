package com.henry.dalapp.storage

import android.content.Context
import android.util.AtomicFile
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.media.AttachmentImporter
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Device-local outbox only. No credentials, remote history or temporary URI permissions. */
@Serializable
data class HostedDraft(val text: String = "", val files: List<MessageAttachment> = emptyList(), val sending: String? = null)

class HostedDraftStore(context: Context, owner: HostedId) {
    private val dir = context.noBackupFilesDir.resolve("hosted-drafts/${owner.server}/${owner.assistant}")
    private val root = dir.resolve("files")
    private val state = AtomicFile(dir.resolve("draft.json"))
    private val lock = Mutex()
    private val resolver = context.applicationContext.contentResolver
    val importer by lazy { AttachmentImporter(resolver, AttachmentStore(root)) }

    suspend fun load(): HostedDraft = withContext(Dispatchers.IO) {
        lock.withLock {
            val draft = try { Json.decodeFromString<HostedDraft>(state.readFully().decodeToString()) }
            catch (e: java.io.FileNotFoundException) { if (state.baseFile.exists()) throw e else HostedDraft() }
            check(draft.files.all { File(it.localPath).canonicalFile.parentFile == root.canonicalFile })
            val keep = draft.files.mapTo(hashSetOf()) { it.localPath }
            root.listFiles()?.filter { it.isFile && it.absolutePath !in keep }?.forEach { it.delete() }
            draft
        }
    }

    suspend fun save(draft: HostedDraft) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(dir.isDirectory || dir.mkdirs())
            val data = Json.encodeToString(HostedDraft.serializer(), draft).encodeToByteArray()
            val out = state.startWrite()
            try { out.write(data); state.finishWrite(out) }
            catch (e: Throwable) { state.failWrite(out); throw e }
        }
    }
}
