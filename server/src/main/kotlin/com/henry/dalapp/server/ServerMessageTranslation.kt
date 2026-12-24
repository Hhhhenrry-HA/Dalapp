package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.server.ServerEngine.Companion.error
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.sql.Connection

private const val MAX_TRANSLATION_CHARS = 256 * 1024

internal suspend fun translatePrivateMessage(
    req: HostRequest, owner: String, store: ServerStore, sharing: ServerSharing, turn: ServerTurn,
    mutex: Mutex, current: () -> HostAssistant?, changed: () -> Unit,
): HostReply = supervisorScope {
    val grant = req.modelGrant ?: return@supervisorScope error("MODEL_UNAVAILABLE")
    val messageId = req.itemId
    if (messageId.length !in 1..160 || messageId.any(Char::isISOControl) || req.text.isNotEmpty())
        return@supervisorScope error("INVALID")
    val lease = "translation:$owner"
    lateinit var worker: Deferred<HostReply>
    mutex.withLock {
        val assistant = current() ?: return@supervisorScope error("NOT_FOUND")
        if (assistant.modelId != req.modelId) return@supervisorScope error("STALE")
        val source = store.readHistory { translationSource(owner, messageId) } ?: return@supervisorScope error("NOT_FOUND")
        if (source.text.isBlank() || source.text.length > MAX_TRANSLATION_CHARS) return@supervisorScope error("INVALID")
        val failure = sharing.admit(lease, assistant.modelId, grant, compression = ServerSharing.Compression.NONE) { _, model ->
            async(start = CoroutineStart.LAZY) {
                val answer = withTimeoutOrNull(90_000) { turn.translate(owner, source.text, model) }
                if (answer.isNullOrBlank() || answer.length > MAX_TRANSLATION_CHARS) return@async error("TRANSLATION_FAILED")
                val child = currentCoroutineContext()
                mutex.withLock commit@{
                    child.ensureActive()
                    val latest = current() ?: return@commit error("NOT_FOUND")
                    if (latest.modelId != req.modelId) return@commit error("STALE")
                    val translated = sharing.withModelGrant(latest.modelId, grant) {
                        child.ensureActive()
                        store.writeHistory {
                            val live = translationSource(owner, messageId) ?: return@writeHistory null
                            if (live != source) return@writeHistory null
                            val updated = live.row.copy(translation = answer)
                            val display = updated.displayDraft() ?: return@writeHistory null
                            saveTranslation(owner, updated)
                            display
                        }
                    } ?: return@commit error("STALE")
                    changed()
                    HostReply(true, messages = listOf(translated))
                }
            }.also { worker = it }
        }
        if (failure != null) return@supervisorScope failure
    }
    try {
        worker.await()
    } catch (e: CancellationException) {
        // Provider authorization revokes the worker, not the requesting session.
        currentCoroutineContext().ensureActive()
        error("STALE")
    } catch (_: Exception) {
        error("TRANSLATION_FAILED")
    } finally {
        sharing.release(lease)
    }
}

internal data class TranslationSource(val row: AgentMessage, val text: String)

/** Receipts belong to this tool batch only. Unrelated history is never included in the request. */
internal fun Connection.translationSource(owner: String, messageId: String): TranslationSource? {
    val (sequence, row) = query("SELECT seq,body FROM messages WHERE owner=? AND journal='' AND id=?", owner, messageId) {
        it.getLong(1) to HostWire.json.decodeFromString<AgentMessage>(it.getString(2))
    }.singleOrNull() ?: return null
    if (row.role !in setOf(MessageRole.USER, MessageRole.ASSISTANT) || row.isStreaming) return null
    val receipts = if (row.role == MessageRole.ASSISTANT && row.toolCalls.isNotEmpty()) query(
        """SELECT body FROM messages WHERE owner=? AND journal='' AND seq>? AND seq<COALESCE((
             SELECT MIN(seq) FROM messages WHERE owner=? AND journal='' AND seq>?
             AND json_extract(body,'$.role') IN ('USER','ASSISTANT','CHECKPOINT')),9223372036854775807)
             AND json_extract(body,'$.role')='TOOL' ORDER BY seq""", owner, sequence, owner, sequence,
    ) { HostWire.json.decodeFromString<AgentMessage>(it.getString(1)) } else emptyList()
    return TranslationSource(row, DeliverResponseProtocol.readableText(row, ToolReceipts(listOf(row) + receipts)))
}

internal fun Connection.saveTranslation(owner: String, row: AgentMessage) = change(
    "UPDATE messages SET body=? WHERE owner=? AND journal='' AND id=?", HostWire.json.encodeToString(row), owner, row.id,
)
