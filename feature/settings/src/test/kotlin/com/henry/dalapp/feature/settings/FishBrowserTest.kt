package com.henry.dalapp.feature.settings

import com.henry.dalapp.speech.FishVoice
import com.henry.dalapp.speech.FishVoicePage
import com.henry.dalapp.speech.FishVoiceQuery
import com.henry.dalapp.speech.FishVoiceType
import com.henry.dalapp.speech.SpeechError
import com.henry.dalapp.speech.SpeechException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FishBrowserTest {
    @Test(timeout = 5000) fun typingDoesNotSendAQueryAndChangingFiltersCancelsTheOlderRequest() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        var calls = 0
        val browser = FishBrowser(this) { query, _ ->
            calls++
            if (query.type == FishVoiceType.ALL) {
                started.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { stopped.complete(Unit) }
            }
            FishVoicePage(listOf(FishVoice("v2", "voice")), false)
        }
        val first = FishVoiceQuery("温柔")
        browser.show(first, false)
        assertTrue(browser.voices.isNotEmpty())
        assertEquals(0, calls)
        browser.show(first, true)
        started.await()
        browser.show(first.copy(type = FishVoiceType.FEMALE), true)
        stopped.await()
        yield()
        assertEquals(listOf("v2"), browser.voices.map { it.id })
        assertFalse(browser.loading)
    }

    @Test fun retryKeepsPreviousPageAndAppendsOnlyNewVoices() = runBlocking {
        val pages = mutableListOf<Int>()
        val a = FishVoice("a", "A")
        val b = FishVoice("b", "B")
        val browser = FishBrowser(this) { _, page ->
            pages += page
            when (pages.size) {
                1 -> FishVoicePage(listOf(a), true)
                2 -> throw SpeechException(SpeechError.NETWORK)
                else -> FishVoicePage(listOf(a, b), false)
            }
        }
        browser.show(FishVoiceQuery(), true)
        yield()
        browser.loadNext()
        yield()
        assertEquals(SpeechError.NETWORK, browser.failure)
        assertEquals(listOf(a), browser.voices)
        browser.loadNext()
        yield()
        assertEquals(listOf(1, 2, 2), pages)
        assertEquals(listOf(a, b), browser.voices)
        assertFalse(browser.more)
        assertEquals(null, browser.failure)
    }
}
