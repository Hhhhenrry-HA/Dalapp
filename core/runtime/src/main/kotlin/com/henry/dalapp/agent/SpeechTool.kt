package com.henry.dalapp.agent

import com.henry.dalapp.speech.*
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

const val GENERATE_SPEECH_TOOL = "generate_speech"

/** Same approval semantics as image generation. The receipt, not the model, owns the playable file. */
class SpeechTool(
    private val config: TtsConfig,
    private val current: () -> TtsConfig,
    private val save: (String, String, ByteArray, String) -> MessageAttachment,
) : AgentTool {
    init { require(config.canGenerateVoice) }

    private val fields = buildJsonObject {
        putJsonObject("text") {
            put("type", "string")
            put("description", "Words to speak, without markup or acting directions.")
            put("minLength", 1)
            put("maxLength", MAX_VOICE_TEXT_CHARS)
        }
        if (config.canChangeVoice) putJsonObject("voice") {
            put("type", "string")
            put("description", "Voice ID. Omit to use the user's chosen voice.")
            put("maxLength", MAX_VOICE_ID_CHARS)
        }
        config.voiceSpeedRange?.let { range -> putJsonObject("speed") {
            put("type", "number")
            put("description", "Playback rate multiplier, default 1.")
            put("minimum", range.start)
            put("maximum", range.endInclusive)
        } }
        if (config.canChangeInstructions) putJsonObject("instructions") {
            put("type", "string")
            put("description", "Delivery direction such as tone or emotion; plain text, not spoken.")
            put("maxLength", MAX_VOICE_INSTRUCTIONS_CHARS)
        }
        putJsonObject("format") {
            put("type", "string")
            put("description", "Audio file format, default mp3.")
            putJsonArray("enum") { config.voiceFormats.forEach { add(it) } }
        }
    }
    override val definition = ToolDefinition(
        name = GENERATE_SPEECH_TOOL,
        description = "Produce an audio file for a recording or voice-over task. " +
            "Success returns ok, fileName and mimeType. On failure, error describes what happened; do not retry an uncertain charge.",
        parametersSchema = buildJsonObject {
            put("type", "object")
            put("properties", fields)
            putJsonArray("required") { add("text") }
            put("additionalProperties", false)
        },
        readOnly = false,
    )

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
        if (current() != config) return failure("Speech settings changed. Start a new turn.")
        val invalid = "Invalid speech parameters."
        for ((key, value) in arguments) {
            if (key !in fields || value !is JsonPrimitive || value is JsonNull ||
                (if (key == "speed") value.isString || value.doubleOrNull == null else !value.isString)) return failure(invalid)
        }
        fun string(key: String) = arguments[key]?.jsonPrimitive?.content?.trim()
        val text = string("text") ?: return failure(invalid)
        val format = string("format") ?: "mp3"
        return try {
            val attachment = synthesize(text, string("voice"), arguments["speed"]?.jsonPrimitive?.doubleOrNull,
                string("instructions"), format)
            ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
                put("ok", true)
                put("fileName", attachment.name)
                put("mimeType", attachment.mimeType)
            }.toString(), attachments = listOf(attachment))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SpeechException) {
            if (e.error == SpeechError.INVALID_ARGUMENTS) failure(invalid)
            else e.mediaToolFailure("Speech generation failed (${e.error.name}).")
        } catch (e: Exception) {
            e.mediaToolFailure("Speech generation failed. The charge is uncertain.")
        }
    }

    internal suspend fun synthesize(text: String, voice: String?, speed: Double?, instructions: String?, format: String): MessageAttachment {
        check(current() == config)
        val bytes = generateVoice(config, text, voice, speed, instructions, format)
        val mime = if (format == "wav") "audio/wav" else "audio/mpeg"
        return withContext(Dispatchers.IO) {
            speechOperation(SpeechError.STORAGE) { save("voice-${UUID.randomUUID()}.$format", mime, bytes, text) }
        }
    }

    private fun failure(reason: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
        put("ok", false)
        put("error", reason)
    }.toString())
}
