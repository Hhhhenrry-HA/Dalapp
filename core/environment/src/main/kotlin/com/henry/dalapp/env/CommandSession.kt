package com.henry.dalapp.env

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.CurrentToolCall
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.PreparedTool
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.TurnToolWork
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

internal const val COMMAND_WAIT_MS = 5_000L
// A wait only suspends this turn; stopping the run cancels it. Builds take minutes, so allow two per poll.
internal const val COMMAND_MAX_WAIT_MS = 120_000L
internal const val COMMAND_TIMEOUT_MS = 30_000L
internal const val COMMAND_MAX_TIMEOUT_MS = 30 * 60 * 1_000L
private const val MAX_COMMANDS_PER_TURN = 16
private const val STOPPED_OUTPUT = -1
private const val OUTPUT_FORMAT = 1

/** Live output of one command for a reader of the chat. Memory only: it ends with the turn and is never stored.
 * Byte counts cover the whole stream; [exitCode] is known only after a normal exit. */
@Serializable
data class CommandTail(
    val stdout: String, val stderr: String, val stdoutBytes: Long, val stderrBytes: Long,
    val finished: Boolean, val exitCode: Int? = null,
) {
    companion object { const val BYTES = 8 * 1024 }
}

/** The turn owns every running command, its staged output and its workspace authorization. */
class CommandSession : Closeable, TurnToolWork {
    override val pending: Boolean get() = synchronized(this) { records.values.any { it.reported == null } }
    override val unconfirmed: Boolean get() = synchronized(this) {
        records.values.any { it.reported == ToolOutcomeStatus.UNCONFIRMED }
    }

    override fun recorded(receipt: AgentMessage) {
        val body = Json.parseToJsonElement(receipt.content).jsonObject
        val id = body["command_id"]?.jsonPrimitive?.content ?: return
        val state = body["state"]?.jsonPrimitive?.content ?: return
        if (state != "running") synchronized(this) {
            records[id]?.reported = checkNotNull(receipt.toolStatus)
        }
    }

    /** A foreground wait is not a workspace fence. Check before observing bytes or preparing mutations. */
    internal suspend fun conflict(target: String): PreparedTool? {
        val commands = synchronized(this) { records.values.filter { it.target == target } }
        for (record in commands) {
            val end = record.end()
            if (end != null && record.terminationKnown(end)) continue
            return PreparedTool(ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
                put("ok", false)
                put("error", if (end == null) "command_running" else "command_outcome_unconfirmed")
                put("command_id", record.id)
            }.toString()))
        }
        return null
    }

    override suspend fun settle(): List<AgentMessage> {
        val outstanding = synchronized(this) { records.values.filterIsInstance<RunningCommand>().filter { it.reported == null } }
        outstanding.forEach { if (!it.isFinished) it.requestStop() }
        return outstanding.map { command ->
            val end = command.join()
            val receipt = command.receipt(end) {
                if (command.target != LOCAL_WORKSPACE_ID) put("workspace", command.target)
            }
            synchronized(this) { command.reported = receipt.status }
            AgentMessage(role = MessageRole.TOOL, toolName = if (end == CommandEnd.Stopped) SHELL_STOP else SHELL_OUTPUT,
                content = receipt.contentJson, toolStatus = receipt.status)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val records = linkedMapOf<String, CommandRecord>()
    private val storageLock = Any()
    private var area: CommandSpillArea? = null
    @Volatile private var closed = false

    internal suspend fun start(target: String, prepared: PreparedCommand, waitMs: Long): RunningCommand? {
        currentCoroutineContext().ensureActive()
        val call = currentCoroutineContext()[CurrentToolCall]?.call?.wireId()
        val command = synchronized(this) {
            check(!closed)
            if (records.size >= MAX_COMMANDS_PER_TURN) {
                val oldest = records.values.firstOrNull {
                    it.reported != null && it.reported != ToolOutcomeStatus.UNCONFIRMED && it.capture.stopConfirmed
                } ?: return null
                records.remove(oldest.id)
                oldest.close()
            }
            val record = RunningCommand(UUID.randomUUID().toString(), target, CommandCapture(::spillDirectory))
            call?.let(record.calls::add)
            record.launch(scope, prepared)
            records[record.id] = record
            record
        }
        try {
            // Preparation and transport handshake do not count as an already running command.
            command.awaitStarted()
            if (waitMs > 0) command.await(waitMs)
            return command
        } catch (e: CancellationException) {
            command.requestStop()
            throw e
        }
    }

    /** Also remembers the calling tool step, so a reader can follow that step's command. */
    internal suspend fun find(target: String, id: String): CommandRecord? {
        val call = currentCoroutineContext()[CurrentToolCall]?.call?.wireId()
        return synchronized(this) {
            records[id]?.takeIf { it.target == target }?.also { record -> call?.let(record.calls::add) }
        }
    }

    /** The latest in-memory output of the command that a tool call of this turn started or addressed. */
    suspend fun tail(callId: String, limit: Int = CommandTail.BYTES): CommandTail? {
        val record = synchronized(this) {
            if (closed) null else records.values.lastOrNull { callId in it.calls }
        } ?: return null
        val end = record.end()
        val finished = end != null
        return CommandTail(record.capture.output.recent(limit, finished), record.capture.error.recent(limit, finished),
            record.capture.output.totalBytes(), record.capture.error.totalBytes(), finished,
            (end as? CommandEnd.Exited)?.result?.takeIf { !it.timedOut && it.exitCode >= 0 }?.exitCode)
    }

    /** Called between model requests by the owner, never while a tool is running. A failed
     * launch has no process output; neither an executing nor an uncertain command can park. */
    suspend fun saveOutputs(owner: String, open: () -> DataOutputStream): Boolean {
        val snapshot = synchronized(this) {
            check(!closed && !pending && !unconfirmed)
            records.values.toList()
        }.mapNotNull { record ->
            val end = checkNotNull(record.end())
            check(record.terminationKnown(end))
            when (end) {
                is CommandEnd.Failed -> null
                is CommandEnd.Exited -> record to end.result.exitCode.also { check(it >= 0 && !end.result.timedOut) }
                CommandEnd.Stopped -> record to STOPPED_OUTPUT
                CommandEnd.Unconfirmed -> error("Unconfirmed command")
            }
        }
        if (snapshot.isEmpty()) return false
        open().use { out ->
            out.writeInt(OUTPUT_FORMAT)
            out.writeUTF(owner)
            out.writeInt(snapshot.size)
            for ((record, code) in snapshot) {
                currentCoroutineContext().ensureActive()
                out.writeUTF(record.id)
                out.writeUTF(record.target)
                out.writeInt(code)
                record.capture.output.save(out)
                record.capture.error.save(out)
            }
        }
        return true
    }

    /** The host validates run ownership and the archive before allowing model requests. */
    fun restoreOutputs(owner: String, input: DataInputStream) {
        check(!closed && records.isEmpty())
        check(input.readInt() == OUTPUT_FORMAT && input.readUTF() == owner) { "Unexpected command output archive" }
        val count = input.readInt().also { require(it in 1..MAX_COMMANDS_PER_TURN) }
        repeat(count) {
            val id = input.readUTF().also { require(it !in records && UUID.fromString(it).toString() == it) }
            val target = input.readUTF().also { require(it.isNotBlank()) }
            val code = input.readInt().also { require(it >= 0 || it == STOPPED_OUTPUT) }
            val end = if (code == STOPPED_OUTPUT) CommandEnd.Stopped else CommandEnd.Exited(ShellExecResult(code, "", ""))
            val record = RecordedOutput(id, target, CommandCapture(::spillDirectory), end)
            records[id] = record // close() owns partial spills even if the archive is incomplete.
            record.reported = record.receipt(end).status
            record.capture.output.restore(input)
            record.capture.error.restore(input)
        }
        check(input.read() == -1)
    }

    private fun spillDirectory(): File? = synchronized(storageLock) {
        if (closed) null else (area ?: CommandSpillArea.open().also { area = it }).directory
    }

    override fun close() {
        val commands = synchronized(this) {
            if (closed) return
            closed = true
            records.values.toList().also { records.clear() }
        }
        scope.cancel()
        try { commands.forEach(CommandRecord::close) } finally {
            synchronized(storageLock) {
                area?.close()
                area = null
            }
        }
    }

    /** Wait for transport and process cleanup before relinquishing the server turn. */
    suspend fun awaitClosed() {
        check(closed)
        scope.coroutineContext[Job]?.join()
    }
}

internal sealed interface CommandEnd {
    class Exited(val result: ShellExecResult) : CommandEnd
    class Failed(val error: Exception) : CommandEnd
    object Stopped : CommandEnd
    object Unconfirmed : CommandEnd
}

internal class StopCommand : CancellationException()

internal sealed class CommandRecord(val id: String, val target: String, val capture: CommandCapture) : Closeable {
    // Guarded by the owning session. A running snapshot never acknowledges the final outcome.
    var reported: ToolOutcomeStatus? = null
    /** Wire IDs of the tool calls that started or addressed this command. Guarded by the owning session. */
    val calls = mutableSetOf<String>()
    abstract suspend fun end(): CommandEnd?
    fun terminationKnown(end: CommandEnd) = end != CommandEnd.Unconfirmed && capture.stopConfirmed
    override fun close() = capture.close()
}

private class RecordedOutput(id: String, target: String, capture: CommandCapture, val terminal: CommandEnd) :
    CommandRecord(id, target, capture) {
    override suspend fun end() = terminal
}

internal class RunningCommand(id: String, target: String, capture: CommandCapture) : CommandRecord(id, target, capture) {
    private val completed = CompletableDeferred<CommandEnd>()
    private lateinit var job: Job
    val isFinished get() = completed.isCompleted

    fun launch(scope: CoroutineScope, prepared: PreparedCommand) {
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                currentCoroutineContext().ensureActive()
                val result = prepared.run(capture)
                if (result.exitCode < 0 && !result.timedOut) capture.markStopUnconfirmed()
                completed.complete(CommandEnd.Exited(result))
            } catch (e: CancellationException) {
                completed.complete(if (capture.stopConfirmed) CommandEnd.Stopped else CommandEnd.Unconfirmed)
                throw e
            } catch (e: Exception) {
                if (e is SshCommandUnconfirmed || capture.ready.isCompleted || !capture.stopConfirmed) {
                    capture.markStopUnconfirmed()
                    completed.complete(CommandEnd.Unconfirmed)
                } else completed.complete(CommandEnd.Failed(e))
            } finally {
                capture.started()
            }
        }
        job.invokeOnCompletion {
            // A cancellation before the dispatcher ran the body still needs a terminal receipt.
            completed.complete(CommandEnd.Stopped)
            capture.started()
        }
        job.start()
    }

    suspend fun awaitStarted() = capture.ready.await()
    suspend fun await(waitMs: Long) { withTimeoutOrNull(waitMs) { completed.await() } }
    override suspend fun end(): CommandEnd? = if (isFinished) completed.await() else null
    fun requestStop() { job.cancel(StopCommand()) }
    suspend fun join(): CommandEnd { job.join(); return completed.await() }
    suspend fun stop(): CommandEnd { requestStop(); return join() }
}
