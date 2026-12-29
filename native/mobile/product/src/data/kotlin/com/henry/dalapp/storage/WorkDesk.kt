package com.henry.dalapp.storage

import com.henry.dalapp.agent.AgentMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

// The same millisecond can be both the record's actual creation time and
// the serializer's computed default. Persist it (and every other fact) explicitly.
internal val storedMessage = Json { encodeDefaults = true }

class DeviceEngine(val mail: DeviceMail, val jobs: WorkDesk, val agent: TurnBridge)

@Serializable
data class WorkThread(
    val id: String, val owner: String, val issuer: String, val handoff: String?,
    val title: String, val state: String, val run: String, val binding: Long, val updated: Long,
) {
    val active get() = state in setOf("running", "approval", "stopping")
}

@Serializable
data class WorkEntry(val job: String, val position: Long, val message: AgentMessage, val assigned: Boolean)

enum class WorkSignal { APPROVAL, RESUME, STOP, SUCCESS, FAILURE, STOPPED, INTERRUPTED }

/** One bridge for the assistant's tools, interactive work pages and the Android effect host. */
class WorkDesk(private val call:suspend (String, JsonObject) -> JsonElement) {
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()

    private suspend fun operation(owner: String, op: String, block: JsonObjectBuilder.()->Unit = {}) =
        call(owner, buildJsonObject { put("op", op); block() })
    private suspend fun change(owner: String, op: String, block: JsonObjectBuilder.()->Unit = {}) =
        operation(owner, op, block).also { revision.update { n -> n + 1 } }

    private fun JsonObjectBuilder.lease(job: WorkThread) { put("id", job.id); put("run", job.run) }

    suspend fun start(owner: ConversationSummary, title: String, question: AgentMessage): WorkThread =
        Json.decodeFromJsonElement(change(owner.id,"start") {
            put("title",title); put("question",storedMessage.encodeToJsonElement(question)); put("binding",owner.modelRevision)
            question.delegationSource?.let { source ->
                putJsonObject("origin") { put("assistant", source.assistantId); put("handoff",source.delegationId) }
            }
        })

    suspend fun follow(job: WorkThread, owner: ConversationSummary, question: AgentMessage, fromEditor: Boolean = false): WorkThread {
        require(job.owner == owner.id)
        return Json.decodeFromJsonElement(change(owner.id,"follow") {
            put("id",job.id); put("previous",job.run); put("from_editor", fromEditor); put("binding",owner.modelRevision)
            put("question",storedMessage.encodeToJsonElement(question))
        })
    }

    suspend fun received(job: WorkThread, message: String): Boolean =
        operation(job.owner, "received") {
            put("id", job.id)
            put("message", message)
        }.jsonPrimitive.boolean

    suspend fun list(owner: String, pendingOnly: Boolean = false): List<WorkThread> = buildList<WorkThread> {
        while (true) {
            val rows = operation(owner, "list") {
                this@buildList.lastOrNull()?.let { put("after", it.updated) }
                if (pendingOnly) put("pending_only", true)
            }.jsonArray
            if (rows.isEmpty()) break
            for (row in rows) add(Json.decodeFromJsonElement<WorkThread>(row))
        }
    }

    suspend fun read(job: WorkThread, after: Long=0, context: Boolean=false): List<WorkEntry> = buildList<WorkEntry> {
        while (true) {
            val cursor = lastOrNull()?.position ?: after
            val rows = operation(job.owner,"transcript") {
                put("id",job.id); put("after",cursor)
                if (context) put("context",job.run)
            }.jsonArray
            if (rows.isEmpty()) break
            for (row in rows) add(Json.decodeFromJsonElement<WorkEntry>(row))
        }
    }

    suspend fun search(owner: String, query: String, before: Long?=null): List<WorkEntry> =
        Json.decodeFromJsonElement(operation(owner,"search") {
            put("text",query)
            if (before!=null) put("before",before)
        })

    suspend fun record(job: WorkThread, message: AgentMessage, reviewed: Set<String> = emptySet(), draft: Boolean=false) {
        operation(job.owner,"record") {
            lease(job)
            put("message",storedMessage.encodeToJsonElement(message)); put("draft",draft)
            if (reviewed.isNotEmpty()) put("reviewed",Json.encodeToJsonElement(reviewed))
        }
        if (!draft) revision.update { it + 1 }
    }

    suspend fun input(job: WorkThread, message: AgentMessage) {
        change(job.owner,"input") { lease(job); put("message",storedMessage.encodeToJsonElement(message)) }
    }

    suspend fun signal(job: WorkThread, signal: WorkSignal): WorkThread =
        Json.decodeFromJsonElement(change(job.owner,"signal") { lease(job); put("signal",signal.name.lowercase()) })

    @Serializable
    data class Editor(val text: String = "", val files: List<com.henry.dalapp.agent.MessageAttachment> = emptyList(),
        val receipts: List<String> = emptyList())

    suspend fun editor(job: WorkThread): Editor = Json.decodeFromJsonElement(
        operation(job.owner, "editor") { put("id", job.id) })

    suspend fun edit(job: WorkThread, draft: LocalDraft, receipt: String? = null) {
        check(draft.owner == job.id)
        operation(job.owner, "edit") {
            put("id", job.id); put("text", draft.text)
            put("files", storedMessage.encodeToJsonElement(draft.attachments))
            if (receipt != null) put("receipt", receipt)
        }
    }

    suspend fun files(owner: String, job: String? = null): Set<String> =
        Json.decodeFromJsonElement(operation(owner, "attachments") { if (job != null) put("id", job) })

    suspend fun remove(job: WorkThread) { change(job.owner,"remove") { lease(job) } }
    suspend fun retire(owner: String) { change(owner,"retire") }
}
