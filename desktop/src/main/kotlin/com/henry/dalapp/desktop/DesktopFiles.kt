package com.henry.dalapp.desktop

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ImageFileFormat
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.groupMedia
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.workspaceDeliveries
import com.henry.dalapp.host.HostAttachmentRef
import com.henry.dalapp.host.HostFileChunk
import com.henry.dalapp.host.HostFileRequest
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.host.copyTo
import com.henry.dalapp.host.hostAttachmentName
import com.henry.dalapp.host.isGroupMediaDescriptor
import com.henry.dalapp.server.WindowsLocalHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLConnection
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID

internal data class DesktopDelivery(
    val name: String,
    val request: HostFileRequest,
    val size: Long? = null,
    val digest: String? = null,
    val workspacePath: String? = null,
    val mime: String = "",
)

internal class DesktopFiles(private val rpc: suspend (HostRequest) -> HostReply) {
    /** Use the same run ID for every selection in this draft and its eventual send. */
    suspend fun upload(assistantId: String, paths: List<Path>, runId: String): List<HostAttachmentRef> =
        withContext(Dispatchers.IO) {
            require(UUID.fromString(runId).toString() == runId)
            require(paths.size <= HostUpload.MAX_FILES) { "一次最多发送 ${HostUpload.MAX_FILES} 个文件" }
            val sources = paths.map { Source(it.toAbsolutePath()) }
            require(HostUpload.fitsBatch(sources.size, sources.sumOf { it.size })) { "附件总大小超过限制" }
            val files = sources.map { it.snapshot() }
            val refs = files.map { it.ref }
            require(HostUpload.acceptsRefs(refs))
            for (file in files) transfer(assistantId, runId, file)
            refs
        }

    private suspend fun transfer(assistantId: String, runId: String, file: Snapshot) {
        val ref = file.ref
        suspend fun exchange(upload: HostUpload, expected: Long) {
            currentCoroutineContext().ensureActive()
            file.source.verify()
            val reply = rpc(HostRequest("upload", assistantId = assistantId, runId = runId, upload = upload))
            val receipt = checkNotNull(reply.upload.takeIf { reply.ok }) { "未收到上传确认" }
            check(receipt.nextOffset == expected && receipt.complete == (expected == ref.size)) {
                "上传进度与已发送的内容不符"
            }
            file.source.verify()
        }
        // Each selection has a fresh UUID, so a probe must not acknowledge any unsent bytes.
        exchange(HostUpload(ref), 0)
        var offset = 0L
        while (offset < ref.size) {
            val end = minOf(offset + HostUpload.BYTES, ref.size)
            val block = file.bytes.copyOfRange(offset.toInt(), end.toInt())
            exchange(HostUpload(ref, offset, Base64.getEncoder().encodeToString(block)), end)
            offset = end
        }
    }

    fun deliveries(row: AgentMessage): List<DesktopDelivery> = buildList {
        workspaceDeliveries(row, EnvironmentKind.SERVER_WORKSPACE).forEachIndexed { index, output ->
            add(DesktopDelivery(output.path.substringAfterLast('/'), HostFileRequest(row.id, index),
                output.sizeBytes, output.digest, output.path))
        }
        for (media in row.groupMedia()) {
            if (media.isGroupMediaDescriptor()) {
                add(DesktopDelivery(media.name, HostFileRequest(attachmentId = media.id), media.sizeBytes,
                    mime = media.mimeType))
            }
        }
    }

    suspend fun load(assistantId: String, delivery: DesktopDelivery): DesktopPreview = withContext(Dispatchers.IO) {
        val output = ByteArrayOutputStream()
        delivery.request.copyTo(output, delivery.size) { request ->
            val reply = rpc(HostRequest("download", assistantId = assistantId, download = request))
            val chunk = checkNotNull(reply.file.takeIf { reply.ok }) { "无法取得文件" }
            check(chunk.data.length <= (HostFileChunk.BYTES + 2) / 3 * 4) { "文件分块过大" }
            if (request.offset == 0L && delivery.digest != null) {
                check(chunk.digest == delivery.digest) { "文件已与交付时的版本不同" }
            }
            chunk
        }
        DesktopPreview.prepare(delivery, output.toByteArray())
    }
}

/** Never reopen a name after a network suspension. Hash and transmit the same bounded bytes. */
private class Source(private val path: Path) {
    private val original = attributes()
    val size = original.size()

    init {
        require(size in 1..MessageAttachment.MAX_BYTES) { "不能发送空文件或超过大小限制的文件" }
    }

    private fun <T> checked(read: () -> T): T = try {
        require(path.normalize() == path && path.fileName != null) { "请选择普通文件" }
        if (path.fileSystem.separator == "\\") WindowsLocalHost.withSelectedFile(path, read)
        else {
            var parent = path.parent
            while (parent != null) {
                check(Files.isDirectory(parent, NOFOLLOW_LINKS)) { "不能通过链接发送文件" }
                parent = parent.parent
            }
            check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "请选择普通文件" }
            if ("unix" in path.fileSystem.supportedFileAttributeViews()) {
                check(Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) == 1) { "不能发送硬链接" }
            }
            read()
        }
    } catch (e: IOException) {
        throw IllegalStateException("无法读取文件，请检查权限、链接或文件是否已更改", e)
    }

    private fun attributes() = checked {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    }

    fun verify() = checked { verifyAttributes() }

    private fun verifyAttributes() {
        val now = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(now.fileKey() == original.fileKey() && now.creationTime() == original.creationTime() &&
            now.lastModifiedTime() == original.lastModifiedTime() && now.size() == size) { "文件已更改，请重新选择" }
    }

    suspend fun snapshot(): Snapshot {
        val bytes = ByteArray(size.toInt())
        val context = currentCoroutineContext()
        checked {
            verifyAttributes()
            FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    context.ensureActive()
                    check(channel.read(buffer) > 0) { "文件读取中断" }
                }
                check(channel.size() == size) { "文件已更改，请重新选择" }
            }
            verifyAttributes()
        }
        val name = hostAttachmentName(path.fileName.toString())
        val mime = ImageFileFormat.detect(bytes)?.mime ?: URLConnection.guessContentTypeFromName(name)
            ?.substringBefore(';')?.lowercase(Locale.ROOT) ?: "application/octet-stream"
        val hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
        val ref = HostAttachmentRef(UUID.randomUUID().toString(), name, mime, size, hash)
        return Snapshot(this, if (ref.valid()) ref else ref.copy(mime = "application/octet-stream"), bytes)
    }
}

private class Snapshot(val source: Source, val ref: HostAttachmentRef, val bytes: ByteArray)
