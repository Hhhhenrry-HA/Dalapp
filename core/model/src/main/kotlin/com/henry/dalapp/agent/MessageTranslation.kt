package com.henry.dalapp.agent

/** Both deployments translate only the selected user-visible text, without tools or chat context. */
fun messageTranslationRequest(sourceText: String, preset: ModelPreset, owner: String): LlmChatRequest {
    val targetLang = if (sourceText.any { it in '\u4E00'..'\u9FFF' }) "自然流畅的英文" else "自然流畅的简体中文"
    return LlmChatRequest(
        preset = preset,
        systemPrompt = "你是一个精准翻译助手，只输出翻译后的正文，不要附加解释。",
        messages = listOf(AgentMessage(role = MessageRole.USER, content = "请将下面内容翻译成${targetLang}：\n\n${sourceText}")),
        conversationId = owner,
        reasoningLevel = ReasoningLevel.OFF,
    )
}
