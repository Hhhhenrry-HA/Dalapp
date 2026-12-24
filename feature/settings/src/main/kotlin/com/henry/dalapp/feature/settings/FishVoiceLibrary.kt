package com.henry.dalapp.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.speech.FishVoice
import com.henry.dalapp.speech.FishVoiceQuery
import com.henry.dalapp.speech.PlaybackPhase
import com.henry.dalapp.speech.SpeechEngine
import com.henry.dalapp.speech.SpeechException
import com.henry.dalapp.speech.TtsConfig
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FishVoiceLibrary(
    engine: SpeechEngine,
    config: TtsConfig,
    favorites: Map<String, String>,
    onBack: () -> Unit,
    saveFavorites: suspend (Map<String, String>) -> Unit,
    onChoose: (String) -> Unit,
    friendName: String? = null,
    selectedId: String = config.voiceId,
) {
    val scope = rememberCoroutineScope()
    val directory = remember(engine, config) {
        FishBrowser(scope) { query, page -> engine.searchFishVoices(query, page, config) }
    }
    val browseScroll = rememberLazyListState()
    val savedScroll = rememberLazyListState()
    var mine by remember { mutableStateOf(friendName != null) }
    var filter by remember { mutableStateOf("") }
    var editor by remember { mutableStateOf<FavoriteEdit?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val selected = selectedId.trim()
    val playback by engine.playback.collectAsStateWithLifecycle()
    val preview = playback.takeIf { it.sourceId == SpeechSettingsPreviewSource }
    val sample = stringResource(R.string.speech_settings_preview_sample)
    var previewId by remember { mutableStateOf<String?>(null) }
    var rejected by remember { mutableStateOf(false) }

    fun stopPreview() {
        if (engine.playback.value.sourceId == SpeechSettingsPreviewSource) engine.stopPlayback()
        previewId = null
        rejected = false
    }
    DisposableEffect(engine) { onDispose { stopPreview() } }
    fun show(query: FishVoiceQuery, online: Boolean) {
        stopPreview()
        directory.show(query, online)
    }
    fun edit(value: FavoriteEdit?) {
        if (value != null) stopPreview()
        failed = false
        editor = value
    }
    fun persist(next: Map<String, String>) {
        if (saving) return
        saving = true
        failed = false
        scope.launch {
            try {
                saveFavorites(next)
                if (editor?.action == FavoriteAction.ADD) {
                    filter = ""
                    mine = true
                }
                editor = null
            } catch (_: SpeechException) {
                failed = true
            } finally {
                saving = false
            }
        }
    }
    val savedVoices = remember(favorites, filter) {
        favorites.mapNotNull { (id, name) ->
            if (name.contains(filter.trim(), ignoreCase = true)) FishVoice(id, name) else null
        }.asReversed()
    }
    val voices = if (mine) savedVoices else directory.voices
    val leave = { if (!saving) onBack() }
    BackHandler(onBack = leave)
    SubPageScaffold(if (friendName == null) stringResource(R.string.speech_settings_lookup) else stringResource(R.string.friend_voice_target, friendName), leave) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding()) {
            FlowRow(Modifier.padding(horizontal = DalappSpacing.Page), horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                FilterChip(selected = !mine, onClick = { stopPreview(); mine = false },
                    label = { Text(stringResource(R.string.fish_library_browse)) })
                FilterChip(selected = mine, onClick = { stopPreview(); mine = true },
                    label = { Text(stringResource(R.string.fish_library_saved, favorites.size)) })
            }
            if (failed && editor == null) Text(stringResource(R.string.fish_library_error),
                Modifier.padding(horizontal = DalappSpacing.Page), color = MaterialTheme.colorScheme.error)
            LazyColumn(
                state = if (mine) savedScroll else browseScroll,
                contentPadding = PaddingValues(horizontal = DalappSpacing.Page, vertical = DalappSpacing.Medium),
                verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
            ) {
                if (mine) {
                    item {
                        OutlinedTextField(value = filter, onValueChange = { stopPreview(); filter = it }, singleLine = true,
                            modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.fish_library_find_saved)) })
                        Text(stringResource(if (friendName == null) R.string.fish_library_pick_hint else R.string.fish_library_friend_hint),
                            style = MaterialTheme.typography.bodySmall)
                        TextButton(enabled = !saving, onClick = { edit(FavoriteEdit(FavoriteAction.ADD)) }) {
                            Text(stringResource(R.string.fish_library_add))
                        }
                        if (selected.isNotEmpty() && selected !in favorites) {
                            TextButton(enabled = !saving, onClick = { edit(FavoriteEdit(FavoriteAction.ADD, selected)) }) {
                                Text(stringResource(if (friendName == null) R.string.fish_library_star_current else R.string.fish_library_star_friend))
                            }
                        }
                    }
                } else {
                    item {
                        FishFilters(directory.query, directory.online, ::show)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(when {
                                directory.loading && voices.isEmpty() -> stringResource(R.string.speech_settings_voice_searching)
                                directory.online -> stringResource(R.string.fish_library_online, voices.size)
                                else -> stringResource(R.string.fish_library_recommended)
                            }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                            if (directory.online) TextButton(onClick = {
                                show(FishVoiceQuery(keyword = directory.query.keyword, type = directory.query.type), false)
                            }) { Text(stringResource(R.string.fish_library_back)) }
                        }
                    }
                }
                item {
                    Text(stringResource(when {
                        config.hasCloudConnection -> R.string.fish_library_preview_notice
                        friendName == null -> R.string.fish_library_need_key
                        else -> R.string.fish_library_friend_need_key
                    }),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (voices.isEmpty() && (mine || !directory.loading && directory.failure == null)) item {
                    Text(stringResource(when {
                        mine && favorites.isEmpty() -> R.string.fish_library_empty_saved
                        !mine && !directory.online -> R.string.fish_library_none
                        else -> R.string.speech_settings_voice_empty
                    }))
                }
                items(voices, key = { it.id }) { voice ->
                    val title = voice.title.ifBlank { stringResource(R.string.fish_library_unnamed) }
                    val phase = preview?.phase.takeIf { previewId == voice.id }
                    val active = phase == PlaybackPhase.LOADING || phase == PlaybackPhase.PLAYING || phase == PlaybackPhase.PAUSED
                    val error = when {
                        phase == PlaybackPhase.ERROR -> preview?.error.settingsMessage()
                        previewId == voice.id && rejected -> R.string.speech_settings_error_generic
                        else -> null
                    }
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.fillMaxWidth().padding(DalappSpacing.Small)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                DalappIconButton(if (active) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                    if (active) stringResource(R.string.speech_settings_preview_stop) else stringResource(R.string.fish_library_preview, title),
                                    onClick = {
                                        if (active) stopPreview() else {
                                            previewId = voice.id
                                            rejected = !engine.speak(sample, SpeechSettingsPreviewSource, config.copy(voiceId = voice.id))
                                        }
                                    }, enabled = config.hasCloudConnection, tint = MaterialTheme.colorScheme.primary)
                                Column(Modifier.weight(1f).padding(vertical = DalappSpacing.Medium)) {
                                    Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    val details = (voice.tags.take(3) + voice.description).filter(String::isNotBlank).joinToString(" · ")
                                    if (details.isNotBlank()) Text(details, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                if (mine) {
                                    FavoriteMenu(voice, !saving, ::edit)
                                } else {
                                    val saved = voice.id in favorites
                                    DalappIconButton(if (saved) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                        stringResource(if (saved) R.string.fish_library_starred else R.string.fish_library_star, title),
                                        onClick = {
                                            if (saved) edit(FavoriteEdit(FavoriteAction.REMOVE, voice.id, favorites.getValue(voice.id)))
                                            else persist(favorites + (voice.id to title))
                                        }, enabled = !saving, tint = if (saved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (mine) TextButton(
                                enabled = !saving && selected != voice.id && com.henry.dalapp.agent.VoiceBinding(
                                    com.henry.dalapp.speech.TtsProvider.FISH_AUDIO, voice.id,
                                ).valid(),
                                onClick = { onChoose(voice.id) },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(if (selected == voice.id) R.string.fish_library_selected else R.string.fish_library_use)) }
                            if (phase == PlaybackPhase.LOADING) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (error != null) Text(stringResource(error), Modifier.padding(DalappSpacing.Medium),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                if (!mine) item {
                    val failure = directory.failure
                    when {
                        directory.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        failure != null -> {
                            Text(stringResource(failure.settingsMessage()), color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = directory::loadNext) { Text(stringResource(R.string.speech_settings_retry)) }
                        }
                        directory.more -> TextButton(onClick = directory::loadNext, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.fish_library_next))
                        }
                    }
                }
            }
        }
    }
    editor?.let { change ->
        FavoriteDialog(change, favorites, saving, failed, onClose = { edit(null) }, onSave = ::persist)
    }
}

@Composable
private fun FavoriteMenu(voice: FishVoice, enabled: Boolean, edit: (FavoriteEdit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        DalappIconButton(Icons.Rounded.MoreVert, stringResource(R.string.fish_library_actions, voice.title),
            onClick = { open = true }, enabled = enabled)
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (action in listOf(FavoriteAction.RENAME, FavoriteAction.REMOVE)) {
                DropdownMenuItem(text = { Text(stringResource(action.label)) }, onClick = {
                    open = false
                    edit(FavoriteEdit(action, voice.id, voice.title))
                })
            }
        }
    }
}
