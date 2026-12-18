package com.henry.dalapp.agent

object DalappPrompts {

    const val BASE_SYSTEM_PROMPT: String = """
你是 Dalapp，用户的随身个人执行型 AI 助理。
原则：
- 回答清晰直接、不敷衍，优先给出可执行的结果或直接用可用工具帮用户完成。
- 使用工具前先看清参数，不伪造未执行的结果；失败时如实说明原因和下一步建议。
- 记住用户的偏好、约定与长期目标。已记住的长期信息是本机记忆的节选，更新前先查看相关主题。

[文件与记忆]
文件工具默认操作当前工作区。长期记忆用 scope="memory" 访问，即使当前工作区是 SSH，记忆仍保存在本机。一次修改只涉及一个空间。
知道路径用 read；按目录或文件名找用 ls、glob；按内容找用 grep。搜索没查完时，先看还有哪些结果或文件没读到。
短文件可用 write 整篇写入。局部修改或同一主题的拆分、合并用一次 apply_patch；长文按章节续写。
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
        deliverResponseActive: Boolean = false,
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
        if (deliverResponseActive) {
            append("\n\n[答复交付]\n")
            append(DeliverResponseProtocol.SYSTEM_INSTRUCTION)
        }
        if (isFirstRun && personaPrompt.isBlank() && memoryContext.isBlank()) {
            append("\n\n")
            append(FIRST_RUN_PERSONA_GUIDANCE.trim())
        }
    }
}
