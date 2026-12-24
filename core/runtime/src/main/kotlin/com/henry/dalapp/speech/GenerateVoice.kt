package com.henry.dalapp.speech

private val voiceTransport by lazy { SpeechTransport() }
internal const val MAX_VOICE_ID_CHARS = 128

/** Generates a standalone attachment, using the configured speech service. */
suspend fun generateVoice(
    config: TtsConfig,
    text: String,
    voice: String?,
    speed: Double?,
    instructions: String?,
    format: String,
): ByteArray {
    validateVoice(config, text, voice, speed, instructions, format)
    return voiceTransport.synthesize(config, text.trim(), voice?.trim(), speed, instructions?.trim(), format)
}

internal fun validateVoice(config: TtsConfig, text: String, voice: String?, speed: Double?, instructions: String?, format: String) {
    if (!config.canGenerateVoice) throw SpeechException(SpeechError.NOT_CONFIGURED)
    val spokenText = text.trim()
    val overrideVoice = voice?.trim()
    val style = instructions?.trim()
    val speedRange = config.voiceSpeedRange
    if (spokenText.isEmpty() || spokenText.length > MAX_VOICE_TEXT_CHARS || '\u0000' in spokenText ||
        format !in config.voiceFormats ||
        overrideVoice != null && (!config.canChangeVoice || overrideVoice.isEmpty() ||
            overrideVoice.length > MAX_VOICE_ID_CHARS || overrideVoice.any { it.isISOControl() }) ||
        speed != null && (speedRange == null || !speed.isFinite() || speed !in speedRange) ||
        style != null && (!config.canChangeInstructions || style.isEmpty() ||
            style.length > MAX_VOICE_INSTRUCTIONS_CHARS || style.any { it.isISOControl() })) {
        throw SpeechException(SpeechError.INVALID_ARGUMENTS)
    }
    if (config.provider == TtsProvider.FISH_AUDIO && style != null && style.any { it in "[]<>" }) {
        // The transport wraps this direction in a single Fish control block.
        throw SpeechException(SpeechError.INVALID_ARGUMENTS)
    }
}
