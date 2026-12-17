package com.henry.dalapp.speech

import kotlinx.serialization.Serializable

@Serializable
data class SpeechConfig(
    val asr: AsrConfig = AsrConfig(),
    val tts: TtsConfig = TtsConfig(),
    val autoSpeak: Boolean = false,
) {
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
