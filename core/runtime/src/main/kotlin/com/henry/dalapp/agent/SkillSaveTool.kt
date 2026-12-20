package com.henry.dalapp.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val SKILL_SAVE_TOOL_NAME = "skill_save"
private val skillIdPattern = Regex("[a-z0-9][a-z0-9_-]{0,63}")
fun isValidSkillId(id: String) = skillIdPattern.matches(id)

/**
 * 从名称或文件名推一个可用标识：保留 ASCII 字母数字，其余折成短横线；
 * 推不出（例如纯中文名）时用 `skill`；与 [taken] 冲突时追加序号。
 */
fun suggestSkillId(source: String, taken: Set<String>): String {
    val slug = source.lowercase()
        .map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }
        .joinToString("")
        .split('-').filter(String::isNotEmpty).joinToString("-")
        .take(48).trimEnd('-')
        .ifEmpty { "skill" }
    return generateSequence(1) { it + 1 }
        .map { n -> if (n == 1) slug else "$slug-$n" }
        .first { it !in taken }
}
class SkillEditException(message: String) : IllegalArgumentException(message)

internal fun SkillDocument.revision(): String =
    "$id\n${SkillMarkdownCodec.format(this)}".toByteArray().sha256()

/** The app supplies the same guarded save used by the manual editor. */
class SkillSaveTool(
    private val repository: MarkdownSkillRepository,
    private val save: suspend (original: SkillDocument?, document: SkillDocument) -> SkillDocument,
) : AgentTool {
    // A skill can change instructions in future conversations, beyond this run's permissions.
    override fun requiresApproval(mode: ApprovalMode): Boolean = true

    private val fields = mapOf(
        "id" to "Stable id, 1–64 lowercase letters, digits, hyphens or underscores, starting with a letter or digit.",
        "name" to "Single-line display name in the user's language.",
        "description" to "One line describing what the skill does and when to use it.",
        "body" to "Complete reusable Markdown instructions without front matter, private records or credentials.",
        "revision" to "Omit when creating. For edits, supply the revision returned by $SKILL_READ_TOOL_NAME for this id.",
    )
    override val definition = ToolDefinition(
        name = SKILL_SAVE_TOOL_NAME,
        description = "Save a reusable workflow in Dalapp's local skill library when the user asks to create or revise a skill. " +
            "New skills start disabled. To edit an enabled skill, read it first and include its revision. " +
            "Returns ok, id, name, created and enabled. On failure returns ok=false and error.",
        parametersSchema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                fields.forEach { (key, explanation) ->
                    put(key, buildJsonObject { put("type", "string"); put("description", explanation) })
                }
            })
            put("required", buildJsonArray { fields.keys.filterNot { it == "revision" }.forEach { add(it) } })
            put("additionalProperties", false)
        },
        readOnly = false,
    )

    override suspend fun execute(arguments: JsonObject): ToolExecutionResult = withContext(Dispatchers.IO) {
        fun string(key: String) = (arguments[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        val id = string("id")
        val name = string("name")
        val description = string("description")
        val body = string("body")
        if (!fields.keys.containsAll(arguments.keys) || !isValidSkillId(id) || name.isBlank() ||
            description.isBlank() || body.isBlank() || listOf(name, description).any { '\n' in it || '\r' in it }) {
            return@withContext failure("Check id, one-line name and description, and nonempty body.")
        }
        val current = repository.readSkill(id)
        if ("revision" in arguments) {
            if (current == null || !current.enabled || current.revision() != string("revision")) {
                return@withContext failure("The skill has changed or is unavailable. Read the enabled skill again before updating it.")
            }
        } else if (current != null) return@withContext failure("This id is already in use. Choose another id for a new skill.")
        val saved = try {
            save(current, SkillDocument(id, name, description, body, enabled = current?.enabled ?: false))
        } catch (e: SkillEditException) {
            return@withContext failure(e.message.orEmpty())
        }
        ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
            put("ok", true)
            put("id", saved.id)
            put("name", saved.name)
            put("created", current == null)
            put("enabled", saved.enabled)
        }.toString())
    }

    private fun failure(reason: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
        put("ok", false)
        put("error", reason)
    }.toString())
}
