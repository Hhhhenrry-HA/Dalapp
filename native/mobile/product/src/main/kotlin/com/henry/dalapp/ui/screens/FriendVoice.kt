package com.henry.dalapp.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.feature.settings.FishVoiceLibrary
import com.henry.dalapp.feature.settings.openAiVoicePresets
import com.henry.dalapp.feature.settings.settingsMessage
import com.henry.dalapp.mobile.*
import com.henry.dalapp.speech.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

@Composable
internal fun voiceLabel(choice: JsonObject?, names: Map<String, String> = emptyMap()): String {
    if (choice == null) return stringResource(R.string.friend_voice_default)
    val fish = choice.string("provider") == TtsProvider.FISH_AUDIO.name
    val id = choice.string("voiceId")
    return stringResource(R.string.friend_voice_bound,
        stringResource(if (fish) R.string.friend_voice_fish else R.string.friend_voice_openai),
        if (fish) names[id] ?: id else id)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FriendVoice(resident: AndroidResident, owner: String, profile: JsonObject,
                         settings: () -> Unit, back: () -> Unit, saved: (JsonObject) -> Unit) {
    val audio = LocalAudio.current
    val player = audio.player
    val scope = rememberCoroutineScope()
    val bound = profile["voice"] as? JsonObject
    var service by remember { mutableStateOf<SpeechForm?>(null) }
    var library by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var issue by remember { mutableIntStateOf(0) }
    var provider by rememberSaveable(owner) { mutableStateOf(bound?.string("provider")) }
    var fish by rememberSaveable(owner) { mutableStateOf(bound?.takeIf { provider == TtsProvider.FISH_AUDIO.name }?.string("voiceId").orEmpty()) }
    var openAi by rememberSaveable(owner) { mutableStateOf(bound?.takeIf { provider == TtsProvider.OPENAI.name }?.string("voiceId") ?: openAiVoicePresets.first()) }
    val speaker = provider?.let { TtsProvider.valueOf(it) }
    val voiceId = if (speaker == TtsProvider.FISH_AUDIO) fish else openAi.trim()
    val choice = speaker?.let { selected -> buildJsonObject {
        put("provider", selected.name)
        put("voiceId", voiceId)
    } }
    val playback by player.playback.collectAsState()
    val previewId = "friend-voice:$owner"
    fun stop() { if (playback.sourceId == previewId || player.active == previewId) player.stopPlayback() }
    fun leave() { if (!saving) { stop(); back() } }
    BackHandler(onBack = ::leave)
    DisposableEffect(player) { onDispose { player.stopPlayback() } }
    LaunchedEffect(owner) {
        try { service = audio.binding.load() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { issue = R.string.speech_settings_error_storage }
    }
    val name = profile.string("name")
    val form = service
    if (library && form != null) {
        FishVoiceLibrary(player, form.voices[TtsProvider.FISH_AUDIO] ?: VoiceFields(), form.fishFavorites,
            onBack = { library = false },
            saveFavorites = { service = audio.binding.saveFishFavorites(it) },
            onChoose = { id -> player.stopPlayback(); fish = id; provider = TtsProvider.FISH_AUDIO.name; library = false },
            friendName = name, selectedId = fish)
        return
    }
    SubPageScaffold(stringResource(R.string.friend_voice_target, name), ::leave) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
            .imePadding().padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.friend_voice_hint), style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((kind, label) in listOf(null to R.string.friend_voice_default,
                    TtsProvider.FISH_AUDIO to R.string.friend_voice_fish, TtsProvider.OPENAI to R.string.friend_voice_openai)) {
                    FilterChip(selected = kind == speaker, enabled = !saving, onClick = {
                        stop()
                        provider = kind?.name
                    }, label = { Text(stringResource(label)) })
                }
            }
            if (speaker == TtsProvider.FISH_AUDIO && form != null) {
                if (fish.isNotBlank()) Text(voiceLabel(choice, form.fishFavorites))
                OutlinedButton({ stop(); library = true }, enabled = !saving) {
                    Text(stringResource(R.string.fish_library_open, form.fishFavorites.size))
                }
            }
            if (speaker == TtsProvider.OPENAI) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (preset in openAiVoicePresets) FilterChip(openAi == preset,
                        { stop(); openAi = preset }, enabled = !saving, label = { Text(preset) })
                }
                OutlinedTextField(openAi, { stop(); openAi = it }, Modifier.fillMaxWidth(), enabled = !saving,
                    label = { Text(stringResource(R.string.speech_settings_voice)) }, singleLine = true)
            }
            if (form != null) {
                val config = form.voices[speaker ?: form.output]
                val sample = stringResource(R.string.speech_settings_preview_sample)
                if (speaker != null && speaker != form.output) Text(stringResource(R.string.friend_voice_mismatch))
                if (config?.hasCloudConnection == true && (speaker == null || voiceId.isNotBlank())) {
                    if (speaker == null && form.output == TtsProvider.FISH_AUDIO && config.voiceId.isBlank()) {
                        Text(stringResource(R.string.friend_voice_missing_default))
                    } else {
                        Text(stringResource(R.string.fish_library_preview_notice), style = MaterialTheme.typography.bodySmall)
                        val playing = player.active == previewId
                        OutlinedButton(enabled = !saving, onClick = {
                            if (playing) stop()
                            else player.speak(sample, previewId, if (speaker == null) config else config.copy(voiceId = voiceId), speaker ?: form.output)
                        }) { Text(stringResource(if (playing) R.string.speech_settings_preview_stop else R.string.speech_settings_preview)) }
                        if (playback.sourceId == previewId && playback.phase == PlaybackPhase.ERROR)
                            Text(stringResource(playback.error.settingsMessage()), color = MaterialTheme.colorScheme.error)
                    }
                } else if (speaker != null && config?.hasCloudConnection != true) Text(stringResource(R.string.friend_voice_unavailable))
            }
            TextButton({ stop(); settings() }, enabled = !saving) { Text(stringResource(R.string.friend_voice_settings)) }
            if (issue != 0) Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
            Button(enabled = !saving && (choice == null || voiceId.isNotBlank()) && choice != bound, onClick = {
                stop()
                saving = true
                scope.launch {
                    try {
                        val next = JsonObject(profile + ("voice" to (choice ?: JsonNull)))
                        val revision = resident.change {
                            command("set_profile") { put("target", target(owner)); put("profile", next) }
                        }
                        saved(JsonObject(next + ("revision" to revision)))
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        issue = if (e.bindingCode() == "stale") R.string.profile_conflict else R.string.profile_save_failed
                    } finally { saving = false }
                }
            }) { Text(stringResource(com.henry.dalapp.designsystem.R.string.chat_profile_save)) }
        }
    }
}
