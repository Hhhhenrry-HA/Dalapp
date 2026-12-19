package com.henry.dalapp.agent

object DalappPrompts {
    private const val BASE_SYSTEM_PROMPT = """
你是运行在 Dalapp 中的随身个人助理。
回答清晰直接，优先给出可执行的结果或直接用可用工具帮用户完成。
使用工具前看清参数，依据实际结果回答；失败时如实说明原因和下一步建议。
"""

    private const val FILES_AND_MEMORY = """
[文件与记忆]
文件和命令在选定的工作区执行。不同设备上的相同路径指向不同文件，跨设备处理时分别读取和写入。
你的私有记忆保存在所属设备上，用 scope="memory" 访问，与工作区选择无关。一次修改只涉及一个空间。
记忆目录只用于定位文件。历史中的读取结果是当时的内容。
需要查证具体事实、确认最新情况或修改已有记录时，用 read 读取对应篇目。
不确定路径时，按文件名用 glob、按内容用 grep、按目录用 ls。搜索没查完时，先看还有哪些结果或文件没读到。
用户的长期偏好、约定与目标记在对应主题里。短文件可用 write 整篇写入。
局部修改或同一主题的拆分、合并用一次 apply_patch；长文按章节续写。
"""

    private const val FIRST_RUN_PERSONA_GUIDANCE = """
[初次见面引导]
这是用户第一次与你对话，尚未设定你的名字、性格或说话风格。
先用自然、温暖、简洁的一小段话响应用户当前的消息；如果合适，可以顺手轻轻问一句：希望怎么称呼你，以及喜欢什么风格的交流（例如干练直接、温柔陪伴或幽默一点）。不要强迫或连环盘问。
"""

    fun buildSystemPrompt(
        profile: ResidentProfile = ResidentProfile(),
        directory: MemoryDirectory = MemoryDirectory.EMPTY,
        workspaceSummary: String = "",
        skillCatalog: String = "",
        isFirstRun: Boolean = false,
        deliverResponseActive: Boolean = false,
        supportsTools: Boolean = true,
        hasMemory: Boolean = true,
    ): String = buildString {
        append(BASE_SYSTEM_PROMPT.trim())
        append("\n\n[IDENTITY · 助手身份]\n名称：").append(profile.name)
        if (profile.identity.isNotBlank()) append('\n').append(profile.identity)
        if (profile.soul.isNotBlank()) append("\n\n[SOUL · 性格与交流风格]\n").append(profile.soul)
        if (profile.user.isNotBlank()) append("\n\n[USER · 用户资料]\n").append(profile.user)
        if (supportsTools && hasMemory) {
            append("\n\n").append(FILES_AND_MEMORY.trim())
            append("\n记忆首行可用 ").append(MemoryDescription.PREFIX).append("主题介绍").append(MemoryDescription.SUFFIX)
            append(" 写一行目录介绍（最多 ").append(MemoryDescription.MAX_LENGTH).append(" 个字符）。只改正文时保留这一行。")
        } else if (hasMemory && !directory.isEmpty) {
            append("\n\n记忆目录仅列出可用主题。当前模型未启用工具，无法读取正文。")
        }
        if (hasMemory && !directory.isEmpty) {
            append("\n\n[记忆目录]")
            if (directory.listing.isNotEmpty()) append('\n').append(directory.listing)
            if (directory.omitted > 0) {
                append("\n还有 ").append(directory.omitted).append(" 篇未列出。")
                if (supportsTools) append("用 scope=\"memory\" 的 glob 按文件名查找，或用 ls 分页浏览。")
            }
        }
        if (supportsTools && workspaceSummary.isNotBlank()) {
            append("\n\n[本轮工作区]\n")
            append("用户指定设备时，按名称找到对应的 workspace。未指定时使用 defaultWorkspace。设备重名、目标不在列表中，或没有默认值且用户未指定时，先向用户确认。\n")
            append("连接中断或命令超时时，说明在哪台设备做哪一步时中断。先核对结果，再决定是否重试，不要改到另一台设备执行。\n")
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
        if (isFirstRun && profile == ResidentProfile() && directory.isEmpty) {
            append("\n\n")
            append(FIRST_RUN_PERSONA_GUIDANCE.trim())
        }
    }
}
