package com.henry.dalapp.speech

import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.mobile.bindingCode
import com.henry.dalapp.storage.ResidentJson
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

enum class AsrProvider { SYSTEM, OPENAI, DEEPSEEK }
enum class TtsProvider { SYSTEM, FISH_AUDIO, OPENAI, DISABLED }
enum class FishVoiceType { ALL, FEMALE, MALE }
enum class FishLanguage { CHINESE, ANY, JAPANESE, ENGLISH }
enum class FishSort { POPULAR, SCORE, NEWEST }
@Serializable
data class FishVoiceQuery(
    val keyword: String = "", val type: FishVoiceType = FishVoiceType.ALL,
    val language: FishLanguage = FishLanguage.CHINESE, val sort: FishSort = FishSort.POPULAR,
)
@Serializable
data class FishVoice(val id: String, val title: String, val description: String = "", val tags: List<String> = emptyList())
@Serializable
data class FishVoicePage(val voices: List<FishVoice>, val hasMore: Boolean)

@Serializable
internal data class VoiceFields(
    val baseUrl: String = "", val apiKey: String = "", val hasKey: Boolean = false,
    val language: String = "", val model: String = "", val voiceId: String = "",
) {
    val hasCloudConnection get() = hasKey || apiKey.isNotBlank()
    override fun toString() = "VoiceFields"
}

@Serializable
internal data class SpeechForm(
    val revision: Long = 0,
    val input: AsrProvider = AsrProvider.SYSTEM,
    val output: TtsProvider = TtsProvider.SYSTEM,
    val inputs: Map<AsrProvider, VoiceFields> = emptyMap(),
    val voices: Map<TtsProvider, VoiceFields> = emptyMap(),
    val rate: Float = 1f, val autoSpeak: Boolean = false,
    val fishFavorites: Map<String, String> = emptyMap(),
) {
    val asr get() = inputs[input] ?: VoiceFields()
    val tts get() = voices[output] ?: VoiceFields()
}

internal enum class SpeechError {
    WRONG_VOICE,
    NOT_CONFIGURED, INVALID_ENDPOINT, INVALID_CREDENTIALS, STORAGE, NETWORK, HTTP,
    INVALID_RESPONSE, PLAYBACK, AUDIO_FOCUS, MICROPHONE_UNAVAILABLE, PERMISSION_DENIED, NO_AUDIO, CLOSED,
}
internal class SpeechException(val error: SpeechError) : Exception(error.name)

@Serializable
internal data class SpeechPlayback(val revision: Long, val speaker: Long, val output: TtsProvider, val rate: Float)

@Serializable
internal data class SpeechDelivery(val run: Long, val audience: JsonElement)

internal class VoiceBinding(private val resident: AndroidResident) {
    private var revision = 0L
    private suspend fun call(
        action: String, version: Long, data: ByteArray? = null,
        fields: JsonObjectBuilder.() -> Unit = {},
    ): ByteArray {
        val id = UUID.randomUUID().toString()
        val command = buildJsonObject {
            put("request", id)
            put("action", action)
            put("revision", version)
            fields()
        }
        try {
            if (action !in setOf("speak", "transcribe", "voices")) return resident.speech(command, data)
            suspend fun signal(event: String) = withContext(NonCancellable) {
                resident.speech(buildJsonObject { put("action", event); put("request", id) })
            }
            return supervisorScope {
                try {
                    signal("begin")
                    ensureActive()
                    async(Dispatchers.IO) { resident.speech(command, data) }.await()
                } finally { signal("stop") }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            throw SpeechException(when (e.bindingCode()) {
                "storage", "stale" -> SpeechError.STORAGE
                "conflict" -> SpeechError.WRONG_VOICE
                "missing" -> SpeechError.NOT_CONFIGURED
                "denied" -> SpeechError.INVALID_CREDENTIALS
                "invalid" -> SpeechError.INVALID_ENDPOINT
                "unavailable" -> SpeechError.NETWORK
                "content" -> SpeechError.INVALID_RESPONSE
                else -> SpeechError.HTTP
            })
        }
    }

    private suspend fun update(action: String, value: JsonElement = JsonNull, shown: Long = revision): SpeechForm {
        val reply = call(action, shown) { put("value", value) }
        val form = Json.decodeFromString<SpeechForm>(reply.decodeToString())
        revision = form.revision
        return form
    }
    suspend fun load() = update("load")
    suspend fun save(draft: SpeechForm) = update("save", ResidentJson.encodeToJsonElement(draft), draft.revision)
    suspend fun clear() = update("clear")
    suspend fun clearCache() { call("clear_cache", revision) }
    suspend fun saveFishFavorites(names: Map<String,String>) = update("favorites", ResidentJson.encodeToJsonElement(names))
    suspend fun transcribe(version: Long, wav: ByteArray) = call("transcribe", version, wav).decodeToString()
    suspend fun playback(assistant: String?, auto: Boolean): SpeechPlayback? {
        val reply = call("playback", revision) {
            assistant?.let { put("assistant", it) }
            put("auto", auto)
        }
        return Json.decodeFromString<SpeechPlayback?>(reply.decodeToString())
    }

    private fun JsonObjectBuilder.source(assistant: String?, delivery: SpeechDelivery?) {
        assistant?.let { put("assistant", it) }
        delivery?.let { put("delivery", ResidentJson.encodeToJsonElement(it)) }
    }

    suspend fun segments(text: String, systemLimit: Int?, assistant: String?, delivery: SpeechDelivery?): List<String> = withContext(Dispatchers.Default) {
        val reply = call("segments", revision, text.encodeToByteArray()) {
            systemLimit?.let { put("systemLimit", it) }
            source(assistant, delivery)
        }
        Json.decodeFromString<List<String>>(reply.decodeToString())
    }

    suspend fun synthesize(text: String, version: Long, preview: VoiceFields?, provider: TtsProvider,
                           assistant: String?, speaker: Long?, delivery: SpeechDelivery? = null) =
        call("speak", version) {
            put("text", text)
            if (preview != null) {
                put("provider", provider.name)
                put("preview", ResidentJson.encodeToJsonElement(preview))
            } else {
                source(assistant, delivery)
                put("speaker", checkNotNull(speaker))
            }
        }

    suspend fun directory(query: FishVoiceQuery, page: Int, draft: VoiceFields): FishVoicePage {
        val reply = call("voices", revision) {
            put("preview", ResidentJson.encodeToJsonElement(draft))
            put("page", page)
            put("query", ResidentJson.encodeToJsonElement(query))
        }
        return Json.decodeFromString(reply.decodeToString())
    }
    fun version() = revision
}
