package com.henry.dalapp.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.ImageGenRequest
import com.henry.dalapp.agent.PortraitSubject
import com.henry.dalapp.agent.withPortraits
import com.henry.dalapp.feature.chat.ChatSpeech
import com.henry.dalapp.feature.memory.FriendPersonaTools
import com.henry.dalapp.feature.memory.MemoryViewModel
import com.henry.dalapp.feature.memory.PersonaScreen
import com.henry.dalapp.feature.settings.AppSettingsViewModel
import com.henry.dalapp.feature.settings.FriendFishVoicePicker
import com.henry.dalapp.feature.settings.FriendOpenAiVoicePicker
import com.henry.dalapp.feature.settings.ImageGenSetupViewModel
import com.henry.dalapp.feature.settings.ImageGenerationScreen
import com.henry.dalapp.feature.settings.SpeechSettingsPreviewSource
import com.henry.dalapp.feature.settings.SpeechSettingsScreen
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.HostFleet
import java.io.File

@Composable
internal fun FriendPersonaRoute(
    owner: String,
    memory: MemoryViewModel,
    settings: AppSettingsViewModel,
    imageSetup: ImageGenSetupViewModel,
    speech: ChatSpeech,
    fleet: HostFleet,
    avatar: File?,
    serverName: String?,
    onBack: () -> Unit,
) {
    val hosted = HostedId.parse(owner)
    val prefs by settings.settings.collectAsStateWithLifecycle()
    val voices by speech.store.config.collectAsStateWithLifecycle()
    PersonaScreen(memory, hosted?.assistant ?: owner, onBack, hosted = hosted, fleet = fleet,
        expressionTools = FriendPersonaTools(
            phoneSpeech = voices.tts,
            fishFavorites = voices.fishFavorites,
            imageConfig = prefs.imageGen.takeUnless { prefs.imageGenUnavailable },
            imageReadFailed = prefs.imageGenUnavailable,
            avatar = avatar,
            serverName = serverName,
            draw = { config, scene, name, appearance, references ->
                val request = ImageGenRequest(prompt = scene, maxImages = 1)
                    .withPortraits(config, listOf(PortraitSubject(name, appearance, references)))
                imageSetup.drawPortrait(config, request)
            },
            fishPicker = { name, selected, back, choose ->
                FriendFishVoicePicker(speech.store, speech.engine, name, selected, back, choose)
            },
            openAiPicker = { name, selected, back, choose -> FriendOpenAiVoicePicker(name, selected, back, choose) },
            speechSettings = { back ->
                BackHandler(onBack = back)
                val system = speech.system
                val source by system.speakingId.collectAsStateWithLifecycle()
                SpeechSettingsScreen(speech.store, speech.engine, prefs.ttsSpeechRate,
                    { rate -> settings.update { it.copy(ttsSpeechRate = rate) } }, back,
                    systemPreviewActive = source == SpeechSettingsPreviewSource,
                    onSystemPreview = { system.speak(SpeechSettingsPreviewSource, it, prefs.ttsSpeechRate) },
                    onStopSystemPreview = { if (system.speakingId.value == SpeechSettingsPreviewSource) system.stop() })
            },
            imageSettings = { back ->
                BackHandler(onBack = back)
                val draw by imageSetup.testDraw.collectAsStateWithLifecycle()
                val models by imageSetup.models.collectAsStateWithLifecycle()
                ImageGenerationScreen(prefs.imageGen, settings::updateImageGeneration, imageSetup, draw, models, back,
                    retryRead = if (prefs.imageGenUnavailable) settings::retryProviderSettings else null)
            },
        ))
}
