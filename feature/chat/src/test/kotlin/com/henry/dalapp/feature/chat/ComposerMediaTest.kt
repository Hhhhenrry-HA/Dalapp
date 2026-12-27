package com.henry.dalapp.feature.chat

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerMediaTest {
    private val hosted = "host:00000000-0000-0000-0000-000000000001:00000000-0000-0000-0000-000000000002"

    @Test fun recreatedLauncherOnlyAcceptsTheSameDestinationAndCaptureKind() {
        for (owner in listOf("local", "group:g", hosted)) {
            val original = ComposerCaptureRequest(owner, CaptureKind.CAMERA, "request-a", "old-process", "content://photo/one")
            val restored = ComposerCaptureRequest.restore(original.savedFields())
            assertEquals(original, restored)
            assertEquals(null, restored.result(CaptureKind.VOICE, spoken = "wrong result"))
            assertEquals(null, restored.result(CaptureKind.CAMERA))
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

    @Test fun systemVoiceReceivesOnlyNonemptyDictationForAnEligibleOwner() {
        val request = ComposerCaptureRequest(hosted, CaptureKind.VOICE, "request-a", "runtime")
        assertEquals(null, request.result(CaptureKind.VOICE, spoken = "  "))
        val group = request.copy(ownerKey = "group:g")
        assertEquals(SystemDraft(group.ownerKey, "group draft", id = group.token),
            group.result(CaptureKind.VOICE, spoken = "group draft"))
        assertFalse(SystemDraftInbox().offer(SystemDraft(group.ownerKey, action = "voice")))
        assertEquals(null, request.copy(ownerKey = "").result(CaptureKind.VOICE, spoken = "missing editor"))
        assertEquals(SystemDraft(hosted, "draft", id = request.token), request.result(CaptureKind.VOICE, spoken = "draft"))
    }

    @Test fun restoredResultQueuesBehindAnImportWithoutReplayingTheCapture() {
        val request = ComposerCaptureRequest(hosted, CaptureKind.VOICE, "request-a", "old-process")
        val restored = ComposerCaptureRequest.restore(request.savedFields())
        val result = checkNotNull(restored.result(CaptureKind.VOICE, spoken = "dictation"))
        assertEquals(SystemDraft(request.ownerKey, "dictation", id = request.token), result)
        val inbox = SystemDraftInbox()
        val earlier = SystemDraft(request.ownerKey, "earlier")
        assertTrue(inbox.offer(earlier))
        assertTrue(inbox.offer(result))
        assertEquals(earlier, inbox.consume(request.ownerKey, earlier.id))
        assertEquals(result, inbox.consume(request.ownerKey, request.token))
        assertTrue(inbox.state.value.isEmpty())
    }

    @Test fun busyShortcutIsRejectedInsteadOfReportedAsStarted() {
        val media = ComposerMedia(Any(), {}, {}, launchPhoto = { false }, launchVoice = { true })
        assertEquals(CaptureActionResult.REJECTED, media.runAction("camera"))
        assertEquals(CaptureActionResult.STARTED, media.runAction("voice"))
        assertEquals(CaptureActionResult.NOT_CAPTURE, media.runAction(null))
    }

    @Test fun normalEditorGrowsToTenLinesAndExpandedEditorUsesAvailableRoom() {
        assertEquals(1, editorLineLimit(18.dp, 24.dp, expanded = false))
        assertEquals(6, editorLineLimit(150.dp, 24.dp, expanded = false))
        assertEquals(10, editorLineLimit(360.dp, 24.dp, expanded = false))
        assertEquals(15, editorLineLimit(360.dp, 24.dp, expanded = true))
    }

    @Test fun compactComposerLeavesMostOfThePhoneWidthForTheEditor() {
        val page = 360.dp
        val width = page - ComposerPageGutter * 2
        val regular = composerGeometry(width, 320.dp, hasContext = true, expanded = false, toggle = false, inlineToggle = false)
        assertFalse(regular.stacked)
        assertTrue(width - regular.before - regular.after >= page * .60f)
        val withoutContext = composerGeometry(width, 320.dp, hasContext = false, expanded = false, toggle = false, inlineToggle = false)
        assertTrue(withoutContext.after < regular.after)
    }

    @Test fun expandedComposerFreesTheEditorWidthWhenThereIsRoomForTheControlsBelow() {
        val expanded = composerGeometry(320.dp, 320.dp, hasContext = true, expanded = true, toggle = true, inlineToggle = false)
        assertTrue(expanded.stacked)
        assertEquals(0.dp, expanded.before)
        assertEquals(0.dp, expanded.after)
        val constrained = composerGeometry(180.dp, 70.dp, hasContext = true, expanded = true, toggle = true, inlineToggle = true)
        assertFalse(constrained.stacked)
        assertTrue(constrained.before + constrained.after < 180.dp)
    }

    @Test fun attachmentOnlyMessageCanBeSentButNeverWhileImportOrUploadIsPending() {
        assertTrue(canSendComposer(editable = true, blocked = false, importing = false, hasModel = true,
            text = "", hasAttachments = true))
        assertTrue(canSendComposer(editable = true, blocked = false, importing = false, hasModel = true,
            text = "caption", hasAttachments = false))
        assertFalse(canSendComposer(editable = true, blocked = false, importing = false, hasModel = false,
            text = "caption", hasAttachments = false))
        assertFalse(canSendComposer(editable = true, blocked = false, importing = false, hasModel = false,
            text = "", hasAttachments = true))
        assertFalse(canSendComposer(editable = true, blocked = false, importing = true, hasModel = true,
            text = "caption", hasAttachments = true))
        assertFalse(canSendComposer(editable = true, blocked = false, importing = false, hasModel = true,
            text = "  ", hasAttachments = false))
        assertFalse(canSendComposer(editable = true, blocked = true, importing = false, hasModel = true,
            text = "caption", hasAttachments = true))
    }
}
