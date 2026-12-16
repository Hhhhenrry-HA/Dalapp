package com.henry.dalapp.dsh

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.TreeMap

/** 会话记录里能看到的一条。只收用户可见的内容；系统提示、请求头等日志事件不进来。 */
sealed interface DshEntry {
    val seq: Long

    /** 用户发的消息。`requestId` 是发送时客户端生成的去重标识。 */
    data class User(override val seq: Long, val text: String, val requestId: String?) : DshEntry

    /** 模型的一次回复（已提交或正在生成）。 */
    data class Assistant(
        override val seq: Long,
        val reasoning: String,
        val text: String,
        val toolCalls: List<DshToolCall>,
        val model: String?,
        val live: Boolean,
    ) : DshEntry

    /** 一个回合没有正常完成。 */
    data class TurnEnded(override val seq: Long, val reason: DshTurnEndReason, val detail: String?) : DshEntry
}

data class DshToolCall(val id: String, val name: String, val arguments: String)

data class DshToolResult(val text: String, val isError: Boolean)

/** 回合非正常结束的原因（`completed` 不记录）。取值对应 DSH 的 `TurnEndReason.kind`。 */
enum class DshTurnEndReason { ABORTED, ERROR, MAX_TOKENS, BLOCKED }

/** 工具调用的审批记录。 */
enum class DshApproval { ASKED, ALLOWED, REJECTED }

/** 会话记录在某一时刻的视图。 */
data class DshTranscriptView(
    val entries: List<DshEntry>,
    val toolResults: Map<String, DshToolResult>,
    val approvals: Map<String, DshApproval>,
    val title: String?,
    val nextModel: DshModelRef?,
    /** 本地已加载的最早记录之前还有更早的历史。 */
    val hasOlder: Boolean,
    /** 已收到第一份快照。 */
    val loaded: Boolean,
) {
    /** 记录里已出现的发送请求，用来撤掉对应的「发送中」占位。 */
    val seenRequestIds: Set<String> by lazy {
        entries.mapNotNullTo(HashSet()) { (it as? DshEntry.User)?.requestId }
    }

    companion object {
        val EMPTY = DshTranscriptView(emptyList(), emptyMap(), emptyMap(), null, null, hasOlder = false, loaded = false)
    }
}

/**
 * 把 `session/follow` 帧与 `session/events` 分页归并成会话记录。只由一个协程调用，不加锁。
 *
 * - 持久事件按 seq 存，重复帧天然去重；重连后的快照与已有记录不衔接时整体换成新快照，避免中间缺一段。
 * - 生成中的回复只放在 [live]，提交后由 `assistant/message` 事件取代，绝不把增量拼进已提交的消息。
 */
class DshTranscript {
    private val events = TreeMap<Long, JsonObject>()
    private var hasOlder = false
    private var loaded = false
    private var title: String? = null
    private var nextModel: DshModelRef? = null
    private var live: LiveAttempt? = null

    private var durable: Durable = Durable(emptyList(), emptyMap(), emptyMap())
    private var durableDirty = false

    val oldestSeq: Long? get() = events.firstEntry()?.key

    /** @return 视图是否变化。 */
    fun apply(frame: JsonObject): Boolean = when (frame.str("type")) {
        "snapshot" -> {
            applySnapshot(frame); true
        }
        "event" -> (frame["event"] as? JsonObject)?.let { addEvent(it) } ?: false
        "assistant-stream" -> (frame["frame"] as? JsonObject)?.let { applyStreamFrame(it) } ?: false
        else -> false
    }

    /** 并入向前翻的一页历史。 */
    fun prepend(page: DshHistoryPage) {
        page.records.forEach { putEvent(it) }
        hasOlder = page.hasMore
    }

    fun view(): DshTranscriptView {
        if (durableDirty) {
            durable = buildDurable()
            durableDirty = false
        }
        val entries = live?.toEntry(events.lastEntry()?.key ?: 0)?.let { durable.entries + it } ?: durable.entries
        return DshTranscriptView(entries, durable.toolResults, durable.approvals, title, nextModel, hasOlder, loaded)
    }

    /** 本地改了下一次使用的模型（`session/selectModel` 成功后）。事件流不推这个投影，所以由调用方告知。 */
    fun setNextModel(model: DshModelRef) {
        nextModel = model
    }

    private fun applySnapshot(frame: JsonObject) {
        val records = recordEvents(frame["records"])
        val snapshotHasMore = frame["hasMore"]?.jsonPrimitive?.content == "true"
        val snapshotOldest = records.minOfOrNull { it.seq() }
        val newestKnown = events.lastEntry()?.key
        val disjoint = newestKnown != null && snapshotOldest != null && snapshotOldest > newestKnown + 1 && snapshotHasMore
        if (events.isEmpty() || disjoint) {
            events.clear()
            hasOlder = snapshotHasMore
        } else if (snapshotOldest != null && snapshotOldest < events.firstKey()) {
            hasOlder = snapshotHasMore
        }
        records.forEach { putEvent(it) }
        durableDirty = true
        loaded = true

        val values = (frame["projections"] as? JsonObject)?.get("values") as? JsonObject
        title = (values?.get("title") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: title
        val selection = values?.get("modelSelection") as? JsonObject
        nextModel = DshModelRef.from(selection?.get("next") as? JsonObject)
            ?: DshModelRef.from(selection?.get("lastUsed") as? JsonObject)

        val baseline = (frame["assistantStream"] as? JsonObject)?.get("activeAttempt") as? JsonObject
        live = baseline?.let { attempt ->
            LiveAttempt(attempt.str("attemptId").orEmpty(), attempt["nextIndex"]?.jsonPrimitive?.int ?: 0).also { a ->
                (attempt["stream"] as? JsonArray).orEmpty().forEach { (it as? JsonObject)?.let(a::applyRecord) }
            }
        }
    }

    private fun addEvent(event: JsonObject): Boolean {
        val seq = event.seq()
        if (events.containsKey(seq)) return false
        putEvent(event)
        when (event.str("type")) {
            // 已提交（或放弃）的回复取代正在生成的那份
            "assistant/message", "assistant/attempt" -> live = null
            "session/title" -> ((event["data"] as? JsonObject)?.get("title") as? JsonPrimitive)?.content?.let { title = it }
        }
        durableDirty = true
        return true
    }

    private fun putEvent(event: JsonObject) {
        events[event.seq()] = event
        durableDirty = true
    }

    private fun applyStreamFrame(frame: JsonObject): Boolean {
        val attemptId = frame.str("attemptId") ?: return false
        return when (frame.str("type")) {
            "start" -> {
                live = LiveAttempt(attemptId, 0); true
            }
            "chunk" -> {
                val current = live?.takeIf { it.attemptId == attemptId } ?: return false
                val index = frame["index"]?.jsonPrimitive?.int ?: return false
                // 只接下一帧；重复帧丢弃。跳号说明漏了帧，下一次快照或提交事件会给出完整内容。
                if (index != current.nextIndex) return false
                (frame["chunk"] as? JsonObject)?.let(current::applyChunk)
                current.nextIndex++
                true
            }
            "end" -> if (live?.attemptId == attemptId) {
                live = null; true
            } else false
            else -> false
        }
    }

    private fun buildDurable(): Durable {
        val entries = ArrayList<DshEntry>()
        val results = HashMap<String, DshToolResult>()
        val approvalCalls = HashMap<String, String>()
        val approvals = HashMap<String, DshApproval>()
        for ((seq, event) in events) {
            val data = event["data"] as? JsonObject ?: continue
            when (event.str("type")) {
                "user/message" -> {
                    val source = data["source"] as? JsonObject
                    if (source?.str("kind") == "user") {
                        entries += DshEntry.User(seq, blocksText(data["content"], "text"), source.str("rpcId"))
                    }
                }
                "assistant/message" -> {
                    val message = data["message"] as? JsonObject ?: continue
                    val content = message["content"]
                    entries += DshEntry.Assistant(
                        seq = seq,
                        reasoning = blocksText(content, "reasoning"),
                        text = blocksText(content, "text"),
                        toolCalls = (content as? JsonArray).orEmpty().mapNotNull { block ->
                            val b = block as? JsonObject ?: return@mapNotNull null
                            if (b.str("type") != "tool-call") return@mapNotNull null
                            DshToolCall(b.str("id").orEmpty(), b.str("name").orEmpty(), b.str("arguments").orEmpty())
                        },
                        model = (message["source"] as? JsonObject)?.str("model"),
                        live = false,
                    )
                }
                "tool/result" -> {
                    val message = data["message"] as? JsonObject ?: continue
                    val callId = message.str("toolCallId") ?: continue
                    results[callId] = DshToolResult(
                        text = blocksText(message["content"], "text"),
                        isError = message["isError"]?.jsonPrimitive?.content == "true",
                    )
                }
                "approval/asked" -> {
                    val id = data.str("id") ?: continue
                    val callId = data.str("callId") ?: continue
                    approvalCalls[id] = callId
                    approvals[callId] = DshApproval.ASKED
                }
                "approval/decided" -> {
                    val callId = approvalCalls[data.str("id")] ?: continue
                    approvals[callId] = if (data.str("outcome") == "allowed-once") DshApproval.ALLOWED else DshApproval.REJECTED
                }
                "turn/end" -> {
                    val reason = data["reason"] as? JsonObject ?: continue
                    val kind = when (reason.str("kind")) {
                        "aborted" -> DshTurnEndReason.ABORTED
                        "error" -> DshTurnEndReason.ERROR
                        "max-tokens" -> DshTurnEndReason.MAX_TOKENS
                        "blocked" -> DshTurnEndReason.BLOCKED
                        else -> null
                    } ?: continue
                    val detail = ((reason["error"] as? JsonObject)?.get("message") as? JsonPrimitive)?.content
                    entries += DshEntry.TurnEnded(seq, kind, detail)
                }
            }
        }
        return Durable(entries, results, approvals)
    }

    private class Durable(
        val entries: List<DshEntry>,
        val toolResults: Map<String, DshToolResult>,
        val approvals: Map<String, DshApproval>,
    )
}

/** 一次正在生成的回复，按块（index）累积。 */
private class LiveAttempt(val attemptId: String, var nextIndex: Int) {
    private class Block(var type: String, val text: StringBuilder = StringBuilder(), var toolId: String = "", var toolName: String = "")

    private val blocks = TreeMap<Int, Block>()

    fun applyChunk(chunk: JsonObject) {
        val index = chunk["index"]?.jsonPrimitive?.int
        when (chunk.str("type")) {
            "block-start" -> if (index != null) blocks[index] = Block(chunk.str("blockType") ?: "text")
            "text-delta" -> if (index != null) block(index, "text").text.append(chunk.str("text").orEmpty())
            "reasoning-delta" -> if (index != null) block(index, "reasoning").text.append(chunk.str("text").orEmpty())
            "tool-call-delta" -> if (index != null) block(index, "tool-call").apply {
                chunk.str("id")?.let { toolId = it }
                chunk.str("name")?.let { toolName = it }
                text.append(chunk.str("argumentsDelta").orEmpty())
            }
            "block-end" -> {
                val final = chunk["block"] as? JsonObject
                if (index != null && final != null) {
                    val type = final.str("type") ?: return
                    blocks[index] = Block(type).apply {
                        when (type) {
                            "tool-call" -> {
                                toolId = final.str("id").orEmpty()
                                toolName = final.str("name").orEmpty()
                                text.append(final.str("arguments").orEmpty())
                            }
                            else -> text.append(final.str("text").orEmpty())
                        }
                    }
                }
            }
        }
    }

    /** 快照里的紧凑记录（`text-chunks` 等），展开成与实时帧相同的增量。 */
    fun applyRecord(record: JsonObject) {
        val index = record["index"]?.jsonPrimitive?.int
        val joined = (record["texts"] as? JsonArray).orEmpty().joinToString("") { it.jsonPrimitive.content }
        when (record.str("type")) {
            "text-chunks" -> if (index != null) block(index, "text").text.append(joined)
            "reasoning-chunks" -> if (index != null) block(index, "reasoning").text.append(joined)
            "tool-call-chunks" -> if (index != null) block(index, "tool-call").apply {
                record.str("id")?.let { toolId = it }
                record.str("name")?.let { toolName = it }
                text.append((record["args"] as? JsonArray).orEmpty().joinToString("") { it.jsonPrimitive.content })
            }
            "chunk" -> (record["chunk"] as? JsonObject)?.let(::applyChunk)
        }
    }

    private fun block(index: Int, type: String): Block = blocks.getOrPut(index) { Block(type) }

    fun toEntry(afterSeq: Long): DshEntry.Assistant = DshEntry.Assistant(
        seq = afterSeq + 1,
        reasoning = blocks.values.filter { it.type == "reasoning" }.joinToString("") { it.text },
        text = blocks.values.filter { it.type == "text" }.joinToString("") { it.text },
        toolCalls = blocks.values.filter { it.type == "tool-call" }.map { DshToolCall(it.toolId, it.toolName, it.text.toString()) },
        model = null,
        live = true,
    )
}

private fun blocksText(content: JsonElement?, type: String): String =
    (content as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonObject)?.takeIf { b -> b.str("type") == type }?.str("text") }
        .joinToString("")

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.seq(): Long = this["seq"]!!.jsonPrimitive.long
