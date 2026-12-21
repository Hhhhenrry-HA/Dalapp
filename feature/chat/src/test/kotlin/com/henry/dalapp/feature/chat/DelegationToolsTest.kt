package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentRunner
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ApprovalRequester
import com.henry.dalapp.agent.AssistantAvailability
import com.henry.dalapp.agent.AssistantConnection
import com.henry.dalapp.agent.AssistantWork
import com.henry.dalapp.agent.DelegationBlock
import com.henry.dalapp.agent.DelegationTarget
import com.henry.dalapp.agent.LlmAdapter
import com.henry.dalapp.agent.LlmChatRequest
import com.henry.dalapp.agent.LlmChatResult
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.RequestLogEntry
import com.henry.dalapp.agent.StreamDraft
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolDefinition
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolRegistry
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.Delegation
import com.henry.dalapp.storage.DelegationStatus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DelegationToolsTest {
    private val caller = assistant("caller")
    private val research = assistant("research")
    private val design = assistant("design")
    private val history = assistant("past").copy(isAssistant = false)
    private val pending = mutableListOf<Delegation>()
    private val tools = delegationTools(
        owner = caller.id,
        assistants = { id -> listOf(caller, research, design, history).filter { id == null || it.id == id }.map {
            val activity = if (pending.any { item -> item.targetId == it.id }) AssistantWork.RUNNING else AssistantWork.IDLE
            it.withAvailability(AssistantAvailability.observed(activity, AssistantConnection.LOCAL, hasModel = true))
        } },
        find = { id -> pending.find { it.id == id } },
        accept = { item, target, task ->
            assertEquals(caller.id, item.ownerId)
            assertEquals(target.id, item.targetId)
            assertEquals("do:${target.id}", task)
            pending.add(item)
        },
    )

    @Test fun callerCompletesAfterBothAcknowledgementsWithoutWaitingForRecipients() = runBlocking {
        val calls = listOf(research, design).map { ToolCall(it.id, DELEGATE_TASK_TOOL, args(it).toString()) }
        val model = object : LlmAdapter {
            override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                val log = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock", statusCode = 200)
                if (request.messages.size == 1) return LlmChatResult("", toolCalls = calls, requestLog = log)
                val receipts = request.messages.filter { it.role == MessageRole.TOOL }
                assertEquals(calls.map { it.id }, receipts.map { it.toolCallId })
                assertTrue(receipts.all { it.toolStatus == ToolOutcomeStatus.SUCCEEDED })
                assertEquals(pending.map { it.id }, receipts.map { fields(it.content).getValue("id").jsonPrimitive.content })
                return LlmChatResult("ack", requestLog = log)
            }
        }
        val produced = AgentRunner(model).run(ModelPreset(name = "test", model = "test"), "",
            listOf(AgentMessage(role = MessageRole.USER, content = "go")), ToolRegistry(tools), ApprovalMode.AUTO,
            object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean = error("unexpected approval")
            })
        assertEquals("ack", produced.last().content)
        assertEquals(listOf(research.id, design.id), pending.map { it.targetId })
        assertTrue(pending.all { it.status == DelegationStatus.QUEUED })
    }

    @Test fun onlyOtherAssistantsCanReceiveWorkAndApprovalDoesNotStartIt() = runBlocking {
        val registry = tools.associateBy { it.definition.name }
        val list = registry.getValue(LIST_ASSISTANTS_TOOL)
        val delegate = registry.getValue(DELEGATE_TASK_TOOL)
        val lookup = registry.getValue(DELEGATION_STATUS_TOOL)
        assertTrue(delegate.requiresApproval(ApprovalMode.ASK))
        assertFalse(list.requiresApproval(ApprovalMode.ASK))
        val rows = fields(list.execute(JsonObject(emptyMap())).contentJson).getValue("assistants").jsonArray
        assertEquals(listOf(research.id, design.id), rows.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        for (target in listOf(caller, history)) assertEquals(ToolOutcomeStatus.FAILED, delegate.execute(args(target)).status)
        val prepared = delegate.prepare(args(research))
        assertEquals(research.id, prepared.preview?.get("targetId")?.jsonPrimitive?.content)
        assertTrue(pending.isEmpty())
        assertEquals(ToolOutcomeStatus.SUCCEEDED, prepared().status)
        assertEquals(ToolOutcomeStatus.FAILED, delegate.execute(args(research)).status)
        val accepted = pending.single()
        val query = buildJsonObject { put("id", accepted.id) }
        pending[0] = accepted.copy(status = DelegationStatus.SUCCEEDED, detail = "result")
        assertEquals("result", fields(lookup.execute(query).contentJson).getValue("detail").jsonPrimitive.content)
        pending[0] = pending.single().copy(ownerId = design.id)
        assertEquals(ToolOutcomeStatus.FAILED, lookup.execute(query).status)
    }

    @Test fun rosterSeparatesActivityFromAvailabilityAndADelegationChecksAgain() = runBlocking {
        var state = AssistantAvailability(AssistantWork.UNKNOWN, AssistantConnection.OFFLINE, DelegationBlock.SERVER_UNREACHABLE)
        val blockedModel = AssistantAvailability.observed(AssistantWork.IDLE, AssistantConnection.ONLINE, hasModel = false)
        val lookups = mutableListOf<String?>()
        val registry = delegationTools(caller.id, assistants = { id ->
            lookups.add(id)
            listOf(research.withAvailability(state), design.withAvailability(blockedModel))
        }, find = { null }, accept = { item, _, _ -> pending.add(item) }).associateBy { it.definition.name }
        val list = registry.getValue(LIST_ASSISTANTS_TOOL)
        val delegate = registry.getValue(DELEGATE_TASK_TOOL)
        val rows = fields(list.execute(JsonObject(emptyMap())).contentJson).getValue("assistants").jsonArray.map { it.jsonObject }
        assertEquals(mapOf("id" to "research", "name" to "research", "activity" to "unknown", "connection" to "offline",
            "can_delegate" to "false", "reason" to "server_unreachable"), rows[0].mapValues { it.value.jsonPrimitive.content })
        assertEquals("idle", rows[1].getValue("activity").jsonPrimitive.content)
        assertEquals("online", rows[1].getValue("connection").jsonPrimitive.content)
        assertEquals("model_unavailable", rows[1].getValue("reason").jsonPrimitive.content)
        assertEquals("model_unavailable", fields(delegate.execute(args(design)).contentJson).getValue("error").jsonPrimitive.content)

        state = AssistantAvailability.observed(AssistantWork.IDLE, AssistantConnection.ONLINE, hasModel = true)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, delegate.execute(args(research)).status)
        assertEquals(listOf(null, design.id, research.id), lookups)
    }

    @Test fun continuationIntentTravelsInTheCommittedToolReceipt() = runBlocking {
        val tool = tools.single { it.definition.name == DELEGATE_TASK_TOOL }
        val arguments = JsonObject(args(research) + (com.henry.dalapp.agent.RESUME_ON_COMPLETION to kotlinx.serialization.json.JsonPrimitive(true)))
        val call = ToolCall("request", DELEGATE_TASK_TOOL, arguments.toString())
        val outcome = tool.execute(arguments)
        val receipt = AgentMessage(role = MessageRole.TOOL, toolName = DELEGATE_TASK_TOOL, toolCallId = call.id,
            toolStatus = outcome.status, content = outcome.contentJson)
        val accepted = checkNotNull(com.henry.dalapp.storage.DelegationReceipt.from(call, receipt))
        assertTrue(accepted.matches(pending.single()))
        assertTrue(accepted.resumeOnCompletion)
    }

    @Test fun continuationWaitsForAllRequestedResultsIncludingFailure() {
        val a = Delegation("a", caller.id, research.id, research.title, "Work A", DelegationStatus.SUCCEEDED)
        val b = Delegation("b", caller.id, design.id, design.title, "Work B", DelegationStatus.APPROVAL)
        val ids = linkedSetOf(a.id, b.id)
        assertEquals(null, settledDelegations(ids, mapOf(a.id to a)))
        assertEquals(null, settledDelegations(ids, mapOf(a.id to a, b.id to b)))
        val failed = b.copy(status = DelegationStatus.INTERRUPTED)
        assertEquals(listOf(a, failed), settledDelegations(ids, mapOf(a.id to a, b.id to failed)))
    }

    private fun fields(raw: String) = AgentJson.parseToJsonElement(raw).jsonObject
    private fun args(target: ConversationSummary) = buildJsonObject {
        put("targetId", target.id); put("title", target.title); put("task", "do:${target.id}")
    }
    private fun ConversationSummary.withAvailability(availability: AssistantAvailability) =
        DelegationTarget(id, title, approvalMode, this, availability)

    private fun assistant(id: String) = ConversationSummary(id, id, null, ReasoningLevel.AUTO,
        ApprovalMode.ASK, 1L, 1L, isAssistant = true)
}
