package com.henry.dalapp.agent

import kotlinx.serialization.json.*

const val TASK_PLAN_TOOL_NAME = "update_task_plan"
private const val MAX_STEPS = 12
private const val MAX_TITLE = 96

data class PlanStep(val title: String, val status: String)

/** The receipt is the sole source of the on-screen plan for this run. */
object TaskPlanTool : AgentTool {
    private val statuses = listOf("pending", "in_progress", "completed")
    override val definition = ToolDefinition(
        name = TASK_PLAN_TOOL_NAME,
        description = "Show the user a plan for work with several distinct steps. Send the full list when starting and as progress changes. Mark a step complete after checking its result. Returns the displayed steps or an error. Simple answers need no plan.",
        parametersSchema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("required", buildJsonArray { add("steps") })
            putJsonObject("properties") {
                putJsonObject("steps") {
                    put("type", "array")
                    put("minItems", 1)
                    put("maxItems", MAX_STEPS)
                    put("description", "Steps in work order, with at most one in progress.")
                    putJsonObject("items") {
                        put("type", "object")
                        put("additionalProperties", false)
                        put("required", buildJsonArray { add("title"); add("status") })
                        putJsonObject("properties") {
                            putJsonObject("title") {
                                put("type", "string")
                                put("description", "A short action in the user's language.")
                                put("maxLength", MAX_TITLE)
                            }
                            putJsonObject("status") {
                                put("type", "string")
                                put("enum", JsonArray(statuses.map(::JsonPrimitive)))
                            }
                        }
                    }
                }
            }
        },
        readOnly = true,
    )

    fun steps(receipt: JsonObject): List<PlanStep>? {
        val items = receipt["steps"] as? JsonArray ?: return null
        if (items.size !in 1..MAX_STEPS) return null
        val list = items.map { value ->
            val item = value as? JsonObject ?: return null
            val title = (item["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: return null
            val status = (item["status"] as? JsonPrimitive)?.content ?: return null
            if (title.length !in 1..MAX_TITLE || title.any { it.isISOControl() } || status !in statuses) return null
            PlanStep(title, status)
        }
        return list.takeIf { it.count { step -> step.status == "in_progress" } <= 1 }
    }

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        val steps = steps(arguments) ?: return ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
            put("error", "Supply 1 to $MAX_STEPS steps with a single-line title of up to $MAX_TITLE characters and a status. Only one step can be in progress.")
        }.toString())
        return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
            putJsonArray("steps") {
                for (step in steps) addJsonObject { put("title", step.title); put("status", step.status) }
            }
        }.toString())
    }
}
