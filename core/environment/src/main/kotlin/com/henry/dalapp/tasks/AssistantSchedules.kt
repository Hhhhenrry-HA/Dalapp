package com.henry.dalapp.tasks

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.PreparedTool
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolWorkspace
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.LOCAL_WORKSPACE_ID
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

const val LIST_TASKS = "list_tasks"
const val SCHEDULE_TASK = "schedule_task"
private const val PAGE_SIZE = 10

enum class ScheduleAction { CREATE, EDIT, PAUSE, RESUME, RUN_NOW, DELETE }

sealed interface ScheduleHost {
    class Phone(val target: (String?) -> ToolWorkspace?, val notificationsEnabled: () -> Boolean) : ScheduleHost
    class Server(val limit: Int, val validContent: (String, String, TaskTiming) -> Boolean) : ScheduleHost
}

/** Keep the exact storage snapshot for the compare-and-set after approval. Only the projection is model-visible. */
class ScheduleEntry<T>(
    val original: T, val id: String, val revision: String, val spec: TaskSpec,
    val nextAt: Long?, val dueAt: Long? = nextAt, val paused: Boolean? = null,
)

enum class ScheduleIssue {
    INVALID_OFFSET, INVALID_START_OR_ZONE, INVALID_TASK_PARAMETERS, INVALID_OR_EXPIRED_SCHEDULE,
    TASK_CHANGED_OR_MISSING, TASK_CHANGED_OR_RUNNING, TASK_LIMIT, TURN_UNAVAILABLE,
    MODEL_UNAVAILABLE, CHECK_REQUIRES_TOOLS, APPROVAL_CHANGED, WORKSPACE_UNAVAILABLE, SCHEDULING_UNAVAILABLE_NOT_SAVED,
}

class ScheduleRejected(val issue: ScheduleIssue) : Exception(issue.name)

private fun field(description: String, choices: List<String> = emptyList(), integer: Boolean = false) = buildJsonObject {
    put("type", if (integer) "integer" else "string")
    put("description", description)
    if (choices.isNotEmpty()) put("enum", JsonArray(choices.map(::JsonPrimitive)))
}

private fun schema(properties: JsonObject, vararg required: String) = buildJsonObject {
    put("type", "object")
    put("properties", properties)
    put("required", JsonArray(required.map(::JsonPrimitive)))
    put("additionalProperties", false)
}

private fun Enum<*>.wire() = name.lowercase(Locale.ROOT)
private fun JsonObject.string(name: String): String? = if (name !in this) null else
    requireNotNull((get(name) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content) { name }
private fun JsonObject.integer(name: String): Int? = if (name !in this) null else
    requireNotNull((get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull) { name }
private inline fun <reified T : Enum<T>> JsonObject.choice(name: String): T? = string(name)?.let { raw ->
    requireNotNull(enumValues<T>().find { it.wire() == raw }) { name }
}

private fun ok(data: JsonObject) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED,
    buildJsonObject { put("ok", true); data.forEach { (k, v) -> put(k, v) } }.toString())
private fun invalid(issue: ScheduleIssue) = ToolExecutionResult(ToolOutcomeStatus.FAILED,
    buildJsonObject { put("ok", false); put("error", issue.wire()) }.toString())

/** Both hosts use the same model contract, owner filter, read-only preparation, preview and receipt. */
class AssistantSchedules<T>(
    private val host: ScheduleHost,
    private val assistantId: String,
    private val preset: ModelPreset,
    private val mode: ApprovalMode,
    private val list: suspend () -> List<ScheduleEntry<T>>,
    private val change: suspend (ScheduleAction, T?, TaskSpec) -> ScheduleEntry<T>?,
    private val now: () -> Instant = { Instant.now() },
) {
    private val phone = host as? ScheduleHost.Phone
    private val kinds = if (phone != null) TaskKind.entries else TaskKind.entries.filter { it.usesModel }

    fun tools(): List<AgentTool> = listOf(TaskListTool(), ScheduleTool())

    private suspend fun owned() = list().filter { it.spec.assistantId == assistantId }

    private fun TaskSpec.fields() = buildJsonObject {
        put("title", title)
        put("kind", kind.wire())
        put("instruction", instruction)
        put("start", timing.start)
        put("zone", timing.zone)
        put("repeat", timing.repeat.wire())
        if (timing.repeat == TaskRepeat.INTERVAL) put("minutes", timing.minutes)
        if (phone != null) put("notice", notice.wire())
        if (usesModel) {
            if (phone != null) put("workspace", workspaceId ?: LOCAL_WORKSPACE_ID)
            put("approval", approval.wire())
            put("modelId", presetId)
        }
    }

    private fun ScheduleEntry<T>.fields() = buildJsonObject {
        spec.fields().forEach { (k, v) -> put(k, v) }
        put("id", id)
        put("revision", revision)
        put("enabled", nextAt != null)
        if (paused != null) put("paused", paused)
        put("next", dueAt?.let { Instant.ofEpochMilli(it).atZone(ZoneId.of(spec.timing.zone)).toOffsetDateTime().toString() })
    }

    private inner class TaskListTool : AgentTool {
        override val definition = ToolDefinition(LIST_TASKS,
            "Read this assistant's schedules and the ${if (phone == null) "server" else "phone"} clock. Use now and zone for relative dates. " +
                "Returns ok, now, zone, tasks and nextOffset if more remain. Each task has id, revision, title, kind, instruction, " +
                "start, zone, repeat, minutes for intervals, enabled and next (due time with offset, or null). " +
                if (phone != null) "Each has notice; model tasks also include modelId, approval and workspace."
                else "Server tasks include modelId, approval and paused. A completed one-time task is neither enabled nor paused.",
            schema(buildJsonObject { put("offset", field("Zero-based, default 0. Up to $PAGE_SIZE schedules per page.", integer = true)) }))

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val offset = try { arguments.integer("offset") ?: 0 } catch (_: IllegalArgumentException) { return invalid(ScheduleIssue.INVALID_OFFSET) }
            if (offset < 0 || arguments.keys.any { it != "offset" }) return invalid(ScheduleIssue.INVALID_OFFSET)
            val tasks = try { owned() } catch (e: ScheduleRejected) { return invalid(e.issue) }
            val zone = ZoneId.systemDefault()
            return ok(buildJsonObject {
                put("now", now().atZone(zone).toOffsetDateTime().toString())
                put("zone", zone.id)
                val page = tasks.drop(offset).take(PAGE_SIZE)
                put("tasks", JsonArray(page.map { it.fields() }))
                if (offset < tasks.size - page.size) put("nextOffset", offset + page.size)
            })
        }
    }

    private inner class ScheduleTool : AgentTool {
        private val properties = buildJsonObject {
            put("action", field("Editing saves and enables the schedule. Deleting removes its run logs. Running now queues one extra occurrence.", ScheduleAction.entries.map { it.wire() }))
            put("id", field("Task id from $LIST_TASKS for any change to an existing schedule."))
            put("revision", field("Revision from the same listing as id."))
            put("title", field("Short name, up to ${TaskSpec.MAX_TITLE} characters."))
            put("kind", field(if (phone != null) "Required on creation. reminder shows a note; assistant runs a fresh turn; check notifies on a matching event; release compares public GitHub releases without a model, starting silently."
                else "Defaults to assistant: a fresh turn in this assistant's server workspace. A check records a new matching event; repeated matches and clear results stay in the task log.", kinds.map { it.wire() }))
            put("instruction", field((if (phone != null) "Reminder text, a self-contained instruction or check condition, or owner/repository for release."
                else "Self-contained instructions for a run with its own history.") + " Up to ${TaskSpec.MAX_INSTRUCTION} characters."))
            put("start", field("Local date and time in ISO yyyy-MM-dd'T'HH:mm. First occurrence anchors the weekday or day of month."))
            put("zone", field("IANA time zone. On creation defaults to the device zone returned by $LIST_TASKS."))
            put("repeat", field("Default once. Missed occurrences are combined.", TaskRepeat.entries.map { it.wire() }))
            put("minutes", field("Interval in minutes, at least ${TaskTiming.MIN_INTERVAL}. Required for interval.", integer = true))
            if (phone != null) {
                put("workspace", field("Default workspace id for the scheduled turn. Omit to inherit this turn's default on creation."))
                put("notice", field("Notify on results and errors (default), errors only, or neither. Checks with no new event stay silent.", TaskNotice.entries.map { it.wire() }))
            }
        }
        override val definition = ToolDefinition(SCHEDULE_TASK,
            "Manage this assistant's future tasks. Create needs title, instruction and start. Changes need id and revision; edit keeps omitted fields. " +
                "Editing, resuming or running a paused assistant task asks the user to confirm the execution settings. " +
                "Returns ok and task as in $LIST_TASKS, or deletedId. Failures return ok=false with error. " + when (host) {
                    is ScheduleHost.Phone -> "Model tasks inherit this turn's model and approval mode on creation. Android may delay execution. " +
                        "The result also includes notificationsEnabled. When false, results stay in 任务 → 执行记录. For reminders, point the user to 任务 → 任务通知设置. " +
                        "${ScheduleIssue.SCHEDULING_UNAVAILABLE_NOT_SAVED.wire()} means the phone could not register the change and the previous schedule still applies."
                    is ScheduleHost.Server -> "This assistant can save up to ${host.limit} schedules on this server. Runs use its model and the schedule's approval mode. " +
                        "Results stay in the task log, without push notifications."
                }, schema(properties, "action"), readOnly = false)

        override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

        override suspend fun prepare(arguments: JsonObject): PreparedTool = try {
            prepareChange(arguments)
        } catch (e: ScheduleRejected) {
            PreparedTool(invalid(e.issue))
        } catch (_: DateTimeException) {
            PreparedTool(invalid(ScheduleIssue.INVALID_START_OR_ZONE))
        } catch (_: IllegalArgumentException) {
            PreparedTool(invalid(ScheduleIssue.INVALID_TASK_PARAMETERS))
        }

        private suspend fun prepareChange(args: JsonObject): PreparedTool {
            require(properties.keys.containsAll(args.keys))
            val action = requireNotNull(args.choice<ScheduleAction>("action"))
            val old = if (action == ScheduleAction.CREATE) {
                require("id" !in args && "revision" !in args)
                null
            } else {
                val id = requireNotNull(args.string("id"))
                val revision = requireNotNull(args.string("revision"))
                owned().find { it.id == id && it.revision == revision }
                    ?: return PreparedTool(invalid(ScheduleIssue.TASK_CHANGED_OR_MISSING))
            }
            val saving = action == ScheduleAction.CREATE || action == ScheduleAction.EDIT
            if (!saving) require(args.keys == setOf("action", "id", "revision"))
            val spec = when {
                saving -> parseSpec(args, old?.spec)
                host is ScheduleHost.Server && (action == ScheduleAction.RESUME || action == ScheduleAction.RUN_NOW) -> {
                    val saved = checkNotNull(old)
                    if (action == ScheduleAction.RESUME) require(saved.paused == true && saved.spec.timing.nextAfter(now().toEpochMilli()) != null)
                    saved.spec.copy(presetId = preset.id, approval = saved.spec.approval.forSchedule(mode))
                }
                else -> checkNotNull(old).spec
            }
            val preview = buildJsonObject {
                put("action", action.wire())
                spec.fields().forEach { (k, v) -> put(k, v) }
                if (spec.usesModel) {
                    val workspace = if (phone == null) EnvironmentKind.SERVER_WORKSPACE.labelZh
                        else phone.target(spec.workspaceId ?: LOCAL_WORKSPACE_ID)?.name ?: spec.workspaceId
                    put("workspaceName", workspace)
                    if (preset.id == spec.presetId) {
                        put("modelName", preset.name)
                        if (host is ScheduleHost.Server) put("providerName", preset.providerName)
                    }
                }
            }
            val enabling = saving || action == ScheduleAction.RESUME || action == ScheduleAction.RUN_NOW
            if (enabling && spec.kind == TaskKind.CHECK && spec.presetId == preset.id && !preset.supportsTools)
                throw ScheduleRejected(ScheduleIssue.CHECK_REQUIRES_TOOLS)
            val reconfirm = enabling && old != null && (old.spec.usesModel || spec.usesModel) &&
                (old.nextAt == null || old.spec.presetId != spec.presetId || old.spec.approval != spec.approval)
            return PreparedTool(preview, requiresExplicitApproval = reconfirm) {
                try {
                    val saved = change(action, old?.original, spec)
                    ok(buildJsonObject {
                        if (phone != null) put("notificationsEnabled", phone.notificationsEnabled())
                        if (saved == null) put("deletedId", checkNotNull(old).id) else put("task", saved.fields())
                    })
                } catch (e: ScheduleRejected) { invalid(e.issue) }
            }
        }
    }

    private fun parseSpec(args: JsonObject, old: TaskSpec?): TaskSpec {
        val kind = args.choice<TaskKind>("kind") ?: old?.kind ?: TaskKind.ASSISTANT.also { require(host is ScheduleHost.Server) }
        require(kind in kinds)
        val timing = old?.timing
        val repeat = args.choice<TaskRepeat>("repeat") ?: timing?.repeat ?: TaskRepeat.ONCE
        val minutes = args.integer("minutes")
        if (repeat == TaskRepeat.INTERVAL) require(minutes != null || timing?.repeat == TaskRepeat.INTERVAL)
        else require(minutes == null)
        val start = LocalDateTime.parse(args.string("start") ?: requireNotNull(timing).start)
        val rule = TaskTiming(start.toString(), args.string("zone") ?: timing?.zone ?: ZoneId.systemDefault().id,
            repeat, minutes ?: timing?.minutes ?: TaskTiming.MIN_INTERVAL)
        require(rule.nextAfter(now().toEpochMilli()) != null)
        val inherited = old?.takeIf { phone != null && it.usesModel }
        val workspace = if (kind.usesModel && phone != null) {
            val id = args.string("workspace") ?: inherited?.let { it.workspaceId ?: LOCAL_WORKSPACE_ID }
            val resolved = phone.target(id) ?: throw ScheduleRejected(ScheduleIssue.WORKSPACE_UNAVAILABLE)
            resolved.id.takeUnless { it == LOCAL_WORKSPACE_ID }
        } else { require("workspace" !in args); null }
        val spec = TaskSpec(args.string("title") ?: requireNotNull(old).title, kind,
            args.string("instruction") ?: requireNotNull(old).instruction, rule,
            if (kind.usesModel) inherited?.presetId ?: preset.id else null, workspace,
            old?.takeIf { it.usesModel && kind.usesModel }?.approval?.forSchedule(mode) ?: mode,
            args.choice<TaskNotice>("notice") ?: old?.notice ?: TaskNotice.ALL, assistantId)
        spec.validate()
        if (host is ScheduleHost.Server) require(host.validContent(spec.title, spec.instruction, spec.timing))
        return spec
    }
}
