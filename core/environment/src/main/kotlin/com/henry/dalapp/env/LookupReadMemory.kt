package com.henry.dalapp.env

import com.henry.dalapp.agent.MessageAttachment
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Shared across turns and workspaces in this process; charges transient lookup content, not task count. */
internal object LookupReadMemory {
    // One maximum-size file fits. Allow for bytes, UTF-8 decoding, normalization and grep's current line.
    private const val PER_SOURCE_BYTE = 9L
    private const val OVERHEAD = 16L * 1024
    private val budget = ReadByteBudget(OVERHEAD + PER_SOURCE_BYTE * MessageAttachment.MAX_BYTES)

    suspend fun <T> read(entry: FileEntry, files: FileAccess, use: suspend (Result<ByteArray>) -> T): T {
        // An invalid size has no content allocation, but still follows the lookup's normal read error path.
        val size = entry.size.takeIf { it in 0..MessageAttachment.MAX_BYTES } ?: 0L
        return budget.withBytes(OVERHEAD + PER_SOURCE_BYTE * size) {
            val bytes = try {
                checkReadSize(entry.size)
                Result.success(files.read(entry.path, expectedSize = entry.size))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Result.failure(e)
            }
            use(bytes)
        }
    }
}

internal class ReadByteBudget(private val capacity: Long) {
    private val available = MutableStateFlow(capacity)
    private val admission = Mutex()

    suspend fun <T> withBytes(bytes: Long, block: suspend () -> T): T {
        require(bytes in 1..capacity)
        // Reserve the entire request or nothing. Later readers cannot starve a large request.
        admission.withLock {
            available.first { it >= bytes }
            available.update { it - bytes }
        }
        try {
            currentCoroutineContext().ensureActive()
            return block()
        } finally {
            available.update { it + bytes }
        }
    }
}
