package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** Accept only numeric, representable counts. Null means no trustworthy count. */
private fun JsonElement?.usageCount(): Int? = int()?.takeIf { it >= 0 }

/** Do not saturate a provider count: an overflowing total is not a measured total. */
private fun usageSum(first: Int, second: Int, third: Int = 0): Int? =
    (first.toLong() + second + third).takeIf { it <= Int.MAX_VALUE }?.toInt()

private fun usage(
    input: Int?, output: Int?, cached: Int? = null, reasoning: Int? = null, fallbackCached: Int? = null,
): TokenUsage? {
    if (input == null && output == null && reasoning == null) return null
    fun validCacheCount(count: Int?): Int? = count?.takeIf { input != null && input > 0 && it <= input }
    return TokenUsage(
        promptTokens = input ?: 0,
        completionTokens = output ?: 0,
        cachedPromptTokens = validCacheCount(cached) ?: validCacheCount(fallbackCached),
        reasoningTokens = reasoning ?: 0,
    )
}

internal object ProviderUsage {
    fun chat(report: JsonObject, family: ModelFamily): TokenUsage? {
        val standard = report["prompt_tokens_details"].obj()?.get("cached_tokens").usageCount()
        val deepSeek = report["prompt_cache_hit_tokens"].usageCount()
        val deepSeekFirst = family == ModelFamily.DEEPSEEK
        return usage(
            input = report["prompt_tokens"].usageCount(),
            output = report["completion_tokens"].usageCount(),
            cached = if (deepSeekFirst) deepSeek else standard,
            reasoning = report["completion_tokens_details"].obj()?.get("reasoning_tokens").usageCount(),
            fallbackCached = if (deepSeekFirst) standard else deepSeek,
        )
    }

    // Some relays also attach Chat Completions fields. Never read them for a Responses request.
    fun responses(report: JsonObject): TokenUsage? = usage(
        input = report["input_tokens"].usageCount(),
        output = report["output_tokens"].usageCount(),
        cached = report["input_tokens_details"].obj()?.get("cached_tokens").usageCount(),
        reasoning = report["output_tokens_details"].obj()?.get("reasoning_tokens").usageCount(),
    )

    // Unlike OpenAI's output count, Gemini's candidate count excludes thinking.
    fun gemini(report: JsonObject): TokenUsage? {
        val reasoning = report["thoughtsTokenCount"].usageCount()
        return usage(
            input = report["promptTokenCount"].usageCount(),
            output = report["candidatesTokenCount"].usageCount()?.let { usageSum(it, reasoning ?: 0) },
            cached = report["cachedContentTokenCount"].usageCount(),
            reasoning = reasoning,
        )
    }

    fun anthropic(report: Map<String, JsonElement>): TokenUsage? {
        val base = report["input_tokens"].usageCount()
        val read = report["cache_read_input_tokens"].usageCount()
        val write = report["cache_creation_input_tokens"].usageCount()
        fun validComponent(key: String, count: Int?): Boolean =
            count != null || report[key].let { it == null || it == JsonNull }
        // A missing or null component is optional; a malformed count makes the sum untrustworthy.
        val validInput = (base != null || read != null || write != null) &&
            validComponent("input_tokens", base) && validComponent("cache_read_input_tokens", read) &&
            validComponent("cache_creation_input_tokens", write)
        return usage(
            input = if (validInput) usageSum(base ?: 0, read ?: 0, write ?: 0) else null,
            output = report["output_tokens"].usageCount(),
            cached = read,
        )
    }
}
