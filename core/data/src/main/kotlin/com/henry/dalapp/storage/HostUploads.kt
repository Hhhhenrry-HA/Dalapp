package com.henry.dalapp.storage

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostAttachmentRef
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.host.HostUploadReceipt
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.hostAttachmentName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID

/** Uploads imported app-private files to one authenticated assistant/run. Progress is delivered
 * on the caller's coroutine context and counts only bytes acknowledged by the server. */
suspend fun HostFleet.uploadAttachments(
    sshId: String, serverId: String, assistantId: String, runId: String, attachments: List<MessageAttachment>,
    onProgress: (Long, Long) -> Unit = { _, _ -> },
): List<HostAttachmentRef> {
    HostedId(serverId, assistantId)
    return uploadFiles(runId, attachments, onProgress) { input ->
        val wire = HostRequest("upload", serverId = serverId, assistantId = assistantId, runId = runId, upload = input)
        try { request(sshId, wire) } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            // A lost acknowledgement can only repeat the same offset and bytes for this run.
            request(sshId, wire)
        }
    }
}

internal suspend fun uploadFiles(runId: String, attachments: List<MessageAttachment>,
    onProgress: (Long, Long) -> Unit, transfer: suspend (HostUpload) -> com.henry.dalapp.host.HostReply,
): List<HostAttachmentRef> {
    require(runId.length == 36 && UUID.fromString(runId).toString() == runId)
    require(attachments.size <= HostUpload.MAX_FILES && attachments.map { it.id }.toSet().size == attachments.size)
    val files = withContext(Dispatchers.IO) {
        var total = 0L
        attachments.map { item ->
            currentCoroutineContext().ensureActive()
            val path = java.io.File(item.localPath).toPath()
            check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Attachment unavailable" }
            val size = Files.size(path)
            require(size in 1..MessageAttachment.MAX_BYTES)
            require(item.sizeBytes == 0L || item.sizeBytes == size)
            total += size
            require(HostUpload.fitsBatch(attachments.size, total))
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { source ->
                val buffer = ByteArray(64 * 1024)
                var readTotal = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = source.read(buffer)
                    if (n < 0) break
                    check(n > 0 && readTotal + n <= size)
                    digest.update(buffer, 0, n)
                    readTotal += n
                }
                check(readTotal == size)
            }
            val id = UUID.nameUUIDFromBytes("$runId\u0000${item.id}".encodeToByteArray()).toString()
            val name = hostAttachmentName(item.name)
            val mime = item.mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
            val candidate = HostAttachmentRef(id, name, mime, size, Base64.getEncoder().encodeToString(digest.digest()))
            path to if (candidate.valid()) candidate else candidate.copy(mime = "application/octet-stream").also { require(it.valid()) }
        }
    }
    val total = files.sumOf { it.second.size }
    var completed = 0L
    onProgress(0, total)
    for ((path, ref) in files) {
        suspend fun exchange(input: HostUpload): HostUploadReceipt {
            val result = transfer(input)
            if (!result.ok) throw HostFailure(result.error)
            val receipt = result.upload ?: throw HostFailure("INVALID")
            if (receipt.nextOffset !in 0..ref.size || receipt.complete != (receipt.nextOffset == ref.size) ||
                (!receipt.complete && receipt.nextOffset % HostUpload.BYTES != 0L)) throw HostFailure("INVALID")
            return receipt
        }
        var offset = exchange(HostUpload(ref)).nextOffset
        onProgress(completed + offset, total)
        while (offset < ref.size) {
            val data = readUploadBlock(path, offset, ref.size)
            val next = exchange(HostUpload(ref, offset, Base64.getEncoder().encodeToString(data))).nextOffset
            if (next <= offset) throw HostFailure("INVALID")
            offset = next
            onProgress(completed + offset, total)
        }
        completed += ref.size
    }
    return files.map { it.second }
}

private suspend fun readUploadBlock(path: Path, offset: Long, size: Long): ByteArray = withContext(Dispatchers.IO) {
    val data = ByteArray(minOf(HostUpload.BYTES.toLong(), size - offset).toInt())
    FileChannel.open(path, READ, NOFOLLOW_LINKS).use { file ->
        check(file.size() == size)
        file.position(offset)
        val buffer = ByteBuffer.wrap(data)
        while (buffer.hasRemaining()) if (file.read(buffer) < 0) throw IOException("Attachment changed during upload")
    }
    data
}
