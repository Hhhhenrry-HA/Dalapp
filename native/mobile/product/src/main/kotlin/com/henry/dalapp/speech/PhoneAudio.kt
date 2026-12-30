package com.henry.dalapp.speech

import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.mobile.AndroidResident
import kotlinx.coroutines.CoroutineScope

internal val LocalAudio = staticCompositionLocalOf<PhoneAudio> { error("Missing audio window") }

internal class PhoneAudio(private val window: View, resident: AndroidResident, scope: CoroutineScope) {
    private val app = window.context.applicationContext
    val binding = VoiceBinding(resident)
    val mic = PhoneMicrophone(app, scope, binding)
    val player = PhonePlayback(app, scope, binding) { visible && !busy }
    var offscreenClip by mutableStateOf<String?>(null)
    val visible get() = window.isShown && window.hasWindowFocus()
    val busy get() = mic.recording.value.phase != RecordingPhase.IDLE

    fun readNew(message: AgentMessage, assistant: String, delivery: SpeechDelivery?) {
        if (visible && !busy) player.readNew(message, assistant, delivery)
    }

    fun play(message: AgentMessage, assistant: String, delivery: SpeechDelivery?) {
        if (visible && !busy) player.play(message, assistant, delivery)
    }

    fun stop() {
        mic.cancel()
        player.stopPlayback()
        offscreenClip = null
    }
}

@Composable
internal fun AudioPage(resident: AndroidResident, content: @Composable () -> Unit) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val audio = remember(resident, view) { PhoneAudio(view, resident, scope) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { audio.stop() }
    DisposableEffect(audio) { onDispose { audio.stop() } }
    CompositionLocalProvider(LocalAudio provides audio, content = content)
}
