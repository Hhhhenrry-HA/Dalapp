package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.CompletionState
import com.henry.dalapp.agent.LlmAdapter
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.env.DalappHostBlocker
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MAX_ADVICE = 300

private const val DEPLOYMENT_PROMPT = """
You review why a Linux server cannot yet host the Dalapp backend, and propose fixes the user can approve.
You have no tools and no SSH access. Dalapp runs each approved action itself, then inspects the server again before installing.

The user message is a JSON object:
- assistantName: your name in Dalapp.
- blockers: installer checks that failed. It may be empty when only disk space or the install path needs attention.
- offered: actions Dalapp can run on this server. Empty means no action applies; explain what the server administrator should check.
- inspection: facts read from the server. "unknown" means the check could not tell.
  - distro, packageManager (apt, dnf or other), init (systemd or other), missingTools (comma-separated).
  - admin: root; sudo_available means sudo is installed but permission to use it without a password is unverified; not_detected.
  - diskStatus, availableMiB, requiredMiB: present when free space is below what the upload and unpacked backend need together.
  - installPathStatus: conflict means files Dalapp did not create occupy its install directory.

What each action does:
- JAVA_17_REQUIRED installs the headless Java 17 runtime with apt or dnf.
- REQUIRED_TOOLS_MISSING installs whichever of unzip, coreutils, findutils and util-linux are missing.
- LINGER_REQUIRED lets services of the current account keep running after it logs out.
Actions run as root or through passwordless sudo. With sudo_available they may fail; say so in advice.
Dalapp never deletes files or replaces an existing installation. For disk space or path conflicts, advise what the administrator can free up or check.

Reply with one JSON object and nothing else:
{"actions": [distinct codes from offered], "advice": "explanation for the user in Simplified Chinese, at most $MAX_ADVICE characters, without shell commands"}
"""
data class DeploymentAdvice(val actions: Set<DalappHostBlocker>, val advice: String)

internal suspend fun suggestHostPreparation(
    llm: LlmAdapter,
    preset: ModelPreset,
    assistantName: String,
    blockers: Set<DalappHostBlocker>,
    offered: Set<DalappHostBlocker>,
    diagnostics: Map<String, String>,
): DeploymentAdvice {
    require((blockers.isNotEmpty() || diagnostics.isNotEmpty()) && blockers.containsAll(offered))
    val data = buildJsonObject {
        put("assistantName", assistantName)
        put("blockers", JsonArray(blockers.map { JsonPrimitive(it.name) }))
        put("offered", JsonArray(offered.map { JsonPrimitive(it.name) }))
        put("inspection", JsonObject(diagnostics.mapValues { JsonPrimitive(it.value) }))
    }
    val answer = llm.streamChat(LlmChatRequest(preset = preset, systemPrompt = DEPLOYMENT_PROMPT.trim(),
        messages = listOf(AgentMessage(role = MessageRole.USER, content = data.toString()))))
    check(answer.completionState == CompletionState.COMPLETE && answer.toolCalls.isEmpty())
    return parseHostPreparation(answer.text, offered)
}

internal fun parseHostPreparation(text: String, offered: Set<DalappHostBlocker>): DeploymentAdvice {
    require(text.length <= 2_048)
    // Many models wrap a requested JSON reply in a Markdown fence. The content is still parsed strictly.
    val body = text.trim().let { if (it.startsWith("```") && it.endsWith("```")) it.substringAfter('\n').removeSuffix("```") else it }
    val plan = Json.parseToJsonElement(body) as? JsonObject ?: error("Expected a deployment proposal")
    require(plan.keys == setOf("actions", "advice"))
    val selected = plan["actions"] as? JsonArray ?: error("Expected an array of deployment actions")
    val advice = plan["advice"] as? JsonPrimitive ?: error("Expected a deployment explanation")
    require(advice.isString && advice.content.isNotBlank() && advice.content.length <= MAX_ADVICE)
    val actions = buildSet {
        for (entry in selected) {
            val value = entry as? JsonPrimitive ?: error("Expected a deployment action")
            require(value.isString)
            val action = offered.singleOrNull { it.name == value.content } ?: error("Action was not offered")
            require(add(action))
        }
    }
    return DeploymentAdvice(actions, advice.content)
}
