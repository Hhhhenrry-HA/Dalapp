package com.henry.dalapp.storage

import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.TurnAttachmentTool
import com.henry.dalapp.agent.withPublicName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ

fun MessageAttachment.hasLocalTurnFile(): Boolean = localPath.isNotEmpty()

/** A filename never selects storage. Both local reads and remote uploads start with the stored handle. */
private fun AttachmentStore.ownedFile(attachment: MessageAttachment): File? {
    if (!Files.isRegularFile(File(attachment.localPath).toPath(), NOFOLLOW_LINKS)) return null
    return resolveOwned(attachment.localPath)
}

suspend fun AttachmentStore.ownedGroupFile(attachment: MessageAttachment): MessageAttachment? = withContext(Dispatchers.IO) {
    try {
        val file = ownedFile(attachment) ?: return@withContext null
        if (attachment.sizeBytes !in 0..MessageAttachment.MAX_BYTES || Files.size(file.toPath()) != attachment.sizeBytes) return@withContext null
        attachment.withPublicName().copy(localPath = file.path, contentSource = null)
    } catch (_: IOException) { null }
    catch (_: SecurityException) { null }
    catch (_: java.nio.file.InvalidPathException) { null }
}

fun AttachmentStore.turnAttachmentTool(
    files: List<MessageAttachment>, group: GroupInput? = null, groups: GroupStore? = null,
): TurnAttachmentTool? {
    val current = files.filter(MessageAttachment::hasLocalTurnFile)
    if (current.isEmpty() && group == null) return null
    val load: (suspend (String, Int) -> MessageAttachment?)? = if (group == null) null else {
        val store = requireNotNull(groups)
        suspend fun loadEvent(message: String, index: Int): MessageAttachment? = withContext(Dispatchers.IO) {
            val original = group.thread.events.singleOrNull { it.id == message && it.profile == null } ?: return@withContext null
            val file = original.attachments.getOrNull(index - 1) ?: return@withContext null
            val latest = store.get(group.thread.id) ?: return@withContext null
            if (latest.profile.members.none { it.id == group.memberId } || latest.events.singleOrNull { it.id == message } != original) {
                return@withContext null
            }
            ownedGroupFile(file)
        }
        ::loadEvent
    }
    return TurnAttachmentTool(if (group == null) current else current.map { it.withPublicName() }, load) { attachment, offset, size ->
        withContext(Dispatchers.IO) {
            try {
                val file = ownedFile(attachment) ?: return@withContext null
                FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS).use { source ->
                    if (source.size() != attachment.sizeBytes) return@withContext null
                    val out = ByteArray(size)
                    val buffer = ByteBuffer.wrap(out)
                    source.position(offset)
                    while (buffer.hasRemaining()) if (source.read(buffer) < 0) return@withContext null
                    out
                }
            } catch (_: IOException) { null }
            catch (_: SecurityException) { null }
            catch (_: java.nio.file.InvalidPathException) { null }
        }
    }
}
