package com.henry.dalapp.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.speech.AsrConfig
import com.henry.dalapp.speech.AsrProvider
import com.henry.dalapp.speech.FishVoice
import com.henry.dalapp.speech.PlaybackPhase
import com.henry.dalapp.speech.SpeechConfig
import com.henry.dalapp.speech.SpeechEngine
import com.henry.dalapp.speech.SpeechError
import com.henry.dalapp.speech.SpeechException
import com.henry.dalapp.speech.SpeechStore
import com.henry.dalapp.speech.TtsConfig
import com.henry.dalapp.speech.TtsProvider
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.DalappSwitchRow
import com.henry.dalapp.ui.components.SectionCard
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import kotlinx.coroutines.launch
import java.text.NumberFormat

const val SpeechSettingsPreviewSource = "speech-settings-preview"
private val systemRateRange = 0.6f..2f
private val openAiVoicePresets = listOf("alloy", "coral", "nova", "onyx", "shimmer")

@Composable
fun SpeechSettingsScreen(
    store: SpeechStore,
    engine: SpeechEngine,
    systemRate: Float,
    onSystemRate: (Float) -> Unit,
    onBack: () -> Unit,
    systemPreviewActive: Boolean = false,
    onSystemPreview: ((String) -> Boolean)? = null,
    onStopSystemPreview: () -> Unit = {},
) {
    val stopSystemPreview by rememberUpdatedState(onStopSystemPreview)
    val scope = rememberCoroutineScope()
    val playback by engine.playback.collectAsStateWithLifecycle()
    var saved by remember(store) { mutableStateOf<SpeechConfig?>(null) }
    var draft by remember(store) { mutableStateOf(SpeechConfig()) }
    var loadAttempt by remember(store) { mutableIntStateOf(0) }
    var loadFailed by remember(store) { mutableStateOf(false) }
    var saving by remember(store) { mutableStateOf(false) }
    var saveFeedback by remember(store) { mutableStateOf<Int?>(null) }
    var validationRequested by remember(store) { mutableStateOf(false) }
    var reset by remember(store) { mutableStateOf(false) }
    var discard by remember(store) { mutableStateOf(false) }
    var clearingCache by remember(engine) { mutableStateOf(false) }
    var cacheFeedback by remember(engine) { mutableStateOf<Int?>(null) }
    var voicePicker by remember(engine) { mutableStateOf(false) }
    var chosenFishVoice by remember(engine) { mutableStateOf<FishVoice?>(null) }
    var previewRejected by remember(engine) { mutableStateOf(false) }
    var previewAttempted by remember(engine) { mutableStateOf(false) }
    val previewSample = stringResource(R.string.speech_settings_preview_sample)
    val dirty = saved != null && draft != saved
    val leave: () -> Unit = { if (!saving) { if (dirty) discard = true else onBack() } }
    BackHandler(enabled = dirty || saving, onBack = leave)

    LaunchedEffect(store, loadAttempt) {
        loadFailed = false
        try {
            val loaded = store.load()
            val config = loaded.copy(
                asrProfiles = loaded.syncedAsrProfiles(),
                ttsProfiles = loaded.syncedTtsProfiles(),
            )
            draft = config
            saved = config
        } catch (error: SpeechException) {
            loadFailed = true
        }
    }
    DisposableEffect(engine) {
        onDispose {
            stopSystemPreview()
            if (engine.playback.value.sourceId == SpeechSettingsPreviewSource) engine.stopPlayback()
        }
    }

    val preview = playback.takeIf { it.sourceId == SpeechSettingsPreviewSource }
    val systemSelected = draft.tts.provider == TtsProvider.SYSTEM
    val previewActive = if (systemSelected) {
        systemPreviewActive
    } else {
        preview?.phase == PlaybackPhase.LOADING || preview?.phase == PlaybackPhase.PLAYING || preview?.phase == PlaybackPhase.PAUSED
    }
    val asrInvalid = draft.asr.provider != AsrProvider.DISABLED && !draft.asr.isConfigured
    val ttsInvalid = draft.tts.provider != TtsProvider.DISABLED && !draft.tts.isConfigured
    val voiceRequired = draft.tts.provider == TtsProvider.FISH_AUDIO && draft.tts.voiceId.isBlank()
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

    fun updateSettings(config: SpeechConfig) {
        draft = config
        saveFeedback = null
    }

    fun resetTtsPreview() {
        stopSystemPreview()
        if (engine.playback.value.sourceId == SpeechSettingsPreviewSource) engine.stopPlayback()
        previewRejected = false
        previewAttempted = false
    }

    fun updateTts(provider: TtsProvider, edit: (TtsConfig) -> TtsConfig) {
        val next = draft.updateTts(provider, edit)
        if (next.tts != draft.tts) resetTtsPreview()
        updateSettings(next)
    }

    fun selectTtsProvider(provider: TtsProvider) {
        if (provider != draft.tts.provider) {
            resetTtsPreview()
            updateSettings(draft.selectTtsProvider(provider))
        }
    }

    SubPageScaffold(stringResource(R.string.speech_settings_title), leave) { padding ->
        LazyColumn(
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
                        ProviderChips(AsrProvider.entries, draft.asr.provider, AsrProvider::label, enabled = !saving) { provider ->
                            updateSettings(draft.selectAsrProvider(provider))
                        }
                        if (draft.asr.provider == AsrProvider.DISABLED) {
                            SpeechSettingsFeedback(R.string.speech_settings_input_system_help, announce = false)
                        } else key(draft.asr.provider) {
                            SpeechSettingsFeedback(R.string.speech_settings_asr_cloud_help, announce = false)
                            val config = draft.asr
                            fun editAsr(edit: (AsrConfig) -> AsrConfig) = updateSettings(draft.updateAsr(config.provider, edit))
                            // DeepSeek 转写接口不接收模型和语言参数，只有 OpenAI 兼容接口显示这两项。
                            val openAiAsr = config.provider == AsrProvider.OPENAI
                            SpeechConnectionFields(
                                value = config.baseUrl,
                                model = config.model,
                                apiKey = config.apiKey,
                                enabled = !saving,
                                keyError = connectionRequired.takeIf { validationRequested && asrInvalid },
                                onUrl = { v -> editAsr { it.copy(baseUrl = v) } },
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
                        ProviderChips(TtsProvider.entries, draft.tts.provider, TtsProvider::label, enabled = !saving) { provider ->
                            selectTtsProvider(provider)
                        }
                        when (draft.tts.provider) {
                            TtsProvider.DISABLED -> Unit
                            TtsProvider.SYSTEM -> {
                                SpeechSettingsFeedback(R.string.speech_settings_output_system_help, announce = false)
                                SystemRateSlider(systemRate, onSystemRate)
                            }
                            TtsProvider.OPENAI, TtsProvider.FISH_AUDIO -> key(draft.tts.provider) {
                                val config = draft.tts
                                fun editTts(edit: (TtsConfig) -> TtsConfig) = updateTts(config.provider, edit)
                                SpeechSettingsFeedback(R.string.speech_settings_tts_cloud_help, announce = false)
                                SpeechConnectionFields(
                                    value = config.baseUrl,
                                    model = config.model,
                                    apiKey = config.apiKey,
                                    enabled = !saving,
                                    keyError = connectionRequired.takeIf { validationRequested && config.apiKey.isBlank() },
                                    onUrl = { v -> editTts { it.copy(baseUrl = v) } },
                                    onModel = { v -> editTts { it.copy(model = v) } },
                                    onKey = { v -> editTts { it.copy(apiKey = v) } },
                                    modelChoices = if (config.provider == TtsProvider.OPENAI) openAiTtsModels else emptyList(),
                                )
                                val fish = config.provider == TtsProvider.FISH_AUDIO
                                if (fish) {
                                    FilledTonalButton(
                                        onClick = { voicePicker = true },
                                        enabled = !saving && config.apiKey.isNotBlank(),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(stringResource(R.string.speech_settings_lookup)) }
                                    if (config.apiKey.isBlank()) {
                                        SpeechSettingsFeedback(R.string.speech_settings_fish_key_required, announce = false)
                                    }
                                    chosenFishVoice?.takeIf { it.id == config.voiceId }?.let { voice ->
                                        Text(stringResource(R.string.speech_settings_voice_selected, voice.title), style = MaterialTheme.typography.bodyMedium)
                                    }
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
                                }
                                SpeechField(
                                    config.voiceId,
                                    R.string.speech_settings_voice,
                                    if (fish) R.string.speech_settings_fish_voice_hint else R.string.speech_settings_openai_voice_hint,
                                    enabled = !saving,
                                    error = connectionRequired.takeIf { validationRequested && voiceRequired },
                                    onChange = { v -> editTts { it.copy(voiceId = v) } },
                                )
                            }
                        }
                        if (draft.tts.provider != TtsProvider.DISABLED) {
                            FilledTonalButton(
                                onClick = {
                                    if (previewActive) {
                                        previewAttempted = false
                                        if (systemSelected) stopSystemPreview() else engine.stopPlayback()
                                    } else {
                                        previewAttempted = true
                                        previewRejected = if (systemSelected) {
                                            onSystemPreview?.invoke(previewSample) != true
                                        } else {
                                            !engine.speak(previewSample, SpeechSettingsPreviewSource, draft.tts)
                                        }
                                    }
                                },
                                enabled = !saving && !ttsInvalid && (!systemSelected || onSystemPreview != null),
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
                                if (asrInvalid || ttsInvalid) {
                                    saveFeedback = R.string.speech_settings_review_fields
                                } else {
                                    val config = draft.cleaned()
                                    saving = true
                                    saveFeedback = null
                                    scope.launch {
                                        try {
                                            store.save(config)
                                            draft = config
                                            saved = config
                                            validationRequested = false
                                            saveFeedback = R.string.speech_settings_saved
                                        } catch (error: SpeechException) {
                                            saveFeedback = R.string.speech_settings_save_failure
                                        } finally {
                                            saving = false
                                        }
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
                                        engine.clearCache()
                                        cacheFeedback = R.string.speech_settings_cache_cleared
                                    } catch (error: SpeechException) {
                                        cacheFeedback = R.string.speech_settings_cache_failure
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
                        cacheFeedback?.takeIf { it == R.string.speech_settings_cache_failure }?.let {
                            SpeechSettingsFeedback(it, isError = true)
                        }
                    }
                }
            }
            if (loadFailed || saved != null && (saved != SpeechConfig() || dirty)) item {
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
                            stopSystemPreview()
                            engine.stopPlayback()
                            engine.clearCache()
                            store.clear()
                            draft = SpeechConfig()
                            saved = draft
                            chosenFishVoice = null
                            validationRequested = false
                            saveFeedback = R.string.speech_settings_saved
                        } catch (error: SpeechException) {
                            if (saved == null) loadFailed = true else saveFeedback = R.string.speech_settings_save_failure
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
    if (voicePicker && draft.tts.provider == TtsProvider.FISH_AUDIO) {
        FishVoiceDialog(
            engine,
            draft.tts,
            onDismiss = { voicePicker = false },
            onSelect = { voice ->
                chosenFishVoice = voice
                updateTts(TtsProvider.FISH_AUDIO) { it.copy(voiceId = voice.id) }
                voicePicker = false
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
    enabled: Boolean,
    keyError: String?,
    onUrl: (String) -> Unit,
    onModel: (String) -> Unit,
    onKey: (String) -> Unit,
    /** 常用模型；null 表示该服务不使用模型参数，不显示模型输入。 */
    modelChoices: List<String>?,
) {
    SpeechField(value, R.string.speech_settings_endpoint, R.string.speech_settings_endpoint_hint, enabled, keyboard = KeyboardType.Uri, onChange = onUrl)
    ApiHttpNotice(com.henry.dalapp.speech.speechApiHttpRisk(value), networkHttpSupported = false)
    val supportingText: (@Composable () -> Unit)? = if (keyError != null) {
        { Text(keyError) }
    } else {
        null
    }
    OutlinedTextField(
        value = apiKey,
        onValueChange = onKey,
        label = { Text(stringResource(R.string.speech_settings_key)) },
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
private fun FishVoiceDialog(engine: SpeechEngine, config: TtsConfig, onDismiss: () -> Unit, onSelect: (FishVoice) -> Unit) {
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf(0 to "") }
    var loading by remember { mutableStateOf(true) }
    var voices by remember { mutableStateOf(emptyList<FishVoice>()) }
    var failure by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(engine, config, search) {
        loading = true
        failure = null
        voices = emptyList()
        try {
            voices = engine.searchFishVoices(search.second, config)
        } catch (error: SpeechException) {
            failure = error.error.settingsMessage()
        } finally {
            loading = false
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.speech_settings_lookup)) },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp),
                verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
            ) {
                item {
                    SpeechField(query, R.string.speech_settings_voice_search, R.string.speech_settings_voice_search_help,
                        enabled = true, keyboard = KeyboardType.Text, onChange = { query = it })
                }
                if (loading) {
                    item {
                        SpeechSettingsFeedback(R.string.speech_settings_voice_searching)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                } else if (failure != null) {
                    item { failure?.let { SpeechSettingsFeedback(it, isError = true) } }
                } else if (voices.isEmpty()) {
                    item { SpeechSettingsFeedback(R.string.speech_settings_voice_empty) }
                }
                items(voices) { voice ->
                    val selected = config.voiceId == voice.id
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = { onSelect(voice) }),
                    ) {
                        Column(Modifier.padding(DalappSpacing.Medium)) {
                            Text(voice.title.ifBlank { voice.id }, style = MaterialTheme.typography.titleSmall)
                            if (voice.description.isNotBlank()) {
                                Text(voice.description, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { search = search.first + 1 to query.trim() }) { Text(stringResource(R.string.speech_settings_voice_search_button)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.speech_settings_close)) }
        },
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

private fun AsrConfig.cleaned() = copy(
    baseUrl = baseUrl.trim(),
    apiKey = apiKey.trim(),
    model = model.trim(),
    language = language.trim(),
)

private fun TtsConfig.cleaned() = copy(
    baseUrl = baseUrl.trim(),
    apiKey = apiKey.trim(),
    model = model.trim(),
    voiceId = voiceId.trim(),
)

private fun SpeechConfig.cleaned() = copy(
    asr = asr.cleaned(),
    tts = tts.cleaned(),
    asrProfiles = syncedAsrProfiles().mapValues { (_, profile) -> profile.cleaned() },
    ttsProfiles = syncedTtsProfiles().mapValues { (_, profile) -> profile.cleaned() },
)

private fun AsrProvider.label() = when (this) {
    AsrProvider.DISABLED -> R.string.speech_settings_input_system
    AsrProvider.OPENAI -> R.string.speech_settings_openai
    AsrProvider.DEEPSEEK -> R.string.speech_settings_deepseek
}

private fun TtsProvider.label() = when (this) {
    TtsProvider.SYSTEM -> R.string.speech_settings_output_system
    TtsProvider.FISH_AUDIO -> R.string.speech_settings_fish
    TtsProvider.OPENAI -> R.string.speech_settings_openai
    TtsProvider.DISABLED -> R.string.speech_settings_disabled
}

private fun SpeechError?.settingsMessage() = when (this) {
    SpeechError.NOT_CONFIGURED -> R.string.speech_settings_error_config
    SpeechError.INVALID_ENDPOINT -> R.string.speech_settings_error_endpoint
    SpeechError.INVALID_CREDENTIALS -> R.string.speech_settings_error_credentials
    SpeechError.STORAGE -> R.string.speech_settings_error_storage
    SpeechError.NETWORK -> R.string.speech_settings_error_network
    SpeechError.HTTP -> R.string.speech_settings_error_http
    SpeechError.INVALID_RESPONSE -> R.string.speech_settings_error_response
    SpeechError.PLAYBACK -> R.string.speech_settings_error_playback
    SpeechError.AUDIO_FOCUS -> R.string.speech_settings_error_audio_focus
    else -> R.string.speech_settings_error_generic
}
