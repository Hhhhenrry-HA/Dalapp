package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyContinuation
import com.henry.dalapp.agent.replyContinuation
import com.henry.dalapp.agent.containsArchivedWork
import com.henry.dalapp.agent.containsInterruptedAttempt
import com.henry.dalapp.agent.hasRepeatRisk
import com.henry.dalapp.agent.rewindMarker
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.agent.searchableReplyExcerpt
import com.henry.dalapp.agent.deliveredChatText
import com.henry.dalapp.agent.isDelegationEvent
import com.henry.dalapp.agent.withoutDelegationQuestion
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.host.HostHistoryHit
import com.henry.dalapp.host.HostHistoryVersion
import com.henry.dalapp.host.HostWire
import java.sql.Connection
import java.util.UUID

internal const val HISTORY_INITIAL = "initial"
private const val HISTORY_VERSION_PREFIX = "reply-version:"
internal fun versionJournal(version: String) = HISTORY_VERSION_PREFIX + version

internal data class HistoryOperation(val action: String, val target: String, val epoch: String, val tail: String, val variant: String = "")
internal data class HistoryRow(val sequence: Long, val message: AgentMessage, val handoff: String?)
internal data class HistoryCandidate(val question: AgentMessage, val tail: String, val hasToolActivity: Boolean,
    val continuation: ReplyContinuation?, val continuationVersion: String?, val candidateNotice: AgentMessage?)

private fun continuationJournal(run: String) = "reply-continuation:$run"

/** Additive schema, installed atomically before accepting requests. Old messages need no rewrite. */
internal fun Connection.installHistoryStorage() = createStatement().use { sql ->
    sql.execute("""CREATE TABLE IF NOT EXISTS chat_history_epoch(owner TEXT PRIMARY KEY REFERENCES assistants(id), epoch TEXT NOT NULL)""")
    sql.execute("""CREATE TABLE IF NOT EXISTS chat_history_operation(owner TEXT NOT NULL REFERENCES assistants(id), id TEXT NOT NULL,
        action TEXT NOT NULL, target TEXT NOT NULL, epoch TEXT NOT NULL, tail TEXT NOT NULL,
        variant TEXT NOT NULL DEFAULT '', PRIMARY KEY(owner,id)) WITHOUT ROWID""")
    if (query("PRAGMA table_info(chat_history_operation)") { it.getString("name") }.none { it == "variant" }) {
        sql.execute("ALTER TABLE chat_history_operation ADD COLUMN variant TEXT NOT NULL DEFAULT ''")
    }
    sql.execute("""CREATE TABLE IF NOT EXISTS chat_history_version(owner TEXT NOT NULL, question TEXT NOT NULL,
        id TEXT NOT NULL, state TEXT NOT NULL CHECK(state IN ('draft','archived','interrupted')), UNIQUE(owner,id),
        FOREIGN KEY(owner,question) REFERENCES messages(owner,id) ON DELETE CASCADE)""")
    sql.execute("CREATE INDEX IF NOT EXISTS chat_history_version_question ON chat_history_version(owner,question)")
}

internal fun Connection.historyEpoch(owner: String) = query("SELECT epoch FROM chat_history_epoch WHERE owner=?", owner) {
    it.getString(1)
}.singleOrNull() ?: HISTORY_INITIAL

internal fun Connection.bumpHistory(owner: String) = change("""INSERT INTO chat_history_epoch VALUES (?,?)
    ON CONFLICT(owner) DO UPDATE SET epoch=excluded.epoch""", owner, UUID.randomUUID().toString())

internal fun Connection.historyOperation(owner: String, id: String) = query(
    "SELECT action,target,epoch,tail,variant FROM chat_history_operation WHERE owner=? AND id=?", owner, id,
) { HistoryOperation(it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5)) }.singleOrNull()

internal fun Connection.recordHistoryOperation(owner: String, id: String, operation: HistoryOperation) = change(
    "INSERT INTO chat_history_operation(owner,id,action,target,epoch,tail,variant) VALUES (?,?,?,?,?,?,?)",
    owner, id, operation.action, operation.target, operation.epoch, operation.tail, operation.variant,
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
    if (suffix.any { it.handoff != null || it.message.isDelegationEvent }) return null
    val tail = suffix.lastOrNull()?.message?.id ?: question.message.id
    // Only the latest interrupted candidate can be resumed, and only over its original base.
    val lastVersion = query("""SELECT v.id,o.epoch,o.tail FROM chat_history_version v
        LEFT JOIN chat_history_operation o ON o.owner=v.owner AND o.id=v.id
        WHERE v.owner=? AND v.question=? AND v.state='interrupted' ORDER BY v.rowid DESC LIMIT 1""", owner, question.message.id) {
        Triple(it.getString(1), it.getString(2), it.getString(3))
    }.singleOrNull()?.takeIf { (_, epoch, base) -> epoch == historyEpoch(owner) && base == tail }?.first
    val versionRows = lastVersion?.let { versionRows(owner, it) }.orEmpty()
    val notice = versionRows.lastOrNull()?.takeIf {
        it.role == MessageRole.NOTICE || it.role == MessageRole.CHECKPOINT && it.compaction?.error != null
    }
    val branch = if (notice?.recovery == null) null else {
        val prefix = historyRows(owner, "AND seq<=? ORDER BY seq", question.sequence).map { it.message }
        val (input, answer) = prefix.withEditedQuestion(versionRows)
        (input + answer).replyContinuation()
    }
    val main = if (lastVersion == null && suffix.lastOrNull()?.message?.recovery != null)
        historyRows(owner, "ORDER BY seq").map { it.message }.replyContinuation() else null
    val hasToolActivity = suffix.any { it.message.hasRepeatRisk() } || versionRows.any { it.hasRepeatRisk() }
    return HistoryCandidate(question.message, tail, hasToolActivity, branch ?: main, lastVersion.takeIf { branch != null }, notice)
}

private fun List<AgentMessage>.withEditedQuestion(rows: List<AgentMessage>): Pair<List<AgentMessage>, List<AgentMessage>> {
    val edit = rows.firstOrNull()?.takeIf { it.role == MessageRole.USER } ?: return this to rows
    return (dropLast(1) + last().copy(content = edit.content, translation = null)) to rows.drop(1)
}

private fun Connection.versionRows(owner: String, version: String) = query(
    "SELECT body FROM messages WHERE owner=? AND journal=? ORDER BY seq", owner, versionJournal(version),
) { HostWire.json.decodeFromString<AgentMessage>(it.getString(1)) }

/** Remove only the proven terminal marker and optional text prefix. Until the run settles, keep a
 * consumed prefix outside main history so a restart before the next reply cannot lose visible text. */
internal fun Connection.consumeContinuation(owner: String, run: String, operation: HistoryOperation, continuation: ReplyContinuation) {
    check(historyEpoch(owner) == operation.epoch && historyTail(owner) == operation.tail && continuation.question.id == operation.target)
    val version = operation.variant.takeIf { it.isNotEmpty() }
    val source = version?.let(::versionJournal).orEmpty()
    val tail = if (version == null) operation.tail else checkNotNull(versionRows(owner, version).lastOrNull()?.id)
    continuation.prefix?.let { prefix ->
        check(prefix.role == MessageRole.ASSISTANT && prefix.attachments.isEmpty() && prefix.toolCalls.isEmpty())
        change("UPDATE messages SET journal=? WHERE owner=? AND id=? AND journal=?", continuationJournal(run), owner, prefix.id, source)
    }
    change("DELETE FROM messages WHERE owner=? AND id=? AND journal=?", owner, tail, source)
    if (version == null) bumpHistory(owner) else {
        change("UPDATE chat_history_version SET id=?,state='draft' WHERE owner=? AND question=? AND id=? AND state='interrupted'",
            run, owner, operation.target, version)
        update("UPDATE messages SET journal=? WHERE owner=? AND journal=?", versionJournal(run), owner, source)
    }
}

internal fun Connection.discardContinuationPrefix(owner: String, run: String, replacedBy: String) {
    update("DELETE FROM messages WHERE owner=? AND journal=? AND id=?", owner, continuationJournal(run), replacedBy)
}

internal fun Connection.takeContinuationPrefix(owner: String, run: String, destination: String): AgentMessage? {
    val journal = continuationJournal(run)
    val prefix = query("""SELECT body FROM messages WHERE owner=? AND journal=? AND seq >
        (SELECT coalesce(max(seq),0) FROM messages WHERE owner=? AND journal=?)""", owner, journal, owner, destination) {
        HostWire.json.decodeFromString<AgentMessage>(it.getString(1))
    }.singleOrNull()
    update("DELETE FROM messages WHERE owner=? AND journal=?", owner, journal)
    return prefix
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

internal fun Connection.preQuestionSummary(owner: String, question: String): AgentMessage? {
    val anchor = checkNotNull(historySequence(owner, question))
    return historyRows(owner, "AND seq>? AND json_extract(body,'$.role')='CHECKPOINT' ORDER BY seq", anchor)
        .map { it.message }.rewindMarker()
}

internal fun Connection.regenerationQuestion(owner: String, run: String) = query(
    "SELECT question FROM chat_history_version WHERE owner=? AND id=? AND state='draft'", owner, run,
) { it.getString(1) }.singleOrNull()

internal fun Connection.draftQuestion(owner: String, run: String): String? = query(
    """SELECT coalesce(json_extract(m.body,'$.content'),json_extract(q.body,'$.content'))
        FROM chat_history_version v JOIN messages q ON q.owner=v.owner AND q.id=v.question AND q.journal=''
        LEFT JOIN messages m ON m.owner=v.owner AND m.journal=? AND m.seq=1 AND json_extract(m.body,'$.role')='USER'
        WHERE v.owner=? AND v.id=? AND v.state='draft'""", versionJournal(run), owner, run,
) { it.getString(1) }.singleOrNull()

private fun Connection.insertVersionQuestion(owner: String, journal: String, question: AgentMessage) {
    val snapshot = AgentMessage(role = MessageRole.USER, content = question.content, createdAt = question.createdAt)
    change("INSERT INTO messages(owner,journal,seq,id,body) VALUES (?,?,1,?,?)", owner, journal, snapshot.id,
        HostWire.json.encodeToString(snapshot))
}

internal fun Connection.stageEditedQuestion(owner: String, run: String, question: AgentMessage) =
    insertVersionQuestion(owner, versionJournal(run), question)

/** Existing committed question and answer survive cancellation, restart or failure. */
internal fun Connection.finishRegeneration(owner: String, run: String, question: String, succeeded: Boolean) {
    val draftJournal = versionJournal(run)
    val candidate = versionRows(owner, run)
    if (!succeeded) {
        if (!candidate.containsInterruptedAttempt()) {
            update("DELETE FROM messages WHERE owner=? AND journal=?", owner, draftJournal)
            change("DELETE FROM chat_history_version WHERE owner=? AND id=? AND state='draft'", owner, run)
        } else change("UPDATE chat_history_version SET state='interrupted' WHERE owner=? AND id=? AND state='draft'", owner, run)
        return
    }
    val edited = candidate.firstOrNull()?.takeIf { it.role == MessageRole.USER }
    val old = historyRows(owner, "AND id=?", question).single()
    val anchor = old.sequence
    val oldAnswer = historyRows(owner, "AND seq>? ORDER BY seq", anchor)
    val hasOldAnswer = oldAnswer.map { it.message }.containsArchivedWork()
    com.henry.dalapp.agent.TurnConclusion(if (edited == null) candidate else candidate.drop(1)).requireReplacement()
    if (edited != null) {
        // Versions made before this edit share the current question unless they already carry a snapshot.
        val previous = query("""SELECT v.id FROM chat_history_version v
            JOIN messages m ON m.owner=v.owner AND m.journal=? || v.id AND m.seq=1
            WHERE v.owner=? AND v.question=? AND v.state<>'draft' AND json_extract(m.body,'$.role')<>'USER'""",
            HISTORY_VERSION_PREFIX, owner, question) { it.getString(1) }
        for (version in previous) {
            val journal = versionJournal(version)
            update("UPDATE messages SET seq=-seq WHERE owner=? AND journal=?", owner, journal)
            update("UPDATE messages SET seq=1-seq WHERE owner=? AND journal=?", owner, journal)
            insertVersionQuestion(owner, journal, old.message)
        }
        change("DELETE FROM messages WHERE owner=? AND journal=? AND id=?", owner, draftJournal, edited.id)
        change("UPDATE messages SET body=? WHERE owner=? AND id=? AND journal=''",
            HostWire.json.encodeToString(old.message.copy(content = edited.content, translation = null)), owner, question)
    }
    if (hasOldAnswer || edited != null) {
        val archived = UUID.randomUUID().toString()
        val journal = versionJournal(archived)
        change("UPDATE chat_history_version SET id=?, state='archived' WHERE owner=? AND id=? AND state='draft'", archived, owner, run)
        if (edited != null) insertVersionQuestion(owner, journal, old.message)
        if (hasOldAnswer) update("UPDATE messages SET journal=?,seq=seq-? WHERE owner=? AND journal='' AND seq>?",
            journal, anchor - if (edited == null) 0 else 1, owner, anchor)
    } else change("DELETE FROM chat_history_version WHERE owner=? AND id=? AND state='draft'", owner, run)
    if (!hasOldAnswer) for (row in oldAnswer) removeHistoryRow(owner, row.message.id)
    update("UPDATE messages SET journal='',seq=seq+? WHERE owner=? AND journal=?",
        anchor - if (edited == null) 0 else 1, owner, draftJournal)
    bumpHistory(owner)
}

private fun Connection.removeHistoryRow(owner: String, id: String) {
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
        for (row in domain.drop(index + 1).takeWhile { it.role != MessageRole.USER }) {
            if (row.recovery != null) change("UPDATE messages SET body=? WHERE owner=? AND id=?",
                HostWire.json.encodeToString(row.copy(recovery = null)), owner, row.id)
        }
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
    for (row in removed) removeHistoryRow(owner, row.message.id)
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
        source.mediaDescriptor) { true }.isNotEmpty()
}

internal fun ServerStore.regenerationHistory(owner: String, run: String): List<AgentMessage>? = readHistory {
    val anchor = regenerationQuestion(owner, run)?.let { historySequence(owner, it) } ?: return@readHistory null
    val history = historyRows(owner, "AND seq<=? ORDER BY seq", anchor).map { it.message }
    val (input, rows) = history.withEditedQuestion(versionRows(owner, run))
    input + rows
}