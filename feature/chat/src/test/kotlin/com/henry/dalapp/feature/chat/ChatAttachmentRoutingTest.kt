package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAttachmentRoutingTest {
    @Test fun validHostedFileIsRoutedRemotelyEvenWhenItIsNotPreviewableMedia() {
        val file = MessageAttachment(name = "notes.pdf", mimeType = "application/pdf", localPath = "", sizeBytes = 128)
        val image = file.copy(name = "photo.png", mimeType = "image/png", kind = AttachmentKind.IMAGE)

        assertTrue(file.isHostedMedia)
        assertTrue(image.isHostedMedia)
        assertFalse(file.copy(localPath = "/local/notes.pdf").isHostedMedia)
        assertFalse(file.copy(id = "bad-id").isHostedMedia)
        assertFalse(file.copy(sizeBytes = 0).isHostedMedia)
    }
}
