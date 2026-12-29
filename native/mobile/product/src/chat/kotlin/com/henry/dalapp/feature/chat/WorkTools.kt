package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.*
import com.henry.dalapp.storage.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal const val SPAWN = "spawn_agent"
internal const val RESUME = "resume_agent"
internal const val OBSERVE = "agent_status"
internal const val WAIT = "wait_agent"
internal const val STOP = "stop_agent"
internal const val FIND = "search_work"

internal fun workToolsFor(
    owner: String, desk: WorkDesk,
    launch: suspend (WorkThread?, String, String) -> WorkThread,
    stop: suspend (WorkThread) -> Unit,
): List<AgentTool> {
    fun WorkThread.summary() = buildJsonObject {
        put("id", id); put("title", title); put("status", state); put("run", run)
    }
    suspend fun owned() = desk.list(owner).filter { it.owner == owner }
    suspend fun report(job: WorkThread): JsonObject = buildJsonObject {
        put("work", job.summary())
        val rows = desk.read(job)
        put("instruction", rows.firstOrNull()?.message?.content.orEmpty())
        putJsonArray("recent") {
            rows.asSequence().map { it.message }.filter { it.content.isNotEmpty() || it.attachments.isNotEmpty() }
                .toList().takeLast(6).forEach { row -> add(buildJsonObject {
                    put("role", row.role.name); put("text", row.content.take(3200))
                    row.toolName?.let { put("tool", it) }
                    if (row.attachments.isNotEmpty()) putJsonArray("files") { for (f in row.attachments) add(f.name) }
                }) }
        }
    }
    fun tool(name: String, description: String, vararg keys: String, sideEffect: Boolean = false,
             action: suspend (List<String>) -> JsonElement): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(name, description, buildJsonObject {
            put("type", "object"); put("additionalProperties", false)
            putJsonObject("properties") {
                for (key in keys) putJsonObject(key) { put("type","string") }
            }
            putJsonArray("required") { for (key in keys) add(key) }
        }, readOnly = !sideEffect)
        // Choosing how to split work is internal. Every effective action in that
        // work still passes through the assistant's own tools and approval gate.
        override fun requiresApproval(mode: ApprovalMode, arguments: JsonObject?) = false
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val inputs = keys.mapNotNull { (arguments[it] as? JsonPrimitive)?.takeIf { it.isString }?.content }
            if (inputs.size != keys.size || arguments.size != keys.size || inputs.any(String::isBlank))
                return ToolExecutionResult(ToolOutcomeStatus.FAILED, """{"error":"invalid_arguments"}""")
            return try {
                ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, action(inputs).toString())
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { ToolExecutionResult(ToolOutcomeStatus.FAILED, """{"error":"check_work_status"}""") }
        }
    }
    return listOf(
        tool(SPAWN, "Run an independent part of the owner's request in parallel as yourself, with your selected model and permissions. Give it the goal, needed context and deliverable; no implicit private transcript. Coordinate and summarize results yourself. Use a friend delegation only for a different assistant.", "title", "instruction", sideEffect = true) {
            launch(null, it[0], it[1]).summary()
        },
        tool(OBSERVE, "List your jobs with id '*' or read one job's original request and recent steps and results by id.", "id") {
            val jobs = owned()
            if (it[0] == "*") JsonArray(jobs.take(60).map { j -> j.summary() })
            else report(jobs.single { j -> j.id == it[0] })
        },
        tool(RESUME, "Follow up on a finished job as yourself, keeping its own history. Use the last observed id and run.", "id", "run", "instruction", sideEffect = true) {
            val job = owned().single { j -> j.id == it[0] && j.run == it[1] && !j.active && j.handoff == null }
            launch(job, job.title, it[2]).summary()
        },
        tool(WAIT, "Wait for one of your background jobs to finish or need approval. Returns its status and latest results. Do other work first, then collect results and report back to the owner.", "id") { (id) ->
            suspend fun current() = owned().single { it.id == id }
            val initial = current()
            withTimeoutOrNull(60_000L) {
                desk.changes.first {
                    val job = current()
                    job.run != initial.run || job.state != "running"
                }
            }
            report(current())
        },
        tool(STOP, "Stop your own background run without stopping any other job. Use the last observed id and run.", "id","run", sideEffect = true) {
            val job = owned().single { j -> j.id == it[0] && j.run == it[1] && j.active && j.handoff == null }
            stop(job)
            buildJsonObject { put("stopping",job.id) }
        },
        tool(FIND, "Recall a past job or an assignment you received from another assistant. Search your own work by literal text; use agent_status to inspect a hit.", "query") {
            JsonArray(desk.search(owner, it[0]).take(20).map { hit -> buildJsonObject {
                put("id", hit.job); put("text",hit.message.content.take(800)); put("role",hit.message.role.name)
            } })
        },
    )
}
