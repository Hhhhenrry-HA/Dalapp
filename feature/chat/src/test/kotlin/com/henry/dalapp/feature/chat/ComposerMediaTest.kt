package com.henry.dalapp.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerMediaTest {
    @Test fun recreatedLauncherOnlyAcceptsTheSameDestinationAndCaptureKind() {
        for (kind in listOf(CaptureKind.IMAGES, CaptureKind.CAMERA, CaptureKind.VOICE)) {
            val original = ComposerCaptureRequest("hosted:owner-a", kind, "request-a", "old-process")
            val restored = ComposerCaptureRequest.restore(original.savedFields())
            assertEquals(original, restored)
            assertTrue(restored.matches("hosted:owner-a", kind))
            assertFalse(restored.matches("phone:owner-a", kind))
            assertFalse(restored.matches("hosted:owner-b", kind))
            assertFalse(restored.matches("hosted:owner-a", CaptureKind.FILES))
        }
    }

    @Test fun speechCanRestoreAfterProcessDeathButNotReviveARequestCancelledInThisRuntime() {
        val original = SystemVoiceCapture("old-process")
        val request = ComposerCaptureRequest("hosted:owner-a", CaptureKind.VOICE, "request-a", original.runtime)
        assertTrue(original.begin(request))
        assertFalse(original.finish(request.copy(token = "different-token")))
        original.select("hosted:owner-b")
        assertFalse(original.finish(request))
        assertTrue(original.begin(request))
        assertTrue(original.finish(request))
        assertFalse(original.finish(request))

        val recreated = SystemVoiceCapture("new-process")
        val restored = ComposerCaptureRequest.restore(request.savedFields())
        assertTrue(recreated.finish(restored))
        assertFalse(recreated.pending)
        assertTrue(recreated.begin(request.copy(speechRuntime = recreated.runtime)))
        assertFalse(recreated.finish(restored))
    }

    @Test fun unreadiedDestinationRequestsRetryInsteadOfDroppingSuccessfulCaptureSilently() {
        val request = ComposerCaptureRequest("hosted:owner-a", CaptureKind.CAMERA, "request-a", "old-process")
        assertEquals(CaptureDelivery.RETRY, request.delivery(editable = false, hasResult = true))
        assertEquals(CaptureDelivery.DELIVER, request.delivery(editable = true, hasResult = true))
        assertEquals(CaptureDelivery.IGNORE, request.delivery(editable = false, hasResult = false))
    }

    @Test fun busyShortcutIsRejectedInsteadOfReportedAsStarted() {
        val media = ComposerMedia(Any(), {}, {}, launchPhoto = { false }, launchVoice = { true }, hasVoiceConfiguration = true)
        assertEquals(CaptureActionResult.REJECTED, media.runAction("camera"))
        assertEquals(CaptureActionResult.STARTED, media.runAction("voice"))
        assertEquals(CaptureActionResult.NOT_CAPTURE, media.runAction(null))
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
