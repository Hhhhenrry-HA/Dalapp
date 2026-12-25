package com.henry.dalapp.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.UUID

internal const val WEB_SNAPSHOT_COUNT = 32
// Allow one saved character per source byte. List markers and indentation can make rendered text longer.
private const val MAX_PAGE_CHARS = WEB_SOURCE_BYTES
private const val MAX_SAVED_CHARS = WEB_BATCH_SIZE * MAX_PAGE_CHARS

/** The tool registry owns these pages. A receipt is a copy of a range, never a live view of the cache. */
internal class WebPageTools(private val http: OkHttpClient, private val current: suspend () -> Boolean) {
    private val snapshots = linkedMapOf<String, Page>()

    val fetch: AgentTool = object : AgentTool {
        override val definition = webFetchDefinition

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            if (!current()) return webFailure(WEB_ACCESS_CHANGED)
            val targets = arguments.targets() ?: return webFailure("Supply url or 1–$WEB_BATCH_SIZE urls.")
            val budget = arguments.budget() ?: return invalidBudget()
            if (budget < targets.size) return webFailure("Allow at least one character per URL.")
            val refresh = when (arguments["refresh"]) {
                null, JsonPrimitive(false) -> false
                JsonPrimitive(true) -> true
                else -> return webFailure("Expected a boolean refresh.")
            }
            return fetchPages(targets, refresh, budget)
        }
    }

    val readMore: AgentTool = object : AgentTool {
        override val definition = webReadMoreDefinition

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult {
            if (!current()) return webFailure(WEB_ACCESS_CHANGED)
            val reference = arguments.webString("reference") ?: return webFailure("Missing reference.")
            val page = snapshots[reference] ?: return webFailure("Unknown or expired page reference.")
            val offset = (arguments["offset"] as? JsonPrimitive)?.intOrNull
            if (offset == null || offset !in 0..page.length) return webFailure("Offset outside the saved page.")
            val budget = arguments.budget() ?: return invalidBudget()
            return receipt(listOf(page.range(offset, budget)), emptyList())
        }
    }

    private suspend fun fetchPages(targets: List<String>, refresh: Boolean, budget: Int): ToolExecutionResult {
        val failures = mutableListOf<JsonObject>()
        val urls = linkedSetOf<HttpUrl>()
        for (target in targets) {
            val url = target.toHttpUrlOrNull()
            if (url == null || url.username.isNotEmpty() || url.password.isNotEmpty()) {
                failures += buildJsonObject {
                    put("url", url?.redact() ?: target.substringBefore('?').substringBefore('#').takeUnless { '@' in it }.orEmpty())
                    put("error", "Expected an HTTP(S) URL without credentials.")
                }
            } else {
                // A fragment is not part of the HTTP request. Query parameters are.
                urls += url.newBuilder().fragment(null).build()
            }
        }
        // Only the parent touches the cache. Complete the reads in parallel but emit in input order.
        val cached = if (refresh) emptyMap() else snapshots.values.associateBy { it.url }
        val slots = Semaphore(2)
        val reads = coroutineScope {
            urls.map { url ->
                async(Dispatchers.Default) {
                    val saved = cached[url]
                    if (saved != null) return@async Result.success(saved)
                    try {
                        Result.success(slots.withPermit { download(url, refresh) })
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Result.failure<Page>(error)
                    }
                }
            }.awaitAll()
        }
        val pages = urls.zip(reads).mapNotNull { (url, read) ->
            read.getOrElse { error ->
                failures += buildJsonObject {
                    // Preserve the failed page path for batch retries; never echo a signed query.
                    put("url", url.newBuilder().query(null).build().toString())
                    put("error", (error as? WebHttpFailure)?.message ?: "Page read failed.")
                }
                return@mapNotNull null
            }
        }
        // Keep this entire batch, even if adding new pages would have evicted an earlier cache hit.
        for (page in pages) {
            snapshots.remove(page.reference)
            snapshots[page.reference] = page
        }
        while (snapshots.size > WEB_SNAPSHOT_COUNT || snapshots.values.sumOf { it.length } > MAX_SAVED_CHARS) {
            snapshots.remove(snapshots.keys.first())
        }
        val sizes = splitBudget(pages, budget)
        return receipt(pages.mapIndexed { index, page -> page.range(0, sizes[index]) }, failures)
    }

    private suspend fun download(url: HttpUrl, refresh: Boolean): Page {
        val request = Request.Builder().url(url).header("User-Agent", "Dalapp/0.3 (Android)")
        if (refresh) request.header("Cache-Control", "no-cache")
        if (!current()) throw IOException()
        val source = http.webText(request.build())
        val text = if (source.html) extractReadableTextFromHtml(source.bytes, source.httpCharset?.name()) else source.decode()
        if (text.isBlank()) throw IOException("No readable page text.")
        val saved = text.takeWebChars(MAX_PAGE_CHARS)
        return Page(url, saved, source.truncated || saved.length < text.length)
    }

    private data class Page(val url: HttpUrl, val text: String, val sourceTruncated: Boolean) {
        val reference: String = UUID.randomUUID().toString()
        val length: Int = text.codePointCount(0, text.length)

        fun range(offset: Int, limit: Int): JsonObject = buildJsonObject {
            val end = minOf(offset + limit, length)
            val startIndex = text.offsetByCodePoints(0, offset)
            put("url", url.toString())
            put("content", text.substring(startIndex, text.offsetByCodePoints(startIndex, end - offset)))
            put("reference", reference)
            put("offset", offset)
            put("nextOffset", if (end < length) JsonPrimitive(end) else JsonNull)
            put("totalChars", length)
            if (sourceTruncated) put("sourceTruncated", true)
        }
    }

    /** Short pages donate unused space to the others. Return slices in request order, not size order. */
    private fun splitBudget(pages: List<Page>, budget: Int): IntArray {
        val sizes = IntArray(pages.size)
        var left = budget
        pages.indices.sortedBy { pages[it].length }.forEachIndexed { allocated, index ->
            val size = minOf(pages[index].length, left / (pages.size - allocated))
            sizes[index] = size
            left -= size
        }
        return sizes
    }

    private fun receipt(results: List<JsonObject>, failures: List<JsonObject>): ToolExecutionResult {
        val ok = results.isNotEmpty()
        return ToolExecutionResult(if (ok) ToolOutcomeStatus.SUCCEEDED else ToolOutcomeStatus.FAILED, buildJsonObject {
            put("ok", ok)
            put("results", JsonArray(results))
            if (failures.isNotEmpty()) put("failures", JsonArray(failures))
        }.toString())
    }

    private fun JsonObject.targets(): List<String>? {
        if (("url" in this) == ("urls" in this)) return null
        if ("url" in this) return webString("url")?.takeIf { it.isNotBlank() }?.let { listOf(it) }
        val urls = this["urls"] as? JsonArray ?: return null
        if (urls.size !in 1..WEB_BATCH_SIZE) return null
        return urls.map { value ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotBlank() } ?: return null
        }
    }

    private fun JsonObject.budget(): Int? = if ("max_chars" !in this) WEB_RESULT_CHARS else
        (this["max_chars"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..WEB_RESULT_CHARS }

    private fun invalidBudget() = webFailure("max_chars must be between 1 and $WEB_RESULT_CHARS.")
}
