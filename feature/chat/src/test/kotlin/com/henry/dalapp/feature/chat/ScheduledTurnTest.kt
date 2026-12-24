package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.tasks.ScheduledTask
import com.henry.dalapp.tasks.TaskKind
import com.henry.dalapp.tasks.TaskNotice
import com.henry.dalapp.tasks.TaskSpec
import com.henry.dalapp.tasks.TaskTiming
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class ScheduledTurnTest {
    private val preset = ModelPreset(id = "model", name = "Test", model = "test")
    private val spec = TaskSpec("Monitor", TaskKind.CHECK, "Check deployment", TaskTiming("2026-12-20T08:00", "UTC"),
        preset.id, "server", ApprovalMode.AUTO)
    private fun turn(previous: String? = null, kind: TaskKind = TaskKind.CHECK) = ScheduledTurn(
        ScheduledTask("id", "version", spec.copy(kind = kind), null, baseline = previous), "run", preset,
        windowEnding = { true },
    )
    private suspend fun ScheduledTurn.signal(status: String, key: String? = null) = checkNotNull(report).execute(buildJsonObject {
        put("outcome", status)
        if (key != null) put("event", key)
    }).status

    @Test fun proseAndMalformedSignalsCannotSilenceAFailedCheck() = runBlocking {
        val check = turn("old")
        assertFalse(checkNotNull(check.report).requiresApproval(ApprovalMode.ASK))
        assertEquals(ToolOutcomeStatus.FAILED, check.signal("matched"))
        assertEquals(ToolOutcomeStatus.FAILED, check.signal("clear", "abc"))
        assertEquals(ToolOutcomeStatus.FAILED, check.signal("completed"))
        check.complete(emptyList(), "No change")
        assertEquals(RunStatus.FAILED, check.result?.status)
        assertNull(check.result?.baseline)
    }

    @Test fun sameEventStaysQuietUntilClearButFailuresNeverRearmIt() = runBlocking {
        suspend fun evaluate(previous: String?, status: String, key: String? = null) = turn(previous).let { check ->
            assertEquals(ToolOutcomeStatus.SUCCEEDED, check.signal(status, key))
            check.complete(emptyList(), "Same visible answer")
            checkNotNull(check.result)
        }
        val first = evaluate(null, "matched", "build-12")
        assertTrue(first.shouldNotify(TaskNotice.ALL))
        val repeat = evaluate(first.baseline, "matched", "build-12")
        assertFalse(repeat.shouldNotify(TaskNotice.ALL))
        val failure = evaluate(repeat.baseline, "failed")
        assertTrue(failure.shouldNotify(TaskNotice.ERRORS))
        assertNull(failure.baseline)
        val cleared = evaluate(repeat.baseline, "clear")
        assertFalse(cleared.shouldNotify(TaskNotice.ALL))
        assertTrue(evaluate(cleared.baseline, "matched", "build-12").shouldNotify(TaskNotice.ALL))
    }

    @Test fun aCheckedGoalCannotLoseItsReviewOrHandoffAtTheWindowBoundary() {
        for (status in listOf("active", "waiting", "blocked")) {
            val task = turn(kind = TaskKind.ASSISTANT)
            val reason = if (status == "active") null else "Missing region"
            val receipt = planReceipt(status, reason)
            val call = com.henry.dalapp.agent.ToolCall(checkNotNull(receipt.toolCallId), checkNotNull(receipt.toolName), receipt.content)
            val batch = listOf(AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call)), receipt)
            assertFalse(task.shouldYield(task.history + batch))
            if (reason != null) {
                task.complete(batch, "A closing reply")
                assertEquals(RunStatus.FAILED, task.result?.status)
                assertEquals(reason, task.result?.detail)
                task.complete(batch + AgentMessage(role = MessageRole.TOOL, toolStatus = ToolOutcomeStatus.UNCONFIRMED), "")
                assertEquals(RunStatus.INTERRUPTED, task.result?.status)
            }
        }
    }

    @Test fun aCheckedAssistantTaskNeedsAResultAndHandoffOverridesAnEarlierSuccess() = runBlocking {
        val task = turn(kind = TaskKind.ASSISTANT)
        fun batch(receipt: AgentMessage): List<AgentMessage> {
            val call = com.henry.dalapp.agent.ToolCall(checkNotNull(receipt.toolCallId), checkNotNull(receipt.toolName), receipt.content)
            return listOf(AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call)), receipt)
        }
        val completed = batch(planReceipt("completed"))
        assertTrue(task.shouldYield(task.history + completed))
        task.complete(completed, "Done")
        assertEquals(RunStatus.FAILED, task.result?.status)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, task.signal("completed"))
        task.complete(completed, "Done")
        assertEquals(RunStatus.SUCCEEDED, task.result?.status)
        task.complete(completed + batch(planReceipt("blocked", "No access")), "Done")
        assertEquals(RunStatus.FAILED, task.result?.status)
        assertEquals("No access", task.result?.detail)
    }

    @Test fun repairedFailureCanCompleteButAnUnknownSideEffectCannot() = runBlocking {
        val task = turn(kind = TaskKind.ASSISTANT)
        val failed = AgentMessage(role = MessageRole.TOOL, toolStatus = ToolOutcomeStatus.FAILED)
        assertFalse(task.shouldYield(task.history))
        assertFalse(task.shouldYield(task.history + failed, pendingWork = true))
        assertTrue(task.shouldYield(task.history + failed, pendingWork = false))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, task.signal("completed"))
        assertFalse(task.shouldYield(task.history + failed))
        task.complete(listOf(failed, failed.copy(toolStatus = ToolOutcomeStatus.SUCCEEDED)), "Done")
        assertEquals(RunStatus.SUCCEEDED, task.result?.status)
        task.complete(listOf(failed.copy(toolStatus = ToolOutcomeStatus.UNCONFIRMED)), "Done")
        assertEquals(RunStatus.INTERRUPTED, task.result?.status)
    }
}
