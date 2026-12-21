package com.henry.dalapp.storage

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.TurnAttachmentTool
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

/** Only the stored attachment handles on the current input can select a private local file. */
fun AttachmentStore.turnAttachmentTool(files: List<MessageAttachment>): TurnAttachmentTool? =
    files.filter(MessageAttachment::hasLocalTurnFile).takeIf { it.isNotEmpty() }?.let { ownedCandidates ->
        TurnAttachmentTool(ownedCandidates) { attachment, offset, size -> withContext(Dispatchers.IO) {
            try {
                val original = File(attachment.localPath).toPath()
                if (!Files.isRegularFile(original, NOFOLLOW_LINKS)) return@withContext null
                val file = resolveOwned(attachment.localPath) ?: return@withContext null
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
        } }
    }
