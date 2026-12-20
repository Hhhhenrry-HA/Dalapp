package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Each run starts with the same snapshot as its system prompt. Editing another field in
 * a later step may build on a successful save, never on an unseen edit from another screen. */
class UpdateProfileTool(
    initial: ResidentProfile,
    private val replace: suspend (ResidentProfile, ResidentProfile) -> Boolean,
) : AgentTool {
    private var observed = initial
    override val definition get() = DEFINITION

    // Like a saved skill these changes affect future conversations, even in automatic mode.
    override fun requiresApproval(mode: ApprovalMode) = true
    override suspend fun execute(arguments: JsonObject) = prepare(arguments).invoke()

    override suspend fun prepare(arguments: JsonObject): PreparedTool {
        if (arguments.isEmpty() || arguments.any { (key, value) ->
                key !in fields || value !is JsonPrimitive || !value.isString
            }) return PreparedTool(failure("Provide at least one profile field as text."))
        fun text(key: String) = (arguments[key] as? JsonPrimitive)?.content?.ifBlank { "" }
        val name = text(NAME)?.trim()
        if (name != null && !ResidentProfile.validName(name)) {
            return PreparedTool(failure(fields.getValue(NAME)))
        }
        val before = observed
        val next = ResidentProfile(
            name = name ?: before.name,
            identity = text(IDENTITY) ?: before.identity,
            soul = text(SOUL) ?: before.soul,
            user = text(USER) ?: before.user,
        )
        val changes = buildJsonObject {
            if (next.name != before.name) put(NAME, next.name)
            if (next.identity != before.identity) put(IDENTITY, next.identity)
            if (next.soul != before.soul) put(SOUL, next.soul)
            if (next.user != before.user) put(USER, next.user)
        }
        if (changes.isEmpty()) return PreparedTool(failure("The proposed fields already match the profile for this turn."))
        return PreparedTool(changes) {
            if (replace(before, next)) {
                observed = next
                ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, buildJsonObject { put("ok", true) }.toString())
            } else failure("The profile changed during this turn. No changes were saved. Ask the user to review the latest profile.")
        }
    }

    private fun failure(reason: String) = ToolExecutionResult(ToolOutcomeStatus.FAILED, buildJsonObject {
        put("ok", false)
        put("error", reason)
    }.toString())

    companion object {
        const val TOOL_NAME = "update_profile"
        const val NAME = "name"
        const val IDENTITY = "identity"
        const val SOUL = "soul"
        const val USER = "user"
        private val fields = mapOf(
            NAME to "Assistant display name, one nonempty line up to ${ResidentProfile.MAX_NAME_LENGTH} characters.",
            IDENTITY to "Assistant identity or role, separate from the name.",
            SOUL to "Assistant personality and communication style.",
            USER to "The user profile (USER), shared by the user's phone assistants.",
        )
        private val DEFINITION = ToolDefinition(
            name = TOOL_NAME,
            description = "When the user asks to change your name, IDENTITY, SOUL or the USER profile, propose new text for their approval. " +
                "Supply the complete new text of each changed field, preserving unrelated details. Omitted fields stay unchanged; an empty string clears a text field. " +
                "Evolving facts and notes belong in memory files. Returns ok on save, approved=false when the user declines, or error on failure. Saved fields take effect from the next turn.",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    for ((key, hint) in fields) put(key, buildJsonObject { put("type", "string"); put("description", hint) })
                })
                put("additionalProperties", false)
            },
            readOnly = false,
        )
    }
}
