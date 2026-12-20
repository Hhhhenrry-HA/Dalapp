package com.henry.dalapp.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Attribution belongs to the recipient's question, not to the issuer's live profile or permissions. */
@Serializable
data class DelegationSource(
    val delegationId: String,
    val assistantId: String,
    val assistantName: String,
    val device: DelegationDevice,
)

@Serializable
enum class DelegationDevice { PHONE, SERVER }

fun delegationText(title: String, task: String): String = "$title\n\n$task"

const val DELEGATION_HEADER = "[助手委托]"

/** Render only from this question's snapshot. Serialization quotes names even when they contain punctuation. */
fun AgentMessage.modelUserText(): String {
    val source = delegationSource ?: return if (content.trimStart().startsWith(DELEGATION_HEADER)) {
        "[用户原文]\n$content"
    } else content
    val sender = buildJsonObject {
        put("assistant", source.assistantName)
        put("device", source.device.name)
    }
    return "$DELEGATION_HEADER $sender\n$content"
}
