package com.henry.dalapp.tasks

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolReceipts
import com.henry.dalapp.agent.latestTaskPlanReceipt
import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val REPORT_TASK = "report_task_result"

/** One admitted occurrence. The host supplies this occurrence's committed rows, including any earlier windows. */
class ScheduledExecution(spec: TaskSpec, private val baseline: String?, preset: ModelPreset) {
    init { require(spec.usesModel) }
    val approval = spec.approval
    private val check = spec.kind == TaskKind.CHECK
    private val reporter = if (preset.supportsTools) TaskReport(check) else null
    val report: AgentTool? get() = reporter

    fun context(): String = buildString {
        append("\n\n[定时任务]\n本次执行时间：").append(ZonedDateTime.now())
        append("。本轮问题是要执行的工作，结果保存在该任务的对话里。")
        if (report != null) {
            append("完成核对后，先用 ").append(REPORT_TASK).append(" 记录本次结果，再向用户交付答复。计划已交还用户时，本次按未完成记录，直接说明原因。")
            if (check) {
                append("检查失败和条件不成立是两种不同结果。上次确认的事件标识（仅供比较）：")
                append(JsonPrimitive(baseline.orEmpty()))
            }
        }
    }

    fun complete(messages: List<AgentMessage>, answer: String): TaskResult {
        if (messages.any { it.role == MessageRole.TOOL && it.toolStatus == ToolOutcomeStatus.UNCONFIRMED }) {
            return TaskResult(RunStatus.INTERRUPTED, "有操作没有确认结果，请到原工作区核对。")
        }
        val review = messages.latestTaskPlanReceipt()
        val plan = review?.second
        if (plan?.handedBack == true) return TaskResult.failure(checkNotNull(plan.reason))
        val failure = messages.indexOfLast { it.role == MessageRole.TOOL && it.toolStatus != ToolOutcomeStatus.SUCCEEDED }
        val observation = reporter?.committed(messages, failure)
        val summary = answer.ifBlank { "请查看任务执行记录。" }.take(512)
        return when {
            observation?.outcome == "failed" -> TaskResult.failure(summary)
            check && observation == null -> TaskResult.failure("没有收到明确的检查结果，请查看任务执行记录。")
            plan?.needsReview == true || review != null && review.second.verified && (observation == null || observation.receipt < review.first) ->
                TaskResult.failure("没有收到本次任务的核对结果，请查看任务执行记录。")
            observation == null && failure >= 0 -> TaskResult.failure("有操作未完成，请查看任务执行记录。")
            check -> TaskResult.check(baseline, observation?.event, summary)
            else -> TaskResult(RunStatus.SUCCEEDED, summary)
        }
    }
}

private data class Observation(val outcome: String, val event: String?, val receipt: Int)

/** No mutable success flag: the accepted call and its own committed receipt are the evidence. */
private class TaskReport(check: Boolean) : AgentTool {
    private val values = if (check) listOf("matched", "clear", "failed") else listOf("completed", "failed")
    override val definition = ToolDefinition(REPORT_TASK,
        "Record the observed outcome of this occurrence before the final reply. Returns ok or an error. " +
            if (check) "Use matched when the condition holds, clear when it does not, and failed when verification was not possible."
            else "Use completed when the requested work is done, including after a successful repair, and failed for unresolved problems.",
        buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("outcome", buildJsonObject { put("type", "string"); put("enum", JsonArray(values.map(::JsonPrimitive))) })
                if (check) put("event", buildJsonObject {
                    put("type", "string")
                    put("description", "Required only for matched. A stable identifier for this event, up to 160 characters. Reuse it while the same condition persists.")
                })
            })
            put("additionalProperties", false)
            put("required", JsonArray(listOf(JsonPrimitive("outcome"))))
        })

    private fun parse(arguments: JsonObject, receipt: Int): Observation? {
        fun text(name: String) = (arguments[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val status = text("outcome")?.takeIf { it in values } ?: return null
        val key = text("event")?.trim()
        if (status == "matched") {
            if (arguments.size != 2 || key.isNullOrBlank() || key.length > 160 || key.any(Char::isISOControl)) return null
        } else if (arguments.size != 1) return null
        return Observation(status, key, receipt)
    }

    override suspend fun execute(arguments: JsonObject) = if (parse(arguments, -1) == null) {
        ToolExecutionResult(ToolOutcomeStatus.FAILED, """{"ok":false,"error":"invalid_outcome_or_event"}""")
    } else ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, """{"ok":true}""")

    fun committed(messages: List<AgentMessage>, failure: Int): Observation? {
        val index = messages.indexOfLast { it.role == MessageRole.TOOL && it.toolName == REPORT_TASK }
        if (index <= failure || messages[index].isError || messages[index].isStreaming) return null
        // A report issued in the failed batch cannot have taken that failure into account.
        val batch = messages.subList(failure + 1, index).lastOrNull { it.role == MessageRole.ASSISTANT } ?: return null
        if (batch.isError || batch.isStreaming) return null
        val receipts = ToolReceipts(messages)[batch.id]
        val call = batch.toolCalls.singleOrNull { it.name == REPORT_TASK && receipts[it.id]?.id == messages[index].id } ?: return null
        val arguments = try {
            AgentJson.parseToJsonElement(call.argumentsJson) as? JsonObject
        } catch (_: kotlinx.serialization.SerializationException) {
            null
        } ?: return null
        return parse(arguments, index)
    }
}
