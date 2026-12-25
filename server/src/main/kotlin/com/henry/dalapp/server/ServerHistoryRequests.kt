package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReplyContinuation
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.host.HostHistoryReply
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.server.ServerEngine.Companion.error
import java.security.MessageDigest
import java.util.Base64

/** Ordinary private chat only. Writes are admitted under the same assistant lane as sends and tasks. */
internal class ServerHistoryRequests(private val id: String, private val store: ServerStore) {
    fun metadata(messages: List<AgentMessage> = emptyList(), activeRun: String? = null): HostHistoryReply = store.readHistory {
        val candidate = historyCandidate(id)
        val questions = (messages.filter { it.role == MessageRole.USER }.map { it.id } + listOfNotNull(candidate?.question?.id)).distinct()
        val tail = historyTail(id)
        HostHistoryReply(historyEpoch(id), replaceableQuestion = candidate?.question?.id, versionQuestions = questions.filter { question ->
            historyVersions(id, question, Long.MAX_VALUE).isNotEmpty()
        }, tail = tail, continuableQuestion = candidate?.takeIf { it.continuation != null }?.question?.id,
            hasToolActivity = candidate?.hasToolActivity == true, continuationVersion = candidate?.continuationVersion,
            candidateNotice = candidate?.candidateNotice, draftQuestion = activeRun?.let { draftQuestion(id, it) })
    }

    fun search(req: HostRequest): HostReply {
        val address = req.history ?: return error("INVALID")
        val text = address.query.trim()
        val before = req.before ?: Long.MAX_VALUE
        if (text.length !in 1..512 || before < 1 || req.after != null) return error("INVALID")
        return store.readHistory {
            if (query("SELECT 1 FROM assistants WHERE id=? AND profile IS NOT NULL", id) { true }.isEmpty()) return@readHistory error("NOT_FOUND")
            val epoch = historyEpoch(id)
            if (address.epoch.isNotEmpty() && address.epoch != epoch) return@readHistory error("CURSOR_INVALID")
            val (hits, more) = searchChatHistory(id, text, before)
            HostReply(true, history = HostHistoryReply(epoch, hits = hits, moreHits = more))
        }
    }

    fun request(current: HostAssistant, req: HostRequest, token: String,
        launch: (AgentMessage, HistoryOperation, ReplyContinuation?) -> HostReply, changed: () -> Unit): HostReply {
        val address = req.history ?: return error("INVALID")
        val clear = req.action == HostHistoryActions.CLEAR ||
            (req.action == HostHistoryActions.DELETE_RECEIPT && address.messageId.isEmpty())
        val target = if (clear) address.expectedTail else address.messageId
        if (target.length !in 1..160 || target.any(Char::isISOControl) || (clear && address.messageId.isNotEmpty()) ||
            address.expectedTail.length > 160 || address.epoch.length > 40 || req.waitMillis != 0) return error("INVALID")
        val epoch = store.readHistory { historyEpoch(id) }
        val text = req.text.trim()
        // The stable question may be edited again; a receipt must still identify exactly what was admitted.
        val editDigest = if (req.action == HostHistoryActions.RESUBMIT && text.length <= com.henry.dalapp.host.HostWire.MAX_CHAT_CHARS)
            Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())) else ""
        val variant = when (req.action) {
            HostHistoryActions.RESUBMIT -> editDigest
            HostHistoryActions.CONTINUE -> address.versionId
            else -> ""
        }
        val op = HistoryOperation(req.action, target, address.epoch, address.expectedTail, variant)
        when (req.action) {
            HostHistoryActions.DELETE_RECEIPT -> {
                if (!validUuid(req.runId) || address.epoch.isBlank()) return error("INVALID")
                val previous = store.readHistory { historyOperation(id, req.runId) } ?: return error("NOT_FOUND")
                if (previous != op.copy(action = if (clear) HostHistoryActions.CLEAR else HostHistoryActions.DELETE)) return error("INVALID")
                return HostReply(true, history = HostHistoryReply(epoch))
            }
            HostHistoryActions.LOCATE -> {
                val sequence = store.readHistory { historySequence(id, address.messageId) } ?: return error("NOT_FOUND")
                val page = store.page(id, null, sequence + 1, store.tail(id))
                return HostReply(true, assistants = listOf(current), messages = page.rows, firstSequence = page.first,
                    lastSequence = page.last, hasEarlier = page.earlier, hasLater = page.later, changeToken = token,
                    history = metadata(page.rows))
            }
            HostHistoryActions.VERSIONS -> {
                if (req.before?.let { it < 1 } == true || req.after != null) return error("CURSOR_INVALID")
                if (store.readHistory { historySequence(id, address.messageId) } == null) return error("NOT_FOUND")
                val versions = store.readHistory { historyVersions(id, address.messageId, req.before ?: Long.MAX_VALUE) }
                return HostReply(true, history = HostHistoryReply(epoch, versions = versions))
            }
            HostHistoryActions.VERSION -> {
                if (req.before != null) return error("CURSOR_INVALID")
                if (!validUuid(address.versionId)) return error("INVALID")
                if (!store.readHistory { hasHistoryVersion(id, address.messageId, address.versionId) }) return error("NOT_FOUND")
                val journal = versionJournal(address.versionId)
                val last = store.tail(id, journal)
                val after = req.after ?: 0
                if (after !in 0..last) return error("CURSOR_INVALID")
                val page = store.page(id, after, null, last, journal)
                return HostReply(true, messages = page.rows, firstSequence = page.first, lastSequence = page.last,
                    hasEarlier = page.earlier, hasLater = page.later, history = HostHistoryReply(epoch))
            }
        }
        if (req.action !in setOf(HostHistoryActions.CLEAR, HostHistoryActions.DELETE, HostHistoryActions.RESUBMIT,
                HostHistoryActions.REGENERATE, HostHistoryActions.CONTINUE) ||
            !validUuid(req.runId) || address.epoch.isBlank() || req.upload != null || req.attachments.isNotEmpty() ||
            req.task != null || req.delegationTitle.isNotEmpty()) return error("INVALID")
        if (!clear && req.action != HostHistoryActions.DELETE && address.expectedTail.isBlank()) return error("INVALID")
        if (req.action == HostHistoryActions.RESUBMIT) {
            if (editDigest.isEmpty()) return error("INVALID")
        } else if (req.text.isNotEmpty()) return error("INVALID")
        if (req.action == HostHistoryActions.CONTINUE) {
            if (address.versionId.isNotEmpty() && !validUuid(address.versionId)) return error("INVALID")
        } else if (address.versionId.isNotEmpty()) return error("INVALID")
        store.readHistory { historyOperation(id, req.runId) }?.let { previous ->
            if (previous != op) return error("INVALID")
            if (clear || req.action == HostHistoryActions.DELETE) return HostReply(true, history = metadata())
            val run = store.runState(id, req.runId) ?: return error("NOT_FOUND")
            return HostReply(true, run = current.active?.takeIf { it.id == req.runId } ?: run)
        }
        if (store.runState(id, req.runId) != null || store.groupKey(id, req.runId) != null) return error("INVALID")
        if (current.active != null) return error("BUSY")
        if (epoch != address.epoch) return error("STALE")
        if (clear) {
            if (current.pendingContinuations != 0) return error("DELEGATION_PENDING")
            when (store.writeHistory { clearPrivateHistory(id, req.runId, op) }) {
                ClearHistoryResult.STALE -> return error("STALE")
                ClearHistoryResult.BUSY -> return error("BUSY")
                ClearHistoryResult.CLEARED -> Unit
            }
            changed()
            return HostReply(true, history = metadata())
        }
        if (req.action == HostHistoryActions.DELETE) {
            val deleted = store.writeHistory {
                if (!deletePrivateMessage(id, address.messageId)) return@writeHistory false
                recordHistoryOperation(id, req.runId, op)
                true
            }
            if (!deleted) return error("NOT_FOUND")
            changed()
            return HostReply(true, history = metadata())
        }
        if (current.modelId != req.modelId || current.mode != req.mode) return error("STALE")
        val candidate = store.readHistory { historyCandidate(id) } ?: return error("STALE")
        val original = candidate.question
        if (original.id != address.messageId || candidate.tail != address.expectedTail) return error("STALE")
        if (!store.readHistory { ownsHistoryMedia(id, original) }) return error("FILE_UNAVAILABLE")
        val continuation = if (req.action == HostHistoryActions.CONTINUE) {
            if (candidate.continuationVersion.orEmpty() != address.versionId) return error("STALE")
            candidate.continuation ?: return error("STALE")
        } else null
        val question = if (req.action == HostHistoryActions.RESUBMIT && text != original.content) {
            if (text.isEmpty() && original.attachments.isEmpty()) return error("INVALID")
            original.copy(content = text, translation = null)
        } else original
        return launch(question, op, continuation)
    }
}
