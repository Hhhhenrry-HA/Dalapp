package com.henry.dalapp.storage

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import com.henry.dalapp.session.resolvePreset
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Only the process-wide owner of the local assistant lane can start or control a turn. */
interface PhoneTurns {
    fun live(owner: String, client: String, decisions: Boolean): Flow<PhoneProgress?>
    suspend fun send(question: PhoneQuestion): HostReply
    suspend fun control(client: String, request: HostRequest): HostReply
}

/** The live text is ephemeral. It never advances the Room cursor or exposes reasoning or tools. */
class PhoneProgress(val run: HostRun, streaming: AgentMessage? = null) {
    internal val draft = streaming?.takeIf {
        run.id.isNotEmpty() && run.status == "RUNNING" && it.isStreaming && it.role == MessageRole.ASSISTANT &&
            !it.privateToTurn && !it.isError && !it.requiresReview && it.delegationSource == null && !it.isDelegationEvent &&
            it.toolCalls.isEmpty() && it.expression == null && it.content.isNotBlank() && it.content.length <= 128 * 1024
    }?.let { AgentMessage(contentDigest(it.id), MessageRole.ASSISTANT, it.content, createdAt = it.createdAt, isStreaming = true) }
}

class PhoneOrigin internal constructor(val client: String, val run: String)

class PhoneQuestion internal constructor(
    val origin: PhoneOrigin,
    val owner: ConversationSummary,
    val settings: AppSettings,
    val profiles: List<ProviderProfile>,
    val preset: ModelPreset,
    val message: AgentMessage,
    private val lease: PhoneLease,
    private val repo: DalappRepository,
) {
    /** Recheck after acquiring the real owner's lane, and again after any suspended preparation. */
    suspend fun checkAccess(): HostReply = lease.admit { HostReply(true) }
    suspend fun commit(enriched: AgentMessage, tail: String?, checkpoint: DalappRepository.PendingSummary?): HostReply = lease.admit {
        require(enriched == message.copy(conversationNotice = enriched.conversationNotice))
        if (!repo.savePhoneQuestion(this, checkNotNull(lease.resident), enriched, tail, checkpoint)) HostReply(false, "STALE")
        else HostReply(true, run = HostRun(origin.run, "RUNNING"))
    }

    internal fun current(record: ConversationSummary, now: AppSettings, available: List<ProviderProfile>): Boolean =
        record.copy(updatedAt = owner.updatedAt) == owner && now.compactionPolicy == settings.compactionPolicy &&
            record.resolvePreset(available.flatMap { it.toPresets() }, now.defaultPresetId) == preset &&
            now.summaryPreset(preset, available) == settings.summaryPreset(preset, profiles)
}

/** The committed question itself is the receipt. Do not create a second history, persist pending
 * requests or let an untrusted client choose a primary key in the phone's global messages table. */
internal fun phoneQuestionId(client: String, owner: String, run: String): String {
    val hash = MessageDigest.getInstance("SHA-256").digest("phone:$client:$owner:$run".encodeToByteArray())
    val bytes = ByteBuffer.wrap(hash)
    return UUID(bytes.long, bytes.long).toString()
}

internal class PhoneChats(private val repo: DalappRepository, private val turns: PhoneTurns) {
    private val histories = ConcurrentHashMap<String, PhoneHistory>()
    private val incarnation = UUID.randomUUID().toString()

    /** A fresh opaque grant changes with the selected service. No unsalted credential digest,
     * endpoint, original profile, other available models or summary model is returned. */
    private inner class Catalog(val settings: AppSettings, val profiles: List<ProviderProfile>) {
        private val presets = profiles.flatMap { it.toPresets() }
        fun selected(owner: ConversationSummary): ModelPreset? {
            val id = owner.resolvePreset(presets, settings.defaultPresetId)?.id ?: return null
            return presets.singleOrNull { it.id == id }?.takeIf { it.model.isNotBlank() }
        }
        val selectable get() = presets.groupBy { it.id }.values.mapNotNull { matches ->
            matches.singleOrNull()?.takeIf { it.id.isNotBlank() && it.model.isNotBlank() }
        }
        fun display(preset: ModelPreset): DesktopModel {
            val summary = settings.summaryPreset(preset, profiles)
            val key = contentDigest(incarnation + HostWire.json.encodeToString(preset) + HostWire.json.encodeToString(summary) +
                HostWire.json.encodeToString(settings.compactionPolicy))
            return DesktopModel(preset.id, preset.name, "", HostModelGrant(key, 1))
        }
    }
    private suspend fun catalog() = Catalog(repo.preferences.settings.first(), repo.getProviderProfiles())

    private suspend fun view(record: ConversationSummary, rights: ClientRights, run: HostRun?, catalog: Catalog? = null): HostAssistant {
        val model = if (rights.send) record.presetId ?: (catalog ?: catalog()).selected(record)?.id.orEmpty() else ""
        return HostAssistant(record.id, record.title, model, record.approvalMode, active = run, revision = record.updatedAt)
    }

    private suspend fun roster(grant: PhoneLease, request: HostRequest): HostReply {
        val chat = catalog()
        val allowed = repo.observeConversations().first().filter { it.isAssistant && it.id in grant.assistants }.sortedBy { it.id }
        val previews = if (allowed.isEmpty()) emptyMap() else repo.observeChatPreviews().first()
        val owners = allowed.map { owner ->
            val run = turns.live(owner.id, grant.client, false).first()?.run
            val preview = previews[owner.id]?.takeIf { it.kind == PreviewKind.TEXT }?.let {
                ChatPreview(contentDigest(it.id), it.createdAt, it.text, it.kind, incoming = 0)
            }
            view(owner, grant.assistants.getValue(owner.id), run, chat).copy(preview = preview)
        }
        val models = if (grant.invitation == null) chat.selectable.map { preset ->
            val provider = chat.profiles.singleOrNull { it.id == preset.providerProfileId }
            chat.display(preset).copy(provider = provider?.effectiveName().orEmpty())
        } else allowed.filter { grant.assistants.getValue(it.id).send }.mapNotNull { chat.selected(it) }
            .distinctBy { it.id }.map { chat.display(it) }
        val token = contentDigest(HostWire.json.encodeToString(owners))
        return HostReply(true, assistants = if (token == request.changeToken) emptyList() else owners,
            desktopServices = DesktopServices(models, null, null, emptyList(), 0, 0), changeToken = token,
            clientGrant = grant.invitation?.copy(assistants = grant.assistants.filterKeys { id -> owners.any { it.id == id } }))
    }

    private suspend fun chat(grant: PhoneLease, request: HostRequest, history: PhoneHistory): HostReply {
        val owner = request.assistantId
        val rights = grant.assistants.getValue(owner)
        val profile = repo.observeConversations().map { friends -> friends.singleOrNull { it.isAssistant && it.id == owner } }
            .distinctUntilChanged()
        val snapshots = combine(repo.observeMessages(owner).map { phoneRows(it) }, turns.live(owner, grant.client, rights.approve),
            profile) { rows, progress, record ->
            if (record == null) return@combine HostReply(false, "NOT_FOUND")
            history.page(request, view(record, rights, progress?.run), rows, progress?.draft)
        }
        val wait = request.waitMillis
        if (wait !in 1..HostWire.MAX_WAIT_MILLIS || request.after == null || request.changeToken.isEmpty()) return snapshots.first()
        var latest: HostReply? = null
        return withTimeoutOrNull(wait.toLong()) {
            snapshots.first { reply ->
                latest = reply
                !reply.ok || reply.changeToken != request.changeToken || reply.messages.isNotEmpty()
            }
        } ?: latest ?: snapshots.first()
    }

    suspend fun select(lease: PhoneLease, request: HostRequest, generation: com.henry.dalapp.session.GenerationState): HostReply {
        if (lease.invitation != null || request.action != HOST_SELECT_MODEL) return HostReply(false, "FORBIDDEN")
        val id = request.assistantId
        val release = generation.tryAcquireChatOperation(id) ?: return HostReply(false, "BUSY")
        try {
            val owner = repo.getConversation(id)?.takeIf { it.isAssistant } ?: return HostReply(false, "NOT_FOUND")
            val catalog = catalog()
            val preset = catalog.selectable.singleOrNull { it.id == request.modelId } ?: return HostReply(false, "MODEL_UNAVAILABLE")
            if (owner.updatedAt + 1 != request.revision || catalog.display(preset).grant != request.modelGrant)
                return HostReply(false, "STALE")
            return lease.admit {
                if (!repo.selectAssistantModel(owner, preset)) return@admit HostReply(false, "STALE")
                val saved = repo.getConversation(id)?.takeIf {
                    it.isAssistant && it.id == owner.id && it.updatedAt > owner.updatedAt && it.presetId == preset.id
                }
                    ?: return@admit HostReply(false, "STALE")
                HostReply(true, assistants = listOf(view(saved, lease.assistants.getValue(id), null, catalog)))
            }
        } finally { release() }
    }

    suspend fun request(lease: PhoneLease, request: HostRequest): HostReply {
        val grant = lease
        if (request.action == "list") return roster(grant, request)
        val owner = request.assistantId
        val history = histories.computeIfAbsent(owner) { PhoneHistory() }
        if (request.action == "chat") return chat(grant, request, history)
        if (request.runId.length != 36 || runCatching { UUID.fromString(request.runId).toString() }.getOrNull() != request.runId)
            return HostReply(false, "INVALID")
        if (request.action == "stop" || request.action == "approve") return lease.admit { turns.control(grant.client, request) }
        if (request.action != "send" && request.action != "run") return HostReply(false, "FORBIDDEN")
        val id = phoneQuestionId(grant.client, owner, request.runId)
        val question = repo.phoneReceipt(owner, id)
        if (question != null) {
            if (request.action == "send" && question != request.text.trim()) return HostReply(false, "STALE")
            // Only attest to admission. A saved question is not evidence of a successful answer.
            return HostReply(true, run = HostRun(request.runId, "ACCEPTED"))
        }
        if (request.action == "run") {
            val live = turns.live(owner, grant.client, false).first()?.run?.takeIf { it.id == request.runId }
            return if (live == null) HostReply(false, "NOT_FOUND") else HostReply(true, run = live)
        }
        if (request.text.isBlank() || request.text.length > HostWire.MAX_CHAT_CHARS || request.attachments.isNotEmpty())
            return HostReply(false, "INVALID")
        val assistant = repo.getConversation(owner)?.takeIf { it.isAssistant } ?: return HostReply(false, "NOT_FOUND")
        val chat = catalog()
        val preset = chat.selected(assistant) ?: return HostReply(false, "MODEL_UNAVAILABLE")
        if (request.modelId != preset.id || request.modelGrant != chat.display(preset).grant || request.compaction != null ||
            request.mode != assistant.approvalMode || request.revision != assistant.updatedAt ||
            request.history?.epoch != history.observe(phoneRows(repo.getMessages(owner)))) return HostReply(false, "STALE")
        val incoming = PhoneQuestion(PhoneOrigin(grant.client, request.runId), assistant, chat.settings, chat.profiles, preset,
            AgentMessage(id = id, role = MessageRole.USER, content = request.text.trim()), lease, repo)
        return turns.send(incoming)
    }
}
