package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

private val WEB_JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

private fun safeHeaderValue(value: String): Boolean = value.all { it == '\t' || it in '\u0020'..'\u007e' }

private class OneShotRequestBody(private val delegate: okhttp3.RequestBody) : okhttp3.RequestBody() {
    override fun contentType() = delegate.contentType()
    override fun contentLength() = delegate.contentLength()
    override fun writeTo(sink: okio.BufferedSink) = delegate.writeTo(sink)
    override fun isOneShot() = true
}

private class SearchFailure(val reason: String) : IOException(reason)

@Serializable
enum class WebSearchProvider(val labelZh: String, val defaultEndpoint: String) {
    NONE("未启用", ""),
    TAVILY("Tavily Search", "https://api.tavily.com/search"),
    EXA("Exa Search", "https://api.exa.ai/search"),
}

private const val DEFAULT_SEARCH_RESULTS = 5

@Serializable
data class WebSearchProviderProfile(
    val apiKey: String = "",
    val endpointOverride: String = "",
    val maxResults: Int = DEFAULT_SEARCH_RESULTS,
) {
    override fun toString() = "WebSearchProviderProfile(redacted)"
}

@Serializable
data class WebSearchConfig(
    val provider: WebSearchProvider = WebSearchProvider.NONE,
    val apiKey: String = "",
    val endpointOverride: String = "",
    val maxResults: Int = DEFAULT_SEARCH_RESULTS,
    val profiles: Map<WebSearchProvider, WebSearchProviderProfile> = emptyMap(),
) {
    override fun toString() = "WebSearchConfig(provider=$provider)"

    fun selectProvider(target: WebSearchProvider): WebSearchConfig =
        if (provider == target) this else applyProfiles(target, syncedProfiles())

    /** An input event belongs to the provider whose form emitted it, even after a switch. */
    fun updateProfile(target: WebSearchProvider, edit: (WebSearchProviderProfile) -> WebSearchProviderProfile): WebSearchConfig {
        require(target != WebSearchProvider.NONE)
        val saved = syncedProfiles()
        val updated = edit(saved[target] ?: WebSearchProviderProfile())
        return applyProfiles(provider, saved + (target to updated))
    }

    private fun applyProfiles(target: WebSearchProvider, saved: Map<WebSearchProvider, WebSearchProviderProfile>): WebSearchConfig {
        val next = saved[target].takeUnless { target == WebSearchProvider.NONE } ?: WebSearchProviderProfile()
        return copy(
            provider = target,
            apiKey = next.apiKey,
            endpointOverride = next.endpointOverride,
            maxResults = next.maxResults.coerceIn(1, WEB_SEARCH_LIMIT),
            profiles = saved,
        )
    }

    fun syncedProfiles(): Map<WebSearchProvider, WebSearchProviderProfile> =
        if (provider != WebSearchProvider.NONE) {
            profiles + (provider to WebSearchProviderProfile(apiKey, endpointOverride, maxResults.coerceIn(1, WEB_SEARCH_LIMIT)))
        } else {
            profiles
        }

    fun withoutSecrets(): WebSearchConfig = copy(
        apiKey = "",
        profiles = syncedProfiles().mapValues { (_, profile) -> profile.copy(apiKey = "") },
    )

    fun preserveSecretsFrom(current: WebSearchConfig): WebSearchConfig {
        val currentMap = current.syncedProfiles()
        val restoredMap = syncedProfiles().mapValues { (key, profile) ->
            val existing = currentMap[key]
            if (existing != null && existing.endpointOverride == profile.endpointOverride) {
                profile.copy(apiKey = existing.apiKey)
            } else {
                profile.copy(apiKey = "")
            }
        }
        val activeKey = if (provider != WebSearchProvider.NONE) restoredMap[provider]?.apiKey.orEmpty() else ""
        return copy(apiKey = activeKey, profiles = restoredMap)
    }
}

@Serializable
data class WebSearchHit(
    val title: String,
    val url: String,
    val snippet: String,
)

class WebToolsClient(
    private val httpClient: OkHttpClient = com.henry.dalapp.network.NetworkRoute.httpBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build(),
) {
    private val searchHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    /** LocalChat creates a fresh registry per run. Only the HTTP connection pool is shared. */
    fun createTools(allowPages: Boolean = true, configProvider: () -> WebSearchConfig): List<AgentTool> = buildList {
        if (configProvider().provider != WebSearchProvider.NONE) add(searchTool(configProvider))
        if (!allowPages) return@buildList
        val pages = WebPageTools(httpClient)
        add(pages.fetch)
        add(pages.readMore)
    }

    private fun searchTool(configProvider: () -> WebSearchConfig) = object : AgentTool {
        override val definition = webSearchDefinition
        // Each query owns its request, cancellation and result. Only the thread-safe HTTP client is shared.
        override fun supportsParallelExecution(arguments: JsonObject): Boolean = true

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            val query = arguments.webString("query")?.takeIf { it.isNotEmpty() } ?: return webFailure("Missing query")
            val config = configProvider()
            val limit = (arguments["max_results"] as? JsonPrimitive)?.intOrNull ?: config.maxResults
            return try {
                val hits = search(config, query, limit)
                ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
                    put("ok", true)
                    put("query", query)
                    put("results", buildJsonArray {
                        for (hit in hits) add(buildJsonObject {
                            put("title", hit.title)
                            put("url", hit.url)
                            put("snippet", hit.snippet)
                        })
                    })
                }.toString())
            } catch (failure: SearchFailure) {
                webFailure(failure.reason)
            }
        }
    }

    // A malformed header, URL or JSON body can end up verbatim in an exception, including its cause.
    suspend fun search(config: WebSearchConfig, query: String, maxResults: Int = config.maxResults): List<WebSearchHit> =
        try {
            requestHits(config, query, maxResults)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SearchFailure) {
            throw failure
        } catch (failure: WebHttpFailure) {
            throw SearchFailure("HTTP ${failure.statusCode}")
        } catch (_: IOException) {
            throw SearchFailure("Search request failed.")
        } catch (_: Exception) {
            throw SearchFailure("Search response was invalid.")
        }

    private suspend fun requestHits(config: WebSearchConfig, query: String, maxResults: Int): List<WebSearchHit> =
        withContext(Dispatchers.Default) {
            val cleaned = query.trim()
            if (cleaned.isEmpty()) return@withContext emptyList()
            val count = maxResults.coerceIn(1, WEB_SEARCH_LIMIT)
            val provider = config.provider
            val endpoint = config.endpointOverride.trim().ifEmpty { provider.defaultEndpoint }
            val apiKey = config.apiKey.trim()
            if (!safeHeaderValue(apiKey)) throw SearchFailure("Invalid search API key. Check the search settings.")
            val builder = Request.Builder()
            val payload = buildJsonObject {
                put("query", cleaned)
                when (provider) {
                    WebSearchProvider.NONE -> throw SearchFailure("请先在「设置 → 联网搜索」中选择 Tavily 或 Exa。")
                    WebSearchProvider.TAVILY -> {
                        builder.header("Authorization", "Bearer $apiKey")
                        put("max_results", count)
                        put("search_depth", "basic")
                        put("chunks_per_source", 1)
                    }
                    WebSearchProvider.EXA -> {
                        builder.header("x-api-key", apiKey)
                        put("numResults", count)
                        put("contents", buildJsonObject {
                            put("highlights", buildJsonObject { put("maxCharacters", WEB_SNIPPET_CHARS) })
                        })
                    }
                }
            }
            val requestBody = OneShotRequestBody(payload.toString().toRequestBody(WEB_JSON_MEDIA))
            val request = builder.url(endpoint).post(requestBody).build()
            val response = searchHttpClient.webText(request)
            if (response.truncated) throw SearchFailure("Search response exceeded $WEB_SOURCE_BYTES bytes")
            val results = AgentJson.parseToJsonElement(response.decode()).jsonObject["results"] as? JsonArray
                ?: throw SearchFailure("Missing search results")
            results.asSequence().mapNotNull { value ->
                val item = value as? JsonObject ?: return@mapNotNull null
                val url = item.webString("url")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val excerpt = if (provider == WebSearchProvider.EXA) {
                    (item["highlights"] as? JsonArray).orEmpty().mapNotNull { part ->
                        (part as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                    }.joinToString("\n")
                } else item.webString("content").orEmpty()
                WebSearchHit(item.webString("title").orEmpty().ifBlank { url }, url, excerpt.takeWebChars(WEB_SNIPPET_CHARS))
            }.take(count).toList()
        }
}

internal fun String.takeWebChars(limit: Int): String =
    if (length <= limit || codePointCount(0, length) <= limit) this else substring(0, offsetByCodePoints(0, limit))
