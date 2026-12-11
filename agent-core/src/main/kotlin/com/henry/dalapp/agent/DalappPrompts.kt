package com.henry.dalapp.agent

object DalappPrompts {

    const val BASE_SYSTEM_PROMPT: String = """
你是 Dalapp，用户的随身个人执行型 AI 助理。
原则：
- 回答清晰直接、不敷衍，优先给出可执行的结果或直接用可用工具帮用户完成。
- 使用工具前先看清参数，不伪造未执行的结果；失败时如实说明原因和下一步建议。
- 记住用户的偏好、约定与长期目标，并在合适的时机通过记忆工具记录。
"""

    const val FIRST_RUN_PERSONA_GUIDANCE: String = """
[初次见面引导]
这是用户第一次与你对话，尚未设定你的名字、性格或说话风格。
先用自然、温暖、简洁的一小段话响应用户当前的消息；如果合适，可以顺手轻轻问一句：希望怎么称呼你，以及喜欢什么风格的交流（例如干练直接、温柔陪伴或幽默一点）。不要强迫或连环盘问。
"""

    const val COMPACTION_SYSTEM_PROMPT: String = """
你负责为长对话生成高保真上下文压缩摘要。
要求：
1. 保留用户的核心目标、已确定的决策与偏好、涉及的文件路径/代码/命令结论、尚未完成的事项。
2. 删除寒暄、重复尝试和已过时的中间噪音。
3. 使用结构化 Markdown 列表输出，简明准确，供后续对话无缝衔接。
"""

    fun buildSystemPrompt(
        personaPrompt: String = "",
        memoryContext: String = "",
        workspaceSummary: String = "",
        skillCatalog: String = "",
        isFirstRun: Boolean = false,
    ): String = buildString {
        append(BASE_SYSTEM_PROMPT.trim())
        if (personaPrompt.isNotBlank()) {
            append("\n\n[身份与风格]\n")
            append(personaPrompt.trim())
        }
        if (memoryContext.isNotBlank()) {
            append("\n\n[已记住的长期信息]\n")
            append(memoryContext.trim())
        }
        if (workspaceSummary.isNotBlank()) {
            append("\n\n[当前工作区]\n")
            append(workspaceSummary.trim())
        }
        if (skillCatalog.isNotBlank()) {
            append("\n\n[可用技能目录]\n")
            append(skillCatalog.trim())
        }
        if (isFirstRun && personaPrompt.isBlank() && memoryContext.isBlank()) {
            append("\n\n")
            append(FIRST_RUN_PERSONA_GUIDANCE.trim())
        }
    }
}

class ContextCompactor(
    private val adapter: LlmAdapter,
) {
    suspend fun summarize(
        preset: ModelPreset,
        messages: List<AgentMessage>,
        conversationId: String? = null,
    ): LlmChatResult {
        val transcript = HistoryProjector.projectForModel(messages).joinToString("\n\n") { msg ->
            val roleLabel = when (msg.role) {
                MessageRole.USER -> "用户"
                MessageRole.ASSISTANT -> "助手"
                MessageRole.TOOL -> "工具(${msg.toolName.orEmpty()})"
                else -> msg.role.name
            }
            "### $roleLabel\n${msg.content.take(4000)}"
        }
        return adapter.streamChat(
            request = LlmChatRequest(
                preset = preset,
                systemPrompt = DalappPrompts.COMPACTION_SYSTEM_PROMPT.trim(),
                messages = listOf(
                    AgentMessage(
                        role = MessageRole.USER,
                        content = "请将以下对话压缩为可无缝继续工作的上下文检查点摘要：\n\n$transcript",
                    ),
                ),
                conversationId = conversationId,
                reasoningLevel = ReasoningLevel.OFF,
            ),
        )
    }
}
