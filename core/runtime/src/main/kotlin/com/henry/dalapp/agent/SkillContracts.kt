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
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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
            val rawValue = line.substring(colon + 1).trim()
            val value = if (rawValue.startsWith('"') && rawValue.endsWith('"')) {
                runCatching { AgentJson.parseToJsonElement(rawValue).jsonPrimitive.content }.getOrDefault(rawValue)
            } else rawValue.removeSurrounding("'")
            when (key) {
                "name" -> if (value.isNotBlank()) name = value
                "description" -> description = value
                "enabled" -> enabled = value.equals("true", ignoreCase = true)
            }
        }
        return SkillDocument(id = id, name = name, description = description, body = body, enabled = enabled, updatedAt = updatedAt)
    }

    private fun headerValue(text: String): String {
        val value = text.replace("\r\n", "\n").replace('\r', ' ').replace('\n', ' ').trim()
        return if (value.startsWith('"') || value.endsWith('"') || value.startsWith('\'') || value.endsWith('\'')) {
            JsonPrimitive(value).toString()
        } else value
    }

    fun format(skill: SkillDocument): String = buildString {
        append("---\n")
        append("name: ").append(headerValue(skill.name)).append('\n')
        append("description: ").append(headerValue(skill.description)).append('\n')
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
        // Full receipts are still available locally. A new range checkpoint keeps their activation;
        // a legacy checkpoint had no record of archived skills and remains a reset boundary.
        val reset = messages.indexOfLast { it.role == MessageRole.CHECKPOINT && it.compaction == null }
        val slice = messages.subList(reset + 1, messages.size)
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
        StarterSkills.install(rootDir, this)
    }

    private fun fileFor(id: String): File {
        require(id.matches(Regex("[a-z0-9_-]+"))) { "Invalid skill id" }
        val canonicalRoot = rootDir.canonicalFile
        val target = File(canonicalRoot, "$id.md").canonicalFile
        if (target.parentFile != canonicalRoot || target.name != "$id.md") {
            throw SecurityException("Invalid skill path: $id")
        }
        return target
    }

    @Synchronized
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

    @Synchronized
    fun readSkill(id: String): SkillDocument? {
        val file = runCatching { fileFor(id) }.getOrNull() ?: return null
        if (file.nameWithoutExtension != id || !file.isFile) return null
        return SkillMarkdownCodec.parse(file.nameWithoutExtension, file.readText(Charsets.UTF_8), file.lastModified())
    }

    /** Both editors write against the version they read. An absent original means create only. */
    @Synchronized
    fun saveSkill(original: SkillDocument?, skill: SkillDocument): SkillDocument {
        if (original != null) verifyOriginal(original)
        if (original?.id != skill.id && !isValidSkillId(skill.id)) throw SkillEditException("请用小写字母或数字开头，标识可含短横线和下划线，最长 64 个字符。")
        val target = fileFor(skill.id)
        val creating = original?.id != skill.id
        if (creating && target.exists()) throw SkillEditException("这个标识已被使用，请换一个。")
        if (skill.name.isBlank() || skill.body.isBlank()) throw SkillEditException("请填写名称和技能正文。")
        if (skill.name.any { it == '\n' || it == '\r' }) throw SkillEditException("名称只能写一行。")
        val text = SkillMarkdownCodec.format(skill)
        val temp = File.createTempFile(".skill-", ".tmp", rootDir)
        try {
            temp.writeText(text, Charsets.UTF_8)
            if (creating) Files.move(temp.toPath(), target.toPath())
            else Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            if (creating && original != null) {
                try {
                    Files.delete(fileFor(original.id).toPath())
                } catch (error: Exception) {
                    Files.delete(target.toPath())
                    throw error
                }
            }
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
        return SkillMarkdownCodec.parse(skill.id, text, target.lastModified())
    }

    private fun verifyOriginal(original: SkillDocument) {
        if (readSkill(original.id) != original) throw SkillEditException("技能已变更，请重新打开后再试。")
    }

    @Synchronized
    fun deleteSkill(original: SkillDocument) {
        verifyOriginal(original)
        Files.delete(fileFor(original.id).toPath())
    }

    /** 备份恢复用：返回目标文件与规范化后的文件内容，由调用方统一落盘。 */
    fun prepareSave(skill: SkillDocument): Pair<File, String> =
        fileFor(skill.id) to SkillMarkdownCodec.format(skill)

    fun createReadSkillTool(): AgentTool = object : AgentTool {
        override val definition = ToolDefinition(
            name = SKILL_READ_TOOL_NAME,
            description = "Read an enabled skill before applying or revising it. Returns ok, id, name, description, instructions and revision for updates. Unavailable skills return ok=false and an error.",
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
                    put("description", JsonPrimitive(skill.description))
                    put("instructions", JsonPrimitive(skill.body))
                    put("revision", JsonPrimitive(skill.revision()))
                }.toString(),
                summary = "已载入技能「${skill.name}」",
            )
        }
    }
}
