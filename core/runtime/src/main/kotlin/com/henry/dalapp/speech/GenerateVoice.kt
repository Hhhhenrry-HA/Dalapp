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
    val audio = voiceTransport.synthesize(config, spokenText, overrideVoice, speed, style, format)
    // A custom gateway can return JSON or a different codec while claiming application/octet-stream.
    if (!audio.matchesVoiceFormat(format)) throw SpeechException(SpeechError.INVALID_RESPONSE)
    return audio
}

private fun ByteArray.matchesVoiceFormat(format: String): Boolean = when (format) {
    "wav" -> size > 44 && matchesAscii(0, "RIFF") && matchesAscii(8, "WAVE")
    "mp3" -> size > 10 && (matchesAscii(0, "ID3") ||
        this[0] == 0xff.toByte() && (this[1].toInt() and 0xe6) == 0xe2)
    else -> false
}

private fun ByteArray.matchesAscii(offset: Int, magic: String): Boolean =
    magic.indices.all { this[offset + it] == magic[it].code.toByte() }
