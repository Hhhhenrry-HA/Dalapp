package com.henry.dalapp.storage

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.ToolOutcomeStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalTurnAttachmentsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun currentInputCannotReadAnUnlistedOwnedFileOrAnyFileOutsideTheAttachmentStore() = runTest {
        val store = AttachmentStore(folder.newFolder())
        val owned = store.fileFor("input.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val old = store.fileFor("older.bin").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val otherDirectory = folder.newFile("unrelated.bin").apply { writeBytes(byteArrayOf(7, 8, 9)) }
        fun descriptor(file: java.io.File) = MessageAttachment(name = file.name, mimeType = "application/octet-stream",
            localPath = file.absolutePath, sizeBytes = file.length())
        val current = descriptor(owned)
        val previous = descriptor(old)
        val escaped = descriptor(otherDirectory)
        val tool = checkNotNull(store.turnAttachmentTool(listOf(current, escaped)))
        fun select(file: MessageAttachment) = JsonObject(mapOf("id" to JsonPrimitive(file.id)))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tool.execute(select(current)).status)
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(select(previous)).status)
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(select(escaped)).status)
    }
}
