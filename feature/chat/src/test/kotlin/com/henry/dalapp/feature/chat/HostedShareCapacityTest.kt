package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.host.HostUpload
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.storage.HostedDraft
import org.junit.Assert.*
import org.junit.Test

class HostedShareCapacityTest {
    @Test fun textCapacityCountsTheNewlineAndAllowsRetryAfterTrimming() {
        val text = "x".repeat(HostWire.MAX_CHAT_CHARS - 1)
        val before = HostedDraft(text = text)
        assertFalse(before.hasShareRoom("y", 0))
        assertTrue(before.hasShareRoom("", 0))
        assertTrue(before.copy(text = text.dropLast(1)).hasShareRoom("y", 0))
        assertTrue(before.completedShares.isEmpty())
    }

    @Test fun onlyRecentShareReceiptsAreRetainedAcrossNormalSends() {
        val draft = (1..100).fold(HostedDraft()) { current, index ->
            current.appendShare("request-$index", "incoming", emptyList()).clearContent()
        }
        assertTrue(draft.completedShares.size <= 16)
        assertTrue("request-100" in draft.completedShares)
        assertEquals(draft, draft.appendShare("request-100", "duplicate", emptyList()))
    }

    @Test fun remoteGroupUploadRequiresAValidBatchBeforePublishingTheQuestion() {
        val file = MessageAttachment(name = "report", mimeType = "application/octet-stream", localPath = "", sizeBytes = 1)
        assertTrue(HostUpload.accepts(List(HostUpload.MAX_FILES) { file.copy(id = it.toString()) }))
        assertFalse(HostUpload.accepts(List(HostUpload.MAX_FILES + 1) { file.copy(id = it.toString()) }))
        assertFalse(HostUpload.accepts(listOf(file.copy(sizeBytes = 0))))
        assertFalse(HostUpload.accepts(listOf(file, file)))
        val full = List(2) { file.copy(id = it.toString(), sizeBytes = HostUpload.MAX_BATCH_BYTES / 2) }
        assertTrue(HostUpload.accepts(full))
        assertFalse(HostUpload.accepts(full + file))
    }

    @Test fun countAndBatchByteLimitsAreIndependentAndAllowExactCapacity() {
        val files = List(HostUpload.MAX_FILES - 1) {
            MessageAttachment(name = "file-$it", mimeType = "application/octet-stream", localPath = "", sizeBytes = 1)
        }
        val draft = HostedDraft(files = files)
        val remaining = HostUpload.MAX_BATCH_BYTES - files.size
        assertTrue(draft.hasShareRoom("", 1, remaining))
        assertFalse(draft.hasShareRoom("", 2, 1))
        assertFalse(draft.hasShareRoom("", 1, remaining + 1))
    }
}
