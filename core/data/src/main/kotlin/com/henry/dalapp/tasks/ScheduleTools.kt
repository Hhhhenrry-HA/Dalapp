package com.henry.dalapp.tasks

import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.PreparedTool
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolWorkspace
import com.henry.dalapp.env.LOCAL_WORKSPACE_ID
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

const val LIST_TASKS = "list_tasks"
const val SCHEDULE_TASK = "schedule_task"
private const val PAGE_SIZE = 10
private val actions = listOf("create", "edit", "pause", "resume", "run_now", "delete")

fun scheduleTools(
    controller: TaskController, preset: ModelPreset, mode: ApprovalMode, target: (String?) -> ToolWorkspace?,
    assistantId: String,
    now: () -> Instant = { Instant.now() },
): List<AgentTool> = listOf(TaskListTool(controller, assistantId, now), ScheduleTool(controller, preset, mode, target, assistantId, now))

private suspend fun TaskController.forOwner(id: String?) = tasks.first().filter { it.spec.assistantId == id }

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

private fun String.wire() = lowercase(Locale.ROOT)
private fun JsonObject.string(name: String): String? = if (name !in this) null else
    requireNotNull((get(name) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content) { name }
private fun JsonObject.integer(name: String): Int? = if (name !in this) null else
    requireNotNull((get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull) { name }
private inline fun <reified T : Enum<T>> JsonObject.choice(name: String): T? = string(name)?.let { raw ->
    requireNotNull(enumValues<T>().find { it.name.wire() == raw }) { name }
}

private fun TaskSpec.fields() = buildJsonObject {
    put("title", title)
    put("kind", kind.name.wire())
    put("instruction", instruction)
    put("start", timing.start)
    put("zone", timing.zone)
    put("repeat", timing.repeat.name.wire())
    if (timing.repeat == TaskRepeat.INTERVAL) put("minutes", timing.minutes)
    put("notice", notice.name.wire())
    if (usesModel) {
        put("workspace", workspaceId ?: LOCAL_WORKSPACE_ID)
        put("approval", approval.name.wire())
        put("modelId", presetId)
    }
}

private fun ScheduledTask.fields() = buildJsonObject {
    spec.fields().forEach { (k, v) -> put(k, v) }
    put("id", id)
    put("revision", revision)
    put("enabled", nextAt != null)
    put("next", dueAt?.let { Instant.ofEpochMilli(it).atZone(ZoneId.of(spec.timing.zone)).toOffsetDateTime().toString() })
}

private fun ok(data: JsonObject) = ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED,
    buildJsonObject { put("ok", true); data.forEach { (k, v) -> put(k, v) } }.toString())
private fun invalid(code: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED,
    buildJsonObject { put("ok", false); put("error", code) }.toString())

private class TaskListTool(private val controller: TaskController, private val assistantId: String, private val now: () -> Instant) : AgentTool {
    override val definition = ToolDefinition(LIST_TASKS,
        "Read the phone clock and schedules saved by this assistant. Use the clock for relative dates and the current id and revision to change a task. " +
            "Returns ok, now, zone, tasks with their rules, model, approval, workspace, enabled state and next due time, and nextOffset if more remain.",
        schema(buildJsonObject { put("offset", field("Zero-based, default 0. Up to $PAGE_SIZE schedules per page.", integer = true)) }))

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        val offset = try { arguments.integer("offset") ?: 0 } catch (_: IllegalArgumentException) { return invalid("invalid_offset") }
        if (offset < 0 || arguments.keys.any { it != "offset" }) return invalid("invalid_offset")
        val tasks = controller.forOwner(assistantId)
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

private class ScheduleTool(
    private val controller: TaskController,
    private val preset: ModelPreset,
    private val mode: ApprovalMode,
    private val target: (String?) -> ToolWorkspace?,
    private val assistantId: String,
    private val now: () -> Instant,
) : AgentTool {
    private val properties = buildJsonObject {
        put("action", field("Editing saves and enables the new schedule. Running now queues one extra occurrence.", actions))
        put("id", field("Task id from $LIST_TASKS for any change to an existing schedule."))
        put("revision", field("Revision from the same listing as id."))
        put("title", field("Short name, up to ${TaskSpec.MAX_TITLE} characters."))
        put("kind", field("reminder shows a note; assistant runs a fresh turn; check notifies on a matching event; release compares public GitHub releases without a model, starting silently.", TaskKind.entries.map { it.name.wire() }))
        put("instruction", field("Reminder text, a self-contained instruction or check condition, or owner/repository for release. Up to ${TaskSpec.MAX_INSTRUCTION} characters."))
        put("start", field("Local date and time in ISO yyyy-MM-dd'T'HH:mm. First occurrence anchors the weekday or day of month."))
        put("zone", field("IANA time zone. Defaults to the phone zone on creation."))
        put("repeat", field("Default once. Missed occurrences are combined.", TaskRepeat.entries.map { it.name.wire() }))
        put("minutes", field("Interval in minutes, at least ${TaskTiming.MIN_INTERVAL}. Required for interval.", integer = true))
        put("workspace", field("Default workspace id for the scheduled turn. Omit to inherit this turn's default on creation."))
        put("notice", field("Notify on results and errors (default), errors only, or neither. Checks with no new event stay silent.", TaskNotice.entries.map { it.name.wire() }))
    }
    override val definition = ToolDefinition(SCHEDULE_TASK,
        "Manage a future task on this phone. Create needs title, kind, instruction and start. Changes need id and revision; edit keeps omitted settings. " +
            "Assistant tasks inherit this turn's model and approval mode on creation. Android may delay execution. " +
            "Returns ok, the saved task with id, revision and next due time (or deletedId), and notificationsEnabled for the app. " +
            "When notificationsEnabled is false, results stay in 任务 → 执行记录. For reminders, point the user to 任务 → 任务通知设置. " +
            "scheduling_unavailable_not_saved means the phone could not register the change and the previous schedule still applies.",
        schema(properties, "action"), readOnly = false)

    override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

    override suspend fun prepare(arguments: JsonObject): PreparedTool = try {
        prepareChange(arguments)
    } catch (_: DateTimeException) {
        PreparedTool(invalid("invalid_start_or_zone"))
    } catch (_: IllegalArgumentException) {
        PreparedTool(invalid("invalid_task_parameters"))
    }

    private suspend fun prepareChange(args: JsonObject): PreparedTool {
        require(properties.keys.containsAll(args.keys))
        val action = requireNotNull(args.string("action"))
        require(action in actions)
        val old = if (action == "create") {
            require("id" !in args && "revision" !in args)
            null
        } else {
            val id = requireNotNull(args.string("id"))
            val revision = requireNotNull(args.string("revision"))
            controller.forOwner(assistantId).find { it.id == id && it.revision == revision }
                ?: return PreparedTool(invalid("task_changed_or_missing"))
        }
        val saving = action == "create" || action == "edit"
        if (!saving) require(args.keys == setOf("action", "id", "revision"))
        val spec = if (saving) parseSpec(args, old?.spec) ?: return PreparedTool(invalid("workspace_unavailable"))
            else requireNotNull(old).spec
        val preview = buildJsonObject {
            put("action", action)
            spec.fields().forEach { (k, v) -> put(k, v) }
            if (spec.usesModel) {
                put("workspaceName", target(spec.workspaceId ?: LOCAL_WORKSPACE_ID)?.name ?: spec.workspaceId)
                if (preset.id == spec.presetId) put("modelName", preset.name)
            }
        }
        return PreparedTool(preview) {
            try {
                val saved = when (action) {
                    "create", "edit" -> controller.save(old, spec)
                    "run_now" -> controller.runNow(checkNotNull(old))
                    "pause", "resume" -> controller.setEnabled(checkNotNull(old), action == "resume")
                    else -> { controller.delete(checkNotNull(old)); null }
                }
                ok(buildJsonObject {
                    put("notificationsEnabled", controller.notificationsEnabled)
                    if (saved == null) put("deletedId", checkNotNull(old).id) else put("task", saved.fields())
                })
            } catch (e: CancellationException) { throw e }
            catch (_: TaskQueueUnavailable) { invalid("scheduling_unavailable_not_saved") }
            catch (e: TaskTargetUnavailable) {
                invalid(if (e.issue == TaskTargetIssue.ASSISTANT_MISSING) "task_changed_or_missing" else "workspace_unavailable")
            }
            catch (_: IllegalArgumentException) { invalid("invalid_or_expired_schedule") }
            catch (_: IllegalStateException) { invalid("task_changed_or_running") }
        }
    }

    private fun parseSpec(args: JsonObject, old: TaskSpec?): TaskSpec? {
        val kind = args.choice<TaskKind>("kind") ?: requireNotNull(old).kind
        val timing = old?.timing
        val repeat = args.choice<TaskRepeat>("repeat") ?: timing?.repeat ?: TaskRepeat.ONCE
        val minutes = args.integer("minutes")
        if (repeat == TaskRepeat.INTERVAL) require(minutes != null || timing?.repeat == TaskRepeat.INTERVAL)
        else require(minutes == null)
        val start = LocalDateTime.parse(args.string("start") ?: requireNotNull(timing).start)
        val rule = TaskTiming(start.toString(), args.string("zone") ?: timing?.zone ?: ZoneId.systemDefault().id,
            repeat, minutes ?: timing?.minutes ?: TaskTiming.MIN_INTERVAL)
        require(rule.nextAfter(now().toEpochMilli()) != null)
        val inherited = old?.takeIf { it.usesModel }
        val usesModel = kind == TaskKind.CHECK || kind == TaskKind.ASSISTANT
        val workspace = if (usesModel) {
            val id = args.string("workspace") ?: inherited?.let { it.workspaceId ?: LOCAL_WORKSPACE_ID }
            val resolved = target(id) ?: return null
            resolved.id.takeUnless { it == LOCAL_WORKSPACE_ID }
        } else { require("workspace" !in args); null }
        val spec = TaskSpec(args.string("title") ?: requireNotNull(old).title, kind,
            args.string("instruction") ?: requireNotNull(old).instruction, rule,
            if (usesModel) inherited?.presetId ?: preset.id else null, workspace,
            inherited?.approval ?: mode, args.choice<TaskNotice>("notice") ?: old?.notice ?: TaskNotice.ALL, assistantId)
        spec.validate()
        return spec
    }
}
