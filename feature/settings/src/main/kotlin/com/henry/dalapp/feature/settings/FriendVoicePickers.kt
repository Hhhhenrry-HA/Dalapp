package com.henry.dalapp.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.VoiceBinding
import com.henry.dalapp.speech.SpeechEngine
import com.henry.dalapp.speech.SpeechException
import com.henry.dalapp.speech.SpeechStore
import com.henry.dalapp.speech.TtsProvider
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth

@Composable
fun FriendFishVoicePicker(
    store: SpeechStore, engine: SpeechEngine, friend: String, selected: String,
    onBack: () -> Unit, onChoose: (String) -> Unit,
) {
    val config by store.config.collectAsStateWithLifecycle()
    var loaded by remember(store) { mutableStateOf(false) }
    var failed by remember(store) { mutableStateOf(false) }
    var attempt by remember(store) { mutableIntStateOf(0) }
    LaunchedEffect(store, attempt) {
        failed = false
        try { store.load(); loaded = true } catch (_: SpeechException) { failed = true }
    }
    if (loaded) {
        // Use the configured Fish connection even when the phone currently reads with a different service.
        // No default voice is needed: each preview supplies the selected item's ID.
        FishVoiceLibrary(engine, config.selectTtsProvider(TtsProvider.FISH_AUDIO).tts,
            config.fishFavorites, onBack, store::saveFishFavorites, onChoose, friendName = friend, selectedId = selected)
    } else {
        BackHandler(onBack = onBack)
        SubPageScaffold(stringResource(R.string.friend_voice_target, friend), onBack) { padding ->
            Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                if (failed) {
                    Text(stringResource(R.string.speech_settings_load_failure), color = MaterialTheme.colorScheme.error)
                    FilledTonalButton(onClick = { attempt++ }) { Text(stringResource(R.string.speech_settings_retry)) }
                } else {
                    Text(stringResource(R.string.speech_settings_loading))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FriendOpenAiVoicePicker(friend: String, selected: String, onBack: () -> Unit, onChoose: (String) -> Unit) {
    var draft by rememberSaveable(friend, selected) { mutableStateOf(selected) }
    val voice = draft.trim()
    val valid = VoiceBinding(TtsProvider.OPENAI, voice).valid()
    BackHandler(onBack = onBack)
    SubPageScaffold(stringResource(R.string.friend_voice_target, friend), onBack) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState())
            .padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
            Text(stringResource(R.string.friend_openai_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                openAiVoicePresets.forEach { preset ->
                    FilterChip(selected = voice == preset, onClick = { draft = preset }, label = { Text(preset) })
                }
            }
            OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(R.string.friend_openai_custom)) }, isError = draft.isNotBlank() && !valid)
            Button(onClick = { onChoose(voice) }, enabled = valid, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.fish_library_use))
            }
        }
    }
}
