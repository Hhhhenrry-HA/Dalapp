package com.henry.dalapp.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.groupMedia
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.workspaceDeliveries
import com.henry.dalapp.host.*
import com.henry.dalapp.media.AttachmentImporter
import kotlinx.coroutines.*
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.nio.file.Files

/** A transient system picker selection, not a portable local path or a persisted URI grant. */
class FamilyAttachment private constructor(private val context: Context, private val uri: Uri, val name: String) {
    companion object {
        suspend fun select(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
            require(uri.scheme == "content")
            val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "attachment"
            FamilyAttachment(context.applicationContext, uri, hostAttachmentName(name))
        }
    }

    internal suspend fun upload(owner: String, runId: String, rpc: suspend (HostRequest) -> HostReply) = withContext(Dispatchers.IO) {
        val importer = AttachmentImporter(context.contentResolver, AttachmentStore(context.cacheDir))
        val snapshot = importer.importDraft(uri)
        try {
            check(hostAttachmentName(snapshot.name) == name)
            uploadFiles(runId, listOf(snapshot), { _, _ -> }) { block ->
                rpc(HostRequest("upload", assistantId = owner, runId = runId, upload = block))
            }
        } finally { Files.deleteIfExists(File(snapshot.localPath).toPath()) }
    }
}

/** Only committed delivery references can be exported. Verify all chunks against the receipt
 * in an unlinked temporary file before opening the user-selected destination. */
class FamilyDelivery private constructor(
    val name: String, private val request: HostFileRequest, private val size: Long, private val digest: String?,
) {
    companion object {
        fun from(row: AgentMessage): List<FamilyDelivery> = buildList {
            if (row.role != MessageRole.TOOL && row.role != MessageRole.ASSISTANT) return@buildList
            if (row.toolName == com.henry.dalapp.agent.PRESENT_TOOL_NAME) {
                val file = workspaceDeliveries(row, EnvironmentKind.SERVER_WORKSPACE).singleOrNull() ?: return@buildList
                add(FamilyDelivery(hostAttachmentName(file.path.substringAfterLast('/')), HostFileRequest(row.id, 0),
                    checkNotNull(file.sizeBytes), checkNotNull(file.digest)))
            }
            for (media in row.groupMedia()) if (media.isGroupMediaDescriptor()) {
                add(FamilyDelivery(hostAttachmentName(media.name), HostFileRequest(attachmentId = media.id), media.sizeBytes, null))
            }
        }
    }

    suspend fun save(context: Context, room: FamilyConversation, uri: Uri) = withContext(Dispatchers.IO) {
        require(uri.scheme == "content")
        val staging = File.createTempFile("family-", ".part", context.cacheDir)
        RandomAccessFile(staging, "rw").use { temp ->
            Files.delete(staging.toPath())
            request.copyTo(Channels.newOutputStream(temp.channel), size) { part ->
                room.download(part).also { if (part.offset == 0L && digest != null) check(it.digest == digest) }
            }
            ensureActive()
            temp.seek(0)
            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val length = temp.read(buffer)
                    if (length < 0) break
                    output.write(buffer, 0, length)
                }
            }
        }
    }
}
