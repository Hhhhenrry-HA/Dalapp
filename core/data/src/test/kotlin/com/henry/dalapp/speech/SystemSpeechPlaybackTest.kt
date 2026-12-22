package com.henry.dalapp.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemSpeechPlaybackTest {
    @Test fun emptySpeechNeverClaimsPlayback() {
        val playback = SystemSpeechPlayback { error("Nothing was queued") }
        assertFalse(playback.speak("message", " \n", 4) { _, _, _ -> error("Empty speech was queued") })
        assertNull(playback.speakingId.value)
    }

    @Test fun rejectedChunkClearsStateAndCancelsQueuedChunks() {
        val queued = mutableListOf<String>()
        val playback = SystemSpeechPlayback { queued.clear() }
        assertFalse(playback.speak("message", "abcdef", 2) { text, _, _ ->
            if (text == "cd") false else queued.add(text)
        })
        assertEquals(emptyList<String>(), queued)
        assertNull(playback.speakingId.value)
    }

    @Test fun delayedCallbacksFromCancelledAndReplacedTurnsDoNotStopCurrentSpeech() {
        val playback = SystemSpeechPlayback {}
        fun speak(): List<String> = buildList {
            assertTrue(playback.speak("same-message", "abcd", 2) { _, utteranceId, _ -> add(utteranceId) })
        }
        val cancelled = speak()
        playback.stop()
        assertNull(playback.speakingId.value)
        val replaced = speak()
        val current = speak()
        playback.complete(cancelled.last())
        playback.fail(replaced.first())
        playback.complete(replaced.last())
        playback.complete(current.first())
        assertEquals("same-message", playback.speakingId.value)
        playback.complete(current.last())
        assertNull(playback.speakingId.value)
    }

    @Test fun asynchronousFailureCancelsTheCurrentQueue() {
        val queued = mutableListOf<String>()
        val playback = SystemSpeechPlayback { queued.clear() }
        assertTrue(playback.speak("message", "abcd", 2) { _, utteranceId, _ -> queued.add(utteranceId) })
        playback.fail(queued.first())
        assertEquals(emptyList<String>(), queued)
        assertNull(playback.speakingId.value)
    }
}
