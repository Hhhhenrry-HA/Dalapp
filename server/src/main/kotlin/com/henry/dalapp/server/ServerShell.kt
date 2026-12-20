package com.henry.dalapp.server

import com.henry.dalapp.env.InteractiveTerminalSession
import com.henry.dalapp.env.PreparedCommand
import com.henry.dalapp.env.ShellExecResult
import com.henry.dalapp.env.ShellExecutionPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One non-interactive command as the daemon's Linux account, starting in the assistant's workspace.
 * The caller owns approval; whether a command may run is decided by the assistant's approval mode. */
internal class ServerShell(private val root: Path) : ShellExecutionPort {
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
            PreparedCommand(root.relativize(directory).toString().ifEmpty { "." }) {
                check(used.compareAndSet(false, true)) { "Prepared command was already used" }
                withContext(Dispatchers.IO) {
                    // An approval names a directory; never run it in one swapped in afterwards.
                    check(approved == listOf(snapshot(root), snapshot(directory))) { "Working directory changed" }
                    launchCommand(directory, command, timeoutMs.coerceIn(1_000L, 120_000L))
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

private suspend fun launchCommand(directory: Path, command: String, timeoutMs: Long): ShellExecResult {
    val stdout = CommandOutput(40_000)
    val stderr = CommandOutput(20_000)
    val start = System.nanoTime()
    currentCoroutineContext().ensureActive()
    val process = try {
        ProcessBuilder(SHELL, "-c", command).directory(directory.toFile()).apply {
            // The daemon's own variables (pairing, service settings) are not the command's environment.
            environment().clear()
            environment()["HOME"] = System.getProperty("user.home")
            environment()["PATH"] = ACCOUNT_PATH
            environment()["LANG"] = "C.UTF-8"
        }.start()
    } catch (_: IOException) {
        throw IOException("Cannot start command")
    }
    try {
        process.outputStream.close()
        while (true) {
            currentCoroutineContext().ensureActive()
            stdout.drain(process.inputStream)
            stderr.drain(process.errorStream)
            if (!process.isAlive) {
                stdout.drain(process.inputStream)
                stderr.drain(process.errorStream)
                return ShellExecResult(process.exitValue(), stdout.text(), stderr.text())
            }
            if (System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(timeoutMs)) {
                return ShellExecResult(-1, stdout.text(), stderr.text(), timedOut = true)
            }
            delay(10)
        }
    } catch (_: IOException) {
        currentCoroutineContext().ensureActive()
        // Launch succeeded but no exit was observed; the tool treats -1 as unconfirmed.
        return ShellExecResult(-1, stdout.text(), stderr.text())
    } finally {
        // Stop, timeout and revocation end the whole tree the command started, not only the shell.
        val tree = process.descendants().toList()
        tree.forEach { it.destroyForcibly() }
        if (process.isAlive) process.destroyForcibly()
        process.waitFor(2, TimeUnit.SECONDS)
    }
}

private class CommandOutput(private val limit: Int) {
    private val bytes = ByteArrayOutputStream(limit)
    private val buffer = ByteArray(8192)
    private var truncated = false

    fun drain(stream: InputStream) {
        // Give both streams, the deadline and cancellation a turn even under infinite output.
        repeat(16) {
            val available = stream.available()
            if (available <= 0) return
            val count = stream.read(buffer, 0, minOf(available, buffer.size))
            if (count <= 0) return
            val keep = minOf(count, limit - bytes.size())
            bytes.write(buffer, 0, keep)
            truncated = truncated || keep < count
        }
    }

    fun text(): String = bytes.toString(Charsets.UTF_8) + if (truncated) "\n[output truncated]" else ""
}
