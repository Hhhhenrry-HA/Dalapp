package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AttachmentKind
import com.henry.dalapp.agent.MessageAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun voiceDurationFormattingAndProportionalWidthStayBounded() {
        assertEquals("1\"", formatVoiceDuration(100L))
        assertEquals("4\"", formatVoiceDuration(4_200L))
        assertEquals("1'00\"", formatVoiceDuration(60_000L))
        assertEquals("2'05\"", formatVoiceDuration(125_000L))

        val unknown = voicePillWidthDp(0L)
        val shortPill = voicePillWidthDp(4_000L)
        val mediumPill = voicePillWidthDp(25_000L)
        val longPill = voicePillWidthDp(60_000L)
        val overMinutePill = voicePillWidthDp(180_000L)
        assertTrue(unknown < mediumPill)
        assertTrue(shortPill < mediumPill)
        assertTrue(mediumPill < longPill)
        assertEquals(longPill, overMinutePill, 0.01f)
    }

    @Test fun voiceDurationCacheEvictsOldEntriesAndIgnoresInvalidDurations() {
        val cache = VoiceDurationCache(maxEntries = 2)
        cache.put("zero", 0L)
        assertNull(cache.get("zero"))
        cache.put("a", 3_000L)
        cache.put("b", 5_000L)
        assertEquals(3_000L, cache.get("a"))
        cache.put("c", 9_000L)
        assertNull(cache.get("b"))
        assertEquals(3_000L, cache.get("a"))
        assertEquals(9_000L, cache.get("c"))
    }

    @Test fun hostedVoicePrefetchCoversSpeechAndSmallAudioWithoutDownloadingLargeTracks() {
        val generatedSpeech = MessageAttachment(
            name = "reply.mp3",
            mimeType = "audio/mpeg",
            localPath = "",
            sizeBytes = 3_000_000L,
            transcript = "hello",
        )
        val smallUploadedVoice = generatedSpeech.copy(transcript = "", sizeBytes = 512_000L)
        val hugeTrack = generatedSpeech.copy(transcript = "", sizeBytes = HOSTED_VOICE_PREFETCH_MAX_BYTES + 1L)
        val localVoice = generatedSpeech.copy(localPath = "/local/reply.mp3")

        assertTrue(shouldPrefetchHostedVoiceDuration(generatedSpeech))
        assertTrue(shouldPrefetchHostedVoiceDuration(smallUploadedVoice))
        assertFalse(shouldPrefetchHostedVoiceDuration(hugeTrack))
        assertFalse(shouldPrefetchHostedVoiceDuration(localVoice))
    }

    @Test fun voiceCaptionAndInPillScrubMathHandleLargeAudioAndBounds() {
        assertEquals("3.0 MB", voiceCaption(durationMs = 0L, scrubPositionMs = null, sizeBytes = 3L * 1024L * 1024L))
        assertEquals("480 KB", voiceCaption(durationMs = 0L, scrubPositionMs = null, sizeBytes = 480L * 1024L))
        assertEquals("12\"", voiceCaption(durationMs = 12_000L, scrubPositionMs = null, sizeBytes = 3L * 1024L * 1024L))
        assertEquals("5\"", voiceCaption(durationMs = 12_000L, scrubPositionMs = 5_000L, sizeBytes = 3L * 1024L * 1024L))

        assertEquals(0f, voiceScrubFraction(50f, 0), 0.001f)
        assertEquals(0f, voiceScrubFraction(-20f, 200), 0.001f)
        assertEquals(0.5f, voiceScrubFraction(100f, 200), 0.001f)
        assertEquals(1f, voiceScrubFraction(260f, 200), 0.001f)
        assertEquals(6_000L, voiceScrubPositionMs(0.5f, 12_000L))
        assertEquals(0L, voiceScrubPositionMs(0.5f, 0L))
    }
}
