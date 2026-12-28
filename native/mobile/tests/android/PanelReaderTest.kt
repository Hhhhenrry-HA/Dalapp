package com.henry.dalapp.mobile

import android.app.KeyguardManager
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech
import java.time.Duration
import java.util.Locale

/** Robolectric records the actual Android speak calls and posts start/done, without a voice service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MobileApplication::class)
class PanelReaderTest {
    private lateinit var controller: ActivityController<PanelActivity>
    private val page get() = controller.get()
    private val reader get() = page.reader
    private val main get() = shadowOf(Looper.getMainLooper())
    private val lock get() = shadowOf(ApplicationProvider.getApplicationContext<MobileApplication>()
        .getSystemService(KeyguardManager::class.java))
    private val reply = Turn(2, 7, "只给助手的问题", "一".repeat(95) + "🌱" + "二".repeat(150) + "。结束")
    private fun voice(network: Boolean = false, features: Set<String> = emptySet()) =
        Voice("local", Locale.CHINA, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, network, features)

    @Before fun open() {
        lock.setKeyguardLocked(false)
        lock.setIsDeviceLocked(false)
        controller = Robolectric.buildActivity(PanelActivity::class.java).setup().windowFocusChanged(true)
        assertTrue(page.hasWindowFocus())
    }

    @After fun close() { controller.close() }

    private fun begin(selected: Voice? = voice()): ShadowTextToSpeech {
        reader.read(reply, page.ticket())
        assertEquals(PanelReader.Phase.PREPARING, reader.current?.phase)
        val tts = requireNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance())
        if (selected != null) tts.setVoice(selected)
        return shadowOf(tts)
    }

    private fun firstPhrase(): ShadowTextToSpeech {
        val tts = begin()
        tts.onInitListener.onInit(TextToSpeech.SUCCESS)
        // Leave the framework's completion callback queued to race the next user action.
        while (reader.current?.phase == PanelReader.Phase.PREPARING) main.runOneTask()
        assertEquals(PanelReader.Phase.READING, reader.current?.phase)
        assertEquals(1, tts.spokenTextList.size)
        return tts
    }

    @Test fun onlyAnswerIsReadAndResumingRepeatsJustTheInterruptedPhrase() {
        val window = page.ticket()
        reader.read(reply.copy(answer = null), window)
        reader.read(reply.copy(answer = "  "), window)
        reader.read(reply.copy(version = null), window)
        assertNull(ShadowTextToSpeech.getLastTextToSpeechInstance())
        val tts = firstPhrase()
        val playback = requireNotNull(reader.current)
        playback.pause()
        assertTrue(tts.isStopped)
        assertEquals(PanelReader.Phase.PAUSED, playback.phase)
        playback.resume()
        assertEquals(2, tts.spokenTextList.size)
        assertEquals(tts.spokenTextList.first(), tts.spokenTextList.last())
        main.idle()
        assertEquals(reply.answer, tts.spokenTextList.drop(1).joinToString(""))
        assertTrue(tts.spokenTextList.all { !it.first().isLowSurrogate() && !it.last().isHighSurrogate() })
        assertTrue(tts.isShutdown)
        assertNull(reader.current)
        assertFalse(reader.unavailable)
    }

    @Test fun missingNetworkAndUninstalledVoicesDoNotReceiveText() {
        for (voice in listOf(null, voice(network = true), voice(features = setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)))) {
            val tts = begin(voice)
            tts.onInitListener.onInit(TextToSpeech.SUCCESS)
            main.idle()
            assertTrue(reader.unavailable)
            assertNull(reader.current)
            assertTrue(tts.spokenTextList.isEmpty())
            assertTrue(tts.isShutdown)
        }
        val stalled = begin()
        main.idleFor(Duration.ofSeconds(11))
        stalled.onInitListener.onInit(TextToSpeech.SUCCESS)
        main.idle()
        assertTrue(reader.unavailable)
        assertTrue(stalled.isShutdown)
        assertTrue(stalled.spokenTextList.isEmpty())
    }

    @Test fun focusLockAndPauseStopTheOriginalEngineAndLateCallbacksCannotRestartIt() {
        val old = page.ticket()
        val delayed = begin()
        controller.pause().resume().windowFocusChanged(true)
        reader.read(reply, old)
        delayed.onInitListener.onInit(TextToSpeech.SUCCESS)
        main.idle()
        assertNull(reader.current)
        assertTrue(delayed.isShutdown)
        assertTrue(delayed.spokenTextList.isEmpty())
        val playing = firstPhrase()
        controller.windowFocusChanged(false)
        assertTrue(playing.isShutdown)
        controller.windowFocusChanged(true)
        val fresh = firstPhrase()
        lock.setIsDeviceLocked(true)
        main.idle()
        assertEquals(1, playing.spokenTextList.size)
        assertEquals(1, fresh.spokenTextList.size)
        assertTrue(fresh.isStopped && fresh.isShutdown)
        assertNull(reader.current)
    }

    @Test fun replacingTheSameReplyAndChangingVoiceCannotAdvanceAnOldQueue() {
        val old = firstPhrase()
        val current = begin()
        assertTrue(old.isShutdown)
        main.idle()
        assertEquals(PanelReader.Phase.PREPARING, reader.current?.phase)
        assertTrue(current.spokenTextList.isEmpty())
        current.onInitListener.onInit(TextToSpeech.SUCCESS)
        while (reader.current?.phase == PanelReader.Phase.PREPARING) main.runOneTask()
        ShadowTextToSpeech.getLastTextToSpeechInstance().setVoice(voice(network = true))
        main.idle()
        assertTrue(reader.unavailable)
        assertTrue(current.isShutdown)
        assertEquals(1, current.spokenTextList.size)
        assertEquals(1, old.spokenTextList.size)
    }
}
