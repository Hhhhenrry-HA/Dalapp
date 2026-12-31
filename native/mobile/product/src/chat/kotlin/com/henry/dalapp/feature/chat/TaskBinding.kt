package com.henry.dalapp.feature.chat

import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.screens.InboxRow
import kotlinx.serialization.json.*

internal enum class TaskKind { Reminder, Work, Check, Release }
internal enum class TaskNotice { All, Errors, None }
internal enum class TaskRepeat { ONCE, DAILY, WEEKLY, MONTHLY, INTERVAL }
internal enum class TaskMode { Ask, Automatic }

internal data class ModelOption(
    val service: String,
    val revision: Long,
    val model: String,
    val name: String,
    val provider: String,
    val tools: Boolean,
)

internal data class PersonOption(
    val id: String,
    val name: String,
    val target: JsonObject,
    val policy: Long,
    val modes: List<TaskMode>,
    val spaces: List<JsonObject>,
    val personal: JsonObject?,
)

internal data class TaskOptions(
    val people: List<PersonOption>,
    val models: List<ModelOption>,
    val titleLimit: Int,
    val instructionLimit: Int,
    val minMinutes: Int,
)

internal class CalendarRow(val data: JsonObject) {
    val id = data.number("id")
    val title = data.string("title")
    val kind = TaskKind.valueOf(data.string("kind"))
    val instruction = data.string("instruction")
    val assistant = (data["target"] as? JsonObject)?.string("assistant")
    val model = data["model"]?.jsonPrimitive?.content
    val service = data["service"]?.jsonPrimitive?.content
    val mode = data["mode"]?.let { TaskMode.valueOf(it.jsonPrimitive.content) }
    val notice = TaskNotice.valueOf(data.string("notice"))
    val due = data.getValue("due").jsonPrimitive.longOrNull
    val canResume = data.flag("can_resume")
    val needsReview = data["needs_confirmation"]?.jsonPrimitive?.boolean == true
    val workspace = data["workspace"] as? JsonObject
    val workspaceMissing = data["workspace_missing"]?.jsonPrimitive?.boolean == true
    val timing = data.getValue("timing").jsonObject
    val zone = timing.string("zone")
    private val cycle = timing.getValue("repeat")
    val repeat = TaskRepeat.valueOf(
        (if (cycle is JsonObject) cycle.keys.single() else cycle.jsonPrimitive.content).uppercase()
    )
    val minutes = (cycle as? JsonObject)?.get("interval")?.jsonObject?.number("ms")?.div(60_000)
    val stamp = buildJsonObject {
        put("id", id)
        put("revision", data.number("revision"))
    }
}

internal fun JsonObject.taskOptions(providerNames: Map<String, String> = emptyMap()): TaskOptions {
    val body = this
    val people = body.getValue("people").jsonArray.map {
        val p = it.jsonObject
        val target = p.getValue("target").jsonObject
        PersonOption(
            target.string("assistant"),
            p.string("name"),
            target,
            p.number("policy"),
            p.getValue("modes").jsonArray.map { mode -> TaskMode.valueOf(mode.jsonPrimitive.content) },
            p.getValue("workspaces").jsonArray.map { entry -> entry.jsonObject },
            p["personal"] as? JsonObject,
        )
    }
    val models = body.getValue("services").jsonArray.flatMap { entry ->
        val service = entry.jsonObject
        val id = service.string("id")
        val provider = providerNames[id] ?: id
        service.getValue("models").jsonArray.map { item ->
            val m = item.jsonObject
            val name = (m["record"] as? JsonObject)?.string("display_name").orEmpty()
            ModelOption(id, service.number("revision"), m.string("name"), name, provider, m.flag("tools"))
        }
    }
    return TaskOptions(
        people,
        models,
        body.number("title_limit").toInt(),
        body.number("instruction_limit").toInt(),
        body.number("min_minutes").toInt()
    )
}

internal class TaskBinding(val resident: AndroidResident) {
    suspend fun options() = resident.read {
        val body = command("task_options").jsonObject
        val providers = body.getValue("services").jsonArray.associate { entry ->
            val id = entry.jsonObject.string("id")
            id to command("service_definition") { put("service", id) }.jsonObject
                .getValue("definition").jsonObject.let(slots::restore).name
        }
        body.taskOptions(providers)
    }

    suspend fun save(edit: JsonObject) = resident.change {
        command("save_plan") { put("edit", edit) }.jsonPrimitive.long
    }

    suspend fun calendars(after: Long? = null) = resident.read {
        command("calendars") {
            if (after != null) put("after", after)
            put("limit", PAGE)
        }.jsonArray.map { CalendarRow(it.jsonObject) }
    }

    suspend fun entries(active: Boolean, before: JsonObject? = null) = resident.read {
        command("task_entries") {
            put("active", active)
            if (before != null) put("before", before)
            put("limit", PAGE)
        }.jsonObject
    }

    suspend fun chats() = resident.read {
        Json.decodeFromJsonElement<List<InboxRow>>(command("inbox")).filter { it.active }
    }

    suspend fun entry(link: JsonObject) = resident.read {
        command("task_entry") { put("link", link) }.jsonObject
    }

    suspend fun transcript(run: Long) = resident.read {
        command("task_transcript") { put("run", run) }.jsonObject.turn()
    }

    suspend fun detail(run: Long) = resident.read {
        command("task") { put("run", run) }.jsonObject
    }

    suspend fun stop(ref: TurnRef) = resident.change {
        command("stop") {
            put("target", target(ref.owner))
            put("run", ref.run)
        }
    }

    suspend fun resume(cursor: JsonObject) = resident.change {
        command("resume_task") { put("cursor", cursor) }
    }

    enum class Change { Run, Resume, Pause, Delete }

    suspend fun change(row: CalendarRow, action: Change, request: String? = null, focused: (() -> Boolean)? = null) = resident.change {
        if (focused != null) check(focused())
        if (row.assistant == null) {
            command("change_timer") {
                put("stamp", row.stamp)
                if (action == Change.Run) putJsonObject("change") {
                    putJsonObject("Run") { put("request", checkNotNull(request)) }
                } else put("change", action.name)
            }
        } else {
            val command = when (action) {
                Change.Run -> "run_plan"
                Change.Resume -> "resume_plan"
                Change.Pause -> "pause"
                Change.Delete -> "delete_plan"
            }
            command(command) {
                row.stamp.forEach { (key, value) -> put(key, value) }
                if (action == Change.Run) put("request", checkNotNull(request))
            }
        }
    }

    companion object {
        const val PAGE = 32
    }
}
