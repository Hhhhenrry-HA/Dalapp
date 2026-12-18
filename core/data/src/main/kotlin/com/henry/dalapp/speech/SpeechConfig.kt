package com.henry.dalapp.speech

import kotlinx.serialization.Serializable

@Serializable
data class SpeechConfig(
    val asr: AsrConfig = AsrConfig(),
    val tts: TtsConfig = TtsConfig(),
    val autoSpeak: Boolean = false,
    val asrProfiles: Map<AsrProvider, AsrConfig> = emptyMap(),
    val ttsProfiles: Map<TtsProvider, TtsConfig> = emptyMap(),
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

@Serializable
data class TtsConfig(
    val provider: TtsProvider = TtsProvider.SYSTEM,
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val voiceId: String = "",
) {
    val isConfigured: Boolean get() = when (provider) {
        TtsProvider.SYSTEM -> true
        TtsProvider.DISABLED -> false
        TtsProvider.FISH_AUDIO -> apiKey.isNotBlank() && voiceId.isNotBlank()
        TtsProvider.OPENAI -> apiKey.isNotBlank()
    }

    override fun toString() = "TtsConfig(provider=$provider)"
}

data class FishVoice(val id: String, val title: String, val description: String = "")

enum class SpeechError {
    NOT_CONFIGURED, INVALID_ENDPOINT, INVALID_CREDENTIALS, PERMISSION_DENIED,
    MICROPHONE_UNAVAILABLE, NO_AUDIO, STORAGE, NETWORK, HTTP, INVALID_RESPONSE, PLAYBACK, AUDIO_FOCUS, CLOSED,
}

/** Only safe metadata crosses the speech boundary. Provider error bodies may contain private input. */
class SpeechException(val error: SpeechError, val httpStatus: Int? = null) :
    Exception(if (httpStatus == null) error.name else "${error.name} ($httpStatus)")

internal inline fun <T> speechOperation(error: SpeechError, block: () -> T): T = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: SpeechException) {
    throw e
} catch (e: Exception) {
    throw SpeechException(error)
}
