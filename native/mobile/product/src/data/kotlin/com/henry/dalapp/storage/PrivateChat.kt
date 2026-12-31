package com.henry.dalapp.storage

import com.henry.dalapp.agent.*
import com.henry.dalapp.mobile.HomeFailure
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

/** One screen snapshot. A delayed click must never borrow a newer selection or history. */
data class ChatStamp(val owner: String, val selection: Long, val policy: Long, val history: Long)
data class PrivateTurn(
    val seq: Long,
    val root: Long?,
    val version: Long?,
    val phase: String?,
    val pinned: Boolean,
    val forwarded: Boolean,
    val audience: JsonElement?,
    val hasHandoffs: Boolean,
    val wroteFiles: Boolean,
    val lines: List<AgentMessage>,
    val exports: List<MessageAttachment>,
    val topicAfter: Boolean,
    val historyDetails: JsonArray? = null,
)
data class ChatPage(
    val stamp: ChatStamp,
    val turns: List<PrivateTurn>,
    val next: JsonObject?,
    val checkpoint: JsonObject?,
    val latest: Long?,
    val readMark: Long?,
    val replaceable: Long?,
    val canCompact: Boolean,
)

data class WorkHead(
    val owner: String,
    val id: Long,
    val address: String,
    val run: Long,
    val title: String,
    val phase: String,
    val active: Boolean,
    val approval: Boolean,
    val handoff: Long?,
    val issuer: String?,
)
data class WorkPage(
    val work: WorkHead,
    val selection: Long,
    val policy: Long,
    val turns: List<PrivateTurn>,
    val next: Long?,
    val latest: Long,
    val checkpoint: JsonObject?,
    val canCompact: Boolean,
)

data class TurnRef(val owner: String, val run: Long, val thread: Long? = null)
data class JournalPosition(val batch: Long?, val input: Long?)
@kotlinx.serialization.Serializable
data class RequestFailure(
    val model: String, val summary: Boolean, val status: Int?, val error: String?, val rejection: String?,
)
data class ReplyFrame(
    val ref: TurnRef,
    val phase: String,
    val active: Boolean,
    val compacting: Boolean,
    val position: JournalPosition,
    val draft: AgentMessage?,
    val review: String?,
    val inputToken: String?,
    val delegation: JsonObject?,
    val resumeStep: String?,
    val receipt: Unresolved?,
    val failure: RequestFailure? = null,
    val summaryPending: Boolean = false,
    val issueId: String? = null,
    val issueDismissed: Boolean = false,
)

class PrivateChat(private val call: suspend (String, String, JsonObjectBuilder.() -> Unit) -> JsonElement) {
    internal companion object {
        const val POST_LOCAL = "post_local"
        const val TRANSLATE = "translate_message"
    }

    suspend fun translate(stamp: ChatStamp, turn: PrivateTurn, key: String): MessageTranslation =
        Json.decodeFromJsonElement(call(stamp.owner, TRANSLATE) {
            putJsonObject("input") {
                put("seq", turn.seq); put("version", turn.version)
                put("selection", stamp.selection); put("line", key)
            }
        })

    suspend fun page(owner: String, search: String = "", after: JsonObject? = null, limit: Int = 32): ChatPage {
        val page = call(owner, "timeline") {
            put("limit", limit)
            if (search.isNotEmpty()) put("search", search)
            after?.let { put("after", it) }
        }.jsonObject
        return page.decodePage(owner)
    }

    suspend fun locate(stamp: ChatStamp, seq: Long, limit: Int = 32): ChatPage = call(stamp.owner, "locate_turn") {
        put("seq", seq)
        put("revision", stamp.history)
        put("limit", limit)
    }.jsonObject.decodePage(stamp.owner)

    private fun JsonObject.decodePage(owner: String): ChatPage {
        val page = this
        val topics = page["topics"]?.jsonArray?.map { it.jsonPrimitive.long }?.toSet().orEmpty()
        return ChatPage(
            ChatStamp(owner, page.long("selection"), page.long("policy"), page.long("revision")),
            page.getValue("turns").jsonArray.map { it.jsonObject.turn(topics) },
            page.objectOrNull("next"),
            page.objectOrNull("checkpoint"),
            page.getValue("latest").jsonPrimitive.longOrNull,
            page.getValue("read_mark").jsonPrimitive.longOrNull,
            page.getValue("replaceable").jsonPrimitive.longOrNull,
            page.flag("can_compact"),
        )
    }

    private fun JsonObjectBuilder.seen(stamp: ChatStamp, settings: CompressionPreference) {
        put("selection", stamp.selection)
        put("policy", stamp.policy)
        put("history", stamp.history)
        compaction(settings)
    }

    private fun JsonObjectBuilder.compaction(settings: CompressionPreference) {
        put("compaction", ResidentJson.encodeToJsonElement(settings))
    }

    /** 'saved' is sent only once the device owns the message, including
     * admission failures which the owner can explicitly retry. */
    suspend fun post(
        stamp: ChatStamp, work: WorkPage?, during: ReplyFrame?, intent: MailIntent,
        settings: CompressionPreference, saved: () -> Unit = {}
    ): Long {
        val result = call(stamp.owner, POST_LOCAL) {
            putJsonObject("post") {
                put("address", intent.address)
                putJsonObject("attempt") {
                    when (intent) {
                        is MailIntent.Send -> {
                            put("kind", "new")
                            put("packet", ResidentJson.encodeToString(intent.letter))
                        }
                        is MailIntent.Retry -> {
                            put("kind", "retry")
                            put("id", intent.item.id)
                            put("revision", intent.item.revision)
                        }
                    }
                }
                putJsonObject("to") {
                    if (during != null) {
                        put("kind", "during")
                        put("run", during.ref.run)
                        during.ref.thread?.let { put("thread", it) }
                        put("token", checkNotNull(during.inputToken))
                    } else {
                        if (work != null) {
                            put("kind", "work")
                            put("thread", work.work.id)
                            put("expected", work.work.run)
                        } else {
                            put("kind", "private")
                            put("history", stamp.history)
                        }
                        put("policy", stamp.policy)
                        compaction(settings)
                    }
                }
            }
        }.jsonObject
        saved()
        result["failed"]?.let { throw HomeFailure(it.jsonPrimitive.content) }
        return result.long("run")
    }

    suspend fun works(owner: String, before: Long? = null, limit: Int = 32): List<WorkHead> = call(owner, "work_list") {
        put("limit", limit)
        before?.let { put("before", it) }
    }.jsonArray.map { it.jsonObject.workHead() }

    internal fun delegations(owner: String, source: Long) = flow {
        do {
            val panel = call(owner, "delegation_panel") { put("source", source) }.jsonObject
            emit(panel)
            val live = panel.flag("live")
            if (live) delay(800)
        } while (live)
    }.distinctUntilChanged()

    suspend fun work(owner: String, id: Long, before: Long? = null, limit: Int = 32): WorkPage =
        call(owner, "work_page") {
            put("id", id)
            put("limit", limit)
            before?.let { put("before", it) }
        }.jsonObject.decodeWork()

    suspend fun locateWork(owner: String, id: Long, seq: Long, limit: Int = 32): WorkPage =
        call(owner, "locate_work") {
            put("id", id)
            put("seq", seq)
            put("limit", limit)
        }.jsonObject.decodeWork()

    private fun JsonObject.decodeWork(): WorkPage {
        val page = this
        return WorkPage(
            page.getValue("work").jsonObject.workHead(),
            page.long("selection"),
            page.long("policy"),
            page.getValue("turns").jsonArray.map { it.jsonObject.turn() },
            page.getValue("next").jsonPrimitive.longOrNull,
            page.long("latest"),
            page.objectOrNull("checkpoint"),
            page.flag("can_compact"),
        )
    }

    suspend fun follow(page: WorkPage, request: String, text: String, settings: CompressionPreference): Long = call(page.work.owner, "continue_work") {
        putJsonObject("input") {
            put("id", page.work.id)
            put("expected", page.work.run)
            put("selection", page.selection)
            put("policy", page.policy)
            put("request", request)
            put("text", text)
            compaction(settings)
        }
    }.jsonPrimitive.long

    suspend fun lookup(work: WorkHead, request: String): Long = call(work.owner, "lookup_work") {
        put("id", work.id)
        put("request", request)
    }.jsonPrimitive.long

    suspend fun remove(work: WorkHead) {
        call(work.owner, "delete_work") {
            put("id", work.id)
            put("expected", work.run)
        }
    }

    suspend fun send(stamp: ChatStamp, request: String, text: String, settings: CompressionPreference): Long = call(stamp.owner, "send") {
        put("request", request)
        put("text", text)
        seen(stamp, settings)
    }.jsonObject.getValue("Admitted").jsonObject.long("run")

    suspend fun status(owner: String, run: Long) = call(owner, "run") { put("run", run) }.jsonObject

    suspend fun dismissIssue(ref: TurnRef, issue: String) {
        call(ref.owner, "dismiss_turn_issue") {
            put("run", ref.run)
            ref.thread?.let { put("thread", it) }
            put("issue", issue)
        }
    }

    /** One subscription for a visible run. Leaving it never stops the worker.
     * Fetch committed lines on journal changes and once when the stream ends. */
    fun frames(ref: TurnRef): Flow<ReplyFrame> = flow {
        val opened = System.currentTimeMillis()
        do {
            val value = call(ref.owner, "turn_progress") {
                put("run", ref.run)
                ref.thread?.let { put("thread", it) }
            }.jsonObject
            val turn = value.getValue("turn").jsonObject
            val active = turn.flag("active")
            val text = value.objectOrNull("progress")?.text("text").orEmpty()
            val thought = value.getValue("thought").jsonPrimitive.contentOrNull
            val draft = if (text.isEmpty() && thought == null) null else AgentMessage(
                id = "live:${ref.run}",
                role = MessageRole.ASSISTANT,
                content = text,
                thoughts = thought?.let { listOf(ThoughtBlock(text = it)) }.orEmpty(),
                isStreaming = true,
                createdAt = opened,
            )
            emit(
                ReplyFrame(
                    ref, turn.text("phase"), active, active && (turn.flag("manual") || turn.flag("summarizing")),
                    JournalPosition(
                        turn.getValue("batch").jsonPrimitive.longOrNull,
                        turn.getValue("input").jsonPrimitive.longOrNull
                    ),
                    draft, value.getValue("review").jsonPrimitive.contentOrNull,
                    turn.getValue("input_token").jsonPrimitive.contentOrNull,
                    turn.objectOrNull("delegation"),
                    value.getValue("resume_step").jsonPrimitive.contentOrNull,
                    value.objectOrNull("receipt")?.unresolved(ref),
                    turn.objectOrNull("failure")?.let { ResidentJson.decodeFromJsonElement<RequestFailure>(it) },
                    turn.flag("summary_pending"),
                    turn.getValue("issue_id").jsonPrimitive.contentOrNull,
                    turn.flag("issue_dismissed"),
                )
            )
            if (active) delay(80)
        } while (active)
    }.distinctUntilChanged()

    suspend fun lookup(owner: String, request: String) = call(owner, "lookup") { put("request", request) }.jsonPrimitive.long

    /** No generation until Android can actually host the saved attempt. */
    suspend fun prepare(stamp: ChatStamp, expected: Long, request: String, edit: String?, settings: CompressionPreference): Long = call(stamp.owner, "prepare_replacement") {
        put("expected", expected)
        put("request", request)
        if (edit != null) put("edit", edit)
        putJsonObject("seen") { seen(stamp, settings) }
    }.jsonPrimitive.long

    suspend fun start(owner: String, run: Long) {
        call(owner, "start_prepared") { put("run", run) }
    }

    suspend fun compact(stamp: ChatStamp, request: String, settings: CompressionPreference): Long = call(stamp.owner, "compact_private") {
        put("request", request)
        put("retry_rejected", true)
        putJsonObject("seen") { seen(stamp, settings) }
    }.jsonPrimitive.long

    suspend fun compact(page: WorkPage, request: String, settings: CompressionPreference): Long = call(page.work.owner, "compact_work") {
        putJsonObject("input") {
            put("id", page.work.id)
            put("expected", page.latest)
            put("selection", page.selection)
            put("policy", page.policy)
            put("request", request)
            compaction(settings)
        }
    }.jsonPrimitive.long

    suspend fun resume(owner: String, run: Long, step: String) {
        call(owner, "resume") {
            put("run", run)
            put("step", step)
        }
    }

    suspend fun reconcile(owner: String, run: Long, operation: String, receipt: String, focused: () -> Boolean) {
        call(owner, "reconcile") {
            check(focused())
            put("run", run)
            put("operation", operation)
            put("receipt", receipt)
        }
    }

    internal suspend fun endUnconfirmedModel(action: Unresolved, focused: () -> Boolean) {
        call(action.ref.owner, "end_unconfirmed_model") {
            check(action.canEnd && action.ref.thread == null && focused())
            put("run", action.ref.run)
            put("operation", action.id)
        }
    }

    suspend fun newTopic(stamp: ChatStamp) {
        call(stamp.owner, "new_topic") { put("revision", stamp.history) }
    }

    suspend fun forget(owner: String, root: Long) {
        call(owner, "forget") { put("root", root) }
    }

    suspend fun stop(owner: String, run: Long) {
        call(owner, "stop") { put("run", run) }
    }

}

private fun JsonObject.long(key: String) = getValue(key).jsonPrimitive.long
private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.boolean
private fun JsonObject.objectOrNull(key: String) = getValue(key).takeUnless { it is JsonNull }?.jsonObject

internal fun JsonObject.workHead() = WorkHead(
    text("assistant"), long("id"), text("address"), long("run"), text("title"), text("phase"), flag("active"), flag("approval"),
    getValue("handoff").jsonPrimitive.longOrNull, getValue("issuer").jsonPrimitive.contentOrNull,
)

internal fun JsonObject.turn(topics: Set<Long> = emptySet()): PrivateTurn {
    val phase = getValue("phase").jsonPrimitive.contentOrNull
    val lines = getValue("lines").jsonArray
    return PrivateTurn(
        long("seq"), getValue("root").jsonPrimitive.longOrNull,
        getValue("version").jsonPrimitive.longOrNull, phase, flag("pinned"), flag("forwarded"),
        getValue("audience").takeUnless { it is JsonNull }, flag("has_handoffs"), flag("wrote_files"),
        lines.mapIndexed { index, item ->
            val line = item.jsonObject
            val message = line.getValue("message").jsonObject
            val id = line.text("id")
            val at = line.long("at")
            val translateKey = line["translate_key"]?.jsonPrimitive?.content
            val translation = line["translation"]?.let { Json.decodeFromJsonElement<MessageTranslation>(it) }
            when (message.keys.single()) {
                "User" -> AgentMessage(
                    id,
                    MessageRole.USER,
                    message.text("User"),
                    translateKey = translateKey, translation = translation,
                    createdAt = at,
                    attachments = line["attachments"]?.let { Json.decodeFromJsonElement<List<MessageAttachment>>(it) }.orEmpty(),
                    forwarded = index == 0 && flag("forwarded")
                )

                "Assistant" -> {
                    val body = message.getValue("Assistant").jsonObject
                    val final = phase == "Answered" && index == lines.lastIndex
                    val thought = body.getValue("reasoning").jsonPrimitive.contentOrNull
                    AgentMessage(
                        id,
                        MessageRole.ASSISTANT,
                        body.text("text"),
                        translateKey = translateKey, translation = translation,
                        createdAt = at,
                        thoughts = thought?.let { listOf(ThoughtBlock(text = it)) }.orEmpty(),
                        toolCalls = body.getValue("calls").jsonArray.map { call ->
                            val tool = call.jsonObject
                            ToolCall(tool.text("id"), tool.text("name"), tool.getValue("arguments").toString())
                        },
                        modelName = getValue("model").jsonPrimitive.contentOrNull,
                        usage = if (final) objectOrNull("usage")?.reported() else null
                    )
                }

                "Tool" -> {
                    val tool = message.getValue("Tool").jsonObject
                    val value = tool.getValue("value")
                    val refused = line.flag("refused")
                    val name = line.text("tool")
                    val shell = ShellTool.named(name)
                    AgentMessage(
                        id,
                        MessageRole.TOOL,
                        if (value is JsonPrimitive && shell == null) value.content else value.toString(),
                        createdAt = at,
                        toolCallId = tool.text("id"),
                        toolName = name,
                        toolStatus = when {
                            refused -> ToolOutcomeStatus.SKIPPED
                            shell != null -> shell.status(value)
                            (value as? JsonObject)?.get("ok") == JsonPrimitive(false) -> ToolOutcomeStatus.FAILED
                            else -> ToolOutcomeStatus.SUCCEEDED
                        }
                    )
                }

                else -> error("timeline")
            }
        },
        Json.decodeFromJsonElement<List<MessageAttachment>>(getValue("exports")),
        long("seq") in topics,
        get("history_details")?.jsonArray,
    )
}

private fun JsonObject.reported(): TokenUsage? {
    if (text("source") != "reported") return null
    return TokenUsage(
        get("input")?.jsonPrimitive?.int ?: 0,
        get("output")?.jsonPrimitive?.int ?: 0,
        get("cached")?.jsonPrimitive?.int,
        get("reasoning")?.jsonPrimitive?.int ?: 0,
    )
}
