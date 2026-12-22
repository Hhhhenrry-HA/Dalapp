package com.henry.dalapp.env

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger

/** Drain both pipes in bounded slices without allocating or waiting for EOF while the process is alive. */
suspend fun collectShellProcess(
    process: Process,
    timeoutMs: Long,
    capture: CommandCapture,
    keepStdinOpen: Boolean = false,
    domainExitCode: (Process) -> Int? = { if (it.isAlive) null else it.exitValue() },
    stop: (Process) -> Unit,
): ShellExecResult {
    val start = System.nanoTime()
    val deadline = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(1_000L, COMMAND_MAX_TIMEOUT_MS))
    val buffer = ByteArray(8192)
    capture.started()
    val outcome = try {
        if (!keepStdinOpen) process.outputStream.close()
        val stdout = process.inputStream
        val stderr = process.errorStream
        var code: Int?
        var timedOut: Boolean
        while (true) {
            currentCoroutineContext().ensureActive()
            drain(stdout, capture.stdout, buffer)
            drain(stderr, capture.stderr, buffer)
            code = domainExitCode(process)
            timedOut = code == null && System.nanoTime() - start >= deadline
            if (code != null || timedOut) break
            delay(10)
        }
        if (code != null) {
            // Snapshot both pipes. A surviving child can keep writing after the shell exits;
            // chasing its output until EOF would keep the group alive until the full timeout.
            val out = stdout.available()
            val err = stderr.available()
            drain(stdout, capture.stdout, buffer, out)
            drain(stderr, capture.stderr, buffer, err)
        }
        (code ?: -1) to timedOut
    } catch (_: IOException) {
        currentCoroutineContext().ensureActive()
        -1 to false
    } finally {
        try { stop(process) } finally {
            // Failing to close one pipe must not mask cancellation or block the others.
            try { closePipe { process.outputStream.close() } } finally {
                try { closePipe { process.inputStream.close() } } finally {
                    closePipe { process.errorStream.close() }
                }
            }
        }
    }
    return capture.result(if (capture.stopConfirmed) outcome.first else -1, outcome.second)
}

private val shellOutputLog = Logger.getLogger("DalappShellOutput")

private inline fun closePipe(close: () -> Unit) {
    try { close() } catch (failure: IOException) {
        shellOutputLog.log(Level.WARNING, "Cannot close command pipe", failure)
    }
}

private suspend fun drain(input: InputStream, output: OutputStream, buffer: ByteArray, limit: Int = 16 * buffer.size) {
    var remaining = limit
    while (remaining > 0) {
        currentCoroutineContext().ensureActive()
        val available = input.available()
        if (available <= 0) return
        val size = input.read(buffer, 0, minOf(available, buffer.size, remaining))
        if (size <= 0) return
        output.write(buffer, 0, size)
        remaining -= size
    }
}
