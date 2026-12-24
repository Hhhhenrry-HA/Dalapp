package com.henry.dalapp.speech

import kotlinx.serialization.Serializable

@Serializable
data class SpeechConfig(
    val asr: AsrConfig = AsrConfig(),
    val tts: TtsConfig = TtsConfig(),
    val autoSpeak: Boolean = false,
    val asrProfiles: Map<AsrProvider, AsrConfig> = emptyMap(),
    val ttsProfiles: Map<TtsProvider, TtsConfig> = emptyMap(),
    // Local library only. TtsConfig is also the service shared with a host.
    val fishFavorites: Map<String, String> = emptyMap(),
) {
    fun selectAsrProvider(target: AsrProvider): SpeechConfig {
        if (asr.provider == target) return this
        val saved = syncedAsrProfiles()
        val next = if (target == AsrProvider.DISABLED) {
            AsrConfig(AsrProvider.DISABLED)
        } else {
            saved[target]?.copy(provider = target) ?: AsrConfig(target)
        }
        return copy(asr = next, asrProfiles = saved)
    }

    fun updateAsr(target: AsrProvider, edit: (AsrConfig) -> AsrConfig): SpeechConfig {
        require(target != AsrProvider.DISABLED)
        val saved = syncedAsrProfiles()
        val next = edit(saved[target] ?: AsrConfig(target)).copy(provider = target)
        return copy(asr = if (asr.provider == target) next else asr, asrProfiles = saved + (target to next))
    }

    fun selectTtsProvider(target: TtsProvider): SpeechConfig {
        if (tts.provider == target) return this
        val saved = syncedTtsProfiles()
        val next = when (target) {
            TtsProvider.DISABLED, TtsProvider.SYSTEM -> TtsConfig(target)
            else -> saved[target]?.copy(provider = target) ?: TtsConfig(target)
        }
        return copy(tts = next, ttsProfiles = saved)
    }

    fun updateTts(target: TtsProvider, edit: (TtsConfig) -> TtsConfig): SpeechConfig {
        require(target != TtsProvider.DISABLED && target != TtsProvider.SYSTEM)
        val saved = syncedTtsProfiles()
        val next = edit(saved[target] ?: TtsConfig(target)).copy(provider = target)
        return copy(tts = if (tts.provider == target) next else tts, ttsProfiles = saved + (target to next))
    }

    fun syncedAsrProfiles(): Map<AsrProvider, AsrConfig> =
        if (asr.provider != AsrProvider.DISABLED) asrProfiles + (asr.provider to asr) else asrProfiles

    fun syncedTtsProfiles(): Map<TtsProvider, TtsConfig> =
        if (tts.provider != TtsProvider.DISABLED && tts.provider != TtsProvider.SYSTEM) {
            ttsProfiles + (tts.provider to tts)
        } else {
            ttsProfiles
        }

    override fun toString() = "SpeechConfig(asr=${asr.provider}, tts=${tts.provider})"
}

@Serializable
enum class AsrProvider { DISABLED, OPENAI, DEEPSEEK }

@Serializable
data class AsrConfig(
    val provider: AsrProvider = AsrProvider.DISABLED,
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val language: String = "",
) {
    val isConfigured: Boolean get() = provider != AsrProvider.DISABLED && apiKey.isNotBlank()

    override fun toString() = "AsrConfig(provider=$provider)"
}

@Serializable
enum class TtsProvider { SYSTEM, FISH_AUDIO, OPENAI, DISABLED }

const val MAX_VOICE_TEXT_CHARS = 4096
const val MAX_VOICE_INSTRUCTIONS_CHARS = 1000
internal const val DEFAULT_OPENAI_TTS_MODEL = "gpt-4o-mini-tts"
internal const val DEFAULT_FISH_TTS_MODEL = "s3-pro"

private val generatedVoiceFormats = setOf("mp3", "wav")
private val fishInstructionModels = setOf("s2-pro", "s2.1-pro", "s2.1-pro-free", DEFAULT_FISH_TTS_MODEL, "s3-pro-free")
private val datedOpenAiInstructionModel = Regex("gpt-4o-mini-tts-\\d{4}-\\d{2}-\\d{2}")

@Serializable
data class TtsConfig(
    val provider: TtsProvider = TtsProvider.SYSTEM,
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val voiceId: String = "",
) {
    /** A cloud service can be saved and shared before the user assigns any default voice. */
    val hasCloudConnection: Boolean get() = apiKey.isNotBlank() &&
        (provider == TtsProvider.FISH_AUDIO || provider == TtsProvider.OPENAI)

    /** Whether the selected default can speak without a per-friend override. */
    val isConfigured: Boolean get() = provider == TtsProvider.SYSTEM || canGenerateVoice

    val canGenerateVoice: Boolean get() = hasCloudConnection &&
        (provider != TtsProvider.FISH_AUDIO || voiceId.isNotBlank())

    val voiceFormats: Set<String> get() = if (canGenerateVoice) generatedVoiceFormats else emptySet()
    val canChangeVoice: Boolean get() = canGenerateVoice
    val voiceSpeedRange: ClosedFloatingPointRange<Double>? get() = if (!canGenerateVoice) null else when (provider) {
        TtsProvider.FISH_AUDIO -> 0.5..2.0
        TtsProvider.OPENAI -> 0.25..4.0
        else -> null
    }
    val canChangeSpeed: Boolean get() = voiceSpeedRange != null
    val canChangeInstructions: Boolean get() = canGenerateVoice && when (provider) {
        TtsProvider.OPENAI -> model.trim().ifEmpty { DEFAULT_OPENAI_TTS_MODEL }.let {
            it == DEFAULT_OPENAI_TTS_MODEL || datedOpenAiInstructionModel.matches(it)
        }
        TtsProvider.FISH_AUDIO -> model.trim().ifEmpty { DEFAULT_FISH_TTS_MODEL } in fishInstructionModels
        else -> false
    }

    override fun toString() = "TtsConfig(provider=$provider)"
}

enum class SpeechError {
    NOT_CONFIGURED, INVALID_ENDPOINT, INVALID_CREDENTIALS, INVALID_ARGUMENTS, PERMISSION_DENIED,
    MICROPHONE_UNAVAILABLE, NO_AUDIO, STORAGE, NETWORK, HTTP, INVALID_RESPONSE, PLAYBACK, AUDIO_FOCUS, CLOSED,
}

/** Only safe metadata crosses the speech boundary. Provider error bodies may contain private input. */
class SpeechException(val error: SpeechError, val httpStatus: Int? = null) :
    Exception(if (httpStatus == null) error.name else "${error.name} ($httpStatus)")

inline fun <T> speechOperation(error: SpeechError, block: () -> T): T = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: SpeechException) {
    throw e
} catch (e: Exception) {
    throw SpeechException(error)
}
