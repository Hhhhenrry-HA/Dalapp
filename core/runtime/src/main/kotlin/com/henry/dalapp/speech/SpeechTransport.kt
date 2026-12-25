package com.henry.dalapp.speech

import com.henry.dalapp.agent.ApiHttpRisk
import com.henry.dalapp.agent.MediaDispatch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val speechHttpLoopbackHosts = setOf("127.0.0.1", "localhost", "::1")

// A custom gateway can claim application/octet-stream for JSON or a different codec.
private fun ByteArray.matchesVoiceFormat(format: String): Boolean = when (format) {
    "wav" -> size > 44 && matchesAscii(0, "RIFF") && matchesAscii(8, "WAVE")
    "mp3" -> size > 10 && (matchesAscii(0, "ID3") ||
        this[0] == 0xff.toByte() && (this[1].toInt() and 0xe6) == 0xe2)
    else -> false
}

private fun ByteArray.matchesAscii(offset: Int, magic: String): Boolean =
    magic.indices.all { this[offset + it] == magic[it].code.toByte() }

fun speechApiHttpRisk(address: String): ApiHttpRisk? {
    val url = address.trim().toHttpUrlOrNull() ?: return null
    if (url.isHttps) return null
    return if (url.host in speechHttpLoopbackHosts) ApiHttpRisk.LOOPBACK else ApiHttpRisk.NETWORK
}

class SpeechTransport(client: OkHttpClient = com.henry.dalapp.network.NetworkRoute.httpBuilder().build()) {
    private class Attempt(val sent: AtomicBoolean = AtomicBoolean())

    private val http = client.newBuilder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .callTimeout(150, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val attempt = checkNotNull(chain.request().tag(Attempt::class.java))
            if (!attempt.sent.compareAndSet(false, true)) throw IOException()
            val response = chain.proceed(chain.request())
            // OkHttp may follow a 503 with Retry-After: 0 even with connection retries disabled.
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        }
        .build()

    private val loopbackHttp by lazy {
        http.newBuilder().proxy(Proxy.NO_PROXY).dns { host ->
            InetAddress.getAllByName(host).filter { it.isLoopbackAddress }.ifEmpty { throw UnknownHostException() }
        }.build()
    }

    suspend fun transcribe(settings: AsrConfig, wav: ByteArray): String {
        val url = asrEndpoint(settings)
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "speech.wav", wav.toRequestBody("audio/wav".toMediaType()))
        if (settings.provider == AsrProvider.OPENAI) {
            multipart.addFormDataPart("model", settings.model.trim().ifEmpty { "whisper-1" })
            multipart.addFormDataPart("response_format", "json")
            settings.language.trim().takeIf(String::isNotEmpty)?.let { multipart.addFormDataPart("language", it) }
        }
        val request = request(url, settings.apiKey).post(oneShot(multipart.build())).build()
        val response = objectResponse(exchange(request, MAX_JSON_BYTES))
        return response.string("text")?.trim()?.takeIf(String::isNotEmpty) ?: throw SpeechException(
            if (response.string("text") != null) SpeechError.NO_AUDIO else SpeechError.INVALID_RESPONSE,
        )
    }

    suspend fun synthesize(settings: TtsConfig, text: String): ByteArray =
        synthesize(settings, text, null, null, null, "mp3")

    internal suspend fun synthesize(
        settings: TtsConfig,
        text: String,
        voice: String?,
        speed: Double?,
        instructions: String?,
        format: String,
    ): ByteArray {
        val url = ttsEndpoint(settings)
        val accept = if (format == "wav") "audio/wav" else "audio/mpeg"
        val builder = request(url, settings.apiKey).header("Accept", accept)
        val payload = buildJsonObject {
            if (settings.provider == TtsProvider.FISH_AUDIO) {
                builder.header("model", fishModel(settings))
                put("text", if (instructions == null) text else "[$instructions] $text")
                put("reference_id", voice ?: settings.voiceId.trim())
                put("format", format)
                if (speed != null) put("prosody", buildJsonObject { put("speed", speed) })
            } else {
                put("input", text)
                put("model", settings.model.trim().ifEmpty { DEFAULT_OPENAI_TTS_MODEL })
                put("voice", voice ?: settings.voiceId.trim().ifEmpty { "alloy" })
                put("response_format", format)
                if (speed != null) put("speed", speed)
                if (instructions != null) put("instructions", instructions)
            }
        }
        val request = builder.post(oneShot(payload.toString().toRequestBody("application/json".toMediaType()))).build()
        val audioType = if (settings.provider == TtsProvider.FISH_AUDIO) accept else "audio/*"
        return exchange(request, MAX_AUDIO_BYTES, audioType).takeIf { it.matchesVoiceFormat(format) }
            ?: throw SpeechException(SpeechError.INVALID_RESPONSE)
    }

    suspend fun searchFishVoices(baseUrl: String, query: FishVoiceQuery, apiKey: String = "", page: Int = 1): FishVoicePage {
        require(page > 0)
        val base = validatedUrl(baseUrl, FISH_URL)
        val prefix = base.encodedPath.trimEnd('/').removeSuffix("/tts").removeSuffix("/v1")
        val path = if (prefix.endsWith("/model")) prefix else "$prefix/model"
        val pageSize = 50
        val builder = base.newBuilder().encodedPath(path)
            .addQueryParameter("page_size", pageSize.toString())
            .addQueryParameter("page_number", page.toString())
            .addQueryParameter("sort_by", query.sort.field)
        query.keyword.trim().takeIf(String::isNotEmpty)?.let { builder.addQueryParameter("title", it) }
        query.language.code?.let { builder.addQueryParameter("language", it) }
        query.type.tag?.let { builder.addQueryParameter("tag", it) }
        val url = builder.build()
        // The official catalog is public; explicitly configured gateways may authenticate all routes.
        val directoryKey = apiKey.takeIf { !isFishOfficial(base) && it.isNotBlank() }
        val response = objectResponse(exchange(request(url, directoryKey).build(), MAX_JSON_BYTES))
        val items = response["items"] as? JsonArray ?: throw SpeechException(SpeechError.INVALID_RESPONSE)
        val voices = items.mapNotNull { item ->
            val voice = item as? JsonObject ?: return@mapNotNull null
            val id = voice.string("_id")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val tags = (voice["tags"] as? JsonArray)?.mapNotNull { tag ->
                (tag as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty)
            }.orEmpty()
            FishVoice(id, voice.string("title")?.trim().orEmpty(), voice.string("description").orEmpty(), tags)
        }.distinctBy(FishVoice::id)
        return FishVoicePage(voices, items.size == pageSize)
    }

    private suspend fun exchange(request: Request, maxBytes: Long, audioType: String? = null): ByteArray =
        suspendCancellableCoroutine { continuation ->
            val call = (if (request.url.isHttps) http else loopbackHttp).newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            if (!continuation.isActive) return@suspendCancellableCoroutine
            if (audioType != null) continuation.context[MediaDispatch]?.submit()
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(SpeechException(SpeechError.NETWORK))
                }

                override fun onResponse(call: Call, response: Response) {
                    val data = try {
                        response.use {
                            if (!it.isSuccessful) throw SpeechException(SpeechError.HTTP, it.code)
                            val body = it.body ?: throw SpeechException(SpeechError.INVALID_RESPONSE)
                            val type = body.contentType()
                            if (audioType != null) {
                                val mime = type?.let { "${it.type}/${it.subtype}" }
                                val valid = mime == "application/octet-stream" || if (audioType == "audio/*") {
                                    type == null || type.type == "audio"
                                } else {
                                    mime == audioType
                                }
                                if (!valid) throw SpeechException(SpeechError.INVALID_RESPONSE)
                            }
                            val source = body.source()
                            if (body.contentLength() > maxBytes || source.request(maxBytes + 1)) {
                                throw SpeechException(SpeechError.INVALID_RESPONSE)
                            }
                            source.readByteArray()
                        }
                    } catch (e: SpeechException) {
                        continuation.resumeWithException(e)
                        return
                    } catch (_: IOException) {
                        continuation.resumeWithException(SpeechException(SpeechError.NETWORK))
                        return
                    }
                    continuation.resume(data)
                }
            })
        }

    private fun request(url: HttpUrl, apiKey: String? = null): Request.Builder = Request.Builder().url(url)
        .tag(Attempt::class.java, Attempt())
        .apply { if (apiKey != null) header("Authorization", "Bearer ${token(apiKey)}") }

    private fun objectResponse(data: ByteArray): JsonObject = speechOperation(SpeechError.INVALID_RESPONSE) {
        Json.parseToJsonElement(data.decodeToString()) as? JsonObject ?: throw SpeechException(SpeechError.INVALID_RESPONSE)
    }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun oneShot(delegate: RequestBody): RequestBody = object : RequestBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)
    }

    companion object {
        private const val OPENAI_URL = "https://api.openai.com"
        private const val FISH_URL = "https://api.fish.audio"
        private const val DEEPSEEK_URL = "https://api.deepseek.com"
        private val fishOfficialHost = FISH_URL.toHttpUrlOrNull()!!.host
        private val fishOfficialModels = setOf(
            "s3-pro-free", DEFAULT_FISH_TTS_MODEL, "drama-3", "s2.1-pro", "s2.1-pro-free", "s2-pro", "s1",
        )
        private const val MAX_JSON_BYTES = 2L * 1024 * 1024
        internal const val MAX_AUDIO_BYTES = 12L * 1024 * 1024

        fun asrEndpoint(settings: AsrConfig): HttpUrl {
            if (!settings.isConfigured) throw SpeechException(SpeechError.NOT_CONFIGURED)
            token(settings.apiKey)
            return when (settings.provider) {
                AsrProvider.OPENAI -> endpoint(settings.baseUrl, OPENAI_URL, "audio/transcriptions")
                AsrProvider.DEEPSEEK -> endpoint(settings.baseUrl, DEEPSEEK_URL, "tools/asr")
                AsrProvider.DISABLED -> throw SpeechException(SpeechError.NOT_CONFIGURED)
            }
        }

        fun ttsEndpoint(settings: TtsConfig): HttpUrl {
            if (!settings.isConfigured) throw SpeechException(SpeechError.NOT_CONFIGURED)
            token(settings.apiKey)
            return when (settings.provider) {
                TtsProvider.OPENAI -> endpoint(settings.baseUrl, OPENAI_URL, "audio/speech")
                TtsProvider.FISH_AUDIO -> {
                    val base = validatedUrl(settings.baseUrl, FISH_URL)
                    val model = fishModel(settings)
                    // The official API may bill an unknown model ID as s3-pro.
                    if (model.any { it !in '!'..'~' } || (isFishOfficial(base) && model !in fishOfficialModels)) {
                        throw SpeechException(SpeechError.NOT_CONFIGURED)
                    }
                    val path = base.encodedPath.trimEnd('/')
                    val synthesisPath = if (path.endsWith("/tts")) path else "${path.removeSuffix("/v1")}/v1/tts"
                    base.newBuilder().encodedPath(synthesisPath).build()
                }
                else -> throw SpeechException(SpeechError.NOT_CONFIGURED)
            }
        }

        private fun isFishOfficial(url: HttpUrl): Boolean = url.host.trimEnd('.') == fishOfficialHost

        private fun fishModel(settings: TtsConfig): String = settings.model.trim().ifEmpty { DEFAULT_FISH_TTS_MODEL }

        private fun token(key: String): String {
            val trimmed = key.trim()
            if (trimmed.isEmpty()) throw SpeechException(SpeechError.NOT_CONFIGURED)
            if (trimmed.any { it !in '!'..'~' }) throw SpeechException(SpeechError.INVALID_CREDENTIALS)
            return trimmed
        }

        private fun validatedUrl(raw: String, default: String): HttpUrl {
            val url = raw.trim().ifEmpty { default }.toHttpUrlOrNull() ?: throw SpeechException(SpeechError.INVALID_ENDPOINT)
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.encodedQuery != null ||
                url.encodedFragment != null || (!url.isHttps && url.host !in speechHttpLoopbackHosts)) {
                throw SpeechException(SpeechError.INVALID_ENDPOINT)
            }
            return url
        }

        private fun endpoint(raw: String, default: String, operation: String): HttpUrl {
            val url = validatedUrl(raw, default)
            val segments = url.encodedPath.trimEnd('/')
            val suffix = "/$operation"
            val path = when {
                segments.endsWith(suffix) -> segments
                segments.isEmpty() -> "/v1$suffix"
                else -> segments + suffix
            }
            return url.newBuilder().encodedPath(path).build()
        }
    }
}
