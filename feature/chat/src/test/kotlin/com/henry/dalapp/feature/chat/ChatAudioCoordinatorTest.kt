package com.henry.dalapp.feature.chat

import org.junit.Assert.*
import org.junit.Test

class ChatAudioCoordinatorTest {
    private class Audio {
        var voicePlaying = false
        var reading = false
        var input = false
        val stopped = mutableListOf<String>()
        val page = ChatVoiceOutput({ voicePlaying }) { voicePlaying = false; stopped += "inline" }
        val coordinator = ChatAudioCoordinator({ input }, { reading },
            { reading = false; stopped += "reading" }, { input = false; stopped += "input" })

        init { coordinator.enter(page) }
    }

    @Test fun automaticReadingDoesNotInterruptExistingPlaybackButManualPlaybackCanSwitch() {
        val audio = Audio().apply { voicePlaying = true }
        assertFalse(audio.coordinator.beforeRead(automatic = true, output = audio.page))
        assertTrue(audio.voicePlaying)
        assertTrue(audio.stopped.isEmpty())

        assertTrue(audio.coordinator.beforeRead(automatic = false, output = audio.page))
        assertFalse(audio.voicePlaying)
        audio.reading = true
        assertFalse(audio.coordinator.beforeRead(automatic = true, output = audio.page))
        assertTrue(audio.reading)
        assertTrue(audio.coordinator.beforeVoice(audio.page))
        assertFalse(audio.reading)
    }

    @Test fun recordingStopsBothOutputsAndBlocksAllPlaybackUntilInputEnds() {
        val audio = Audio().apply { voicePlaying = true; reading = true }
        assertTrue(audio.coordinator.beforeInput(audio.page))
        assertFalse(audio.voicePlaying)
        assertFalse(audio.reading)
        audio.input = true

        assertFalse(audio.coordinator.beforeVoice(audio.page))
        assertFalse(audio.coordinator.beforeRead(automatic = false, output = audio.page))
        assertFalse(audio.coordinator.beforeRead(automatic = true, output = audio.page))
        assertFalse(audio.coordinator.beforeInput(audio.page))
        assertTrue(audio.input)
        assertEquals(listOf("inline", "reading"), audio.stopped)

        audio.input = false
        assertTrue(audio.coordinator.beforeVoice(audio.page))
    }

    @Test fun journalHandoffReleasesThePreviousChatAndIgnoresItsLateCallbacks() {
        val audio = Audio().apply { voicePlaying = true; reading = true; input = true }
        var journalPlaying = false
        val journal = ChatVoiceOutput({ journalPlaying }) { journalPlaying = false }
        audio.coordinator.enter(journal)
        assertFalse(audio.input)
        assertFalse(audio.voicePlaying)
        assertFalse(audio.reading)

        assertTrue(audio.coordinator.beforeVoice(journal))
        journalPlaying = true
        audio.coordinator.leave(audio.page)
        assertTrue(journalPlaying)
        assertFalse(audio.coordinator.beforeVoice(audio.page))
        assertFalse(audio.coordinator.beforeRead(automatic = true, output = audio.page))

        audio.coordinator.leave(journal)
        assertFalse(journalPlaying)
        assertFalse(audio.coordinator.beforeRead(automatic = false))
        assertFalse(audio.coordinator.beforeInput(journal))
    }
}
