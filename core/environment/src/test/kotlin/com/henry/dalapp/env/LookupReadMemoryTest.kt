package com.henry.dalapp.env

import com.henry.dalapp.agent.MessageAttachment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class LookupReadMemoryTest {
    @Test fun readAndGrepShareTheContentBudgetAcrossIndependentSpaces() = runTest {
        val firstEntered = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            lookup(ToolNames.READ, buildJsonObject { put("path", "large.txt") }, largeFile(firstEntered))
        }
        firstEntered.await()
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            lookup(ToolNames.GREP, buildJsonObject { put("pattern", "find me") }, largeFile(secondEntered))
        }
        assertFalse(secondEntered.isCompleted)
        first.cancelAndJoin()
        secondEntered.await()
        second.cancelAndJoin()
    }

    private fun largeFile(entered: CompletableDeferred<Unit>): FileAccess = object : FileAccess {
        private val file = FileEntry("large.txt", directory = false, size = MessageAttachment.MAX_BYTES)
        override suspend fun stat(path: String): FileEntry? = file.takeIf { path == it.path }
        override suspend fun list(path: String): List<FileEntry> = listOf(file)
        override suspend fun read(path: String, expectedSize: Long?): ByteArray {
            entered.complete(Unit)
            awaitCancellation()
        }
    }

    @Test fun cancellingWhileQueuedDoesNotReleaseBytesOwnedByOtherReaders() = runTest {
        val budget = ReadByteBudget(100)
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            budget.withBytes(60) { awaitCancellation() }
        }
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            budget.withBytes(60) { error("Read should still be queued") }
        }
        cancelled.cancelAndJoin()
        val admitted = CompletableDeferred<Unit>()
        val reader = launch(start = CoroutineStart.UNDISPATCHED) {
            budget.withBytes(60) { admitted.complete(Unit) }
        }
        assertFalse(admitted.isCompleted)
        holder.cancelAndJoin()
        admitted.await()
        reader.join()
    }

    @Test fun boundedStreamRejectsGrowthAndShrinkageRatherThanObservingATruncatedFile() {
        assertArrayEquals(byteArrayOf(1, 2), byteArrayOf(1, 2).inputStream().readFileBytes(2))
        assertThrows(IOException::class.java) { byteArrayOf(1, 2, 3).inputStream().readFileBytes(2) }
        assertThrows(IOException::class.java) { byteArrayOf(1).inputStream().readFileBytes(2) }
        assertThrows(IOException::class.java) { byteArrayOf(1).inputStream().readFileBytes(0) }
    }
}
