package com.henry.dalapp.agent

import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val DELEGATE_TASK_TOOL = "delegate_task"
const val LIST_ASSISTANTS_TOOL = "list_assistants"
const val DELEGATION_STATUS_TOOL = "delegation_status"
const val MAX_DELEGATION_DETAIL = 8_000

enum class AssistantWork {
    IDLE, RUNNING, AWAITING_APPROVAL, UNKNOWN;

    companion object {
        fun fromLiveRun(status: String?) = when (status) {
            null -> IDLE
            "RUNNING" -> RUNNING
            "APPROVAL" -> AWAITING_APPROVAL
            else -> UNKNOWN
        }
    }
}
enum class AssistantConnection { LOCAL, ONLINE, OFFLINE, UNKNOWN }
enum class DelegationBlock {
    ASSISTANT_RUNNING, AWAITING_APPROVAL, MODEL_UNAVAILABLE, OPERATION_IN_PROGRESS, ASSISTANT_DELETING,
    ACTIVITY_UNCONFIRMED, SERVER_UNREACHABLE, CONNECTION_UNCONFIRMED, PAIRING_REQUIRED, SERVER_INCOMPATIBLE,
}

data class AssistantAvailability(
    val activity: AssistantWork,
    val connection: AssistantConnection,
    val reason: DelegationBlock?,
) {
    val canDelegate get() = reason == null

    companion object {
        fun observed(activity: AssistantWork, connection: AssistantConnection, hasModel: Boolean) = AssistantAvailability(
            activity, connection, when (activity) {
                AssistantWork.RUNNING -> DelegationBlock.ASSISTANT_RUNNING
                AssistantWork.AWAITING_APPROVAL -> DelegationBlock.AWAITING_APPROVAL
                AssistantWork.UNKNOWN -> DelegationBlock.ACTIVITY_UNCONFIRMED
                AssistantWork.IDLE -> if (hasModel) null else DelegationBlock.MODEL_UNAVAILABLE
            },
        )
    }
}

data class DelegationTarget<T>(
    val id: String, val title: String, val approvalMode: ApprovalMode, val stamp: T, val availability: AssistantAvailability,
)
data class DelegationHandoff(
    val id: String, val ownerId: String, val targetId: String, val targetName: String,
    val title: String, val status: String, val detail: String = "",
    val resumeOnCompletion: Boolean = false,
)

const val RESUME_ON_COMPLETION = "resumeOnCompletion"

private const val MAX_TITLE = 100
private const val MAX_TASK = 8_000

private fun schema(vararg fields: Pair<String, String>, delegation: Boolean = false) = buildJsonObject {
    put("type", "object")
    put("additionalProperties", false)
    put("required", JsonArray(fields.map { JsonPrimitive(it.first) }))
    put("properties", buildJsonObject {
        fields.forEach { (name, hint) -> put(name, buildJsonObject { put("type", "string"); put("description", hint) }) }
        if (delegation) put(RESUME_ON_COMPLETION, buildJsonObject {
            put("type", "boolean")
            put("description", "Default false: the result is available on your next turn. Set true when you need it to finish the request and keep an unfinished plan active. Dalapp can resume you once after all marked handoffs finish, including failures. A waiting or blocked plan hands control back to the user and cancels this turn's follow-up.")
        })
    })
}

private fun JsonObject.argument(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }
    ?.content?.trim()?.takeIf { it.isNotEmpty() }

private fun failure(reason: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
    put("ok", false); put("error", reason)
}.toString())

private fun receipt(item: DelegationHandoff, dispatch: Boolean = false) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
    put("ok", true)
    put("id", item.id)
    put("targetId", item.targetId)
    put("targetName", item.targetName)
    put("title", item.title)
    put("status", item.status.lowercase())
    if (dispatch) put(RESUME_ON_COMPLETION, item.resumeOnCompletion)
    if (item.detail.isNotBlank()) put("detail", item.detail)
}.toString())

/**
 * The callbacks bind to a single owner. The model never supplies a caller or a permission mode.
 * [linkedHosts]: some targets live on another host reached through a delegation link and return text only.
 */
fun <T> delegationTools(
    owner: String,
    assistants: suspend (targetId: String?) -> List<DelegationTarget<T>>,
    find: suspend (String) -> DelegationHandoff?,
    linkedHosts: Boolean = false,
    accept: suspend (DelegationHandoff, DelegationTarget<T>, String) -> Boolean,
): List<AgentTool> {
    suspend fun others(targetId: String? = null) = assistants(targetId).filter { it.id != owner }
    val list = object : AgentTool {
        override val definition = ToolDefinition(LIST_ASSISTANTS_TOOL,
            "List the other assistants visible to you and check their availability. Takes no arguments. " +
                "Returns ok and assistants, each with id, name, activity (idle, running, awaiting_approval or unknown), " +
                "connection (local, online, offline or unknown), can_delegate, and a blocking reason when can_delegate is false. " +
                "Local means the assistant is on your device. Unknown activity means it could not be verified. " +
                "An idle assistant may still be unable to take work. Use an available assistant's id with $DELEGATE_TASK_TOOL; " +
                "the receiver checks again when the task is sent. Names for assistants on another device include the device name. " +
                "If a requested name matches several assistants, ask which one to use.", schema())
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            if (arguments.isNotEmpty()) return failure("unexpected_arguments")
            val rows = others().map { item -> buildJsonObject {
                val availability = item.availability
                put("id", item.id)
                put("name", item.title)
                put("activity", availability.activity.name.lowercase())
                put("connection", availability.connection.name.lowercase())
                put("can_delegate", availability.canDelegate)
                availability.reason?.let { put("reason", it.name.lowercase()) }
            } }
            return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
                put("ok", true); put("assistants", JsonArray(rows))
            }.toString())
        }
    }
    val delegate = object : AgentTool {
        override val definition = ToolDefinition(DELEGATE_TASK_TOOL,
            "Assign one independent part of the request to another assistant so you can continue while they work. Their separate task session receives your name, title and task; include necessary context, constraints and the deliverable. " +
                "They work with their own memory, tools and approvals, and cannot see your conversation. A queued receipt gives ok, id, targetId, targetName, title, status and $RESUME_ON_COMPLETION, not a result. " +
                "For artwork, describe the image in the task. If the recipient can generate images, the user can open the returned originals on the handoff card. " +
                (if (linkedHosts) "An assistant whose name ends with another host's name in brackets works on that host and returns text only. " else "") +
                "Send independent handoffs together and finish this turn without polling. A failure returns ok=false and error; duplicate_handoff means this dispatch was already attempted.",
            schema("targetId" to "Assistant id from $LIST_ASSISTANTS_TOOL.", "title" to "Short activity label on one line, up to $MAX_TITLE characters.",
                "task" to "Self-contained instruction, up to $MAX_TASK characters. Share only what the task requires.", delegation = true), readOnly = false)

        override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

        override suspend fun prepare(arguments: JsonObject): PreparedTool {
            val id = arguments.argument("targetId")
            val title = arguments.argument("title")
            val task = arguments.argument("task")
            val resume = when (arguments[RESUME_ON_COMPLETION]) {
                null, JsonPrimitive(false) -> false
                JsonPrimitive(true) -> true
                else -> return PreparedTool(failure("invalid_handoff"))
            }
            val size = if (RESUME_ON_COMPLETION in arguments) 4 else 3
            if (arguments.size != size || id == null || title == null || title.length > MAX_TITLE || title.any(Char::isISOControl) ||
                task == null || task.length > MAX_TASK) return PreparedTool(failure("invalid_handoff"))
            if (id == owner) return PreparedTool(failure("assistant_not_found"))
            val target = others(id).singleOrNull { it.id == id } ?: return PreparedTool(failure("assistant_not_found"))
            target.availability.reason?.let { return PreparedTool(failure(it.name.lowercase())) }
            val preview = buildJsonObject {
                put("targetName", target.title); put("targetId", id); put("title", title); put("task", task)
                put(RESUME_ON_COMPLETION, resume)
                put("approval", target.approvalMode.name.lowercase())
            }
            // Provider call ids may repeat in different batches. Only this accepted action is single-use.
            val claimed = java.util.concurrent.atomic.AtomicBoolean()
            return PreparedTool(preview) {
                if (!claimed.compareAndSet(false, true)) return@PreparedTool failure("duplicate_handoff")
                val item = DelegationHandoff(UUID.randomUUID().toString(), owner, id, target.title, title, "QUEUED", resumeOnCompletion = resume)
                if (accept(item, target, task)) {
                    receipt(item, dispatch = true)
                } else failure("assistant_unavailable_or_changed")
            }
        }
    }
    val status = object : AgentTool {
        override val definition = ToolDefinition(DELEGATION_STATUS_TOOL,
            "Check your own handoff for progress or retrieve a missing or truncated result by id. " +
                "Status is queued, running, approval, succeeded, failed, interrupted or stopped. " +
                "Returns ok, id, targetId, targetName, title, status and optional detail (up to $MAX_DELEGATION_DETAIL characters). " +
                "Succeeded describes the handoff, not every requested action. An image-only result can have no detail; the status receipt contains no pixels. On failure, check error.",
            schema("id" to "Handoff id from the $DELEGATE_TASK_TOOL receipt."))
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val id = arguments.argument("id") ?: return failure("missing_id")
            if (arguments.size != 1) return failure("unexpected_arguments")
            val item = find(id)?.takeIf { it.ownerId == owner } ?: return failure("handoff_not_found")
            return receipt(item)
        }
    }
    return listOf(list, delegate, status)
}

const val CANCEL_CONTINUATIONS_TOOL = "cancel_delegation_followups"

fun cancelContinuationsTool(cancel: suspend () -> Boolean): AgentTool = object : AgentTool {
    override val definition = ToolDefinition(CANCEL_CONTINUATIONS_TOOL,
        "Cancel all your pending automatic follow-ups when the user asks you to stop following up. Other assistants keep working and return their results. cancelled is false if nothing was waiting.",
        schema(), readOnly = false)

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        if (arguments.isNotEmpty()) return failure("unexpected_arguments")
        val cancelled = cancel()
        return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
            put("ok", true); put("cancelled", cancelled)
        }.toString())
    }
}
