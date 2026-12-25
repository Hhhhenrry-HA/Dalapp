package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.host.*
import com.henry.dalapp.tasks.*
import com.henry.dalapp.parity.checkSequence
import com.henry.dalapp.parity.AfterFailure
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerScheduledExecutionTest {
    @get:Rule val folder = TemporaryFolder()

    private class Fixture(val engine: ServerEngine, val owner: HostRequest) {
        private val listing get() = owner.copy(action = "tasks")
        private var tick = System.currentTimeMillis()
        suspend fun queue(plan: HostTask): HostRun {
            val manual = owner.copy(action = RUN_TASK_NOW, task = plan)
            val previous = engine.request(listing).taskRuns.map { it.id }
            val queued = engine.request(manual).tasks.single { it.id == plan.id }
            assertEquals("STALE", engine.request(manual).error)
            assertEquals(plan.nextAt, queued.nextAt)
            tick = maxOf(tick + 1, checkNotNull(queued.manualAt))
            engine.runDue(tick)
            return engine.request(listing).taskRuns.single { it.id !in previous }
        }

        suspend fun await(run: HostRun, status: String): HostReply {
            val log = owner.copy(action = "taskLog", runId = run.id)
            val journal = withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    var reply = engine.request(log)
                    while (reply.run?.status == "RUNNING") {
                        delay(10)
                        reply = engine.request(log)
                    }
                    reply
                }
            }
            assertEquals(status, journal.run?.status)
            val before = engine.request(listing).taskRuns.map { it.id }
            engine.runDue(tick)
            assertEquals(before, engine.request(listing).taskRuns.map { it.id })
            return journal
        }

        suspend fun plan() = engine.request(listing).tasks.single()
        suspend fun visible() = engine.request(owner.copy(action = "list")).assistants.single().latestTask?.id
        suspend fun create(kind: TaskKind, mode: ApprovalMode = ApprovalMode.ASK): HostTask {
            val plan = HostTask(UUID.randomUUID().toString(), "Report", "Check deployment",
                TaskTiming("2099-01-01T09:00", "UTC", TaskRepeat.DAILY), owner.modelId, mode, kind = kind)
            val request = owner.copy(action = "schedule", task = plan)
            assertEquals("INVALID", engine.request(request.copy(task = plan.copy(baseline = "forged"))).error)
            return engine.request(request).tasks.single()
        }
    }

    private fun scenario(calls: (LlmChatRequest) -> ToolCall?, verify: suspend Fixture.() -> Unit) = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val worker = CoroutineScope(Dispatchers.IO + SupervisorJob(backgroundScope.coroutineContext[Job]))
            val engine = ServerEngine(store, worker, object : LlmAdapter {
                override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
                override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                    assertTrue(request.tools.any { it.name == REPORT_TASK })
                    assertFalse(request.tools.any { it.name == SCHEDULE_TASK || it.name == DELEGATE_TASK_TOOL })
                    val call = calls(request)
                    return LlmChatResult(if (call == null) "Done" else "", toolCalls = listOfNotNull(call),
                        requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"))
                }
            })
            val base = HostRequest("pair", store.config().serverId, UUID.randomUUID().toString())
            assertTrue(engine.request(base).ok)
            val model = ProviderModel(id = "model", modelId = "test")
            val provider = ProviderProfile(id = "owner", name = "Test", models = listOf(model))
            assertTrue(engine.request(base.copy(action = "sync", itemId = provider.id, revision = 1, provider = provider)).ok)
            assertTrue(engine.request(base.copy(action = HOST_COMPACTION_POLICY, revision = 1, compaction = HostCompaction())).ok)
            val owner = base.copy(action = "create", assistantId = UUID.randomUUID().toString(), name = "A", modelId = model.id,
                mode = ApprovalMode.AUTO, modelGrant = HostModelGrant(provider.id, 1))
            assertTrue(engine.request(owner).ok)
            try { Fixture(engine, owner).verify() }
            finally { worker.coroutineContext.job.cancelAndJoin() }
        }
    }

    @Test fun manualChecksPreserveTheCalendarAndOnlySurfaceNewEventsOrProblems() {
        val signals = ConcurrentLinkedQueue(checkSequence)
        scenario({ request ->
            if (request.messages.last().role == MessageRole.TOOL) null else {
                val step = signals.remove()
                val args = buildJsonObject {
                    put("outcome", step.outcome)
                    step.event?.let { put("event", it) }
                }
                ToolCall("report", REPORT_TASK, args.toString())
            }
        }) {
            val initial = create(TaskKind.CHECK)
            var lastVisible: String? = null
            suspend fun once(status: String, baseline: String) {
                val run = queue(plan())
                val journal = await(run, status)
                val saved = plan()
                assertNull(saved.manualAt)
                assertEquals(initial.nextAt, saved.nextAt)
                assertEquals(baseline, saved.baseline)
                if (status == "QUIET") assertFalse(journal.messages.any { it.role == MessageRole.NOTICE && it.isError })
                else lastVisible = run.id
                assertEquals(lastVisible, visible())
            }
            for (step in checkSequence) once(step.expected.name, step.saved)
            assertTrue(signals.isEmpty())
        }
    }

    @Test fun failedScheduledWorkNeedsExplicitConfirmationAfterRepairNotJustClosingText() {
        val attempts = ConcurrentLinkedQueue(AfterFailure.entries)
        scenario({ request ->
            val case = attempts.element()
            val call = when (request.messages.count { it.role == MessageRole.TOOL }) {
                0 -> ToolCall("bad", ToolNames.LS, """{"path":"missing-directory"}""")
                1 -> if (case.repair) ToolCall("repair", ToolNames.LS, """{"path":""}""") else null
                2 -> if (case.report) ToolCall("report", REPORT_TASK, """{"outcome":"completed"}""") else null
                else -> null
            }
            if (call == null) attempts.remove()
            call
        }) {
            create(TaskKind.ASSISTANT)
            for (case in AfterFailure.entries) {
                val journal = await(queue(plan()), case.expected.name)
                val expected = buildList {
                    add(ToolOutcomeStatus.FAILED)
                    if (case.repair) add(ToolOutcomeStatus.SUCCEEDED)
                    if (case.report) add(ToolOutcomeStatus.SUCCEEDED)
                }
                assertEquals(expected, journal.messages.filter { it.role == MessageRole.TOOL }.map { it.toolStatus })
            }
            assertTrue(attempts.isEmpty())
        }
    }

    @Test fun aPausedTaskCanRunOnceWithoutReenablingItsCalendar() = scenario({ null }) {
        val initial = create(TaskKind.ASSISTANT, ApprovalMode.AUTO)
        assertTrue(engine.request(owner.copy(action = "update", revision = 1, name = "Renamed")).ok)
        assertEquals(initial, plan())
        val queued = engine.request(owner.copy(action = RUN_TASK_NOW, task = initial)).tasks.single()
        assertTrue(engine.request(owner.copy(action = "update", revision = 2, mode = ApprovalMode.ASK)).ok)
        val paused = plan()
        assertEquals(ApprovalMode.ASK, paused.mode)
        assertTrue(paused.paused)
        assertNull(paused.dueAt)
        assertEquals("STALE", engine.request(owner.copy(action = RUN_TASK_NOW, task = queued)).error)
        engine.runDue(checkNotNull(queued.manualAt))
        assertTrue(engine.request(owner.copy(action = "tasks")).taskRuns.isEmpty())
        await(queue(paused), "SUCCEEDED")
        assertTrue(plan().paused)
        assertNull(plan().dueAt)
    }

    @Test fun stricterPlanStillAsksAndRejectingTheWriteDoesNotCompleteTheTask() = scenario({ request ->
        if (request.messages.last().role == MessageRole.TOOL) null else
            ToolCall("write", ToolNames.WRITE, """{"path":"report.txt","content":"draft"}""")
    }) {
        val run = queue(create(TaskKind.ASSISTANT, ApprovalMode.ASK))
        await(run, "APPROVAL")
        val pending = checkNotNull(engine.request(owner.copy(action = "run", runId = run.id)).run)
        assertEquals(ToolNames.WRITE, pending.approvalCall?.name)
        assertTrue(engine.request(owner.copy(action = "approve", runId = run.id, approvalId = pending.approvalId, approved = false)).ok)
        val journal = await(run, "FAILED")
        assertNotEquals(ToolOutcomeStatus.SUCCEEDED, journal.messages.single { it.role == MessageRole.TOOL }.toolStatus)
    }
}
