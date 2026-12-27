package com.henry.dalapp.env

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/*
 * A project folder on a paired Dalapp host, used by an assistant running elsewhere (the phone).
 * The caller's FileSpace coordinates transactions exactly as for SSH; the host only executes
 * primitives inside the registered folder and runs commands there. Commands run as the host's
 * daemon account. The working directory is not a sandbox.
 */

const val PROJECT_CHUNK_BYTES = 1024 * 1024
const val PROJECT_POLL_MS = 10_000L
private const val PROJECT_STOP_WAIT_MS = 15_000L
private const val PROJECT_RESULT_RETENTION_MS = 5 * 60_000L

@Serializable
enum class ProjectOp { STAT, LIST, READ, DIGEST, MKDIR, PUT, APPEND, RENAME, REMOVE, COPY_MODE, EXEC, POLL, STOP }

@Serializable
data class ProjectCall(
    val project: String,
    val op: ProjectOp,
    val path: String = "",
    val target: String = "",
    val offset: Long = 0,
    /** Base64 slice for PUT and APPEND, at most [PROJECT_CHUNK_BYTES] decoded. */
    val data: String = "",
    val directory: Boolean = false,
    val command: String = "",
    val timeoutMs: Long = 0,
    /** Chosen by the caller before EXEC, so a lost EXEC reply can still be stopped. */
    val execId: String = "",
) {
    override fun toString() = "ProjectCall($op)"
}

@Serializable
data class ProjectEntry(
    val path: String, val directory: Boolean, val size: Long,
    val revision: String = "", val blocked: Boolean = false, val identity: String = "",
)

@Serializable
enum class ProjectFailure { MISSING, EXISTS, NOT_DIRECTORY, NOT_EMPTY, UNSAFE, CONFLICT, INVALID, IO }

@Serializable
enum class ProjectExecState { RUNNING, EXITED, STOPPED, UNCONFIRMED }

@Serializable
data class ProjectResult(
    val entry: ProjectEntry? = null,
    val entries: List<ProjectEntry> = emptyList(),
    val data: String = "",
    val digest: String = "",
    /** A definite filesystem outcome inside the folder. Authorization failures are host errors instead. */
    val failure: ProjectFailure? = null,
    val message: String = "",
    val paths: List<String> = emptyList(),
    val state: ProjectExecState? = null,
    val exec: ShellExecResult? = null,
)

/** The host refused the call outright (for example a revoked grant). Nothing was executed. */
class ProjectRejected(val code: String) : IOException("Project workspace refused: $code")

/** Delivers one call to the owning host. Transport loss throws IOException; refusal throws [ProjectRejected]. */
fun interface ProjectChannel {
    suspend fun call(call: ProjectCall): ProjectResult
}

private fun FileEntry.wire() = ProjectEntry(path, directory, size, revision, blocked, identity)
private fun ProjectEntry.local() = FileEntry(path, directory, size, revision, blocked, identity)

internal class RemoteProjectFiles(private val project: String, private val channel: ProjectChannel) : FileBackend {
    private suspend fun send(call: ProjectCall): ProjectResult {
        val result = channel.call(call)
        val failure = result.failure ?: return result
        val path = call.path
        throw when (failure) {
            ProjectFailure.MISSING -> NoSuchFileException(path)
            ProjectFailure.EXISTS -> FileAlreadyExistsException(call.target.ifEmpty { path })
            ProjectFailure.NOT_DIRECTORY -> NotDirectoryException(path)
            ProjectFailure.NOT_EMPTY -> DirectoryNotEmptyException(path)
            ProjectFailure.UNSAFE -> SecurityException(result.message.ifEmpty { "Unsafe path: $path" })
            ProjectFailure.CONFLICT -> WorkspaceConflict(result.paths.ifEmpty { listOf(path) })
            ProjectFailure.INVALID -> IllegalArgumentException(result.message.ifEmpty { "Invalid request: $path" })
            ProjectFailure.IO -> IOException(result.message.ifEmpty { "Project file operation failed: $path" })
        }
    }

    private fun call(op: ProjectOp, path: String = "", target: String = "", offset: Long = 0, data: String = "",
                     directory: Boolean = false) = ProjectCall(project, op, path, target, offset, data, directory)

    override suspend fun stat(path: String): FileEntry? = send(call(ProjectOp.STAT, path)).entry?.local()

    override suspend fun list(path: String): List<FileEntry> = send(call(ProjectOp.LIST, path)).entries.map { it.local() }

    override suspend fun read(path: String, expectedSize: Long?): ByteArray {
        val first = send(call(ProjectOp.READ, path))
        val entry = checkNotNull(first.entry)
        checkReadSnapshot(entry.size, expectedSize)
        val out = ByteArray(entry.size.toInt())
        var offset = 0
        var chunk = first
        while (true) {
            if (chunk.entry != entry) throw IOException("File size changed during lookup")
            val bytes = Base64.getDecoder().decode(chunk.data)
            if (offset + bytes.size > out.size || bytes.isEmpty() && offset < out.size) throw IOException("File size changed during lookup")
            bytes.copyInto(out, offset)
            offset += bytes.size
            if (offset == out.size) return out
            chunk = send(call(ProjectOp.READ, path, offset = offset.toLong()))
        }
    }

    override suspend fun digest(path: String): String = send(call(ProjectOp.DIGEST, path)).digest

    override suspend fun mkdir(path: String) { send(call(ProjectOp.MKDIR, path)) }

    override suspend fun put(path: String, bytes: ByteArray) {
        val encoder = Base64.getEncoder()
        var offset = 0
        do {
            val end = minOf(bytes.size, offset + PROJECT_CHUNK_BYTES)
            val data = encoder.encodeToString(bytes.copyOfRange(offset, end))
            send(call(if (offset == 0) ProjectOp.PUT else ProjectOp.APPEND, path, offset = offset.toLong(), data = data))
            offset = end
        } while (offset < bytes.size)
    }

    override suspend fun rename(from: String, to: String) { send(call(ProjectOp.RENAME, from, to)) }
    override suspend fun remove(path: String, directory: Boolean) { send(call(ProjectOp.REMOVE, path, directory = directory)) }
    override suspend fun copyMode(from: String, to: String) { send(call(ProjectOp.COPY_MODE, from, to)) }
}

/** The caller side of one host project. Approval happens here, under the assistant's own mode. */
class RemoteProjectWorkspace(
    override val status: EnvironmentStatus,
    private val channel: ProjectChannel,
    fileMutex: Mutex = Mutex(),
) : WorkspacePort, ShellExecutionPort {
    init { require(status.kind == EnvironmentKind.PROJECT_WORKSPACE) }

    override val files = FileSpace(RemoteProjectFiles(status.id, channel), fileMutex)

    override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long): PreparedCommand {
        val directory = listOf(status.rootPath.trimEnd('/', '\\'), relativeWorkingDir).filter(String::isNotEmpty).joinToString("/")
        return PreparedCommand.capturing(directory) { capture -> run(command, relativeWorkingDir, timeoutMs, capture) }
    }

    private suspend fun run(command: String, directory: String, timeoutMs: Long, capture: CommandCapture): ShellExecResult {
        val id = UUID.randomUUID().toString()
        fun call(op: ProjectOp) = ProjectCall(status.id, op, execId = id)
        var dispatched = false
        try {
            var result = try {
                dispatched = true
                channel.call(ProjectCall(status.id, ProjectOp.EXEC, path = directory, command = command,
                    timeoutMs = timeoutMs, execId = id))
            } catch (refused: ProjectRejected) {
                throw refused
            } catch (lost: IOException) {
                // The host may have started the command without the reply arriving.
                capture.markStopUnconfirmed()
                throw lost
            }
            result.failure?.let { throw IOException(result.message.ifEmpty { it.name }) }
            capture.started()
            while (result.state == ProjectExecState.RUNNING) {
                result = try { channel.call(call(ProjectOp.POLL)) } catch (lost: IOException) {
                    capture.markStopUnconfirmed()
                    throw lost
                }
            }
            val exec = result.exec
            if (result.state != ProjectExecState.EXITED || exec == null) {
                capture.markStopUnconfirmed()
                throw IOException(result.message.ifEmpty { "Command outcome on the host is unconfirmed" })
            }
            capture.stdout.write(exec.stdout.encodeToByteArray())
            capture.stderr.write(exec.stderr.encodeToByteArray())
            return exec
        } catch (stop: CancellationException) {
            if (!dispatched) throw stop
            val state = withContext(NonCancellable) {
                try { channel.call(call(ProjectOp.STOP)).state } catch (_: Exception) { null }
            }
            if (state != ProjectExecState.STOPPED && state != ProjectExecState.EXITED) capture.markStopUnconfirmed()
            throw stop
        }
    }

    override suspend fun openInteractiveTerminal(cols: Int, rows: Int): InteractiveTerminalSession =
        throw UnsupportedOperationException("Project workspaces have no interactive terminal")
}

/** Host side: executes one file primitive inside a registered folder. Build per call; it holds no state. */
class ProjectFileHost(root: Path, links: WorkspaceFileLinks) {
    private val files = LocalFiles(root, EnvironmentKind.PROJECT_WORKSPACE, links)

    suspend fun execute(call: ProjectCall): ProjectResult = try {
        val path = call.path
        val mutates = call.op !in setOf(ProjectOp.STAT, ProjectOp.LIST, ProjectOp.READ, ProjectOp.DIGEST)
        // Only lookups can address the folder itself; it is never created, moved or removed from here.
        require(!mutates || path.isNotEmpty() && (call.target.isNotEmpty() ||
            call.op != ProjectOp.RENAME && call.op != ProjectOp.COPY_MODE)) { "Invalid path" }
        when (call.op) {
            ProjectOp.STAT -> ProjectResult(entry = files.stat(path)?.wire())
            ProjectOp.LIST -> ProjectResult(entries = files.list(path).map { it.wire() })
            ProjectOp.READ -> {
                val (entry, bytes) = files.readRange(path, call.offset, PROJECT_CHUNK_BYTES)
                ProjectResult(entry = entry.wire(), data = Base64.getEncoder().encodeToString(bytes))
            }
            ProjectOp.DIGEST -> ProjectResult(digest = files.digest(path))
            ProjectOp.MKDIR -> { files.mkdir(path); ProjectResult() }
            ProjectOp.PUT, ProjectOp.APPEND -> {
                val bytes = Base64.getDecoder().decode(call.data)
                require(bytes.size <= PROJECT_CHUNK_BYTES) { "Chunk too large" }
                if (call.op == ProjectOp.PUT) {
                    require(call.offset == 0L) { "Invalid offset" }
                    files.put(path, bytes)
                } else files.append(path, call.offset, bytes)
                ProjectResult()
            }
            ProjectOp.RENAME -> { files.rename(path, call.target); ProjectResult() }
            ProjectOp.REMOVE -> { files.remove(path, call.directory); ProjectResult() }
            ProjectOp.COPY_MODE -> { files.copyMode(path, call.target); ProjectResult() }
            ProjectOp.EXEC, ProjectOp.POLL, ProjectOp.STOP -> throw IllegalArgumentException("Not a file operation")
        }
    } catch (e: CancellationException) { throw e }
      catch (_: NoSuchFileException) { ProjectResult(failure = ProjectFailure.MISSING) }
      catch (_: FileAlreadyExistsException) { ProjectResult(failure = ProjectFailure.EXISTS) }
      catch (_: NotDirectoryException) { ProjectResult(failure = ProjectFailure.NOT_DIRECTORY) }
      catch (_: DirectoryNotEmptyException) { ProjectResult(failure = ProjectFailure.NOT_EMPTY) }
      catch (e: SecurityException) { ProjectResult(failure = ProjectFailure.UNSAFE, message = e.message.orEmpty()) }
      catch (e: WorkspaceConflict) { ProjectResult(failure = ProjectFailure.CONFLICT, paths = e.paths) }
      catch (e: IllegalArgumentException) { ProjectResult(failure = ProjectFailure.INVALID, message = e.message.orEmpty()) }
      catch (e: IllegalStateException) { ProjectResult(failure = ProjectFailure.INVALID, message = e.message.orEmpty()) }
      // Platform messages can carry absolute host paths. Only the failure kind leaves the host.
      catch (e: IOException) { ProjectResult(failure = ProjectFailure.IO, message = e.javaClass.simpleName) }
}

/**
 * Host side: commands started by remote callers. Process state lives only in this run; a restarted
 * host answers UNCONFIRMED for an unknown command. [caller] binds each command to one project and assistant.
 */
class ProjectCommands(private val scope: CoroutineScope) {
    private class Exec(val caller: String, val job: Job, val done: CompletableDeferred<ProjectResult>) {
        @Volatile var finishedAt = 0L
    }

    private val execs = ConcurrentHashMap<String, Exec>()

    private fun sweep(now: Long = System.currentTimeMillis()) {
        execs.entries.removeIf { (_, exec) -> exec.finishedAt != 0L && now - exec.finishedAt > PROJECT_RESULT_RETENTION_MS }
    }

    suspend fun start(caller: String, call: ProjectCall, shell: () -> ShellExecutionPort): ProjectResult {
        sweep()
        val id = call.execId
        val valid = try { UUID.fromString(id).toString() == id } catch (_: IllegalArgumentException) { false }
        if (!valid || call.command.isBlank() || call.timeoutMs !in 1..COMMAND_MAX_TIMEOUT_MS) {
            return ProjectResult(failure = ProjectFailure.INVALID)
        }
        execs[id]?.let { return if (it.caller == caller) wait(it, 0) else ProjectResult(failure = ProjectFailure.INVALID) }
        val prepared = try { shell().prepareCommand(call.command, call.path, call.timeoutMs) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { return ProjectResult(failure = ProjectFailure.INVALID, message = e.javaClass.simpleName) }
        val done = CompletableDeferred<ProjectResult>()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val capture = CommandCapture()
            try {
                val result = prepared.run(capture)
                done.complete(ProjectResult(state = ProjectExecState.EXITED, exec = result))
            } catch (e: CancellationException) {
                done.complete(ProjectResult(state = if (capture.stopConfirmed) ProjectExecState.STOPPED else ProjectExecState.UNCONFIRMED))
                throw e
            } catch (_: Exception) {
                done.complete(ProjectResult(state = ProjectExecState.UNCONFIRMED))
            } finally {
                capture.close()
            }
        }
        val exec = Exec(caller, job, done)
        job.invokeOnCompletion {
            // Cancelled before the body ran: nothing was started.
            done.complete(ProjectResult(state = ProjectExecState.STOPPED))
            exec.finishedAt = System.currentTimeMillis()
        }
        execs[id] = exec
        job.start()
        return wait(exec, 0)
    }

    suspend fun poll(caller: String, id: String): ProjectResult {
        sweep()
        val exec = execs[id]?.takeIf { it.caller == caller } ?: return unknown()
        return wait(exec, PROJECT_POLL_MS)
    }

    suspend fun stop(caller: String, id: String): ProjectResult {
        val exec = execs[id]?.takeIf { it.caller == caller } ?: return unknown()
        exec.job.cancel()
        return withTimeoutOrNull(PROJECT_STOP_WAIT_MS) { exec.done.await() } ?: ProjectResult(state = ProjectExecState.UNCONFIRMED)
    }

    /** A revoked grant ends the caller's running commands as well as its future calls. */
    fun revoke(granted: (String) -> Boolean) {
        for (exec in execs.values) if (!granted(exec.caller)) exec.job.cancel()
    }

    private suspend fun wait(exec: Exec, millis: Long): ProjectResult =
        (if (millis == 0L) exec.done.takeIf { it.isCompleted }?.await() else withTimeoutOrNull(millis) { exec.done.await() })
            ?: ProjectResult(state = ProjectExecState.RUNNING)

    private fun unknown() = ProjectResult(state = ProjectExecState.UNCONFIRMED, message = "Unknown command")
}
