package com.henry.dalapp.env

import com.jcraft.jsch.ChannelSftp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

internal class SftpRequestTimeout(timeoutMs: Long, cause: Throwable?) :
    IOException("SFTP operation timed out after $timeoutMs ms", cause)

// Independent of the caller: JSch can keep reading replies while unwinding an
// interrupted file stream, and transaction rollback runs in NonCancellable.
private val deadlineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Called under the SFTP lock; the captured channel is never reused after a timeout. */
internal fun <T> sftpWithDeadline(channel: ChannelSftp, timeoutMs: Long, operation: () -> T): T {
    val worker = Thread.currentThread()
    val guard = Any()
    var finished = false
    var expired = false
    val watchdog = deadlineScope.launch(start = CoroutineStart.UNDISPATCHED) {
        delay(timeoutMs)
        val close = synchronized(guard) {
            // Do not interrupt a pooled worker after its request has returned.
            if (finished) false else {
                expired = true
                worker.interrupt()
                true
            }
        }
        // Interrupt wakes ordinary replies and the startup handshake; closing
        // the channel also ends any further reads in JSch's stream cleanup.
        if (close) channel.disconnect()
    }
    try {
        val result = runCatching(operation)
        val timedOut = synchronized(guard) {
            finished = true
            expired
        }
        if (timedOut) {
            Thread.interrupted()
            throw SftpRequestTimeout(timeoutMs, result.exceptionOrNull())
        }
        return result.getOrThrow()
    } finally {
        watchdog.cancel()
    }
}
