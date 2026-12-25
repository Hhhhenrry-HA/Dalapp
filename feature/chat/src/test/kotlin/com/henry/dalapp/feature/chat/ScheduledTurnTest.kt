package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.parity.checkSequence
import com.henry.dalapp.parity.AfterFailure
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
    private suspend fun ScheduledTurn.signal(status: String, key: String? = null): List<AgentMessage> {
        val args = buildJsonObject {
            put("outcome", status)
            if (key != null) put("event", key)
        }
        val tool = checkNotNull(report)
        val call = com.henry.dalapp.agent.ToolCall("report", tool.definition.name, args.toString())
        val receipt = tool.execute(args)
        return listOf(AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call)),
            AgentMessage(role = MessageRole.TOOL, toolCallId = call.id, toolName = call.name,
                toolStatus = receipt.status, content = receipt.contentJson))
    }

    @Test fun proseAndMalformedSignalsCannotSilenceAFailedCheck() = runBlocking {
        val check = turn("old")
        assertFalse(checkNotNull(check.report).requiresApproval(ApprovalMode.ASK))
        val invalid = listOf(check.signal("matched"), check.signal("clear", "abc"), check.signal("completed"))
        assertTrue(invalid.all { it.last().toolStatus == ToolOutcomeStatus.FAILED })
        check.complete(invalid.flatten(), "No change")
        assertEquals(RunStatus.FAILED, check.result?.status)
        assertNull(check.result?.baseline)
    }

    @Test fun aReportMustHaveItsOwnCommittedReceiptAfterTheFailedBatch() = runBlocking {
        val task = turn(kind = TaskKind.ASSISTANT)
        val failure = AgentMessage(role = MessageRole.TOOL, toolName = "read", toolCallId = "read", toolStatus = ToolOutcomeStatus.FAILED)
        val (batch, accepted) = task.signal("completed")
        val call = batch.toolCalls.single()
        val sameBatch = batch.copy(toolCalls = listOf(com.henry.dalapp.agent.ToolCall("read", "read", "{}"), call))
        for (rows in listOf(
            listOf(sameBatch, failure, accepted),
            listOf(failure, batch),
            listOf(failure, accepted),
            listOf(failure, batch, accepted.copy(toolCallId = "wrong")),
            listOf(failure, batch.copy(isStreaming = true), accepted),
            listOf(failure, batch, accepted.copy(isError = true)),
            listOf(failure, batch.copy(toolCalls = listOf(call.copy(argumentsJson = "{"))), accepted),
        )) {
            task.complete(rows, "Done")
            assertEquals(RunStatus.FAILED, task.result?.status)
        }
    }

    @Test fun sameEventStaysQuietUntilClearButFailuresNeverRearmIt() = runBlocking {
        var saved: String? = null
        for (step in checkSequence) {
            val job = turn(saved)
            val batch = job.signal(step.outcome, step.event)
            assertEquals(ToolOutcomeStatus.SUCCEEDED, batch.last().toolStatus)
            job.complete(batch, "Same visible answer")
            val result = checkNotNull(job.result)
            assertEquals(step.expected, result.status)
            assertEquals(step.expected != RunStatus.QUIET, result.shouldNotify(TaskNotice.ALL))
            assertEquals(step.expected == RunStatus.FAILED, result.shouldNotify(TaskNotice.ERRORS))
            if (step.expected == RunStatus.FAILED) assertNull(result.baseline)
            saved = result.baseline ?: saved
            assertEquals(step.saved, saved)
        }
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
        val reported = completed + task.signal("completed")
        task.complete(reported, "Done")
        assertEquals(RunStatus.SUCCEEDED, task.result?.status)
        task.complete(reported + batch(planReceipt("blocked", "No access")), "Done")
        assertEquals(RunStatus.FAILED, task.result?.status)
        assertEquals("No access", task.result?.detail)
    }

    @Test fun repairedFailureCanCompleteButAnUnknownSideEffectCannot() = runBlocking {
        val task = turn(kind = TaskKind.ASSISTANT)
        val failed = AgentMessage(role = MessageRole.TOOL, toolStatus = ToolOutcomeStatus.FAILED)
        assertFalse(task.shouldYield(task.history))
        assertFalse(task.shouldYield(task.history + failed, pendingWork = true))
        assertTrue(task.shouldYield(task.history + failed, pendingWork = false))
        val fixed = listOf(failed, failed.copy(id = "fixed", toolStatus = ToolOutcomeStatus.SUCCEEDED))
        val report = task.signal("completed")
        assertFalse(task.shouldYield(task.history + fixed + report))
        for (case in AfterFailure.entries) {
            val rows = if (case.repair) fixed else listOf(failed)
            task.complete(if (case.report) rows + report else rows, "Done")
            assertEquals(case.expected, task.result?.status)
        }
        task.complete(report + failed, "Done")
        assertEquals(RunStatus.FAILED, task.result?.status)
        task.complete(listOf(failed.copy(toolStatus = ToolOutcomeStatus.UNCONFIRMED)) + report, "Done")
        assertEquals(RunStatus.INTERRUPTED, task.result?.status)

        val resumed = ScheduledTurn(task.plan, task.runId, preset, task.history + fixed)
        resumed.complete(emptyList(), "Done")
        assertEquals(RunStatus.FAILED, resumed.result?.status)
        resumed.complete(report, "Done")
        assertEquals(RunStatus.SUCCEEDED, resumed.result?.status)
    }
}
