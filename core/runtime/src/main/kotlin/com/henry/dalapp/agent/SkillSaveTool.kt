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

/** The preview, local editor and remote receipt all use the same normalized proposal. */
class SkillProposal private constructor(val document: SkillDocument, private val revision: String?) {
    val updating get() = revision != null
    val id get() = document.id
    fun matches(current: SkillDocument?): Boolean = if (updating) {
        current != null && current.enabled && current.revision() == revision
    } else current == null

    companion object {
        fun parse(arguments: JsonObject): SkillProposal? {
            fun text(key: String) = (arguments[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            val id = text("id")?.takeIf(::isValidSkillId) ?: return null
            fun line(key: String) = text(key)?.takeIf { it.isNotEmpty() && '\n' !in it && '\r' !in it }
            val name = line("name") ?: return null
            val description = line("description") ?: return null
            val body = text("body")?.replace("\r\n", "\n")?.takeIf { it.isNotEmpty() } ?: return null
            val revision = if ("revision" in arguments) text("revision") ?: return null else null
            if (arguments.size != (if (revision == null) 4 else 5)) return null
            return SkillProposal(SkillDocument(id, name, description, body, enabled = revision != null), revision)
        }
    }
}

/** The app supplies the same guarded save used by the manual editor. */
class SkillSaveTool(
    private val read: (String) -> SkillDocument?,
    private val save: suspend (original: SkillDocument?, document: SkillDocument) -> SkillDocument,
) : AgentTool {
    // A skill can change instructions in future conversations, beyond this run's permissions.
    override fun requiresApproval(mode: ApprovalMode, arguments: JsonObject?): Boolean = true

    private val fields = mapOf(
        "id" to "Stable id, 1–64 lowercase letters, digits, hyphens or underscores, starting with a letter or digit.",
        "name" to "Single-line display name in the user's language.",
        "description" to "One line describing what the skill does and when to use it.",
        "body" to "Complete reusable Markdown instructions without front matter, private records or credentials.",
        "revision" to "Omit when creating. For edits, supply the revision returned by $SKILL_READ_TOOL_NAME for this id.",
    )
    override val definition = ToolDefinition(
        name = SKILL_SAVE_TOOL_NAME,
        description = "Propose a reusable workflow for the owner's approval in the phone's skill library. " +
            "New skills start disabled and unshared. To edit an available skill, read it first and include its revision. " +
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

    override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

    override suspend fun prepare(arguments: JsonObject): PreparedTool = withContext(Dispatchers.IO) {
        fun invalid(reason: String) = PreparedTool(failure(reason))
        val proposal = SkillProposal.parse(arguments)
            ?: return@withContext invalid("Check id, one-line name and description, and nonempty body.")
        val current = read(proposal.id)
        if (!proposal.matches(current)) {
            return@withContext invalid(if (proposal.updating)
                "The skill has changed or is unavailable. Read the enabled skill again before updating it."
            else "This id is already in use. Choose another id for a new skill.")
        }
        PreparedTool {
            try {
                val saved = save(current, proposal.document)
                ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject {
                    put("ok", true)
                    put("id", saved.id)
                    put("name", saved.name)
                    put("created", current == null)
                    put("enabled", saved.enabled)
                }.toString())
            } catch (e: SkillEditException) {
                failure(e.message.orEmpty())
            }
        }
    }

    private fun failure(reason: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
        put("ok", false)
        put("error", reason)
    }.toString())
}
