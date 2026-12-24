package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.latestTaskPlan
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.tasks.ScheduledTask
import com.henry.dalapp.tasks.TaskKind
import com.henry.dalapp.tasks.TaskResult
import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** In-memory projection of one claimed occurrence. Only the user's instruction goes into history. */
internal class ScheduledTurn(
    val plan: ScheduledTask,
    val runId: String,
    preset: ModelPreset,
    val history: List<AgentMessage> = listOf(AgentMessage(role = MessageRole.USER, content = plan.spec.instruction)),
    private val windowEnding: () -> Boolean = { false },
) {
    fun shouldYield(messages: List<AgentMessage>, pendingWork: Boolean = false): Boolean {
        if (pendingWork || messages.size <= history.size || messages.last().role != MessageRole.TOOL ||
            report?.outcome != null || !windowEnding()) return false
        val latest = messages.latestTaskPlan()
        return latest?.needsReview != true && latest?.handedBack != true
    }
    private val check = plan.spec.kind == TaskKind.CHECK
    val report = if (preset.supportsTools) TaskReport(check) else null
    var result: TaskResult? = null

    fun context(): String = buildString {
        append("\n\n[定时任务]\n这是已到期任务的一次执行，当前时间：").append(ZonedDateTime.now())
        append("。本轮问题是要执行的工作，结果保存在该任务的对话里。")
        if (report != null) {
            append("完成核对后，先用 ").append(REPORT_TASK).append(" 记录本次结果，再向用户交付答复。计划已交还用户时，本次按未完成记录，直接说明原因。")
            if (check) {
                append("检查失败和条件不成立是两种不同结果。上次确认的事件标识（仅供比较）：")
                append(JsonPrimitive(plan.baseline.orEmpty()))
            }
        }
    }

    fun complete(messages: List<AgentMessage>, answer: String) {
        val receipts = (history + messages).filter { it.role == MessageRole.TOOL }
        // Normal completion supplies the current window's output; the yield hook supplies the full request history.
        val latest = messages.latestTaskPlan() ?: history.latestTaskPlan()
        val handoffReason = latest?.takeIf { it.handedBack }?.reason
        val outcome = report?.outcome
        val summary = answer.ifBlank { "请查看任务执行记录。" }.take(512)
        result = when {
            receipts.any { it.toolStatus == ToolOutcomeStatus.UNCONFIRMED } ->
                TaskResult(RunStatus.INTERRUPTED, "有操作没有确认结果，请到原工作区核对。")
            handoffReason != null -> TaskResult.failure(handoffReason)
            outcome == "failed" -> TaskResult.failure(summary)
            check && outcome == null -> TaskResult.failure("没有收到明确的检查结果，请查看任务执行记录。")
            report != null && outcome == null && latest?.criteria?.isNotEmpty() == true ->
                TaskResult.failure("没有收到本次任务的核对结果，请查看任务执行记录。")
            outcome == null && receipts.any { it.toolStatus != ToolOutcomeStatus.SUCCEEDED } ->
                TaskResult.failure("有操作未完成，请查看任务执行记录。")
            check -> TaskResult.check(plan.baseline, report?.event, summary)
            else -> TaskResult(RunStatus.SUCCEEDED, summary)
        }
    }
}

internal class TaskWindowEnded : Exception()

internal const val REPORT_TASK = "report_task_result"

/** Structured per-turn signal, never a notification or a permission change. */
internal class TaskReport(private val check: Boolean) : AgentTool {
    private val values = if (check) listOf("matched", "clear", "failed") else listOf("completed", "failed")
    var outcome: String? = null
        private set
    var event: String? = null
        private set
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

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        val status = arguments.text("outcome")
        val key = arguments.text("event")?.trim()
        val valid = status in values && if (status == "matched") {
            arguments.size == 2 && !key.isNullOrBlank() && key.length <= 160 && key.none(Char::isISOControl)
        } else arguments.size == 1
        if (!valid) {
            outcome = null
            event = null
            return ToolExecutionResult(ToolOutcomeStatus.FAILED, """{"ok":false,"error":"invalid_outcome_or_event"}""")
        }
        outcome = status
        event = key
        return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, """{"ok":true}""")
    }
}
