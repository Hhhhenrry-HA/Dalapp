package com.henry.dalapp.mobile

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.R
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.speech.AsrProvider
import com.henry.dalapp.speech.VoiceBinding
import com.henry.dalapp.speech.VoiceFields
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAudioRecord

internal class MicrophoneJourneyTest : OriginalScreenJourney() {
    // Granting access starts the requested capture only in the unlocked editor.
    // Cancel must not upload audio, buy a transcription or replace the draft.
    @Test fun grantInTheEditorThenCancelWithoutTranscribing() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val guard = shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java)))
        shadowOf(checkNotNull(app.getSystemService(PowerManager::class.java))).setIsInteractive(true)
        guard.setKeyguardLocked(false)
        guard.setIsDeviceLocked(false)
        val reads = AtomicInteger()
        val name = "速记员"
        fun ComponentActivity.grantAfterTap(locked: Boolean) {
            shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
            button(name)
            icon(getString(R.string.composer_add_to_chat))
            button(getString(R.string.composer_voice_input))
            await { shadowOf(this).lastRequestedPermission?.requestedPermissions?.contains(Manifest.permission.RECORD_AUDIO) == true }
            val request = checkNotNull(shadowOf(this).lastRequestedPermission)
            guard.setIsDeviceLocked(locked)
            shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
            assertTrue(activityResultRegistry.dispatchResult(request.requestCode, true))
        }
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
                    // Model a short capture. A non-blocking device with an
                    // unlimited stream could hit the recording limit before the next frame.
                    return if (reads.getAndIncrement() == 0) size else 0
                }
            }
        }
        try {
            val id = home(true).use { h ->
                val resident = AndroidResident { h }
                val who = runBlocking {
                    val voice = VoiceBinding(resident)
                    val profile = VoiceFields(baseUrl = "https://voice.invalid", apiKey = "sample")
                    voice.save(voice.load().copy(input = AsrProvider.OPENAI, inputs = mapOf(AsrProvider.OPENAI to profile)))
                    AssistantModels(resident, UiMessages()).create(name)
                }
                h.command("draft") {
                    put("address", who)
                    putJsonObject("edit") { put("text", "原稿"); putJsonArray("files") {} }
                }
                screen(resident) {
                    grantAfterTap(locked = true)
                    await { has(getString(R.string.composer_retry_voice_capture)) }
                }
                assertEquals(0, reads.get())
                guard.setIsDeviceLocked(false)
                screen(resident) {
                    grantAfterTap(locked = false)
                    await { reads.get() > 0 }
                    button(getString(R.string.chat_speech_cancel))
                }
                who
            }
            home(false).use { h ->
                assertEquals("原稿", h.command("draft") { put("address", id) }.jsonObject.string("text"))
                assertTrue(calls.isEmpty())
            }
        } finally {
            ShadowAudioRecord.clearSource()
        }
    }
}
