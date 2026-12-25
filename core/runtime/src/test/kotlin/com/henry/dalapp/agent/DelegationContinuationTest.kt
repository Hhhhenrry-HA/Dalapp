package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DelegationContinuationTest {
    private val result = DelegationHandoff("job", "owner", "b", "B", "check", "SUCCEEDED", "line 1\n\"line 2\"")

    @Test fun approvalIsSingleUseButAnotherCheckWithTheSameWordsIsAllowed() = runTest {
        val accepted = mutableListOf<DelegationHandoff>()
        val idle = AssistantAvailability.observed(AssistantWork.IDLE, AssistantConnection.LOCAL, hasModel = true)
        val tool = delegationTools(owner = "owner", assistants = { listOf(DelegationTarget("b", "B", ApprovalMode.ASK, Unit, idle)) },
            find = { null }) { item, _, _ -> accepted.add(item) }.single { it.definition.name == DELEGATE_TASK_TOOL }
        fun args(flag: JsonElement? = null) = buildJsonObject {
            put("targetId", "b"); put("title", "lookup"); put("task", "check")
            if (flag != null) put(RESUME_ON_COMPLETION, flag)
        }
        for (bad in listOf(JsonNull, JsonPrimitive("true"), JsonPrimitive(1))) {
            assertEquals(ToolOutcomeStatus.FAILED, tool.execute(args(bad)).status)
        }
        val prepared = tool.prepare(args(JsonPrimitive(true)))
        assertEquals(JsonPrimitive(true), prepared.preview?.get(RESUME_ON_COMPLETION))
        assertTrue(accepted.isEmpty())
        val receipt = AgentJson.parseToJsonElement(prepared().contentJson).jsonObject
        assertEquals(JsonPrimitive(true), receipt[RESUME_ON_COMPLETION])
        assertEquals(ToolOutcomeStatus.FAILED, prepared().status)
        assertTrue(accepted.single().resumeOnCompletion)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tool.execute(args()).status)
        assertFalse(accepted.last().resumeOnCompletion)
        assertNotEquals(accepted.first().id, accepted.last().id)
    }

    @Test fun resultIsAStableRecordAndExtendingHistoryPreservesTheModelPrefix() {
        val event = delegationResultMessage(result)
        assertEquals(MessageRole.NOTICE, event.role)
        assertEquals(delegationResultId(result.id), event.id)
        assertTrue(runCatching { delegationResultMessage(result.copy(status = "APPROVAL")) }.isFailure)
        val initial = listOf(AgentMessage(role = MessageRole.USER, content = "request"),
            AgentMessage(role = MessageRole.ASSISTANT, content = "queued"), event,
            AgentMessage(role = MessageRole.USER, content = "question"))
        val projected = HistoryProjector.projectForModel(initial)
        assertEquals(initial.map { it.id }, projected.map { it.id })
        val row = AgentJson.parseToJsonElement(projected[2].content.substringAfter('\n')).jsonObject
        assertEquals(JsonPrimitive(result.detail), row["detail"])
        assertEquals(JsonPrimitive(result.id), row["id"])
        assertFalse("ownerId" in row)
        val resume = delegationContinuationMessage(listOf(result.id), initial.first())
        val longer = initial + AgentMessage(role = MessageRole.ASSISTANT, content = "answer") + resume
        val next = HistoryProjector.projectForModel(longer)
        assertEquals(projected, next.take(projected.size))
        assertEquals(1, next.count { it.id == event.id })
        assertEquals(resume.id, next.last().id)
        assertEquals(resume, CompactionRange(longer, ModelPreset(name = "test", model = "fake")).pinned.single())
        val marker = AgentMessage(role = MessageRole.CHECKPOINT, content = "compressed",
            compaction = CompactionRecord(100, 50, longer.size, true))
        val after = HistoryProjector.projectForModel(longer + marker)
        assertEquals(listOf(marker.id, resume.id), after.map { it.id })
    }

    @Test fun displayRenameDoesNotChangeAnUnattendedAdmissionButIdentityOrAuthorityDoes() {
        val model = ModelPreset(name = "test", model = "mock", reasoningLevel = ReasoningLevel.OFF)
        val profile = ResidentProfile(name = "A", identity = "researcher")
        fun identity(person: ResidentProfile = profile, main: ModelPreset = model, mode: ApprovalMode = ApprovalMode.ASK) =
            ContinuationIdentity.of(person, main, mode, model)
        assertEquals(identity(), identity(profile.copy(name = "B")))
        assertNotEquals(identity(), identity(profile.copy(identity = "editor")))
        assertNotEquals(identity(), identity(profile.copy(user = "different")))
        assertNotEquals(identity(), identity(main = model.copy(id = "another")))
        assertNotEquals(identity(), identity(main = model.copy(reasoningLevel = ReasoningLevel.HIGH)))
        assertNotEquals(identity(), identity(mode = ApprovalMode.AUTO))
    }

    @Test fun eventFollowsUnconfirmedReceiptsInsteadOfSplittingTheBatch() {
        val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(ToolCall("id", "read", "{}")))
        val event = delegationResultMessage(result)
        val history = HistoryProjector.projectForModel(listOf(batch, event))
        assertEquals(ToolOutcomeStatus.UNCONFIRMED, history[1].toolStatus)
        assertEquals(event.id, history.last().id)
    }
}
