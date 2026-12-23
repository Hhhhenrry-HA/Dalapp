package com.henry.dalapp.server

import com.henry.dalapp.agent.GroupAttachmentDeclined
import com.henry.dalapp.agent.GroupInput
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.TurnAttachmentTool
import com.henry.dalapp.agent.publicFileNames
import com.henry.dalapp.host.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.util.UUID

/** Owned by one live group run. Polling, answering and retirement all take the lane mutex. */
internal class ServerGroupAttachments(
    private val owner: String,
    private val run: HostRun,
    private val input: GroupInput,
    private val uploads: ServerUploads,
    private val mutex: Mutex,
    private val changed: () -> Unit,
) {
    private class Pending(val request: HostGroupAttachmentRequest, val name: String) {
        val answer = CompletableDeferred<HostGroupAttachmentAnswer>()
    }

    private var pending: Pending? = null
    private val transfers = mutableSetOf<String>()
    private val loaded = mutableMapOf<String, HostGroupAttachmentAnswer>()
    val request get() = pending?.request

    suspend fun load(messageId: String, index: Int): MessageAttachment? {
        val event = input.thread.events.singleOrNull { it.id == messageId && it.profile == null } ?: return null
        val name = event.publicFileNames().getOrNull(index - 1) ?: return null
        val ticket = HostGroupAttachmentRequest(UUID.randomUUID().toString(), messageId, index)
        val next = Pending(ticket, hostAttachmentName(name))
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            check(pending == null)
            transfers.add(ticket.transferId)
            pending = next
            changed()
        }
        // A disconnected phone can resume groupRun and see the same ticket. Stop cancels this wait.
        val answer = next.answer.await()
        if (answer.failure == GroupAttachmentFailure.DECLINED) throw GroupAttachmentDeclined()
        return answer.file?.attachment()
    }

    fun answer(req: HostRequest): HostReply {
        val waiting = pending ?: return ServerEngine.error("STALE")
        val answer = req.groupAttachment ?: return ServerEngine.error("INVALID")
        if (req.assistantId != owner || req.runId != run.id || req.groupId != run.groupId ||
            waiting.request.transferId != answer.transferId) return ServerEngine.error("STALE")
        val ref = answer.file
        if (ref != null) {
            if (ref.name != waiting.name || ref.id in loaded) return ServerEngine.error("INVALID")
            if (!uploads.retainGroupFile(owner, answer.transferId, ref)) return ServerEngine.error("FILE_UNAVAILABLE")
            loaded[ref.id] = answer
        }
        pending = null
        changed()
        waiting.answer.complete(answer)
        return HostReply(true)
    }

    fun read(file: MessageAttachment, offset: Long, size: Int): ByteArray? {
        val answer = loaded[file.id] ?: return null
        val ref = answer.file ?: return null
        if (ref.attachment() != file || size !in 0..HostUpload.BYTES || offset !in 0..ref.size - size) return null
        return try {
            uploads.withCompleted(owner, answer.transferId, listOf(ref)) { files ->
                FileChannel.open(Path.of(files.single().localPath), READ, NOFOLLOW_LINKS).use { channel ->
                    channel.position(offset)
                    val buffer = ByteBuffer.allocate(size)
                    while (buffer.hasRemaining()) if (channel.read(buffer) < 0) return@withCompleted null
                    buffer.array()
                }
            }
        } catch (_: IOException) { null }
        catch (_: SecurityException) { null }
    }

    fun close() {
        pending?.answer?.cancel()
        pending = null
        loaded.clear()
        for (transfer in transfers) try {
            uploads.discard(owner, transfer)
        } catch (e: Exception) {
            // The bounded upload sweep retries orphan cleanup without failing the committed turn.
            System.err.println("Group upload cleanup failed (${e.javaClass.simpleName}).")
        }
        transfers.clear()
    }
}

internal fun ServerStore.turnAttachmentTool(
    owner: String, run: HostRun, current: List<MessageAttachment>, group: GroupInput?, groupFiles: ServerGroupAttachments?,
): TurnAttachmentTool? {
    if (group == null && current.isEmpty()) return null
    val load: (suspend (String, Int) -> MessageAttachment?)? = if (group == null) null else { messageId, index ->
        if (messageId == group.triggerId && current.isNotEmpty()) current.getOrNull(index - 1)
        else groupFiles?.load(messageId, index)
    }
    return TurnAttachmentTool(current, load) { file, offset, size -> withContext(Dispatchers.IO) {
        if (file in current) readTurnAttachment(owner, file, offset, size, run.id.takeIf { run.isGroup }.orEmpty())
        else groupFiles?.read(file, offset, size)
    } }
}
