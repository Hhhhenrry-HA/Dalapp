package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.TokenUsage
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.SshAuthType
import com.henry.dalapp.env.SshEnvironmentConfig
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LastMainInputTest {
    private val question = AgentMessage(role = MessageRole.USER, content = "question")
    private val reply = AgentMessage(role = MessageRole.ASSISTANT, content = "answer", usage = TokenUsage(promptTokens = 190))
    private val preset = ModelPreset(name = "Test", model = "model")
    private val request = LlmChatRequest(preset, "system", listOf(question), conversationId = "chat", reasoningLevel = ReasoningLevel.LOW)
    private val current = request.copy(preset = preset.copy(reasoningLevel = ReasoningLevel.LOW), messages = listOf(question, reply))

    @Test fun matchesTheRequestPlusItsOwnCommittedReply() {
        val sample = requireNotNull(LastMainInput.completed(request, listOf(reply)))
        assertEquals(190, sample.tokensFor(current))
        val translated = current.copy(messages = listOf(question, reply.copy(translation = "translation")))
        assertEquals(190, sample.tokensFor(translated))

        val changedContexts = listOf(
            current.copy(conversationId = "other"),
            current.copy(preset = current.preset.copy(id = "other")),
            current.copy(preset = current.preset.copy(model = "other")),
            current.copy(reasoningLevel = ReasoningLevel.HIGH),
            current.copy(systemPrompt = "changed"),
            current.copy(tools = listOf(ToolDefinition("new", "", buildJsonObject {}))),
            current.copy(messages = listOf(question.copy(content = "edited"), reply)),
            current.copy(messages = listOf(question, reply.copy(id = "replacement"))),
            current.copy(messages = listOf(question, reply, AgentMessage(role = MessageRole.CHECKPOINT))),
            current.copy(messages = listOf(question, reply, AgentMessage(role = MessageRole.TOOL))),
        )
        changedContexts.forEach { assertNull(sample.tokensFor(it)) }
    }

    @Test fun sameWorkspaceLabelAndDirectoryDoNotHideSshConnectionChanges() {
        val ssh = SshEnvironmentConfig(name = "server", host = "dev.example", username = "user",
            remoteRootDir = "/srv", password = "fixture", updatedAt = 100L)
        val sample = checkNotNull(LastMainInput.completed(request, listOf(reply), listOf(ssh)))
        assertEquals(190, sample.tokensFor(current, listOf(ssh.copy(updatedAt = 200L))))
        assertNull(sample.tokensFor(current))
        for (changed in listOf(ssh.copy(host = "other.example"), ssh.copy(port = 2222), ssh.copy(username = "other"),
            ssh.copy(assistantHostKey = "SHA256:changed"), ssh.copy(password = "rotated"), ssh.copy(authType = SshAuthType.PRIVATE_KEY),
            ssh.copy(privateKeyPem = "fixture-key"), ssh.copy(passphrase = "fixture-passphrase"))) {
            assertNull(sample.tokensFor(current, listOf(changed)))
        }
    }

    @Test fun onlyFinalPromptTokensCountAndTheEvidenceMustStillMatch() {
        val call = ToolCall("source", "read", "{}")
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call), usage = TokenUsage(promptTokens = 102))
        val evidence = AgentMessage(role = MessageRole.TOOL, content = "page", toolCallId = call.id, toolStatus = ToolOutcomeStatus.SUCCEEDED)
        val answer = reply.copy(usage = TokenUsage(promptTokens = 190, completionTokens = 50, cachedPromptTokens = 120))
        val beforeReply = request.copy(messages = listOf(question, assistant, evidence))
        val sample = requireNotNull(LastMainInput.completed(beforeReply, listOf(assistant, evidence, answer)))
        assertEquals(190, sample.tokensFor(current.copy(messages = beforeReply.messages + answer)))
        val changed = current.copy(messages = listOf(question, assistant, evidence.copy(content = "other page"), answer))
        assertNull(sample.tokensFor(changed))
    }

    @Test fun acceptsACommittedDeliveryButNotAnIncompleteOrMixedToolBatch() {
        val deliver = ToolCall("delivery", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"answer"}""")
        val another = ToolCall("other", "search", "{}")
        val delivery = reply.copy(content = "", toolCalls = listOf(deliver))
        val delivered = AgentMessage(role = MessageRole.TOOL, toolCallId = deliver.id, toolStatus = ToolOutcomeStatus.SUCCEEDED)
        val searched = AgentMessage(role = MessageRole.TOOL, toolCallId = another.id, toolStatus = ToolOutcomeStatus.SUCCEEDED)
        val produced = listOf(delivery, delivered)
        val sample = requireNotNull(LastMainInput.completed(request, produced))

        assertEquals(190, sample.tokensFor(current.copy(messages = listOf(question) + produced)))
        assertNull(sample.tokensFor(current.copy(messages = listOf(question, delivery))))
        assertNull(LastMainInput.completed(request, listOf(delivery)))
        assertNull(LastMainInput.completed(request, listOf(delivery, delivered.copy(toolStatus = ToolOutcomeStatus.FAILED))))
        assertNull(LastMainInput.completed(request, listOf(delivery.copy(toolCalls = listOf(deliver, another)), delivered, searched)))
    }

    @Test fun doesNotReuseUsageByItselfWithoutAValidMainRequestAndReply() {
        assertNull(LastMainInput.completed(null, listOf(reply)))
        assertNull(LastMainInput.completed(request, listOf(reply.copy(usage = null))))
        assertNull(LastMainInput.completed(request, listOf(reply.copy(usage = TokenUsage(completionTokens = 10)))))
        assertNull(LastMainInput.completed(request, listOf(reply.copy(isStreaming = true))))
    }
}
