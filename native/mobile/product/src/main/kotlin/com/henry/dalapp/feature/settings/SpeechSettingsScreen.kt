package com.henry.dalapp.feature.settings

import com.henry.dalapp.R
import com.henry.dalapp.speech.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.DalappSwitchRow
import com.henry.dalapp.ui.components.SectionCard
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import kotlinx.coroutines.launch
import java.text.NumberFormat

const val SpeechSettingsPreviewSource = "speech-settings-preview"
private val systemRateRange = 0.6f..2f
internal val openAiVoicePresets = listOf("alloy", "coral", "nova", "onyx", "shimmer")

@Composable
internal fun SpeechSettingsScreen(
    binding: VoiceBinding,
    player: PhonePlayback,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val playback by player.playback.collectAsStateWithLifecycle()
    var saved by remember(binding) { mutableStateOf<SpeechForm?>(null) }
    var draft by remember(binding) { mutableStateOf(SpeechForm()) }
    var loadAttempt by remember(binding) { mutableIntStateOf(0) }
    var loadFailed by remember(binding) { mutableStateOf(false) }
    var saving by remember(binding) { mutableStateOf(false) }
    var saveFeedback by remember(binding) { mutableStateOf<Int?>(null) }
    var validationRequested by remember(binding) { mutableStateOf(false) }
    var reset by remember(binding) { mutableStateOf(false) }
    var discard by remember(binding) { mutableStateOf(false) }
    var clearingCache by remember(player) { mutableStateOf(false) }
    var cacheFeedback by remember(player) { mutableStateOf<Int?>(null) }
    var voicePicker by remember(player) { mutableStateOf(false) }
    var previewRejected by remember(player) { mutableStateOf(false) }
    var previewAttempted by remember(player) { mutableStateOf(false) }
    val previewSample = stringResource(R.string.speech_settings_preview_sample)
    val dirty = saved != null && draft != saved
    val leave: () -> Unit = { if (!saving) { if (dirty) discard = true else onBack() } }
    BackHandler(enabled = dirty || saving, onBack = leave)

    LaunchedEffect(binding, loadAttempt) {
        loadFailed = false
        try {
            val config = binding.load()
            draft = config
            saved = config
        } catch (error: SpeechException) {
            loadFailed = true
        }
    }
    DisposableEffect(player) {
        onDispose {

            if (player.playback.value.sourceId == SpeechSettingsPreviewSource) player.stopPlayback()
        }
    }

    val preview = playback.takeIf { it.sourceId == SpeechSettingsPreviewSource }
    val systemSelected = draft.output == TtsProvider.SYSTEM
    val previewActive = preview?.phase == PlaybackPhase.LOADING || preview?.phase == PlaybackPhase.PLAYING || preview?.phase == PlaybackPhase.PAUSED
    val asrInvalid = draft.input != AsrProvider.SYSTEM && !draft.asr.hasCloudConnection
    val ttsInvalid = !systemSelected && draft.output != TtsProvider.DISABLED && !draft.tts.hasCloudConnection
    val connectionRequired = stringResource(R.string.speech_settings_required)
    val previewStatus = when {
        !previewAttempted -> null
        systemSelected && previewRejected -> R.string.speech_settings_error_system
        systemSelected -> null
        preview?.phase == PlaybackPhase.LOADING -> R.string.speech_settings_preview_loading
        preview?.phase == PlaybackPhase.ERROR -> preview.error.settingsMessage()
        previewRejected -> R.string.speech_settings_error_generic
        else -> null
    }

    fun updateSettings(config: SpeechForm) {
        draft = config
        saveFeedback = null
    }

    fun resetTtsPreview() {

        if (player.playback.value.sourceId == SpeechSettingsPreviewSource) player.stopPlayback()
        previewRejected = false
        previewAttempted = false
    }

    fun updateTts(provider: TtsProvider, edit: (VoiceFields) -> VoiceFields) {
        val next = draft.copy(voices = draft.voices + (provider to edit(draft.voices[provider] ?: VoiceFields())))
        if (next.tts != draft.tts) resetTtsPreview()
        updateSettings(next)
    }

    fun selectTtsProvider(provider: TtsProvider) {
        if (provider != draft.output) {
            resetTtsPreview()
            updateSettings(draft.copy(output = provider))
        }
    }

    val settingsScroll = rememberLazyListState()
    if (voicePicker) {
        FishVoiceLibrary(
            player, draft.tts, draft.fishFavorites,
            onBack = { voicePicker = false },
            saveFavorites = { favorites ->
                val updated = binding.saveFishFavorites(favorites)
                saved = updated
                draft = draft.copy(revision = updated.revision, fishFavorites = updated.fishFavorites)
            },
            onChoose = { id ->
                updateTts(TtsProvider.FISH_AUDIO) { it.copy(voiceId = id) }
                voicePicker = false
            },
        )
        return
    }

    SubPageScaffold(stringResource(R.string.speech_settings_title), leave) { padding ->
        LazyColumn(
            state = settingsScroll,
            modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding).imePadding(),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            if (saved == null) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                        if (loadFailed) {
                            SpeechSettingsFeedback(R.string.speech_settings_load_failure, isError = true)
                            FilledTonalButton(onClick = { loadAttempt++ }) { Text(stringResource(R.string.speech_settings_retry)) }
                        } else {
                            SpeechSettingsFeedback(R.string.speech_settings_loading)
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    }
                }
            } else {
                item {
                    SectionCard(stringResource(R.string.speech_settings_input)) {
                        ProviderChips(AsrProvider.entries, draft.input, AsrProvider::label, enabled = !saving) { provider ->
                            updateSettings(draft.copy(input = provider))
                        }
                        if (draft.input != AsrProvider.SYSTEM) key(draft.input) {
                            SpeechSettingsFeedback(R.string.speech_settings_asr_cloud_help, announce = false)
                            val config = draft.asr
                            fun editAsr(edit: (VoiceFields) -> VoiceFields) = updateSettings(draft.copy(inputs = draft.inputs + (draft.input to edit(config))))
                            // DeepSeek 转写接口不接收模型和语言参数，只有 OpenAI 兼容接口显示这两项。
                            val openAiAsr = draft.input == AsrProvider.OPENAI
                            SpeechConnectionFields(
                                value = config.baseUrl,
                                model = config.model,
                                apiKey = config.apiKey, hasKey = config.hasKey,
                                enabled = !saving,
                                keyError = connectionRequired.takeIf { validationRequested && asrInvalid },
                                onUrl = { v -> editAsr { it.copy(baseUrl = v, apiKey = "") } },
                                onModel = { v -> editAsr { it.copy(model = v) } },
                                onKey = { v -> editAsr { it.copy(apiKey = v) } },
                                modelChoices = if (openAiAsr) openAiAsrModels else null,
                            )
                            if (openAiAsr) {
                                SpeechField(
                                    config.language,
                                    R.string.speech_settings_language,
                                    R.string.speech_settings_language_hint,
                                    enabled = !saving,
                                    onChange = { v -> editAsr { it.copy(language = v) } },
                                )
                                SuggestionChips(
                                    choices = asrLanguages.map { (code, label) -> code to stringResource(label) },
                                    selected = config.language.trim(),
                                    enabled = !saving,
                                ) { v -> editAsr { it.copy(language = v) } }
                            }
                        }
                    }
                }
                item {
                    SectionCard(stringResource(R.string.speech_settings_output)) {
                        ProviderChips(TtsProvider.entries, draft.output, TtsProvider::label, enabled = !saving) { provider ->
                            selectTtsProvider(provider)
                        }
                        when (draft.output) {
                            TtsProvider.DISABLED -> Unit
                            TtsProvider.SYSTEM -> {
                                SystemRateSlider(draft.rate) { rate -> updateSettings(draft.copy(rate = rate)) }
                            }
                            TtsProvider.OPENAI, TtsProvider.FISH_AUDIO -> key(draft.output) {
                                val config = draft.tts
                                fun editTts(edit: (VoiceFields) -> VoiceFields) = updateTts(draft.output, edit)
                                SpeechSettingsFeedback(R.string.speech_settings_tts_cloud_help, announce = false)
                                SpeechConnectionFields(
                                    value = config.baseUrl,
                                    model = config.model,
                                    apiKey = config.apiKey, hasKey = config.hasKey,
                                    enabled = !saving,
                                    keyError = connectionRequired.takeIf { validationRequested && ttsInvalid },
                                    onUrl = { v -> editTts { it.copy(baseUrl = v, apiKey = "") } },
                                    onModel = { v -> editTts { it.copy(model = v) } },
                                    onKey = { v -> editTts { it.copy(apiKey = v) } },
                                    modelChoices = if (draft.output == TtsProvider.OPENAI) openAiTtsModels else emptyList(),
                                )
                                if (draft.output == TtsProvider.FISH_AUDIO) {
                                    FilledTonalButton(
                                        onClick = { resetTtsPreview(); voicePicker = true },
                                        enabled = !saving,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(stringResource(R.string.fish_library_open, draft.fishFavorites.size)) }
                                    val name = draft.fishFavorites[config.voiceId.trim()]
                                    when {
                                        name != null -> Text(stringResource(R.string.speech_settings_voice_selected, name),
                                            style = MaterialTheme.typography.bodyMedium)
                                        config.voiceId.isBlank() -> SpeechSettingsFeedback(R.string.fish_library_no_default)
                                        else -> SpeechSettingsFeedback(R.string.fish_library_enabled)
                                    }
                                    if (config.voiceId.isNotBlank()) TextButton(enabled = !saving, onClick = {
                                        editTts { it.copy(voiceId = "") }
                                    }) { Text(stringResource(R.string.fish_library_clear_default)) }
                                } else {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                                        openAiVoicePresets.forEach { voice ->
                                            FilterChip(
                                                selected = config.voiceId.trim().ifEmpty { openAiVoicePresets.first() } == voice,
                                                enabled = !saving,
                                                onClick = { editTts { it.copy(voiceId = voice) } },
                                                label = { Text(voice) },
                                            )
                                        }
                                    }
                                    SpeechField(
                                        config.voiceId, R.string.speech_settings_voice, R.string.speech_settings_openai_voice_hint,
                                        enabled = !saving,
                                        onChange = { v -> editTts { it.copy(voiceId = v) } },
                                    )
                                }
                            }
                        }
                        if (draft.output != TtsProvider.DISABLED) {
                            FilledTonalButton(
                                onClick = {
                                    if (previewActive) {
                                        previewAttempted = false
                                        player.stopPlayback()
                                    } else {
                                        previewAttempted = true
                                        previewRejected = !player.speak(previewSample, SpeechSettingsPreviewSource, draft.tts, draft.output, draft.rate)
                                    }
                                },
                                enabled = !saving && (systemSelected || draft.tts.hasCloudConnection && (draft.output != TtsProvider.FISH_AUDIO || draft.tts.voiceId.isNotBlank())),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(if (previewActive) R.string.speech_settings_preview_stop else R.string.speech_settings_preview))
                            }
                            if (preview?.phase == PlaybackPhase.LOADING) LinearProgressIndicator(Modifier.fillMaxWidth())
                            previewStatus?.let {
                                SpeechSettingsFeedback(it, isError = previewRejected || preview?.phase == PlaybackPhase.ERROR)
                            }
                            DalappSwitchRow(
                                title = stringResource(R.string.speech_settings_auto_speak),
                                subtitle = stringResource(R.string.speech_settings_auto_speak_help),
                                checked = draft.autoSpeak,
                                onCheckedChange = { if (!saving) updateSettings(draft.copy(autoSpeak = it)) },
                            )
                        }
                    }
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                        Button(
                            onClick = {
                                validationRequested = true
                                val pending = draft
                                saving = true
                                saveFeedback = null
                                scope.launch {
                                    try {
                                        val config = binding.save(pending)
                                        draft = config
                                        saved = config
                                        validationRequested = false
                                        saveFeedback = R.string.speech_settings_saved
                                    } catch (error: SpeechException) {
                                        saveFeedback = error.error.settingsMessage()
                                    } finally {
                                        saving = false
                                    }
                                }
                            },
                            enabled = !saving && draft != saved,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            val label = when {
                                saving -> R.string.speech_settings_saving
                                saveFeedback == R.string.speech_settings_saved -> R.string.speech_settings_saved
                                else -> R.string.speech_settings_save
                            }
                            Text(stringResource(label), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                        saveFeedback?.takeUnless { it == R.string.speech_settings_saved }?.let {
                            SpeechSettingsFeedback(it, isError = true)
                        }
                        SpeechSettingsFeedback(R.string.speech_settings_saved_hint, announce = false)
                    }
                }
                item {
                    SectionCard(stringResource(R.string.speech_settings_cache), stringResource(R.string.speech_settings_cache_help)) {
                        FilledTonalButton(
                            enabled = !clearingCache,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                clearingCache = true
                                cacheFeedback = null
                                scope.launch {
                                    try {
                                        player.clearCache()
                                        cacheFeedback = R.string.speech_settings_cache_cleared
                                    } catch (error: SpeechException) {
                                        cacheFeedback = error.error.settingsMessage()
                                    } finally {
                                        clearingCache = false
                                    }
                                }
                            },
                        ) {
                            val label = when {
                                clearingCache -> R.string.speech_settings_cache_clearing
                                cacheFeedback == R.string.speech_settings_cache_cleared -> R.string.speech_settings_cache_cleared
                                else -> R.string.speech_settings_cache_clear
                            }
                            Text(stringResource(label), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                        cacheFeedback?.takeUnless { it == R.string.speech_settings_cache_cleared }?.let {
                            SpeechSettingsFeedback(it, isError = true)
                        }
                    }
                }
            }
            if (loadFailed || saved != null && (saved?.copy(revision = 0) != SpeechForm() || dirty)) item {
                TextButton(enabled = !saving, onClick = { reset = true }) {
                    Text(stringResource(R.string.speech_settings_reset), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (reset) {
        AlertDialog(
            onDismissRequest = { reset = false },
            title = { Text(stringResource(R.string.speech_settings_reset)) },
            text = { Text(stringResource(R.string.speech_settings_reset_body)) },
            confirmButton = {
                TextButton(onClick = {
                    reset = false
                    saving = true
                    scope.launch {
                        try {

                            player.stopPlayback()
                            player.clearCache()
                            draft = binding.clear()
                            saved = draft
                            validationRequested = false
                            saveFeedback = R.string.speech_settings_saved
                        } catch (error: SpeechException) {
                            if (saved == null) loadFailed = true else saveFeedback = error.error.settingsMessage()
                        } finally { saving = false }
                    }
                }) { Text(stringResource(R.string.speech_settings_reset_confirm)) }
            },
            dismissButton = { TextButton(onClick = { reset = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
    if (discard) {
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text(stringResource(R.string.speech_settings_discard_title)) },
            text = { Text(stringResource(R.string.speech_settings_discard_body)) },
            confirmButton = {
                TextButton(onClick = onBack) { Text(stringResource(R.string.speech_settings_discard)) }
            },
            dismissButton = {
                TextButton(onClick = { discard = false }) { Text(stringResource(R.string.speech_settings_keep_editing)) }
            },
        )
    }
}

@Composable
private fun <T> ProviderChips(
    providers: List<T>,
    selected: T,
    label: (T) -> Int,
    enabled: Boolean,
    onSelect: (T) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
        providers.forEach { provider ->
            FilterChip(
                selected = selected == provider,
                enabled = enabled,
                onClick = { onSelect(provider) },
                label = { Text(stringResource(label(provider))) },
            )
        }
    }
}

@Composable
private fun SpeechConnectionFields(
    value: String,
    model: String,
    apiKey: String,
    hasKey: Boolean,
    enabled: Boolean,
    keyError: String?,
    onUrl: (String) -> Unit,
    onModel: (String) -> Unit,
    onKey: (String) -> Unit,
    /** 常用模型；null 表示该服务不使用模型参数，不显示模型输入。 */
    modelChoices: List<String>?,
) {
    SpeechField(value, R.string.speech_settings_endpoint, R.string.speech_settings_endpoint_hint, enabled, keyboard = KeyboardType.Uri, onChange = onUrl)
    if (value.trim().startsWith("http:", ignoreCase = true)) Text(stringResource(R.string.settings_http_speech_network), style = MaterialTheme.typography.bodySmall)
    val supportingText: (@Composable () -> Unit)? = if (keyError != null) {
        { Text(keyError) }
    } else if (hasKey) {
        { Text(stringResource(R.string.speech_settings_key_target)) }
    } else {
        null
    }
    OutlinedTextField(
        value = apiKey,
        onValueChange = onKey,
        label = { Text(stringResource(if (hasKey) R.string.ext_secret else R.string.speech_settings_key)) },
        supportingText = supportingText,
        enabled = enabled,
        isError = keyError != null,
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    )
    if (modelChoices == null) return
    SpeechField(model, R.string.speech_settings_model, R.string.speech_settings_model_hint, enabled, onChange = onModel)
    if (modelChoices.isNotEmpty()) {
        SuggestionChips(modelChoices.map { it to it }, model.trim(), enabled, onModel)
    }
}

/** 常用 OpenAI 转写模型；留空时服务端默认 whisper-1。 */
private val openAiAsrModels = listOf("whisper-1", "gpt-4o-transcribe", "gpt-4o-mini-transcribe")

/** 常用 OpenAI 朗读模型；留空时使用 gpt-4o-mini-tts。 */
private val openAiTtsModels = listOf("gpt-4o-mini-tts", "tts-1", "tts-1-hd")

/** ISO 639-1 识别语言；空串表示自动识别。 */
private val asrLanguages = listOf(
    "" to R.string.speech_settings_language_auto,
    "zh" to R.string.speech_settings_language_zh,
    "en" to R.string.speech_settings_language_en,
    "ja" to R.string.speech_settings_language_ja,
    "ko" to R.string.speech_settings_language_ko,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SuggestionChips(
    choices: List<Pair<String, String>>,
    selected: String,
    enabled: Boolean,
    onChoose: (String) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
        choices.forEach { (value, label) ->
            FilterChip(
                selected = selected == value,
                enabled = enabled,
                onClick = { onChoose(value) },
                label = { Text(label) },
            )
        }
    }
}

@Composable
private fun SpeechField(
    value: String,
    label: Int,
    help: Int,
    enabled: Boolean,
    error: String? = null,
    keyboard: KeyboardType = KeyboardType.Ascii,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        supportingText = { Text(error ?: stringResource(help)) },
        enabled = enabled,
        isError = error != null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SystemRateSlider(systemRate: Float, onSystemRate: (Float) -> Unit) {
    var dragRate by remember(systemRate) { mutableStateOf<Float?>(null) }
    val rate = (dragRate ?: systemRate).coerceIn(systemRateRange)
    val label = stringResource(R.string.speech_settings_rate)
    val formattedRate = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }.format(rate)
    Text(stringResource(R.string.speech_settings_rate_summary, label, formattedRate), style = MaterialTheme.typography.bodyMedium)
    Slider(
        value = rate,
        onValueChange = { dragRate = it },
        onValueChangeFinished = {
            dragRate?.let(onSystemRate)
            dragRate = null
        },
        valueRange = systemRateRange,
        modifier = Modifier.semantics { contentDescription = label },
    )
}

@Composable
private fun SpeechSettingsFeedback(message: Int, isError: Boolean = false, announce: Boolean = true) {
    Text(
        stringResource(message),
        style = MaterialTheme.typography.bodyMedium,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
    )
}

private fun AsrProvider.label() = when (this) {
    AsrProvider.SYSTEM -> R.string.speech_settings_input_system
    AsrProvider.OPENAI -> R.string.speech_settings_openai
    AsrProvider.DEEPSEEK -> R.string.speech_settings_deepseek
}

private fun TtsProvider.label() = when (this) {
    TtsProvider.SYSTEM -> R.string.speech_settings_output_system
    TtsProvider.FISH_AUDIO -> R.string.speech_settings_fish
    TtsProvider.OPENAI -> R.string.speech_settings_openai
    TtsProvider.DISABLED -> R.string.speech_settings_disabled
}

internal fun SpeechError?.settingsMessage() = when (this) {
    SpeechError.WRONG_VOICE -> R.string.chat_read_voice_channel
    SpeechError.NOT_CONFIGURED -> R.string.speech_settings_error_config
    SpeechError.BINDING -> R.string.speech_settings_error_binding
    SpeechError.INVALID_REQUEST -> R.string.speech_settings_error_request
    SpeechError.STALE -> R.string.speech_settings_error_stale
    SpeechError.UNCONFIRMED -> R.string.speech_settings_error_unconfirmed
    SpeechError.LIMIT -> R.string.speech_settings_error_limit
    SpeechError.BUSY -> R.string.speech_settings_error_busy
    SpeechError.INVALID_CREDENTIALS -> R.string.speech_settings_error_credentials
    SpeechError.STORAGE -> R.string.speech_settings_error_storage
    SpeechError.NETWORK -> R.string.speech_settings_error_network
    SpeechError.HTTP -> R.string.speech_settings_error_http
    SpeechError.INVALID_RESPONSE -> R.string.speech_settings_error_response
    SpeechError.PLAYBACK -> R.string.speech_settings_error_playback
    SpeechError.AUDIO_FOCUS -> R.string.speech_settings_error_audio_focus
    else -> R.string.speech_settings_error_generic
}
