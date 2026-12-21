package com.henry.dalapp.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerMediaTest {
    @Test fun anotherEditorCannotConsumeSpeechEvenIfItHasTheSameDisplayIdentity() {
        data class Editor(val label: String)
        val first = Editor("Assistant")
        val next = first.copy()
        val input = ComposerCaptureSlot<Editor, String>()
        assertTrue(input.begin(first, "recognizer"))
        assertNull(input.take(next))
        assertFalse(input.begin(next, "unrelated"))
        assertEquals("recognizer", input.take(first))
        assertNull(input.take(first))
    }

    @Test fun switchingTheVisibleEditorInvalidatesTheOldCapture() {
        val phone = Any()
        val hosted = Any()
        val input = ComposerCaptureSlot<Any, Unit>()
        assertTrue(input.begin(phone, Unit))
        input.clearUnlessOwnedBy(phone)
        assertTrue(input.pending)
        input.clearUnlessOwnedBy(hosted)
        assertFalse(input.pending)
        assertTrue(input.begin(hosted, Unit))
        assertNull(input.take(phone))
        assertEquals(Unit, input.take(hosted))
    }

    @Test fun attachmentOnlyMessageCanBeSentButNeverWhileImportOrUploadIsPending() {
        assertTrue(canSendComposer(editable = true, blocked = false, importing = false, hasModel = true,
            text = "", hasAttachments = true))
        assertTrue(canSendComposer(editable = true, blocked = false, importing = false, hasModel = true,
            text = "caption", hasAttachments = false))
        assertFalse(canSendComposer(editable = true, blocked = false, importing = true, hasModel = true,
            text = "caption", hasAttachments = true))
        assertFalse(canSendComposer(editable = true, blocked = false, importing = false, hasModel = true,
            text = "  ", hasAttachments = false))
        assertFalse(canSendComposer(editable = true, blocked = true, importing = false, hasModel = true,
            text = "caption", hasAttachments = true))
    }
}
