package com.henry.dalapp.agent

import kotlinx.serialization.json.*

/** The approval card and the write both refer to this turn's prepared, normalized values. */
class UpdateProfileTool(
    initial: ResidentProfile,
    canEditUser: Boolean = true,
    private val replace: suspend (ResidentProfile, ResidentProfile) -> Boolean,
) : AgentTool {
    private var observed = initial
    private val fields = if (canEditUser) allFields else allFields - USER
    override val definition = ToolDefinition(
        name = TOOL_NAME,
        description = "Propose permanent profile changes for the owner's approval. Your name, IDENTITY and SOUL belong to you across conversations. " +
            "Supply complete replacements for changed fields only. Empty text clears a field other than the name. " +
            "Use memory files for evolving facts and notes. Returns ok on save, approved=false on decline or error on failure. The next turn starts with the saved profile.",
        parametersSchema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                for ((key, hint) in fields) putJsonObject(key) {
                    put("type", "string"); put("description", hint)
                    if (key != NAME) put("maxLength", ResidentProfile.MAX_FIELD_LENGTH)
                }
            })
            put("additionalProperties", false)
        },
        readOnly = false,
    )

    override fun requiresApproval(mode: ApprovalMode) = true
    override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

    override suspend fun prepare(arguments: JsonObject): PreparedTool {
        if (arguments.isEmpty() || arguments.any { (key, value) ->
                key !in fields || value !is JsonPrimitive || !value.isString || value.content.length > ResidentProfile.MAX_FIELD_LENGTH
            }) return PreparedTool(failure("Provide one or more available profile fields as text within the field limits."))
        val before = observed
        fun text(key: String) = (arguments[key] as? JsonPrimitive)?.content?.ifBlank { "" }
        val name = text(NAME)?.trim()
        if (name != null && !ResidentProfile.validEditedName(name, before.name)) return PreparedTool(failure(fields.getValue(NAME)))
        val next = ResidentProfile(name ?: before.name, text(IDENTITY) ?: before.identity,
            text(SOUL) ?: before.soul, text(USER) ?: before.user)
        val changed = buildMap<String, Pair<String, String>> {
            fun field(key: String, old: String, new: String) { if (old != new) put(key, old to new) }
            field(NAME, before.name, next.name)
            field(IDENTITY, before.identity, next.identity)
            field(SOUL, before.soul, next.soul)
            field(USER, before.user, next.user)
        }
        if (changed.isEmpty()) return PreparedTool(failure("The proposed fields already match your profile."))
        val preview = buildJsonObject {
            putJsonObject(BEFORE) { for ((key, values) in changed) put(key, values.first) }
            for ((key, values) in changed) put(key, values.second)
        }
        return PreparedTool(preview) {
            if (replace(before, next)) {
                observed = next
                ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject { put("ok", true) }.toString())
            } else failure("The profile could not be saved.")
        }
    }

    private fun failure(reason: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
        put("ok", false); put("error", reason)
    }.toString())

    companion object {
        const val TOOL_NAME = "update_profile"
        const val BEFORE = "before"
        const val NAME = "name"
        const val IDENTITY = "identity"
        const val SOUL = "soul"
        const val USER = "user"
        private val allFields = mapOf(
            NAME to "Display name, one nonempty line up to ${ResidentProfile.DISPLAY_NAME_UNITS} units. ASCII characters count as one, others as two.",
            IDENTITY to "Your identity or role, separate from your name.",
            SOUL to "Your personality and communication style.",
            USER to "The owner's shared profile (USER). Saved on the phone and synced to authorized devices.",
        )
    }
}
