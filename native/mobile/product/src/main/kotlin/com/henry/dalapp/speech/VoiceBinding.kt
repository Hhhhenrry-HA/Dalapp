package com.henry.dalapp.speech

import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.mobile.SpeechBindingFailure
import com.henry.dalapp.contract.resident.WireSpeechError
import com.henry.dalapp.contract.resident.WireAsrProvider
import com.henry.dalapp.contract.resident.WireTtsProvider
import com.henry.dalapp.contract.resident.WireSpeechSegments
import com.henry.dalapp.contract.resident.WireSpeechDelivery
import com.henry.dalapp.contract.resident.WireSpeechOperation
import com.henry.dalapp.contract.resident.WireSpeechPlayback
import com.henry.dalapp.contract.resident.WireSpeechRequest
import com.henry.dalapp.contract.resident.WireVoiceProfile
import com.henry.dalapp.contract.resident.WireVoicePage
import com.henry.dalapp.contract.resident.WireVoiceQuery
import com.henry.dalapp.contract.resident.WireVoiceSettings
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal typealias AsrProvider = WireAsrProvider
internal typealias TtsProvider = WireTtsProvider
internal typealias FishVoiceType = com.henry.dalapp.contract.resident.WireFishVoiceType
internal typealias FishLanguage = com.henry.dalapp.contract.resident.WireFishLanguage
internal typealias FishSort = com.henry.dalapp.contract.resident.WireFishSort
internal data class FishVoiceQuery(
    val keyword: String = "", val type: FishVoiceType = FishVoiceType.ALL,
    val language: FishLanguage = FishLanguage.CHINESE, val sort: FishSort = FishSort.POPULAR,
)
@Serializable
data class FishVoice(val id: String, val title: String, val description: String = "", val tags: List<String> = emptyList())
data class FishVoicePage(val voices: List<FishVoice>, val hasMore: Boolean)

internal data class VoiceFields(
    val baseUrl: String = "", val apiKey: String = "", val hasKey: Boolean = false,
    val language: String = "", val model: String = "", val voiceId: String = "",
) {
    val hasCloudConnection get() = hasKey || apiKey.isNotBlank()
    override fun toString() = "VoiceFields"
    fun wire() = WireVoiceProfile(baseUrl, apiKey, model, voiceId, language, hasKey)
}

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
    fun wire() = WireVoiceSettings(revision.toULong(), input, output,
        inputs.mapValues { it.value.wire() },
        voices.mapValues { it.value.wire() }, fishFavorites, autoSpeak, rate)
}

internal typealias SpeechError = WireSpeechError
internal class SpeechException(val error: SpeechError, cause: Throwable? = null) : Exception(error.name, cause)

internal data class SpeechPlayback(val revision: Long, val speaker: Long, val output: TtsProvider, val rate: Float)

internal typealias SpeechDelivery = WireSpeechDelivery

private fun WireVoiceProfile.fields() = VoiceFields(base_url, api_key, has_key, language, model, voice_id)
private fun WireVoiceSettings.form() = SpeechForm(
    revision.toLong(), input, output,
    inputs.mapValues { it.value.fields() },
    voices.mapValues { it.value.fields() }, rate, auto_speak, fish_favorites
)

internal class VoiceBinding(private val resident: AndroidResident) {
    private var revision = 0L
    private suspend fun call(
        operation: WireSpeechOperation, version: Long = revision, data: ByteArray? = null,
    ): ByteArray {
        val command = WireSpeechRequest(UUID.randomUUID().toString(), version.toULong(), operation)
        try {
            val cancellable = operation is WireSpeechOperation.Speak || operation is WireSpeechOperation.Preview ||
                operation is WireSpeechOperation.Voices || operation == WireSpeechOperation.Transcribe
            if (!cancellable) return resident.speech(command, data)
            suspend fun signal(event: WireSpeechOperation) = withContext(NonCancellable) {
                resident.speech(command.copy(operation = event))
            }
            return supervisorScope {
                signal(WireSpeechOperation.Begin)
                var primary: Throwable? = null
                try {
                    ensureActive()
                    async(Dispatchers.IO) { resident.speech(command, data) }.await()
                } catch (failure: Throwable) {
                    primary = failure
                    throw failure
                } finally {
                    try { signal(WireSpeechOperation.Stop) }
                    catch (cleanup: Exception) { primary?.addSuppressed(cleanup) ?: throw cleanup }
                }
            }
        } catch (e: SpeechBindingFailure) {
            throw SpeechException(e.issue.error, e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SpeechException(SpeechError.BINDING, e)
        }
    }

    private suspend fun update(operation: WireSpeechOperation, shown: Long = revision): SpeechForm {
        val reply = call(operation, shown)
        val form = WireVoiceSettings.read(Json.parseToJsonElement(reply.decodeToString())).form()
        revision = form.revision
        return form
    }
    suspend fun load() = update(WireSpeechOperation.Load)
    suspend fun save(draft: SpeechForm) = update(WireSpeechOperation.Save(draft.wire()), draft.revision)
    suspend fun clear() = update(WireSpeechOperation.Clear)
    suspend fun clearCache() { call(WireSpeechOperation.ClearCache) }
    suspend fun saveFishFavorites(names: Map<String,String>) = update(WireSpeechOperation.Favorites(names))
    suspend fun transcribe(version: Long, wav: ByteArray) = call(WireSpeechOperation.Transcribe, version, wav).decodeToString()
    suspend fun playback(assistant: String?, auto: Boolean): SpeechPlayback? {
        val reply = Json.parseToJsonElement(call(WireSpeechOperation.Playback(assistant, auto)).decodeToString())
        if (reply is JsonNull) return null
        val view = WireSpeechPlayback.read(reply)
        return SpeechPlayback(view.revision.toLong(), view.speaker, view.output, view.rate)
    }

    suspend fun segments(text: String, systemLimit: Int?, assistant: String?, delivery: SpeechDelivery?): List<String> = withContext(Dispatchers.Default) {
        val reply = call(WireSpeechOperation.Segments(systemLimit, assistant, delivery), data = text.encodeToByteArray())
        WireSpeechSegments.read(Json.parseToJsonElement(reply.decodeToString())).parts
    }

    suspend fun synthesize(text: String, version: Long, preview: VoiceFields?, provider: TtsProvider,
                           assistant: String?, speaker: Long?, delivery: SpeechDelivery? = null) =
        call(if (preview != null) WireSpeechOperation.Preview(text, provider, preview.wire())
            else WireSpeechOperation.Speak(text, assistant, delivery, checkNotNull(speaker)), version)

    suspend fun directory(query: FishVoiceQuery, page: Int, draft: VoiceFields): FishVoicePage {
        val filter = WireVoiceQuery(query.keyword, query.type, query.language, query.sort)
        val reply = call(WireSpeechOperation.Voices(page, filter, draft.wire()))
        val result = WireVoicePage.read(Json.parseToJsonElement(reply.decodeToString()))
        return FishVoicePage(result.voices.map { FishVoice(it.id, it.title, it.description, it.tags) }, result.has_more)
    }
    fun version() = revision
}
