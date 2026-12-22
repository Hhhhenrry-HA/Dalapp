package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentTool
import com.henry.dalapp.agent.PreparedTool
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

const val SHELL_OUTPUT = "shell_output"
const val SHELL_STOP = "shell_stop"

/** A stop request succeeds; a later page of that command's output reports STOPPED. */
fun AgentMessage.isConfirmedStoppedOutput(): Boolean {
    if (toolStatus != ToolOutcomeStatus.STOPPED || toolName != SHELL_OUTPUT || toolCallId.isNullOrBlank()) return false
    val body = try { AgentJson.parseToJsonElement(content) as? JsonObject }
        catch (_: IllegalArgumentException) { null } ?: return false
    val command = body["command_id"] as? JsonPrimitive ?: return false
    return command.isString && command.content.isNotBlank() && body["state"] == JsonPrimitive("stopped") &&
        body["terminationConfirmed"] == JsonPrimitive(true) && body["outputRead"] == JsonPrimitive(true)
}

private fun parameter(type: String, description: String) = buildJsonObject {
    put("type", type)
    put("description", description)
}

private fun definition(name: String, description: String, readOnly: Boolean, required: List<String>,
    fields: Map<String, JsonObject>,
) = ToolDefinition(name = name, description = description, parametersSchema = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(fields))
    put("required", JsonArray(required.map(::JsonPrimitive)))
    put("additionalProperties", false)
}, readOnly = readOnly)

private val shellDefinition = definition(ToolNames.SHELL,
    "Run a command on the selected device. Returns ok, command_id, state, exitCode when known, timedOut, " +
        "and stdout/stderr previews with totalBytes, omittedBytes and storedBytes for each stream. " +
        "When state is running, shell_output reads the same command and shell_stop requests termination. " +
        "After a timeout or stop, terminationConfirmed records whether termination was verified. " +
        "Use shell_output at offset 0 to recover omitted output. Command IDs and output are available only this turn.",
    false, listOf("command"), mapOf(
        "command" to parameter("string", "Command to execute."),
        "working_dir" to parameter("string", "Relative working directory. Default is the workspace root."),
        "timeout_ms" to parameter("integer", "Execution limit in milliseconds. Default $COMMAND_TIMEOUT_MS; range 1000–$COMMAND_MAX_TIMEOUT_MS."),
        "wait_ms" to parameter("integer", "How long this call waits after launch. Default $COMMAND_WAIT_MS; range 0–$COMMAND_MAX_WAIT_MS."),
    ))

private val outputDefinition = definition(SHELL_OUTPUT,
    "Read a page of output for a command started in this turn and report its current state. Returns ok, command_id, " +
        "state, exitCode when known, timedOut, text, offset, nextOffset, totalBytes and skippedBytes. " +
        "Pass nextOffset on the next read of the same stream. A running command can produce more output at the same offset. " +
        "Skipped bytes are no longer available. A command can exit unsuccessfully even when its output was retrieved successfully.",
    true, listOf("command_id"), mapOf(
        "command_id" to parameter("string", "Command ID returned by shell on this workspace."),
        "stream" to buildJsonObject {
            put("type", "string"); put("description", "Output stream. Default stdout.")
            put("enum", JsonArray(listOf(JsonPrimitive("stdout"), JsonPrimitive("stderr"))))
        },
        "offset" to parameter("integer", "Byte offset. Default 0; use nextOffset from the previous page to continue."),
        "limit_bytes" to parameter("integer", "Maximum bytes to read. Range 4–$COMMAND_PAGE_BYTES; default $COMMAND_PAGE_BYTES."),
        "wait_ms" to parameter("integer", "Optional wait for command completion before reading. Default 0; range 0–$COMMAND_MAX_WAIT_MS."),
    ))

private val stopDefinition = definition(SHELL_STOP,
    "Request termination of a command started in this turn. Returns ok, command_id, state, exitCode when known, and timedOut. " +
        "If the device does not confirm termination, state is unconfirmed. Output remains available through shell_output.",
    true, listOf("command_id"), mapOf("command_id" to parameter("string", "Command ID returned by shell on this workspace.")))

internal val commandDefinitions = listOf(shellDefinition, outputDefinition, stopDefinition)

fun createCommandTools(shell: ShellExecutionPort, commands: CommandSession, target: String = LOCAL_WORKSPACE_ID): List<AgentTool> =
    commandDefinitions.map { contract -> object : AgentTool {
        override val definition = contract
        override val turnWork = commands
        override fun supportsParallelExecution(arguments: JsonObject): Boolean = contract == outputDefinition
        override suspend fun execute(arguments: JsonObject): ToolExecutionResult = prepare(arguments).invoke()

        override suspend fun prepare(arguments: JsonObject): PreparedTool {
            val fields = contract.parametersSchema.getValue("properties").jsonObject
            if (arguments.keys.any { it !in fields }) return invalid("invalid_command_arguments")
            val wait = arguments.number("wait_ms", if (contract == shellDefinition) COMMAND_WAIT_MS else 0)
                ?.takeIf { it in 0..COMMAND_MAX_WAIT_MS } ?: return invalid("invalid_wait_ms")
            if (contract == shellDefinition) {
                val command = arguments["command"].patchString()?.trim()?.takeIf { it.isNotEmpty() && '\u0000' !in it }
                    ?: return invalid("invalid_command")
                val workingDir = if ("working_dir" !in arguments) "" else arguments["working_dir"].patchString()
                    ?: return invalid("invalid_working_dir")
                val timeout = arguments.number("timeout_ms", COMMAND_TIMEOUT_MS)?.coerceIn(1_000L, COMMAND_MAX_TIMEOUT_MS)
                    ?: return invalid("invalid_timeout_ms")
                val relative = try { relativePath(workingDir, allowRoot = true) }
                    catch (_: SecurityException) { return invalid("invalid_working_dir") }
                commands.conflict(target)?.let { return it }
                val prepared = shell.prepareCommand(command, relative, timeout)
                val preview = buildJsonObject {
                    put("command", command)
                    put("working_dir", prepared.directory)
                    put("timeout_ms", timeout)
                    put("wait_ms", wait)
                }
                return PreparedTool(preview) { withContext(Dispatchers.IO) {
                    val record = commands.start(target, prepared, wait)
                        ?: return@withContext failure("command_capacity_reached")
                    val end = record.end()
                    record.receipt(end) {
                        preview("stdout", record.capture.output.preview(finished = end != null))
                        preview("stderr", record.capture.error.preview(finished = end != null))
                    }
                } }
            }
            val id = arguments["command_id"].patchString()?.takeIf { it.isNotBlank() }
                ?: return invalid("invalid_command_id")
            if (contract == stopDefinition) return PreparedTool { withContext(Dispatchers.IO) {
                val record = commands.find(target, id) as? RunningCommand ?: return@withContext failure("command_unavailable")
                record.receipt(record.stop(), requestedStop = true)
            } }
            val stream = if ("stream" !in arguments) "stdout" else arguments["stream"].patchString()
            if (stream != "stdout" && stream != "stderr") return invalid("invalid_stream")
            val offset = arguments.number("offset", 0)?.takeIf { it >= 0 } ?: return invalid("invalid_offset")
            val limit = arguments.number("limit_bytes", COMMAND_PAGE_BYTES.toLong())?.takeIf { it in 4..COMMAND_PAGE_BYTES.toLong() }
                ?: return invalid("invalid_limit_bytes")
            return PreparedTool { withContext(Dispatchers.IO) {
                val record = commands.find(target, id) ?: return@withContext failure("command_unavailable")
                if (wait > 0 && record is RunningCommand) record.await(wait)
                val end = record.end()
                val source = if (stream == "stdout") record.capture.output else record.capture.error
                record.receipt(end) {
                    val page = source.page(offset, limit.toInt(), end != null)
                    put("outputRead", true)
                    put("text", page.text)
                    put("offset", page.offset)
                    put("nextOffset", page.nextOffset)
                    put("totalBytes", page.totalBytes)
                    put("skippedBytes", page.skippedBytes)
                }
            } }
        }
    } }

private fun JsonObject.number(key: String, default: Long): Long? = if (key !in this) default
    else (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

private fun failure(code: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
    put("ok", false); put("error", code)
}.toString())

private fun invalid(code: String) = PreparedTool(failure(code))

private fun JsonObjectBuilder.preview(name: String, preview: CommandPreview) {
    put(name, preview.text)
    put("${name}Info", buildJsonObject {
        put("totalBytes", preview.totalBytes)
        put("omittedBytes", preview.omittedBytes)
        put("storedBytes", preview.storedBytes)
    })
}

internal fun CommandRecord.receipt(end: CommandEnd?, requestedStop: Boolean = false,
                                   fields: JsonObjectBuilder.() -> Unit = {}): ToolExecutionResult {
    val result = (end as? CommandEnd.Exited)?.result
    val state = when {
        end == null -> "running"
        result?.timedOut == true -> "timed_out"
        !terminationKnown(end) || (result != null && result.exitCode < 0) -> "unconfirmed"
        end is CommandEnd.Stopped -> "stopped"
        end is CommandEnd.Failed -> "failed_to_start"
        else -> "exited"
    }
    val status = when {
        state == "unconfirmed" || state == "timed_out" -> ToolOutcomeStatus.UNCONFIRMED
        end == CommandEnd.Stopped && !requestedStop -> ToolOutcomeStatus.STOPPED
        state == "failed_to_start" || result?.exitCode?.let { it != 0 } == true -> ToolOutcomeStatus.FAILED
        else -> ToolOutcomeStatus.SUCCEEDED
    }
    return ToolExecutionResult(status, buildJsonObject {
        put("ok", status == ToolOutcomeStatus.SUCCEEDED)
        put("command_id", id)
        put("state", state)
        put("timedOut", result?.timedOut == true)
        if (result != null && result.exitCode >= 0) put("exitCode", result.exitCode)
        if (state == "timed_out" || state == "stopped" || state == "unconfirmed") {
            put("terminationConfirmed", state != "unconfirmed" && capture.stopConfirmed)
        }
        if (status == ToolOutcomeStatus.UNCONFIRMED) put("error", "command_outcome_unconfirmed")
        if (end is CommandEnd.Failed) {
            put("error", if (end.error is SshHostChanged) "ssh_host_changed" else "workspace_operation_failed")
            end.error.message?.let { put("message", it) }
        }
        fields()
    }.toString())
}
