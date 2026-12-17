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
