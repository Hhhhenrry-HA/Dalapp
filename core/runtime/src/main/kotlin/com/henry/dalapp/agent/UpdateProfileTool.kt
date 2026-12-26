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
        description = "Propose a lasting change to profile text when the owner wants to change the saved setting. Use memory files for evolving facts and notes. " +
            "Supply complete replacements for changed fields only. Empty text clears a field other than the name. " +
            "The owner reviews the old and new values before any save. Returns ok=true on save, approved=false on decline, or error on failure. The next turn starts with the saved profile.",
        parametersSchema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                for ((key, hint) in fields) putJsonObject(key) {
                    put("type", "string"); put("description", hint)
                    when (key) {
                        NAME -> Unit // The limit is in display units, not string length.
                        GENDER -> put("maxLength", FriendExpression.MAX_GENDER)
                        APPEARANCE -> put("maxLength", FriendExpression.MAX_APPEARANCE)
                        else -> put("maxLength", ResidentProfile.MAX_FIELD_LENGTH)
                    }
                }
            })
            put("additionalProperties", false)
        },
        readOnly = false,
    )

    override fun requiresApproval(mode: ApprovalMode, arguments: JsonObject?) = true
    override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

    override suspend fun prepare(arguments: JsonObject): PreparedTool {
        if (arguments.isEmpty() || arguments.any { (key, value) -> key !in fields || value !is JsonPrimitive || !value.isString }) {
            return PreparedTool(failure("Provide one or more available profile fields as text."))
        }
        val before = observed
        for ((key, value) in arguments) {
            val raw = (value as JsonPrimitive).content
            val valid = when (key) {
                NAME -> raw.length <= ResidentProfile.MAX_FIELD_LENGTH && ResidentProfile.validEditedName(raw, before.name)
                GENDER -> FriendExpression.validGender(raw)
                APPEARANCE -> FriendExpression.validAppearance(raw)
                else -> raw.length <= ResidentProfile.MAX_FIELD_LENGTH
            }
            if (!valid) return PreparedTool(failure("Invalid $key. ${fields.getValue(key)}"))
        }
        fun text(key: String) = (arguments[key] as? JsonPrimitive)?.content?.ifBlank { "" }
        val next = before.copy(
            name = text(NAME)?.trim() ?: before.name,
            identity = text(IDENTITY) ?: before.identity,
            soul = text(SOUL) ?: before.soul,
            user = text(USER) ?: before.user,
            expression = before.expression.copy(
                gender = text(GENDER) ?: before.expression.gender,
                appearance = text(APPEARANCE) ?: before.expression.appearance,
            ),
        )
        val changed = buildMap<String, Pair<String, String>> {
            fun field(key: String, old: String, new: String) { if (old != new) put(key, old to new) }
            field(NAME, before.name, next.name)
            field(IDENTITY, before.identity, next.identity)
            field(SOUL, before.soul, next.soul)
            field(GENDER, before.expression.gender, next.expression.gender)
            field(APPEARANCE, before.expression.appearance, next.expression.appearance)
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
            } else failure("The profile could not be saved. Ask the owner to check the current settings before trying again.")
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
        const val GENDER = "gender"
        const val APPEARANCE = "appearance"
        const val USER = "user"
        private val allFields = mapOf(
            NAME to "Display name, one nonempty line up to ${ResidentProfile.DISPLAY_NAME_UNITS} units. ASCII characters count as one, others as two.",
            IDENTITY to "Your identity or role, separate from your name.",
            SOUL to "Your personality and communication style.",
            GENDER to "How you describe your own gender, on one line.",
            APPEARANCE to "Your stable physical features across scenes, apart from a particular outfit, pose or setting.",
            USER to "The owner's shared profile (USER). Saved on the phone and synced to authorized devices.",
        )
    }
}
