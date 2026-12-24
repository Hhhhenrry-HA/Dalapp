package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.agent.searchableReplyExcerpt
import com.henry.dalapp.agent.deliveredChatText
import com.henry.dalapp.agent.isDelegationEvent
import com.henry.dalapp.agent.withoutDelegationQuestion
import com.henry.dalapp.host.HostHistoryHit
import com.henry.dalapp.host.HostHistoryVersion
import com.henry.dalapp.host.HostWire
import java.sql.Connection
import java.util.UUID

internal const val HISTORY_INITIAL = "initial"
private const val HISTORY_VERSION_PREFIX = "reply-version:"
internal fun versionJournal(version: String) = HISTORY_VERSION_PREFIX + version

internal data class HistoryOperation(val action: String, val target: String, val epoch: String, val tail: String)
internal data class HistoryRow(val sequence: Long, val message: AgentMessage, val handoff: String?)
internal data class HistoryCandidate(val question: AgentMessage, val sequence: Long, val tail: String)

/** Additive schema, installed atomically before accepting requests. Old messages need no rewrite. */
internal fun Connection.installHistoryStorage() = createStatement().use { sql ->
    sql.execute("""CREATE TABLE IF NOT EXISTS chat_history_epoch(owner TEXT PRIMARY KEY REFERENCES assistants(id), epoch TEXT NOT NULL)""")
    sql.execute("""CREATE TABLE IF NOT EXISTS chat_history_operation(owner TEXT NOT NULL REFERENCES assistants(id), id TEXT NOT NULL,
        action TEXT NOT NULL, target TEXT NOT NULL, epoch TEXT NOT NULL, tail TEXT NOT NULL, PRIMARY KEY(owner,id)) WITHOUT ROWID""")
    sql.execute("""CREATE TABLE IF NOT EXISTS chat_history_version(owner TEXT NOT NULL, question TEXT NOT NULL,
        id TEXT NOT NULL, state TEXT NOT NULL CHECK(state IN ('draft','archived','interrupted')), UNIQUE(owner,id),
        FOREIGN KEY(owner,question) REFERENCES messages(owner,id) ON DELETE CASCADE)""")
    sql.execute("CREATE INDEX IF NOT EXISTS chat_history_version_question ON chat_history_version(owner,question)")
}

internal fun Connection.historyEpoch(owner: String) = query("SELECT epoch FROM chat_history_epoch WHERE owner=?", owner) {
    it.getString(1)
}.singleOrNull() ?: HISTORY_INITIAL

private fun Connection.bumpHistory(owner: String) = change("""INSERT INTO chat_history_epoch VALUES (?,?)
    ON CONFLICT(owner) DO UPDATE SET epoch=excluded.epoch""", owner, UUID.randomUUID().toString())

internal fun Connection.historyOperation(owner: String, id: String) = query(
    "SELECT action,target,epoch,tail FROM chat_history_operation WHERE owner=? AND id=?", owner, id,
) { HistoryOperation(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }.singleOrNull()

internal fun Connection.recordHistoryOperation(owner: String, id: String, operation: HistoryOperation) = change(
    "INSERT INTO chat_history_operation VALUES (?,?,?,?,?,?)", owner, id, operation.action, operation.target, operation.epoch, operation.tail,
)

internal fun Connection.historyTail(owner: String): String = query(
    "SELECT id FROM messages WHERE owner=? AND journal='' ORDER BY seq DESC LIMIT 1", owner,
) { it.getString(1) }.singleOrNull().orEmpty()

internal fun Connection.historySequence(owner: String, messageId: String): Long? = query(
    "SELECT seq FROM messages WHERE owner=? AND id=? AND journal=''", owner, messageId,
) { it.getLong(1) }.singleOrNull()

internal enum class ClearHistoryResult { CLEARED, STALE, BUSY }

/** Never parse or replay the old provider payload. The receipt and new cursor commit with the deletion. */
internal fun Connection.clearPrivateHistory(owner: String, operationId: String, operation: HistoryOperation): ClearHistoryResult {
    if (historyEpoch(owner) != operation.epoch || historyTail(owner) != operation.tail) return ClearHistoryResult.STALE
    if (query("SELECT 1 FROM runs WHERE active=1 AND (owner=? OR sender=?) LIMIT 1", owner, owner) { true }.isNotEmpty()) {
        return ClearHistoryResult.BUSY
    }
    // A maintenance run can reference an answer that later moved into a version journal. Keep only
    // anonymous question anchors for deduplication, never an old answer, media or runnable handoff.
    val journals = """(journal='' OR journal IN (SELECT ? || id FROM chat_history_version WHERE owner=?))"""
    val rows = "SELECT id FROM messages WHERE owner=? AND $journals"
    update("DELETE FROM generated_media WHERE owner=? AND receipt IN ($rows)", owner, owner, HISTORY_VERSION_PREFIX, owner)
    update("UPDATE runs SET state=json_remove(state,'$.detail') WHERE owner=? AND question IN ($rows)",
        owner, owner, HISTORY_VERSION_PREFIX, owner)
    val anchors = query("""SELECT id FROM messages WHERE owner=? AND $journals
        AND id IN (SELECT question FROM runs WHERE owner=?)""", owner, HISTORY_VERSION_PREFIX, owner, owner) { it.getString(1) }
    for (id in anchors) {
        change("UPDATE messages SET journal=?,seq=1,body=?,handoff=NULL,returned=NULL WHERE owner=? AND id=?",
            "deleted-question:$id", HostWire.json.encodeToString(AgentMessage(id = id, role = MessageRole.NOTICE)), owner, id)
    }
    update("DELETE FROM messages WHERE owner=? AND journal IN (SELECT ? || id FROM chat_history_version WHERE owner=?)",
        owner, HISTORY_VERSION_PREFIX, owner)
    update("DELETE FROM chat_history_version WHERE owner=?", owner)
    update("DELETE FROM messages WHERE owner=? AND journal=''", owner)
    bumpHistory(owner)
    recordHistoryOperation(owner, operationId, operation)
    return ClearHistoryResult.CLEARED
}

private fun Connection.historyRows(owner: String, condition: String, vararg values: Any?): List<HistoryRow> = query(
    "SELECT seq,body,handoff FROM messages WHERE owner=? AND journal='' $condition", owner, *values,
) { HistoryRow(it.getLong(1), HostWire.json.decodeFromString<AgentMessage>(it.getString(2)), it.getString(3)) }

internal fun Connection.historyCandidate(owner: String): HistoryCandidate? {
    val question = historyRows(owner, "AND json_extract(body,'$.role')='USER' ORDER BY seq DESC LIMIT 1").singleOrNull() ?: return null
    if (question.message.delegationSource != null) return null
    val suffix = historyRows(owner, "AND seq>? ORDER BY seq", question.sequence)
    if (suffix.any { it.handoff != null || it.message.isDelegationEvent } ||
        suffix.none { it.message.role in setOf(MessageRole.ASSISTANT, MessageRole.TOOL, MessageRole.NOTICE) }) return null
    return HistoryCandidate(question.message, question.sequence, suffix.last().message.id)
}

private const val SEARCH_LIMIT = 40
internal fun Connection.searchChatHistory(owner: String, query: String, before: Long): Pair<List<HostHistoryHit>, Boolean> {
    val hits = mutableListOf<HostHistoryHit>()
    var boundary = before
    while (hits.size <= SEARCH_LIMIT) {
        // SQLite lower() is ASCII-only, so final matching uses the same Unicode semantics as the phone.
        val candidates = historyRows(owner, "AND seq<? AND json_extract(body,'$.role') IN ('USER','ASSISTANT') ORDER BY seq DESC LIMIT 64", boundary)
        for ((seq, message, handoff) in candidates) {
            if (handoff != null || message.delegationSource != null || message.isError || message.isStreaming) continue
            val text = if (message.role == MessageRole.ASSISTANT && message.toolCalls.isNotEmpty()) {
                if (message.toolCalls.none { it.name == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL }) continue
                val receipts = historyRows(owner, """AND seq>? AND seq<coalesce((SELECT min(seq) FROM messages
                    WHERE owner=? AND journal='' AND seq>? AND json_extract(body,'$.role') IN ('USER','ASSISTANT','CHECKPOINT')),
                    9223372036854775807) AND json_extract(body,'$.role')='TOOL' ORDER BY seq""", seq, owner, seq).map {
                    if (it.handoff == null) it.message else it.message.copy(isError = true)
                }
                deliveredChatText(message, receipts)?.second ?: continue
            } else message.searchableReplyExcerpt(query) ?: continue
            val match = text.indexOf(query, ignoreCase = true)
            if (match >= 0) {
                val left = (match - 44).coerceAtLeast(0)
                val right = (match + query.length + 100).coerceAtMost(text.length)
                hits += HostHistoryHit(message.id, seq, message.role,
                    (if (left > 0) "…" else "") + text.substring(left, right) + if (right < text.length) "…" else "", message.createdAt)
                if (hits.size > SEARCH_LIMIT) return hits.take(SEARCH_LIMIT) to true
            }
        }
        if (candidates.size < 64) break
        boundary = candidates.last().sequence
    }
    return hits to false
}

internal fun Connection.historyVersions(owner: String, question: String, before: Long) = query(
    """SELECT id,rowid,state FROM chat_history_version WHERE owner=? AND question=? AND state<>'draft'
        AND rowid<? ORDER BY rowid DESC LIMIT 32""", owner, question, before,
) { HostHistoryVersion(it.getString(1), it.getLong(2), it.getString(3) == "interrupted") }

internal fun Connection.hasHistoryVersion(owner: String, question: String, version: String) = query(
    "SELECT 1 FROM chat_history_version WHERE owner=? AND question=? AND id=? AND state<>'draft'", owner, question, version,
) { true }.isNotEmpty()

internal fun Connection.beginRegeneration(owner: String, run: String, operation: HistoryOperation) = change(
    "INSERT INTO chat_history_version(owner,question,id,state) VALUES (?,?,?,'draft')", owner, operation.target, run,
)

internal fun Connection.regenerationQuestion(owner: String, run: String) = query(
    "SELECT question FROM chat_history_version WHERE owner=? AND id=? AND state='draft'", owner, run,
) { it.getString(1) }.singleOrNull()

/** Existing committed reply survives cancellation, restart, or tool failure. Only success promotes the draft. */
internal fun Connection.finishRegeneration(owner: String, run: String, question: String, succeeded: Boolean) {
    val draftJournal = versionJournal(run)
    if (!succeeded) {
        change("UPDATE chat_history_version SET state='interrupted' WHERE owner=? AND id=? AND state='draft'", owner, run)
        return
    }
    val archived = UUID.randomUUID().toString()
    val anchor = checkNotNull(historySequence(owner, question))
    change("UPDATE chat_history_version SET id=?, state='archived' WHERE owner=? AND id=? AND state='draft'", archived, owner, run)
    update("UPDATE messages SET journal=?,seq=seq-? WHERE owner=? AND journal='' AND seq>?", versionJournal(archived), anchor, owner, anchor)
    update("UPDATE messages SET journal='',seq=seq+? WHERE owner=? AND journal=?", anchor, owner, draftJournal)
    bumpHistory(owner)
}

internal fun Connection.deletePrivateMessage(owner: String, targetId: String): Boolean {
    val target = historyRows(owner, "AND id=?", targetId).singleOrNull() ?: return false
    if (target.message.isDelegationEvent || target.handoff != null) return false
    val history = historyRows(owner, "ORDER BY seq")
    val domain = history.map { it.message }
    val index = history.indexOfFirst { it.message.id == targetId }
    val paired = mutableSetOf<String>()
    val prelude = DeliverResponseProtocol.findPreludeContaining(domain, targetId)
    if (prelude != null) paired += prelude.ids else if (target.message.role == MessageRole.ASSISTANT) {
        ToolReceipts(domain)[targetId].values.mapTo(paired) { it.id }
        if (index >= 4 && domain.drop(index + 1).takeWhile { it.role != MessageRole.USER && it.role != MessageRole.CHECKPOINT }
                .none { it.role == MessageRole.ASSISTANT }) {
            DeliverResponseProtocol.matchPreludeAt(domain, index - 4)?.let { paired += it.ids }
        }
    }
    val removed = history.filter { row -> row.message.id == targetId || row.message.id in paired ||
        row.sequence > target.sequence && row.message.role == MessageRole.CHECKPOINT && target.message.role != MessageRole.NOTICE }
    // A server-to-server handoff has a separate owner and possible pending return; never orphan it.
    if (removed.any { it.handoff != null || it.message.isDelegationEvent }) return false
    if (target.message.role == MessageRole.USER) {
        val versions = query("SELECT id FROM chat_history_version WHERE owner=? AND question=?", owner, targetId) { it.getString(1) }
        // Remove archive receipts first; their generated media follows the receipt FK.
        for (version in versions) update("DELETE FROM messages WHERE owner=? AND journal=?", owner, versionJournal(version))
        update("DELETE FROM chat_history_version WHERE owner=? AND question=?", owner, targetId)
        for (row in domain) {
            val replacement = row.withoutDelegationQuestion(targetId) ?: continue
            val sanitized = row.copy(content = replacement)
            change("UPDATE messages SET body=? WHERE owner=? AND id=?", HostWire.json.encodeToString(sanitized), owner, row.id)
        }
    }
    if (target.message.role != MessageRole.USER && target.message.role != MessageRole.CHECKPOINT) {
        // Run status is retry metadata, not a second readable copy of a deleted answer.
        val input = domain.take(index + 1).lastOrNull { it.role == MessageRole.USER || it.isDelegationEvent }
        if (input != null) update("UPDATE runs SET state=json_remove(state,?) WHERE owner=? AND question=?", "$.detail", owner, input.id)
    }
    for (row in removed) {
        val id = row.message.id
        val admitted = query("SELECT 1 FROM runs WHERE owner=? AND question=? LIMIT 1", owner, id) { true }.isNotEmpty()
        if (admitted) {
            // A redacted anchor keeps run IDs fenced and committed media owned by surviving receipts readable.
            update("DELETE FROM generated_media WHERE owner=? AND receipt=?", owner, id)
            val tombstone = AgentMessage(id = id, role = MessageRole.NOTICE)
            change("UPDATE messages SET journal=?,seq=1,body=? WHERE owner=? AND id=?",
                "deleted-question:$id", HostWire.json.encodeToString(tombstone), owner, id)
            update("UPDATE runs SET state=json_remove(state,'$.detail') WHERE owner=? AND question=?", owner, id)
        } else change("DELETE FROM messages WHERE owner=? AND id=?", owner, id)
    }
    // Densify only the suffix; the temporary negative sequence values cannot collide with old or new rows.
    update("UPDATE messages SET seq=-seq WHERE owner=? AND journal='' AND seq>=?", owner, removed.minOf { it.sequence })
    val firstRemoved = removed.minOf { it.sequence }
    val survivors = query("SELECT seq FROM messages WHERE owner=? AND journal='' AND seq<0 ORDER BY seq DESC", owner) { it.getLong(1) }
    survivors.forEachIndexed { offset, old ->
        change("UPDATE messages SET seq=? WHERE owner=? AND journal='' AND seq=?", firstRemoved + offset, owner, old)
    }
    bumpHistory(owner)
    return true
}

internal fun Connection.ownsHistoryMedia(owner: String, question: AgentMessage): Boolean = question.attachments.all { source ->
    source.localPath.isEmpty() && query("""SELECT 1 FROM generated_media
        WHERE owner=? AND id=? AND receipt=? AND descriptor=?""", owner, source.id, question.id,
        HostWire.json.encodeToString(source)) { true }.isNotEmpty()
}

/** New user messages exclusively own their uploaded bytes; do not retain references to older receipts. */
internal fun Connection.copyHistoryMedia(owner: String, run: String, originalId: String, question: AgentMessage) {
    val original = historyRows(owner, "AND id=?", originalId).single().message
    check(original.attachments.size == question.attachments.size)
    for ((source, target) in original.attachments.zip(question.attachments)) {
        check(target == source.copy(id = target.id) && target.id != source.id)
        change("""INSERT INTO generated_media(owner,id,run_id,receipt,descriptor,size,digest)
            SELECT owner,?,?,?,?,size,digest FROM generated_media
            WHERE owner=? AND id=? AND receipt=? AND descriptor=?""", target.id, run, question.id,
            HostWire.json.encodeToString(target), owner, source.id, original.id, HostWire.json.encodeToString(source))
        check(update("""INSERT INTO generated_media_block(owner,media_id,start,data)
            SELECT owner,?,start,data FROM generated_media_block WHERE owner=? AND media_id=?""", target.id, owner, source.id) > 0)
    }
}

internal fun ServerStore.regenerationHistory(owner: String, run: String): List<AgentMessage>? = readHistory {
    val anchor = regenerationQuestion(owner, run)?.let { historySequence(owner, it) } ?: return@readHistory null
    historyRows(owner, "AND seq<=? ORDER BY seq", anchor).map { it.message }
}