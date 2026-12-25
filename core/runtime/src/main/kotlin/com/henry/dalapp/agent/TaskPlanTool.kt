package com.henry.dalapp.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

const val TASK_PLAN_TOOL_NAME = "update_task_plan"
private const val MAX_STEPS = 12
private const val MAX_TITLE = 96
private const val MAX_GOAL = 320
private const val MAX_CRITERIA = 8
private const val MAX_CONTINUATIONS = 5
private val stepStates = listOf("pending", "in_progress", "completed")
private val goalStates = listOf("active", "completed", "waiting", "blocked")

@Serializable
data class PlanStep(val title: String, val status: String)

@Serializable
data class PlanCriterion(val title: String, val met: Boolean)

/** A point-in-time record, not a request to start or resume work. */
@Serializable
data class TaskPlan(
    val goal: String,
    val steps: List<PlanStep>,
    val criteria: List<PlanCriterion> = emptyList(),
    val status: String = "active",
    val reason: String? = null,
) {
    val needsReview get() = status == "active" && criteria.isNotEmpty()
    val verified get() = status == "completed" && criteria.isNotEmpty()
    val handedBack get() = status == "waiting" || status == "blocked"
}

/** Read a single turn's paired receipts, never a queue or a source of permission to resume. */
fun List<AgentMessage>.latestTaskPlan(): TaskPlan? = latestTaskPlanReceipt()?.second

internal fun List<AgentMessage>.latestTaskPlanReceipt(): Pair<Int, TaskPlan>? {
    val start = indexOfLast { it.startsModelTurn }.coerceAtLeast(0)
    val receipts by lazy { ToolReceipts(subList(start, size)) }
    for (i in lastIndex downTo start) {
        val plan = TaskPlanTool.fromReceipt(this[i]) ?: continue
        if (receipts.isAttached(this[i])) return i to plan
    }
    return null
}

private fun textField(description: String, limit: Int) = buildJsonObject {
    put("type", "string")
    put("description", description)
    put("minLength", 1)
    put("maxLength", limit)
}

private fun String.validLine(max: Int) = length in 1..max && isNotBlank() &&
    none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

/** The tool definition is shared. Each AgentRunner invocation owns its own TaskPlanRun. */
object TaskPlanTool : AgentTool {
    override val definition = ToolDefinition(
        name = TASK_PLAN_TOOL_NAME,
        description = "Track a multi-step request in a plan the user can see. Simple answers need no plan. " +
            "Send the full plan in the user's language when work starts and as it changes. " +
            "The first accepted plan fixes the goal and the ordered list of criterion titles for this turn, even if the list is empty. " +
            "Returns goal, steps, criteria, status and any reason. An error leaves the last accepted plan in place.",
        parametersSchema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonArray("required") { add("goal"); add("steps") }
            putJsonObject("properties") {
                put("goal", textField("Name the result the user should receive and its essential constraints in one line. Put your approach in steps.", MAX_GOAL))
                putJsonObject("criteria") {
                    put("type", "array")
                    put("maxItems", MAX_CRITERIA)
                    put("description", "Include distinct checks when finishing the steps alone would not establish success, such as meeting constraints or verifying a deliverable. Omit for routine work. While active, a plan with checks holds delivery for review, up to $MAX_CONTINUATIONS reminders this turn.")
                    putJsonObject("items") {
                        put("type", "object"); put("additionalProperties", false)
                        putJsonArray("required") { add("title"); add("met") }
                        putJsonObject("properties") {
                            put("title", textField("One observable condition for success.", MAX_TITLE))
                            putJsonObject("met") {
                                put("type", "boolean")
                                put("description", "True only after checking the actual result, independently of step progress.")
                            }
                        }
                    }
                }
                putJsonObject("steps") {
                    put("type", "array"); put("minItems", 1); put("maxItems", MAX_STEPS)
                    put("description", "Actions in work order, with at most one in progress. Revise them as the approach changes. For plans with criteria, use these steps for progress updates; text alongside tool calls is withheld.")
                    putJsonObject("items") {
                        put("type", "object"); put("additionalProperties", false)
                        putJsonArray("required") { add("title"); add("status") }
                        putJsonObject("properties") {
                            put("title", textField("A short action.", MAX_TITLE))
                            putJsonObject("status") {
                                put("type", "string")
                                put("enum", JsonArray(stepStates.map(::JsonPrimitive)))
                            }
                        }
                    }
                }
                putJsonObject("status") {
                    put("type", "string")
                    put("enum", JsonArray(goalStates.map(::JsonPrimitive)))
                    put("description", "Defaults to active. With criteria, check the results of changes before marking completed and delivering. Reopen as active before making further changes. Ordinary plans can finish with a normal reply. Use waiting for a user decision or blocked for an obstacle you cannot resolve. Both leave only a written closing reply.")
                }
                put("reason", textField("Required only for waiting or blocked: the decision needed or the concrete obstacle.", MAX_GOAL))
            }
        },
        readOnly = true,
    )

    fun fromReceipt(message: AgentMessage): TaskPlan? {
        if (message.role != MessageRole.TOOL || message.toolName != TASK_PLAN_TOOL_NAME ||
            message.toolStatus != ToolOutcomeStatus.SUCCEEDED || message.toolCallId.isNullOrBlank() ||
            message.isError || message.isStreaming) return null
        return try {
            val payload = AgentJson.parseToJsonElement(message.content) as? JsonObject ?: return null
            parse(payload, AgentJson)
        } catch (_: IllegalArgumentException) { null }
    }

    // The model may see a reminder beside a valid receipt. New submissions use the strict decoder.
    internal fun parse(input: JsonObject, json: Json = Json): TaskPlan {
        val plan = try { json.decodeFromJsonElement<TaskPlan>(input) }
        catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Send the full plan: goal, steps with title and status, and any criteria with title and boolean met.")
        }
        require(plan.goal.validLine(MAX_GOAL)) { "goal must be one nonblank line of up to $MAX_GOAL characters." }
        require(plan.status in goalStates) { "Unknown goal status. Choose from ${goalStates.joinToString()}." }
        require(plan.steps.size in 1..MAX_STEPS) { "Supply 1 to $MAX_STEPS steps." }
        require(plan.steps.count { it.status == "in_progress" } <= 1) { "Only one step can be in_progress." }
        plan.steps.forEachIndexed { i, step ->
            require(step.title.validLine(MAX_TITLE)) { "Step ${i + 1} needs a one-line title of up to $MAX_TITLE characters." }
            require(step.status in stepStates) { "Unknown status for step ${i + 1}. Choose from ${stepStates.joinToString()}." }
        }
        require(plan.criteria.size <= MAX_CRITERIA) { "Supply at most $MAX_CRITERIA criteria." }
        val titles = mutableSetOf<String>()
        plan.criteria.forEachIndexed { i, criterion ->
            require(criterion.title.validLine(MAX_TITLE)) { "Criterion ${i + 1} needs a one-line title of up to $MAX_TITLE characters." }
            require(titles.add(criterion.title.trim())) { "Criterion ${i + 1} repeats an earlier title." }
            require(input.getValue("criteria").jsonArray[i].jsonObject["met"]?.jsonPrimitive?.isString == false) {
                "Criterion ${i + 1} needs a boolean met value."
            }
        }
        require(plan.status != "completed" || plan.criteria.all { it.met }) { "Completion requires every criterion to be verified and marked met." }
        if (plan.handedBack) {
            require(plan.reason?.validLine(MAX_GOAL) == true) { "${plan.status} requires a one-line reason of up to $MAX_GOAL characters." }
        } else require("reason" !in input) { "Omit reason for ${plan.status} goals." }
        return plan
    }

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult = TaskPlanRun().execute(arguments)
}

/** Only the scheduler's validated occurrence window may carry plan constraints. */
internal class TaskPlanRun(previous: TaskPlan? = null) : AgentTool {
    override val definition get() = TaskPlanTool.definition
    private var current: TaskPlan? = previous
    private var continuations = 0
    val needsReview get() = current?.needsReview == true
    val verified get() = current?.verified == true
    val handoffReason get() = current?.reason

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        val previous = current
        fun failure(error: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED,
            buildJsonObject { put("error", error) }.toString())
        val next = try { TaskPlanTool.parse(arguments) }
        catch (e: IllegalArgumentException) { return failure(checkNotNull(e.message)) }
        if (previous != null) {
            if (previous.goal != next.goal) return failure("Repeat the original goal exactly. Revise the steps as needed.")
            if (previous.criteria.map { it.title } != next.criteria.map { it.title }) {
                return failure(if (previous.criteria.isEmpty()) "The first plan has no criteria. Update the steps and status only."
                    else "Repeat every criterion title in its original order. Update met as results are verified.")
            }
        }
        current = next
        return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, AgentJson.encodeToString(next))
    }

    fun review(pendingWork: Boolean): AgentMessage {
        if (continuations >= MAX_CONTINUATIONS) throw UnfinishedGoal()
        continuations++
        val reminder = buildString {
            append("[Dalapp task check $continuations/$MAX_CONTINUATIONS] Delivery is on hold. ")
            if (pendingWork) append("Collect the outstanding command result before deciding what remains. ")
            append("Compare the results with the last accepted criteria. Continue only missing work within the original permissions. ")
            append("Use $TASK_PLAN_TOOL_NAME to record verified completion, a needed user decision, or a blocker before replying. ")
            append("This check grants no approval. Reuse existing results rather than repeating actions.")
        }
        return AgentMessage(role = MessageRole.USER, content = reminder)
    }
}

internal fun AgentMessage.isGeneratedProduct(): Boolean = role == MessageRole.TOOL && !isStreaming && !isError &&
    !privateToTurn && toolStatus == ToolOutcomeStatus.SUCCEEDED && attachments.isNotEmpty() &&
    (toolName == IMAGE_GENERATE_TOOL_NAME || toolName == GENERATE_SPEECH_TOOL)

/** Hosts apply the same transition to retained receipts in the transaction that accepts the check. */
fun AgentMessage.releaseMedia(verification: AgentMessage): AgentMessage {
    check(TaskPlanTool.fromReceipt(verification)?.verified == true)
    check(isGeneratedProduct() && attachments.all { it.awaitingReview })
    return copy(attachments = attachments.map { it.copy(awaitingReview = false) })
}

class UnfinishedGoal(
    val detail: String = "目标尚未确认达成，已停止自动继续。请查看计划和已有结果，再决定是否继续。",
) : Exception(detail)
