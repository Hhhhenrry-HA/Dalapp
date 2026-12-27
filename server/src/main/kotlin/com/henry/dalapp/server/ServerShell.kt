package com.henry.dalapp.server

import com.henry.dalapp.env.CommandCapture
import com.henry.dalapp.env.InteractiveTerminalSession
import com.henry.dalapp.env.collectShellProcess
import com.henry.dalapp.env.PreparedCommand
import com.henry.dalapp.env.ShellExecResult
import com.henry.dalapp.env.ShellExecutionPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/** One non-interactive command as the daemon's Linux account, starting in the assistant's workspace.
 * The caller owns approval; whether a command may run is decided by the assistant's approval mode.
 * [toolDirs] are a project's registered tool folders; the assistant's own workspace has none. */
internal class ServerShell(private val root: Path, private val toolDirs: List<Path> = emptyList()) : ShellExecutionPort {
    override suspend fun openInteractiveTerminal(cols: Int, rows: Int): InteractiveTerminalSession =
        throw UnsupportedOperationException("Server shell has no interactive terminal")

    override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long): PreparedCommand =
        withContext(Dispatchers.IO) {
            require(command.isNotBlank() && '\u0000' !in command)
            require(root.isAbsolute && root == root.normalize() && root.parent != null)
            val relative = Path.of(relativeWorkingDir)
            require(!relative.isAbsolute && relative.none { it.toString() == ".." }) { "Invalid working directory" }
            val directory = root.resolve(relative).normalize()
            val approved = listOf(snapshot(root), snapshot(directory))
            val used = AtomicBoolean()
            PreparedCommand.capturing(root.relativize(directory).toString().ifEmpty { "." }) { capture ->
                check(used.compareAndSet(false, true)) { "Prepared command was already used" }
                withContext(Dispatchers.IO) {
                    // An approval names a directory; never run it in one swapped in afterwards.
                    check(approved == listOf(snapshot(root), snapshot(directory))) { "Working directory changed" }
                    launchCommand(directory, command, timeoutMs, capture, toolDirs)
                }
            }
        }

    private fun snapshot(path: Path): Any = try {
        check(path.toRealPath() == path) { "Working directory is an alias" }
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(attrs.isDirectory) { "Working directory must be an existing directory" }
        checkNotNull(attrs.fileKey()) { "Cannot identify working directory" }
    } catch (_: IOException) {
        throw IOException("Cannot access the selected working directory")
    }
}

private const val SHELL = "/bin/sh"
private const val ACCOUNT_PATH = "/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin"
private val processLog = Logger.getLogger("DalappServerShell")

// Keep the session leader (and thus the process-group ID) alive after the user shell has exited.
// The control pipe is not inherited as stdin by the user command.
private val supervisor = """
    IFS= read -r start || exit 125
    [ "${'$'}start" = start ] || exit 125
    /bin/sh -c "${'$'}1" </dev/null
    printf '%s\n' "${'$'}?" > "${'$'}2" || exit 125
    IFS= read -r unused
""".trimIndent()

/** Pure: the daemon's own variables (pairing, service settings) are not the command's environment. */
internal fun linuxEnvironment(home: String, toolDirs: List<Path>, javaHome: Path?): Map<String, String> = buildMap {
    put("HOME", home)
    put("PATH", commandSearchPath(toolDirs, ACCOUNT_PATH.split(':'), ':'))
    put("LANG", "C.UTF-8")
    javaHome?.let { put("JAVA_HOME", it.toString()) }
}

private suspend fun launchCommand(
    directory: Path, command: String, timeoutMs: Long, capture: CommandCapture, toolDirs: List<Path>,
): ShellExecResult {
    val setsid = systemExecutable("setsid")
    val kill = systemExecutable("kill")
    val status = Files.createTempFile("dalapp-exit-", ".status")
    try {
        currentCoroutineContext().ensureActive()
        val process = ProcessBuilder(setsid, SHELL, "-c", supervisor, "dalapp-command", command, status.toString())
            .directory(directory.toFile()).apply {
                environment().clear()
                environment().putAll(linuxEnvironment(System.getProperty("user.home"), toolDirs, commandJavaHome(toolDirs, "java")))
            }.start()
        val pid = process.pid()
        // Don't let the supervisor execute the command until setsid has isolated this exact child.
        // A failed/forked setsid or inaccessible procfs must not run an untracked command.
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (linuxGroup(pid) != pid) {
                currentCoroutineContext().ensureActive()
                if (!process.isAlive || System.nanoTime() - deadline >= 0) throw IOException("Cannot isolate command process group")
                kotlinx.coroutines.delay(5)
            }
            currentCoroutineContext().ensureActive()
        } catch (failure: Throwable) {
            process.destroyForcibly()
            closeUncollected(process)
            throw failure
        }
        try {
            process.outputStream.write("start\n".encodeToByteArray())
            process.outputStream.flush()
        } catch (failure: IOException) {
            try { stopGroup(process, kill, capture) } finally { closeUncollected(process) }
            throw failure
        }
        return collectShellProcess(process, timeoutMs, capture, keepStdinOpen = true, domainExitCode = {
            if (!it.isAlive) -1 else Files.readString(status).takeIf { text -> text.endsWith('\n') }?.trim()?.toIntOrNull()
        }) { stopGroup(it, kill, capture) }
    } finally {
        try { Files.deleteIfExists(status) } catch (failure: IOException) {
            processLog.log(Level.WARNING, "Cannot remove command exit status", failure)
        }
    }
}

private fun closeUncollected(process: Process) {
    for (pipe in listOf(process.outputStream, process.inputStream, process.errorStream)) {
        try { pipe.close() } catch (failure: IOException) {
            processLog.log(Level.WARNING, "Cannot close supervisor pipe", failure)
        }
    }
}

private fun systemExecutable(name: String): String = listOf("/usr/bin/$name", "/bin/$name")
    .firstOrNull { Files.isExecutable(Path.of(it)) } ?: throw IOException("Missing Linux command supervisor utility: $name")

private fun stopGroup(process: Process, kill: String, capture: CommandCapture) {
    val pid = process.pid()
    try {
        // Never signal a negative PID if this original, anchored group cannot be verified.
        if (!process.isAlive || linuxGroup(pid) != pid || !process.isAlive) {
            capture.markStopUnconfirmed()
            return
        }
        val signal = ProcessBuilder(kill, "-KILL", "--", "-$pid")
            .redirectInput(java.io.File("/dev/null"))
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        if (!signal.waitFor(2, TimeUnit.SECONDS)) {
            signal.destroyForcibly()
            capture.markStopUnconfirmed()
            return
        }
        if (signal.exitValue() != 0) {
            capture.markStopUnconfirmed()
            return
        }
        while (process.isAlive || groupHasLiveMembers(pid)) {
            if (System.nanoTime() - deadline >= 0) {
                capture.markStopUnconfirmed()
                return
            }
            Thread.sleep(10)
        }
    } catch (failure: IOException) {
        processLog.log(Level.WARNING, "Cannot verify command process group cleanup", failure)
        capture.markStopUnconfirmed()
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        capture.markStopUnconfirmed()
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

private val proc = Path.of("/proc")

private fun procFields(pid: Path): List<String> = Files.readString(pid.resolve("stat"), Charsets.ISO_8859_1)
    .substringAfterLast(") ", "").trim().split(' ')

private fun linuxGroup(pid: Long): Long? = try {
    val stat = procFields(proc.resolve(pid.toString()))
    stat.getOrNull(2)?.toLongOrNull()?.takeIf { stat.getOrNull(3)?.toLongOrNull() == pid }
} catch (_: java.nio.file.NoSuchFileException) { null }

private fun groupHasLiveMembers(group: Long): Boolean = Files.newDirectoryStream(proc).use { entries ->
    entries.any { pid ->
        if (pid.fileName.toString().toLongOrNull() == null) false else try {
            val stat = procFields(pid)
            stat.getOrNull(2)?.toLongOrNull() == group && stat.first() !in setOf("Z", "X", "x")
        } catch (_: java.nio.file.NoSuchFileException) { false }
        catch (_: java.nio.file.AccessDeniedException) { false } // e.g. procfs hidepid for another UID
        catch (failure: IOException) {
            if (Files.notExists(pid)) false else throw failure // process disappeared between open and read
        }
    }
}
