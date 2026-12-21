package com.henry.dalapp.agent

import java.util.UUID

private val modelNameSeparators = Regex("""[._\s]+""")
private fun String.normalizedModelName(): String =
    substringAfterLast('/').trim().lowercase().replace(modelNameSeparators, "-")

/** Family identity comes from the model ID; a relay prefix or endpoint is not a capability. */
enum class ModelFamily {
    DEEPSEEK, KIMI, GEMINI, CLAUDE, OPENAI, OTHER;

    companion object {
        private val GPT = Regex("""(?:^|-)gpt(?:\d|-|$)""")
        private val O_SERIES = Regex("""(?:^|-)o\d+(?:-|$)""")

        fun resolve(modelId: String): ModelFamily {
            val name = modelId.normalizedModelName()
            return when {
                "deepseek" in name -> DEEPSEEK
                "kimi" in name || "moonshot" in name -> KIMI
                "gemini" in name -> GEMINI
                "claude" in name -> CLAUDE
                GPT.containsMatchIn(name) || O_SERIES.containsMatchIn(name) -> OPENAI
                else -> OTHER
            }
        }
    }
}

/** Shared by new-model suggestions and the Anthropic wire rules. Dates are not minor versions. */
data class ClaudeModel(val tier: String?, val version: Pair<Int, Int>?) {
    fun atLeast(major: Int, minor: Int): Boolean =
        version != null && compareValuesBy(version, major to minor, { it.first }, { it.second }) >= 0

    companion object {
        private const val TIER = "opus|sonnet|haiku|fable|mythos"
        private const val END = """(?=$|[^0-9a-z])"""
        private const val VERSION = """(\d{1,2})(?:-(\d{1,2})$END)?$END"""
        private val tierFirst = Regex("""\bclaude-($TIER)-$VERSION""")
        private val versionFirst = Regex("""\bclaude-?$VERSION(?:-($TIER)$END)?""")
        private val tierOnly = Regex("""\bclaude-($TIER)$END""")

        fun parse(model: String): ClaudeModel? {
            if (ModelFamily.resolve(model) != ModelFamily.CLAUDE) return null
            val name = model.normalizedModelName()
            tierFirst.find(name)?.destructured?.let { (tier, major, minor) ->
                return ClaudeModel(tier, major.toInt() to (minor.toIntOrNull() ?: 0))
            }
            versionFirst.find(name)?.destructured?.let { (major, minor, tier) ->
                return ClaudeModel(tier.ifEmpty { null }, major.toInt() to (minor.toIntOrNull() ?: 0))
            }
            return ClaudeModel(tierOnly.find(name)?.groupValues?.get(1), null)
        }
    }
}

/** Only new chat models receive suggestions. Existing presets keep their explicit switches. */
object ModelCapabilitiesInference {
    private val gemini4 = Regex("""\bgemini-?4\b""")
    private val gpt6 = Regex("""\bgpt-?6\b""")
    private val deepSeek4 = Regex("""\bdeepseek-?(?:v?4\b|flash\b)""")
    private val flash = Regex("""\bflash\b""")

    fun inferProviderModel(modelId: String, id: String = UUID.randomUUID().toString()): ProviderModel {
        val clean = modelId.trim()
        val name = clean.normalizedModelName()
        val family = ModelFamily.resolve(clean)
        val supported = when (family) {
            ModelFamily.GEMINI -> gemini4.containsMatchIn(name)
            ModelFamily.OPENAI -> gpt6.containsMatchIn(name)
            ModelFamily.CLAUDE -> ClaudeModel.parse(clean)?.atLeast(4, 5) == true
            ModelFamily.DEEPSEEK -> deepSeek4.containsMatchIn(name)
            else -> false
        }
        // DeepSeek's current Flash accepts images; V4 Pro does not. Do not infer vision from V4 alone.
        val vision = supported && (family != ModelFamily.DEEPSEEK || flash.containsMatchIn(name))
        return ProviderModel(
            id = id, modelId = clean, displayName = clean,
            contextLength = DEFAULT_MODEL_CONTEXT_LENGTH, maxOutputTokens = DEFAULT_MODEL_MAX_OUTPUT_TOKENS,
            supportsVision = vision, supportsReasoning = supported, supportsTools = supported,
            reasoningLevel = if (supported) ReasoningLevel.AUTO else ReasoningLevel.OFF,
        )
    }

    fun formatContextTokens(tokens: Int): String = when {
        tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
        tokens >= 1_000_000 -> String.format("%.1fM", tokens / 1_000_000.0)
        tokens >= 1_000 -> "${tokens / 1_000}K"
        else -> "$tokens"
    }
}
