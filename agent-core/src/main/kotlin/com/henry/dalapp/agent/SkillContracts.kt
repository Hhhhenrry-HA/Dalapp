package com.henry.dalapp.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

const val SKILL_READ_TOOL_NAME: String = "skill_read"

@Serializable
data class SkillDocument(
    val id: String,
    val name: String,
    val description: String,
    val body: String,
    val enabled: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * 技能 Markdown Frontmatter 编解码器（纯文本可读可改，零额外 YAML 库依赖）。
 */
object SkillMarkdownCodec {

    fun parse(id: String, raw: String, updatedAt: Long = System.currentTimeMillis()): SkillDocument {
        val normalized = raw.replace("\r\n", "\n")
        if (!normalized.startsWith("---\n")) {
            val title = normalized.lineSequence().firstOrNull { it.trim().startsWith("#") }
                ?.trim()?.trimStart('#')?.trim()?.takeIf { it.isNotBlank() } ?: id
            return SkillDocument(id = id, name = title, description = "", body = normalized.trim(), enabled = true, updatedAt = updatedAt)
        }
        val endIdx = normalized.indexOf("\n---\n", startIndex = 4)
        if (endIdx < 0) {
            return SkillDocument(id = id, name = id, description = "", body = normalized.trim(), enabled = true, updatedAt = updatedAt)
        }
        val header = normalized.substring(4, endIdx)
        val body = normalized.substring(endIdx + 5).trim()
        var name = id
        var description = ""
        var enabled = true
        for (line in header.lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim().trim('"', '\'')
            when (key) {
                "name" -> if (value.isNotBlank()) name = value
                "description" -> description = value
                "enabled" -> enabled = value.equals("true", ignoreCase = true)
            }
        }
        return SkillDocument(id = id, name = name, description = description, body = body, enabled = enabled, updatedAt = updatedAt)
    }

    fun format(skill: SkillDocument): String = buildString {
        append("---\n")
        append("name: ").append(skill.name.replace("\n", " ").trim()).append('\n')
        append("description: ").append(skill.description.replace("\n", " ").trim()).append('\n')
        append("enabled: ").append(skill.enabled).append('\n')
        append("---\n\n")
        append(skill.body.trim())
        append('\n')
    }
}

/**
 * 忠实于小白助手 skill-tools.js 的核心不变量：
 * 只有当会话历史上存在与助手调用配对、且真实返回 SUCCEEDED 的 `skill_read` 回执时，
 * 该技能才算在本会话内被激活；助手纯文本自称或失败/未确认回执不算激活。
 */
object SkillActivationProjector {

    fun activeSkillIds(messages: List<AgentMessage>): Set<String> {
        val slice = HistoryProjector.activeSlice(messages)
        val pendingReadCallIds = LinkedHashMap<String, String>()
        val unlocked = LinkedHashSet<String>()

        for (msg in slice) {
            when (msg.role) {
                MessageRole.ASSISTANT -> {
                    pendingReadCallIds.clear()
                    for (call in msg.toolCalls) {
                        if (call.name != SKILL_READ_TOOL_NAME) continue
                        val requestedId = runCatching {
                            AgentJson.parseToJsonElement(call.argumentsJson).jsonObject["id"]?.jsonPrimitive?.contentOrNull
                        }.getOrNull()?.trim().orEmpty()
                        if (requestedId.isNotEmpty()) {
                            pendingReadCallIds[call.id] = requestedId
                            call.providerId?.takeIf { it.isNotBlank() }?.let { pendingReadCallIds[it] = requestedId }
                        }
                    }
                }

                MessageRole.TOOL -> {
                    val callId = msg.toolCallId ?: continue
                    val requestedId = pendingReadCallIds[callId] ?: continue
                    if (msg.toolName == SKILL_READ_TOOL_NAME && msg.toolStatus == ToolOutcomeStatus.SUCCEEDED) {
                        val payloadOk = runCatching {
                            val obj = AgentJson.parseToJsonElement(msg.content).jsonObject
                            obj["ok"]?.jsonPrimitive?.contentOrNull == "true"
                        }.getOrDefault(false)
                        if (payloadOk) {
                            val confirmedId = runCatching {
                                AgentJson.parseToJsonElement(msg.content).jsonObject["id"]?.jsonPrimitive?.contentOrNull
                            }.getOrNull()?.takeIf { it.isNotBlank() } ?: requestedId
                            unlocked.add(confirmedId)
                        }
                    }
                }

                MessageRole.USER, MessageRole.CHECKPOINT -> pendingReadCallIds.clear()
                MessageRole.NOTICE -> Unit
            }
        }
        return unlocked
    }

    fun buildCatalogPrompt(skills: List<SkillDocument>): String {
        val enabled = skills.filter { it.enabled }
        if (enabled.isEmpty()) return ""
        return buildString {
            append("以下技能可按需调用 `skill_read` 工具读取完整说明后启用（不要猜测未读取技能的细节）：\n")
            for (s in enabled) {
                append("- `").append(s.id).append("` (").append(s.name).append(")")
                if (s.description.isNotBlank()) append("：").append(s.description)
                append('\n')
            }
        }.trim()
    }
}

class MarkdownSkillRepository(private val rootDir: File) {

    init {
        if (!rootDir.exists()) rootDir.mkdirs()
        seedBuiltInSkillsIfEmpty()
    }

    private fun safeId(rawId: String): String {
        val cleaned = rawId.trim().lowercase().replace(Regex("""[^a-z0-9_\-]"""), "-")
            .trim('-')
        require(cleaned.isNotEmpty()) { "Skill id must not be empty" }
        return cleaned
    }

    private fun fileFor(id: String): File {
        val canonicalRoot = rootDir.canonicalFile
        val target = File(canonicalRoot, "${safeId(id)}.md").canonicalFile
        if (target.parentFile != canonicalRoot) {
            throw SecurityException("Invalid skill path: $id")
        }
        return target
    }

    fun listSkills(): List<SkillDocument> {
        if (!rootDir.exists()) return emptyList()
        return rootDir.listFiles()
            .orEmpty()
            .filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
            .map { file ->
                val id = file.nameWithoutExtension
                val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
                SkillMarkdownCodec.parse(id, raw, file.lastModified())
            }
            .sortedBy { it.name.lowercase() }
    }

    fun readSkill(id: String): SkillDocument? {
        val file = runCatching { fileFor(id) }.getOrNull() ?: return null
        if (!file.exists() || !file.isFile) return null
        return SkillMarkdownCodec.parse(file.nameWithoutExtension, file.readText(Charsets.UTF_8), file.lastModified())
    }

    fun saveSkill(skill: SkillDocument): SkillDocument {
        val normalized = normalize(skill)
        fileFor(normalized.id).writeText(SkillMarkdownCodec.format(normalized), Charsets.UTF_8)
        return normalized
    }

    /** 备份恢复用：返回目标文件与规范化后的文件内容，由调用方统一落盘。 */
    fun prepareSave(skill: SkillDocument): Pair<File, String> {
        val normalized = normalize(skill)
        return fileFor(normalized.id) to SkillMarkdownCodec.format(normalized)
    }

    private fun normalize(skill: SkillDocument): SkillDocument =
        skill.copy(id = safeId(skill.id), updatedAt = System.currentTimeMillis())

    fun deleteSkill(id: String): Boolean {
        val file = runCatching { fileFor(id) }.getOrNull() ?: return false
        return if (file.exists()) file.delete() else false
    }

    fun createReadSkillTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = SKILL_READ_TOOL_NAME,
            description = "Load the full instructions of an enabled skill by its id before applying it.",
            parametersSchema = buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("id", buildJsonObject { put("type", JsonPrimitive("string")); put("description", JsonPrimitive("Skill id from the catalog")) })
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("id")) })
            },
            readOnly = true,
        )

        override suspend fun execute(arguments: JsonObject): ToolExecutionResult = withContext(Dispatchers.IO) {
            val id = arguments["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val skill = readSkill(id)
            if (skill == null || !skill.enabled) {
                return@withContext ToolExecutionResult(
                    status = ToolOutcomeStatus.FAILED,
                    contentJson = buildJsonObject {
                        put("ok", JsonPrimitive(false))
                        put("error", JsonPrimitive("Skill not found or disabled: $id"))
                    }.toString(),
                    summary = "未找到技能 $id",
                )
            }
            ToolExecutionResult(
                status = ToolOutcomeStatus.SUCCEEDED,
                contentJson = buildJsonObject {
                    put("ok", JsonPrimitive(true))
                    put("id", JsonPrimitive(skill.id))
                    put("name", JsonPrimitive(skill.name))
                    put("instructions", JsonPrimitive(skill.body))
                }.toString(),
                summary = "已载入技能「${skill.name}」",
            )
        }
    }

    private fun seedBuiltInSkillsIfEmpty() {
        val existing = rootDir.listFiles().orEmpty().filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
        if (existing.isNotEmpty()) return
        saveSkill(
            SkillDocument(
                id = "shell-ops",
                name = "安全运维排错",
                description = "在执行本机或远程 SSH 命令排查服务器问题时使用的安全规范与诊断步骤。",
                body = """
                # 安全运维排错规范

                1. 先执行只读探测命令（`pwd`、`ls`、`uname -a`、`df -h`、`free -h`、`ps`、`tail`），确认环境再做修改。
                2. 任何破坏性操作（`rm`、`kill`、覆盖配置文件、重启服务）必须先说明影响面并确认绝对路径。
                3. 输出诊断结果时按「现状 → 根因 → 建议命令」三段呈现，保持克制清晰。
                """.trimIndent(),
                enabled = true,
            ),
        )
        saveSkill(
            SkillDocument(
                id = "writing-polish",
                name = "精简润色",
                description = "将草稿改写得直接有力、去废话、结构清晰。",
                body = """
                # 精简润色指南

                - 第一句先给核心结论，不铺垫套话。
                - 删去空洞修饰词和重复同义句。
                - 保留原意与关键数据，必要时用短列表呈现。
                """.trimIndent(),
                enabled = true,
            ),
        )
    }
}
