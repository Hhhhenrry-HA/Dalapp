package com.henry.dalapp.agent

/**
 * 跨供应商的协议规则：模型家族识别、推理档位映射、完成态判定。
 * 参照小白助手 agent-core 的 model-family.js / reasoning-capabilities.js / response-completion.js。
 */
internal enum class ModelFamily { DEEPSEEK, KIMI, GEMINI, CLAUDE, OPENAI, OTHER }

/** Effective wire limit, including any minimum enforced by the adapter. */
fun ModelPreset.outputReserve(level: ReasoningLevel = reasoningLevel): Int {
    if (provider != ProviderType.ANTHROPIC) return maxOutputTokens.coerceAtLeast(0)
    val min = ProviderProtocolRules.ANTHROPIC_MIN_BUDGET
    val manual = ProviderProtocolRules.mode(this, level) == ProviderProtocolRules.ReasoningMode.ON &&
        ProviderProtocolRules.anthropicThinking(model) == ProviderProtocolRules.AnthropicThinking.MANUAL
    return if (manual && maxOutputTokens <= min) 2 * min else maxOutputTokens.coerceAtLeast(min)
}

/** Avoid inflating a short summary's output allowance to accommodate manual thinking. */
fun ModelPreset.summaryReasoning(): ReasoningLevel =
    if (provider == ProviderType.ANTHROPIC && outputReserve() > outputReserve(ReasoningLevel.AUTO)) ReasoningLevel.OFF
    else reasoningLevel

internal object ProviderProtocolRules {

    /** 只按模型名判断；供应商 URL 是路由细节，不参与能力判断。具体家族名优先于 `openai/...` 这类中转前缀。 */
    fun family(model: String): ModelFamily {
        val m = model.trim().lowercase()
        return when {
            "deepseek" in m -> ModelFamily.DEEPSEEK
            "kimi" in m || "moonshot" in m -> ModelFamily.KIMI
            "gemini" in m -> ModelFamily.GEMINI
            "claude" in m -> ModelFamily.CLAUDE
            Regex("""(?:^|[/_.-])gpt(?:\d|[/_.-]|$)""").containsMatchIn(m) ||
                Regex("""(?:^|[/_.-])o\d+(?:[/_.-]|$)""").containsMatchIn(m) -> ModelFamily.OPENAI
            else -> ModelFamily.OTHER
        }
    }

    /** AUTO 交给模型默认（不发送控制字段）；OFF 显式关闭；其余为开启并指定强度。 */
    enum class ReasoningMode { INHERIT, OFF, ON }

    fun mode(preset: ModelPreset, level: ReasoningLevel): ReasoningMode = when {
        !preset.supportsReasoning || level == ReasoningLevel.AUTO -> ReasoningMode.INHERIT
        level == ReasoningLevel.OFF -> ReasoningMode.OFF
        else -> ReasoningMode.ON
    }

    /** 把用户档位投影到协议支持的强度集合（升序）；超出时取最近的可用档。 */
    fun effort(level: ReasoningLevel, supported: List<String>): String {
        val wanted = when (level) {
            ReasoningLevel.LOW -> listOf("low")
            ReasoningLevel.MEDIUM -> listOf("medium", "high")
            ReasoningLevel.HIGH -> listOf("high")
            ReasoningLevel.XHIGH -> listOf("xhigh", "max", "high")
            ReasoningLevel.OFF, ReasoningLevel.AUTO -> error("effort() requires an enabled level, got $level")
        }
        return wanted.firstOrNull { it in supported } ?: supported.last()
    }

    // ---- OpenAI Chat Completions 兼容 ----

    private val OPENAI_EFFORTS = listOf("low", "medium", "high", "xhigh", "max")
    private val THREE_STEP_EFFORTS = listOf("low", "high", "max")
    private val GEMINI_EFFORTS = listOf("minimal", "low", "medium", "high", "xhigh")
    private val DEFAULT_EFFORTS = listOf("low", "medium", "high")

    fun openAiCompatibleEfforts(family: ModelFamily): List<String> = when (family) {
        ModelFamily.OPENAI, ModelFamily.CLAUDE -> OPENAI_EFFORTS
        ModelFamily.DEEPSEEK, ModelFamily.KIMI -> THREE_STEP_EFFORTS
        ModelFamily.GEMINI -> GEMINI_EFFORTS
        ModelFamily.OTHER -> DEFAULT_EFFORTS
    }

    /** OpenAI 推理模型（o 系列、gpt-5 起）在任何推理模式下都拒绝自定义 temperature；其余模型仅在开启推理时省略。 */
    fun omitTemperatureOpenAiCompatible(family: ModelFamily, mode: ReasoningMode, supportsReasoning: Boolean): Boolean =
        mode == ReasoningMode.ON || (family == ModelFamily.OPENAI && supportsReasoning)

    /** Responses 只服务 OpenAI 家族，规则同上。 */
    fun omitTemperatureResponses(mode: ReasoningMode, supportsReasoning: Boolean): Boolean =
        mode == ReasoningMode.ON || supportsReasoning

    fun usesMaxCompletionTokens(family: ModelFamily): Boolean = family == ModelFamily.OPENAI

    // ---- OpenAI Responses ----

    val RESPONSES_EFFORTS: List<String> = OPENAI_EFFORTS

    // ---- Anthropic ----

    enum class AnthropicThinking { ADAPTIVE, MANUAL }

    /** 「关闭思考」在各型号上的发送方式。 */
    enum class ClaudeThinkingOff { DISABLED, BETWEEN_TOOLS, UNSUPPORTED }

    /**
     * 从模型名解析出的 Claude 型号。只认模型名本身，兼容中转常见写法：
     * `L/claude-opus-5-5`、`claude-opus-5.5`、`anthropic.claude-sonnet-4-5-20250929-v1:0`、
     * `claude-3-5-sonnet-latest`、`claude-opus-4-6[1m]`、`Claude Opus 4.5`。
     * [version] 为 null 表示名称里没有可识别的版本号（如 `claude-mythos-preview`、自定义别名）。
     */
    data class ClaudeModel(val tier: String?, val version: Pair<Int, Int>?)

    private val CLAUDE_TIERS = "opus|sonnet|haiku|fable|mythos"
    private const val NAME_END = """(?=$|[^0-9a-z])"""

    /** 新命名：claude-opus-4-5、claude-opus-4（minor 只取紧随的 1~2 位，不吞日期和 1m 这类后缀）。 */
    private val CLAUDE_NEW_NAME = Regex("""claude-($CLAUDE_TIERS)-(\d+)(?:-(\d{1,2})$NAME_END)?$NAME_END""")

    /** 旧命名：claude-3-5-sonnet、claude-3-opus、claude-4-sonnet。 */
    private val CLAUDE_OLD_NAME = Regex("""claude-(\d)(?:-(\d))?-($CLAUDE_TIERS)$NAME_END""")
    private val CLAUDE_TIER_ONLY = Regex("""claude-($CLAUDE_TIERS)$NAME_END""")

    fun claudeModel(model: String): ClaudeModel? {
        val m = model.trim().lowercase().replace(Regex("""[._\s]+"""), "-")
        if (family(m) != ModelFamily.CLAUDE) return null
        CLAUDE_NEW_NAME.find(m)?.let {
            return ClaudeModel(it.groupValues[1], it.groupValues[2].toInt() to (it.groupValues[3].toIntOrNull() ?: 0))
        }
        CLAUDE_OLD_NAME.find(m)?.let {
            return ClaudeModel(it.groupValues[3], it.groupValues[1].toInt() to (it.groupValues[2].toIntOrNull() ?: 0))
        }
        return ClaudeModel(CLAUDE_TIER_ONLY.find(m)?.groupValues?.get(1), null)
    }

    private fun ClaudeModel.atLeast(major: Int, minor: Int): Boolean =
        version != null && compareValuesBy(version, major to minor, { it.first }, { it.second }) >= 0

    /*
     * 以下按型号的规则来自 Anthropic 官方表格：
     * https://platform.claude.com/docs/en/build-with-claude/thinking-troubleshooting
     * https://platform.claude.com/docs/en/build-with-claude/effort
     * 名称里没有版本号的 Claude（中转自定义别名）按当前一代处理。
     */

    /** 4.5 及更早只支持手动预算（发 adaptive 返回 400）；4.6 起用 adaptive，4.7 起拒绝手动预算。非 Claude 名称走手动预算。 */
    fun anthropicThinking(model: String): AnthropicThinking {
        val claude = claudeModel(model) ?: return AnthropicThinking.MANUAL
        return if (claude.version == null || claude.atLeast(4, 6)) AnthropicThinking.ADAPTIVE else AnthropicThinking.MANUAL
    }

    /** Fable / Mythos 全系与 Opus 5.5 关不掉思考，发 `disabled` 返回 400；Sonnet 5.5 用 `between_tools` 代替 `disabled`。 */
    fun claudeThinkingOff(model: String): ClaudeThinkingOff {
        val claude = claudeModel(model) ?: return ClaudeThinkingOff.DISABLED
        return when {
            claude.tier == "fable" || claude.tier == "mythos" -> ClaudeThinkingOff.UNSUPPORTED
            claude.tier == "opus" && claude.version == (5 to 5) -> ClaudeThinkingOff.UNSUPPORTED
            claude.tier == "sonnet" && claude.version == (5 to 5) -> ClaudeThinkingOff.BETWEEN_TOOLS
            else -> ClaudeThinkingOff.DISABLED
        }
    }

    private val CLAUDE_46_EFFORTS = listOf("low", "medium", "high", "max")

    /** adaptive 的 effort 档位：xhigh 从 4.7 起才有，4.6 与 Mythos Preview 只到 max。 */
    fun claudeEfforts(model: String): List<String> {
        val claude = claudeModel(model) ?: return DEFAULT_EFFORTS
        return when {
            claude.tier == "mythos" && claude.version == null -> CLAUDE_46_EFFORTS
            claude.version == null || claude.atLeast(4, 7) -> OPENAI_EFFORTS
            claude.atLeast(4, 6) -> CLAUDE_46_EFFORTS
            else -> DEFAULT_EFFORTS
        }
    }

    /**
     * Claude 4.7 起任何非默认 temperature / top_p / top_k 都返回 400；开启思考时所有 Claude 都只接受默认值。
     * https://platform.claude.com/docs/en/build-with-claude/working-with-messages
     */
    fun anthropicAcceptsTemperature(model: String, mode: ReasoningMode): Boolean {
        if (mode == ReasoningMode.ON) return false
        val claude = claudeModel(model) ?: return true
        return claude.version != null && !claude.atLeast(4, 7)
    }

    fun anthropicBudget(level: ReasoningLevel): Int = when (level) {
        ReasoningLevel.LOW -> 2_048
        ReasoningLevel.MEDIUM -> 6_144
        ReasoningLevel.HIGH -> 12_288
        ReasoningLevel.XHIGH -> 24_576
        ReasoningLevel.OFF, ReasoningLevel.AUTO -> error("anthropicBudget() requires an enabled level, got $level")
    }

    /** budget_tokens ≥ 1024 且必须小于 max_tokens。 */
    const val ANTHROPIC_MIN_BUDGET = 1_024

    // ---- 完成态 ----

    enum class Protocol { OPENAI, ANTHROPIC, GOOGLE, RESPONSES }

    private val COMPLETED = mapOf(
        Protocol.OPENAI to setOf("stop", "tool_calls", "function_call"),
        Protocol.ANTHROPIC to setOf("end_turn", "stop_sequence", "tool_use"),
        Protocol.GOOGLE to setOf("STOP"),
        Protocol.RESPONSES to setOf("completed"),
    )
    private val REFUSED = mapOf(
        Protocol.OPENAI to setOf("content_filter"),
        Protocol.ANTHROPIC to setOf("refusal"),
        Protocol.GOOGLE to setOf(
            "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII",
            "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION",
        ),
        Protocol.RESPONSES to setOf("content_filter"),
    )
    private val TRUNCATED = setOf("length", "max_tokens", "max_output_tokens", "MAX_TOKENS")

    /** 部分中转在 HTTP 200 的 finish_reason 里报告上游失败；只匹配其协议标记，不匹配正文里的词。 */
    private val PROXY_FAILURE = Regex("""^Proxy error \(HTTP ([45]\d{2})\b[^)]*\)$""", RegexOption.IGNORE_CASE)

    fun completion(protocol: Protocol, reason: String?, refused: Boolean = false): CompletionState {
        if (protocol == Protocol.OPENAI && reason != null && !refused) {
            PROXY_FAILURE.matchEntire(reason)?.let { match ->
                val status = match.groupValues[1].toInt()
                throw ProviderProtocolException(ProviderMessages.proxyFailure(status), status)
            }
        }
        if (refused || (reason != null && reason in REFUSED.getValue(protocol))) {
            throw ProviderProtocolException(ProviderMessages.REFUSED, issue = ReplyIssue.REFUSED)
        }
        return when {
            reason == null -> CompletionState.INCOMPLETE
            reason in TRUNCATED -> CompletionState.TRUNCATED
            reason in COMPLETED.getValue(protocol) -> CompletionState.COMPLETE
            else -> CompletionState.INCOMPLETE
        }
    }
}
