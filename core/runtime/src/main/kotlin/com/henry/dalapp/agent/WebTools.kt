package com.henry.dalapp.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

private val WEB_JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

@Serializable
enum class WebSearchProvider(val labelZh: String, val defaultEndpoint: String) {
    NONE("未启用", ""),
    TAVILY("Tavily Search", "https://api.tavily.com/search"),
    EXA("Exa Search", "https://api.exa.ai/search"),
}

@Serializable
data class WebSearchConfig(
    val provider: WebSearchProvider = WebSearchProvider.NONE,
    val apiKey: String = "",
    val endpointOverride: String = "",
    val maxResults: Int = 5,
)

@Serializable
data class WebSearchHit(
    val title: String,
    val url: String,
    val snippet: String,
)

class WebToolsClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build(),
) {

    suspend fun search(config: WebSearchConfig, query: String, maxResults: Int = config.maxResults): List<WebSearchHit> =
        withContext(Dispatchers.IO) {
            val cleaned = query.trim()
            if (cleaned.isEmpty()) return@withContext emptyList()
            val count = maxResults.coerceIn(1, 10)
            when (config.provider) {
                WebSearchProvider.NONE -> throw IllegalStateException("未配置联网搜索服务，请先在「联网、生图与语音」中选择 Tavily 或 Exa")
                WebSearchProvider.TAVILY -> searchTavily(config, cleaned, count)
                WebSearchProvider.EXA -> searchExa(config, cleaned, count)
            }
        }

    private fun searchTavily(config: WebSearchConfig, query: String, maxResults: Int): List<WebSearchHit> {
        val url = config.endpointOverride.trim().ifEmpty { WebSearchProvider.TAVILY.defaultEndpoint }
        val payload = buildJsonObject {
            put("query", JsonPrimitive(query))
            put("max_results", JsonPrimitive(maxResults))
            put("search_depth", JsonPrimitive("basic"))
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey.trim()}")
            .post(payload.toRequestBody(WEB_JSON_MEDIA))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body.string()
            if (!resp.isSuccessful) throw IOException("Tavily HTTP ${resp.code}: ${raw.take(260)}")
            val obj = AgentJson.parseToJsonElement(raw).jsonObject
            val results = obj["results"]?.jsonArray ?: JsonArray(emptyList())
            return results.mapNotNull { elem ->
                val item = elem.jsonObject
                val itemUrl = item["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                WebSearchHit(
                    title = item["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { itemUrl },
                    url = itemUrl,
                    snippet = item["content"]?.jsonPrimitive?.contentOrNull.orEmpty().take(800),
                )
            }
        }
    }

    private fun searchExa(config: WebSearchConfig, query: String, maxResults: Int): List<WebSearchHit> {
        val url = config.endpointOverride.trim().ifEmpty { WebSearchProvider.EXA.defaultEndpoint }
        val payload = buildJsonObject {
            put("query", JsonPrimitive(query))
            put("numResults", JsonPrimitive(maxResults))
            put("contents", buildJsonObject { put("text", buildJsonObject { put("maxCharacters", JsonPrimitive(800)) }) })
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("x-api-key", config.apiKey.trim())
            .post(payload.toRequestBody(WEB_JSON_MEDIA))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body.string()
            if (!resp.isSuccessful) throw IOException("Exa HTTP ${resp.code}: ${raw.take(260)}")
            val obj = AgentJson.parseToJsonElement(raw).jsonObject
            val results = obj["results"]?.jsonArray ?: JsonArray(emptyList())
            return results.mapNotNull { elem ->
                val item = elem.jsonObject
                val itemUrl = item["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                WebSearchHit(
                    title = item["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { itemUrl },
                    url = itemUrl,
                    snippet = item["text"]?.jsonPrimitive?.contentOrNull.orEmpty().take(800),
                )
            }
        }
    }

    suspend fun fetchReadableText(url: String, maxChars: Int = 16_000): String = withContext(Dispatchers.IO) {
        val cleaned = url.trim()
        require(cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
            "Only http:// or https:// URLs are supported"
        }
        val req = Request.Builder()
            .url(cleaned)
            .header("User-Agent", "Dalapp/0.3 (Android)")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} fetching $cleaned")
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            val bodyBytes = resp.body.bytes()
            val raw = String(bodyBytes.copyOf(bodyBytes.size.coerceAtMost(512_000)), Charsets.UTF_8)
            val text = if (contentType.contains("html") || raw.trimStart().startsWith("<")) {
                extractReadableTextFromHtml(raw)
            } else {
                raw
            }
            if (text.length <= maxChars) text else text.take(maxChars) + "\n... [truncated]"
        }
    }

    fun createTools(configProvider: () -> WebSearchConfig): List<AgentTool> {
        val tools = mutableListOf<AgentTool>()
        if (configProvider().provider != WebSearchProvider.NONE) {
            tools.add(
                object : AgentTool {
                    override val definition = ToolDefinition(
                        name = "web_search",
                        description = "Search the live web for up-to-date facts, docs, and news.",
                        parametersSchema = buildJsonObject {
                            put("type", JsonPrimitive("object"))
                            put(
                                "properties",
                                buildJsonObject {
                                    put("query", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Search query")) })
                                    put("max_results", buildJsonObject { put("type", JsonPrimitive("integer")); put("description", JsonPrimitive("1-10")) })
                                },
                            )
                            put("required", buildJsonArray { add(JsonPrimitive("query")) })
                        },
                        readOnly = true,
                    )

                    override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                        val query = arguments["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val cfg = configProvider()
                        val limit = arguments["max_results"]?.jsonPrimitive?.intOrNull ?: cfg.maxResults
                        val hits = search(cfg, query, limit)
                        return ToolExecutionResult(
                            status = ToolOutcomeStatus.SUCCEEDED,
                            contentJson = buildJsonObject {
                                put("ok", JsonPrimitive(true))
                                put("query", JsonPrimitive(query))
                                put(
                                    "results",
                                    buildJsonArray {
                                        hits.forEach { h ->
                                            add(
                                                buildJsonObject {
                                                    put("title", JsonPrimitive(h.title))
                                                    put("url", JsonPrimitive(h.url))
                                                    put("snippet", JsonPrimitive(h.snippet))
                                                },
                                            )
                                        }
                                    },
                                )
                            }.toString(),
                            summary = "搜索到 ${hits.size} 条结果",
                        )
                    }
                },
            )
        }

        tools.add(
            object : AgentTool {
                override val definition = ToolDefinition(
                    name = "web_fetch",
                    description = "Fetch a web page by HTTP(S) URL and return its readable text content.",
                    parametersSchema = buildJsonObject {
                        put("type", JsonPrimitive("object"))
                        put(
                            "properties",
                            buildJsonObject {
                                put("url", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("HTTP(S) URL")) })
                            },
                        )
                        put("required", buildJsonArray { add(JsonPrimitive("url")) })
                    },
                    readOnly = true,
                )

                override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
                    val url = arguments["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val text = fetchReadableText(url)
                    return ToolExecutionResult(
                        status = ToolOutcomeStatus.SUCCEEDED,
                        contentJson = buildJsonObject {
                            put("ok", JsonPrimitive(true))
                            put("url", JsonPrimitive(url))
                            put("content", JsonPrimitive(text))
                        }.toString(),
                        summary = "已读取网页 (${text.length} 字符)",
                    )
                }
            },
        )

        return tools
    }

    companion object {
        private val SCRIPT_STYLE_REGEX = Regex("""(?is)<(script|style|noscript|svg)[^>]*>.*?</\1>""")
        private val BLOCK_BREAK_REGEX = Regex("""(?i)</?(p|div|br|li|h[1-6]|tr|article|section)[^>]*>""")
        private val TAG_REGEX = Regex("""<[^>]+>""")
        private val MULTI_SPACE_REGEX = Regex("""[ \t]+""")
        private val MULTI_NEWLINE_REGEX = Regex("""\n{3,}""")

        fun extractReadableTextFromHtml(html: String): String {
            var s = SCRIPT_STYLE_REGEX.replace(html, " ")
            s = BLOCK_BREAK_REGEX.replace(s, "\n")
            s = TAG_REGEX.replace(s, " ")
            s = s.replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&amp;", "&")
            s = MULTI_SPACE_REGEX.replace(s, " ")
            s = s.lines().joinToString("\n") { it.trim() }
            return MULTI_NEWLINE_REGEX.replace(s, "\n\n").trim()
        }
    }
}
