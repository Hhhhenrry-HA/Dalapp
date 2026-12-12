package com.henry.dalapp.agent

import java.util.UUID

/**
 * 参照原项目 ModelRegistry 的模型能力推断：
 * 根据 modelId 给出合理的识图/思考/工具初始开关；新建模型上下文统一默认 256K，所有项均可手动覆盖。
 */
object ModelCapabilitiesInference {
    fun inferProviderModel(modelId: String, id: String = UUID.randomUUID().toString()): ProviderModel {
        val clean = modelId.trim()
        val lower = clean.lowercase()

        val supportsVision = inferVision(lower)
        val supportsReasoning = inferReasoning(lower)
        val supportsTools = inferTools(lower)

        return ProviderModel(
            id = id,
            modelId = clean,
            displayName = clean,
            contextLength = DEFAULT_MODEL_CONTEXT_LENGTH,
            maxOutputTokens = DEFAULT_MODEL_MAX_OUTPUT_TOKENS,
            supportsVision = supportsVision,
            supportsReasoning = supportsReasoning,
            supportsTools = supportsTools,
            reasoningLevel = if (supportsReasoning) ReasoningLevel.AUTO else ReasoningLevel.OFF,
        )
    }

    fun inferVision(modelIdLower: String): Boolean {
        // 明确纯文本/嵌入/语音/仅代码或已知无视觉输入的常见模型
        val nonVisionHints = listOf(
            "deepseek-chat",
            "deepseek-reasoner",
            "deepseek-r1",
            "deepseek-v3",
            "deepseek-coder",
            "o1-mini",
            "o3-mini",
            "gpt-3.5",
            "text-embedding",
            "embedding",
            "whisper",
            "tts",
            "qwen-coder",
            "qwen2.5-coder",
            "qwen3-coder",
            "glm-4-air",
            "glm-4-flash",
            "kimi-k2",
            "minimax-text",
            "minimax-m",
        )
        if (nonVisionHints.any { modelIdLower.contains(it) }) {
            // 若显式带 vl / vision / omni 仍判为支持识图
            if (modelIdLower.contains("-vl") || modelIdLower.contains("vision") || modelIdLower.contains("omni")) {
                return true
            }
            return false
        }

        // 明确支持视觉的主流家族
        val visionHints = listOf(
            "gemini",
            "claude-3",
            "claude-4",
            "claude-sonnet-4",
            "claude-opus-4",
            "claude-haiku-4",
            "gpt-4o",
            "gpt-4.1",
            "gpt-4.5",
            "gpt-5",
            "gpt-6",
            "o1",
            "o3",
            "o4",
            "grok-2-vision",
            "grok-3",
            "grok-4",
            "-vl",
            "vision",
            "omni",
            "pixtral",
            "qvq",
            "glm-4v",
            "glm-4.5v",
            "doubao-1-5-vision",
            "step-1v",
        )
        return visionHints.any { modelIdLower.contains(it) }
    }

    fun inferReasoning(modelIdLower: String): Boolean {
        val reasoningHints = listOf(
            "gemini-2.5",
            "gemini-3",
            "gemini-4",
            "thinking",
            "reasoner",
            "deepseek-r1",
            "claude-3-7",
            "claude-3.7",
            "claude-4",
            "claude-sonnet-4",
            "claude-opus-4",
            "claude-haiku-4",
            "o1",
            "o3",
            "o4",
            "gpt-5",
            "gpt-6",
            "qwen3",
            "qwq",
            "qvq",
            "grok-3-mini",
            "grok-4",
            "glm-4.5",
            "glm-5",
            "kimi-k2-thinking",
        )
        return reasoningHints.any { modelIdLower.contains(it) }
    }

    fun inferTools(modelIdLower: String): Boolean {
        val nonToolHints = listOf(
            "embedding",
            "whisper",
            "tts",
            "dall-e",
            "imagen",
            "flux",
            "midjourney",
        )
        return nonToolHints.none { modelIdLower.contains(it) }
    }

    fun formatContextTokens(tokens: Int): String = when {
        tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
        tokens >= 1_000_000 -> String.format("%.1fM", tokens / 1_000_000.0)
        tokens >= 1_000 -> "${tokens / 1_000}K"
        else -> "$tokens"
    }
}
