package com.henry.dalapp.mobile

import android.Manifest
import android.app.KeyguardManager
import android.os.Bundle
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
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
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowTextToSpeech
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MobileApplication::class)
class PanelDictationTest {
    private lateinit var controller: ActivityController<PanelActivity>
    private val app get() = ApplicationProvider.getApplicationContext<MobileApplication>()
    private val page get() = controller.get()
    private val input get() = page.dictation
    private val main get() = shadowOf(Looper.getMainLooper())
    private val lock get() = shadowOf(app.getSystemService(KeyguardManager::class.java))
    private val draft = mutableStateOf("原有草稿")
    private val reply = Turn(2, 7, "问题", "答复")

    @Before fun open() {
        lock.setKeyguardLocked(false)
        lock.setIsDeviceLocked(false)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        controller = Robolectric.buildActivity(PanelActivity::class.java).setup().windowFocusChanged(true)
    }

    @After fun close() { controller.close() }

    private fun listen(to: MutableState<String> = draft): ShadowSpeechRecognizer {
        input.begin(page.ticket(), to) { fail("already granted") }
        assertEquals(PanelDictation.Phase.PREPARING, input.phase)
        main.idle()
        val shadow = shadowOf(requireNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
        shadow.triggerOnReadyForSpeech(Bundle())
        assertEquals(PanelDictation.Phase.LISTENING, input.phase)
        return shadow
    }

    private fun words(vararg values: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(*values))
    }

    @Test fun deviceSupportAndFreshGestureAreRequiredEvenAfterGrant() {
        val window = page.ticket()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
        input.begin(window, draft) { fail("no on-device recognition") }
        assertNotEquals(0, input.error)
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(true)
        var asked = 0
        input.begin(window, draft) { asked++ }
        assertEquals(1, asked)
        controller.pause()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        controller.resume().windowFocusChanged(true)
        input.begin(window, draft) { fail("expired window") }
        main.idle()
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        assertNull(input.phase)
        val active = listen()
        assertTrue(active.lastRecognizerIntent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))
        assertNull(active.latestModelDownloadIntent)
        input.cancel()
        assertTrue(active.isDestroyed)
    }

    @Test fun dictationStopsPlaybackAndAppendsOnlyOneFinalResultToTheOriginalDraft() {
        page.reader.read(reply, page.ticket())
        val voice = shadowOf(requireNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance()))
        val active = listen()
        assertTrue(voice.isShutdown)
        page.reader.read(reply, page.ticket())
        assertNull(page.reader.current)
        active.triggerOnPartialResults(words("中间结果"))
        assertEquals("原有草稿", draft.value)
        input.finish()
        assertEquals(PanelDictation.Phase.FINISHING, input.phase)
        active.triggerOnResults(words("第一候选", "第二候选"))
        active.triggerOnResults(words("重复"))
        assertTrue(active.isDestroyed)
        assertNull(input.phase)
        assertEquals("原有草稿\n第一候选", draft.value)
        assertEquals(0, input.error)
    }

    @Test fun revokedLockedAndReplacedEditorsNeverReceiveLateSpeech() {
        val removed = listen()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        removed.triggerOnResults(words("已经撤权"))
        assertTrue(removed.isDestroyed)
        assertNotEquals(0, input.error)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val locked = listen()
        lock.setIsDeviceLocked(true)
        locked.triggerOnResults(words("已经锁屏"))
        assertTrue(locked.isDestroyed)
        lock.setIsDeviceLocked(false)
        val previous = listen()
        controller.windowFocusChanged(false)
        assertTrue(previous.isDestroyed)
        controller.windowFocusChanged(true)
        val next = mutableStateOf(draft.value)
        val fresh = listen(next)
        previous.triggerOnResults(words("另一位助手"))
        previous.triggerOnError(SpeechRecognizer.ERROR_CLIENT)
        assertEquals(PanelDictation.Phase.LISTENING, input.phase)
        next.value = "已手动修改"
        fresh.triggerOnResults(words("基版已变"))
        assertEquals("已手动修改", next.value)
        assertEquals("原有草稿", draft.value)
        assertNull(input.phase)
        assertNotEquals(0, input.error)
    }

    @Test fun failureTimeoutAndPauseReleaseTheMicWithoutChangingText() {
        val failed = listen()
        failed.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        assertTrue(failed.isDestroyed)
        assertNotEquals(0, input.error)
        val stalled = listen()
        stalled.triggerOnEndOfSpeech()
        main.idleFor(Duration.ofSeconds(11))
        assertTrue(stalled.isDestroyed)
        assertNotEquals(0, input.error)
        val leaving = listen()
        controller.pause().resume()
        assertTrue(leaving.isDestroyed)
        leaving.triggerOnResults(words("已离开"))
        assertNull(input.phase)
        assertEquals("原有草稿", draft.value)
    }
}
