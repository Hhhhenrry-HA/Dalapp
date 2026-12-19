package com.henry.dalapp.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolWorkspace
import com.henry.dalapp.tasks.LIST_TASKS
import com.henry.dalapp.tasks.SCHEDULE_TASK
import com.henry.dalapp.tasks.ScheduledTask
import com.henry.dalapp.tasks.TaskController
import com.henry.dalapp.tasks.scheduleTools
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.henry.dalapp.agent.MarkdownSkillRepository
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.tasks.RunStatus
import com.henry.dalapp.tasks.TaskKind
import com.henry.dalapp.tasks.TaskRepeat
import com.henry.dalapp.tasks.TaskSpec
import com.henry.dalapp.tasks.TaskTiming
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TaskRepositoryTest {
    private lateinit var context: Context
    private lateinit var db: DalappDatabase
    private lateinit var repo: DalappRepository
    private val now = Instant.parse("2026-12-19T00:00:00Z").toEpochMilli()
    private val first = now + 60_000
    private val step = 900_000L
    private val spec = TaskSpec(
        title = "Report", kind = TaskKind.ASSISTANT, instruction = "Summarize notes", presetId = "test-model",
        timing = TaskTiming("2026-12-19T00:01:00", "UTC", TaskRepeat.INTERVAL, minutes = 15),
    )

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, DalappDatabase::class.java).build()
        repo = repository(db)
    }

    @After fun tearDown() = db.close()

    @Test fun earlyManualPreservesScheduleAndLateManualCoalescesMissedOccurrences() = runTest {
        val store = repo.taskStore
        val original = store.save(null, spec, now)
        assertNull(store.claim(original, now))
        val early = store.runNow(original, now)
        assertNotEquals(original.revision, early.revision)
        assertEquals(first, early.nextAt)
        assertRejected { store.runNow(original, now) }
        assertRejected { store.runNow(early, now) }
        val firstRun = checkNotNull(store.claim(early, now))
        val advanced = checkNotNull(store.get(original.id))
        assertEquals(first, advanced.dueAt)
        assertEquals(early.revision, advanced.revision)
        assertRejected { store.delete(advanced) }
        store.finish(firstRun.id, RunStatus.SUCCEEDED, "", now)
        assertRejected { store.save(early, spec, now) }

        val late = first + 3 * step + 1
        val merged = store.runNow(advanced, late)
        val claims = List(4) { async { store.claim(merged, late) } }.awaitAll().filterNotNull()
        val mergedRun = claims.single()
        assertEquals(first + 4 * step, store.get(original.id)?.dueAt)
        assertEquals(merged.revision, store.get(original.id)?.revision)
        store.finish(mergedRun.id, RunStatus.SUCCEEDED, "", late)
        assertNull(store.claim(merged, late + step))
        val current = checkNotNull(store.get(original.id))
        val paused = store.setEnabled(current, false, late)
        assertNotEquals(current.revision, paused.revision)
        assertNull(paused.dueAt)
        assertRejected { store.setEnabled(paused, false, late) }
        assertNull(store.claim(current, late + step))
        val manualWhilePaused = store.runNow(paused, late)
        val independentRun = checkNotNull(store.claim(manualWhilePaused, late))
        store.finish(independentRun.id, RunStatus.SUCCEEDED, "", late)
        assertNull(store.get(original.id)?.dueAt)
    }

    @Test fun registrationFailureDoesNotPublishAnUnreachableVersion() = runTest {
        val store = repo.taskStore
        var orphan: ScheduledTask? = null
        val reject: suspend (ScheduledTask) -> Unit = { orphan = it; error("Queue unavailable") }
        assertRejected { store.save(null, spec, now, reject) }
        assertTrue(store.tasks.first().isEmpty())
        assertNull(store.claim(checkNotNull(orphan), first))
        val original = store.save(null, spec, now)
        assertRejected { store.runNow(original, now, reject) }
        assertNull(store.claim(checkNotNull(orphan), now))
        assertEquals(original, store.get(original.id))
        val paused = store.setEnabled(original, false, now, reject)
        assertRejected { store.setEnabled(paused, true, now, reject) }
        assertEquals(paused, store.get(original.id))
    }

    @Test fun pendingNotificationSurvivesBaselineChangeAndRestartUntilHandled() = runTest {
        val store = repo.taskStore
        val plan = store.save(null, spec.copy(kind = TaskKind.CHECK), now)
        val run = checkNotNull(store.claim(plan, first))
        store.finish(run.id, RunStatus.SUCCEEDED, "event", first, "new", notificationsEnabled = true)
        val reopened = repository(db).taskStore
        assertTrue(reopened.recover(first + 1, notificationsEnabled = true).isEmpty())
        assertEquals("new", reopened.get(plan.id)?.baseline)
        assertNull(reopened.claim(plan, first + 1))
        val pending = reopened.pendingNotices().single()
        assertEquals(run.id, pending.first.id)
        assertEquals(TaskKind.CHECK, pending.second)
        reopened.noticeHandled(run.id)
        assertTrue(reopened.pendingNotices().isEmpty())
        val quiet = checkNotNull(reopened.claim(checkNotNull(reopened.get(plan.id)), first + step))
        reopened.finish(quiet.id, RunStatus.QUIET, "event", first + step, "new", notificationsEnabled = true)
        assertTrue(reopened.pendingNotices().isEmpty())
        val muted = checkNotNull(reopened.claim(checkNotNull(reopened.get(plan.id)), first + 2 * step))
        reopened.finish(muted.id, RunStatus.FAILED, "failed", first + 2 * step, notificationsEnabled = false)
        assertTrue(reopened.pendingNotices().isEmpty())
    }

    @Test fun editsResetOnlyInapplicableBaselinesAndValidateReplacementBeforeCommit() = runTest {
        val store = repo.taskStore
        val task = store.save(null, spec.copy(kind = TaskKind.CHECK), now)
        val firstRun = checkNotNull(store.claim(task, first))
        store.finish(firstRun.id, RunStatus.QUIET, "", first, baseline = "same")
        val advanced = checkNotNull(store.get(task.id))
        val renamed = store.save(advanced, advanced.spec.copy(title = "Renamed"), first)
        assertEquals("same", renamed.baseline)
        val run2 = checkNotNull(store.claim(renamed, first + step))
        store.finish(run2.id, RunStatus.FAILED, "", first + step)
        assertEquals("same", store.get(task.id)?.baseline)
        val afterFailure = checkNotNull(store.get(task.id))
        assertInvalid { store.save(afterFailure, spec.copy(timing = spec.timing.copy(zone = "invalid/zone")), now) }
        assertInvalid { store.save(afterFailure, spec.copy(timing = spec.timing.copy(minutes = 1)), now) }
        assertInvalid { store.save(afterFailure, spec.copy(timing = spec.timing.copy(repeat = TaskRepeat.ONCE)), first) }
        assertInvalid { store.save(afterFailure, spec.copy(instruction = " "), now) }
        assertEquals(afterFailure, store.get(task.id))
        val run3 = checkNotNull(store.claim(afterFailure, first + 2 * step))
        store.finish(run3.id, RunStatus.QUIET, "", first + 2 * step, baseline = "")
        val afterReset = checkNotNull(store.get(task.id))
        assertEquals("", afterReset.baseline)
        val changed = store.save(afterReset, afterReset.spec.copy(instruction = "Different condition"), first + 2 * step)
        assertNotEquals(afterReset.revision, changed.revision)
        assertNull(changed.baseline)
        assertNull(store.claim(afterReset, first + 3 * step))
    }

    @Test fun coldRecoveryDoesNotReviveApprovalOrConsumeAnotherOccurrence() = runTest {
        val beforeRestart = repo.taskStore
        val task = beforeRestart.save(null, spec, now)
        val waiting = checkNotNull(beforeRestart.claim(task, first))
        beforeRestart.approval(waiting.id, waiting = true)
        assertEquals(RunStatus.APPROVAL, beforeRestart.runs.first().single().status)
        val checkpoint = checkNotNull(beforeRestart.get(task.id))
        val reopened = repository(db).taskStore
        reopened.recover(first + step)
        assertEquals(checkpoint, reopened.get(task.id))
        assertNull(reopened.claim(task, first + step))
        assertEquals(RunStatus.INTERRUPTED, reopened.runs.first().single().status)
        reopened.approval(waiting.id, waiting = false)
        reopened.finish(waiting.id, RunStatus.SUCCEEDED, "", first + step, baseline = "late result")
        assertNull(reopened.get(task.id)?.baseline)
        val another = checkNotNull(reopened.claim(checkpoint, first + step))
        reopened.recover(first + 2 * step)
        assertEquals(RunStatus.RUNNING, reopened.runs.first().single { it.id == another.id }.status)
    }

    @Test fun recentHistoryKeepsOlderActiveRunsOutsideTheTerminalLimit() = runTest {
        val store = repo.taskStore
        val longRunPlan = store.save(null, spec, now)
        val oldestActive = checkNotNull(store.claim(longRunPlan, first))
        store.approval(oldestActive.id, waiting = true)
        var plan = store.save(null, spec.copy(kind = TaskKind.REMINDER), now)
        val terminalIds = List(101) { index ->
            val at = first + 1 + index
            val manual = store.runNow(plan, at)
            val run = checkNotNull(store.claim(manual, at))
            store.finish(run.id, RunStatus.SUCCEEDED, "", at)
            plan = checkNotNull(store.get(plan.id))
            run.id
        }
        val history = store.runs.first()
        assertEquals(oldestActive.id, history.single { it.active }.id)
        assertEquals(terminalIds.drop(1).asReversed(), history.filterNot { it.active }.map { it.id })
    }

    @Test fun taskJournalUsesItsOwnConversationAndDoesNotTouchDraftsOrSelection() = runTest {
        val store = repo.taskStore
        val draft = LocalDraft(null, "unsent personal draft", emptyList())
        val personal = repo.saveQuestion(null, question("Personal"), "Personal", "separate-model", ReasoningLevel.AUTO,
            com.henry.dalapp.agent.ApprovalMode.ASK, "phone")
        repo.completeRun(personal)
        repo.preferences.update { it.copy(lastConversationId = personal) }
        repo.saveDraft(draft)
        val task = store.save(null, spec, now)
        val firstRun = checkNotNull(store.claim(task, first))
        val firstQuestion = question("Scheduled input")
        val result = repo.startTaskQuestion(task, firstRun.id, firstQuestion, ReasoningLevel.AUTO, "task-space")
        assertNotEquals(personal, result)
        assertEquals(result, store.get(task.id)?.conversationId)
        assertEquals(result, store.runs.first().single().conversationId)
        assertRejected { repo.startTaskQuestion(task, firstRun.id, question("Duplicate"), ReasoningLevel.AUTO, "task-space") }
        val reply = AgentMessage(role = MessageRole.ASSISTANT, content = "Partial reply")
        repo.checkpointReply(result, reply)
        assertEquals(listOf(result), repo.recoverInterruptedRuns("interrupted"))
        store.finish(firstRun.id, RunStatus.INTERRUPTED, "", first)
        assertEquals(listOf(firstQuestion.id, reply.id), repo.getMessages(result).take(2).map { it.id })

        val current = checkNotNull(store.get(task.id))
        val resultDraft = LocalDraft(result, "result chat draft", emptyList())
        repo.saveDraft(resultDraft)
        val secondRun = checkNotNull(store.claim(current, first + step))
        assertEquals(result, repo.startTaskQuestion(current, secondRun.id, question("Next input"), ReasoningLevel.AUTO, "task-space"))
        assertEquals(setOf(draft, resultDraft), repo.loadDrafts().toSet())
        assertEquals(personal, repo.preferences.current().lastConversationId)
        repo.completeRun(result)
        store.finish(secondRun.id, RunStatus.SUCCEEDED, "", first + step)
        assertEquals(listOf("Scheduled input", "Next input"), repo.getMessages(result).filter { it.role == MessageRole.USER }.map { it.content })

        repo.deleteConversation(result)
        val detached = checkNotNull(store.get(task.id))
        assertNull(detached.conversationId)
        assertTrue(store.runs.first().all { it.conversationId == null })
        val thirdRun = checkNotNull(store.claim(detached, first + 2 * step))
        val replacement = repo.startTaskQuestion(detached, thirdRun.id, question("New inbox"), ReasoningLevel.AUTO, "task-space")
        assertNotEquals(result, replacement)
        repo.completeRun(replacement)
        store.finish(thirdRun.id, RunStatus.SUCCEEDED, "", first + 2 * step)
        store.delete(checkNotNull(store.get(task.id)))
        assertTrue(store.tasks.first().isEmpty())
        assertTrue(store.runs.first().isEmpty())
        assertEquals("New inbox", repo.getMessages(replacement).single().content)
    }

    @Test fun scheduleToolsInheritTheTurnAndShareTheSameApprovalAndMutationRules() = runTest {
        val store = repo.taskStore
        val controller = object : TaskController {
            override val notificationsEnabled = false
            override val tasks = store.tasks
            override val runs = store.runs
            override suspend fun save(original: ScheduledTask?, spec: TaskSpec) = store.save(original, spec, now)
            override suspend fun runNow(original: ScheduledTask) = store.runNow(original, now)
            override suspend fun setEnabled(original: ScheduledTask, enabled: Boolean) = store.setEnabled(original, enabled, now)
            override suspend fun delete(original: ScheduledTask) = store.delete(original)
            override fun stop(runId: String) = error("not a scheduling action")
        }
        val model = ModelPreset(id = "chosen", name = "Test", model = "model")
        fun tools(selected: String, mode: ApprovalMode) = scheduleTools(controller, model, mode, { id ->
            (id ?: selected).takeIf { it in setOf("local", "vps") }?.let { ToolWorkspace(it, it) }
        }) { Instant.ofEpochMilli(now) }.associateBy { it.definition.name }
        val auto = tools("vps", ApprovalMode.AUTO)
        val changes = auto.getValue(SCHEDULE_TASK)
        assertTrue(changes.requiresApproval(ApprovalMode.ASK))
        assertTrue(!changes.requiresApproval(ApprovalMode.AUTO))
        assertTrue(!auto.getValue(LIST_TASKS).requiresApproval(ApprovalMode.ASK))
        val create = buildJsonObject {
            put("action", "create"); put("kind", "assistant"); put("title", "Deploy"); put("instruction", "Deploy and verify")
            put("start", "2026-12-19T00:01"); put("zone", "UTC"); put("repeat", "daily")
        }
        assertEquals(ToolOutcomeStatus.FAILED, tools("revoked", ApprovalMode.AUTO).getValue(SCHEDULE_TASK).execute(create).status)
        val prepared = changes.prepare(create)
        assertTrue(store.tasks.first().isEmpty())
        assertEquals("vps", prepared.preview?.get("workspace")?.jsonPrimitive?.content)
        val created = prepared()
        assertEquals(ToolOutcomeStatus.SUCCEEDED, created.status)
        assertEquals(kotlinx.serialization.json.JsonPrimitive(false), AgentJson.parseToJsonElement(created.contentJson).jsonObject["notificationsEnabled"])
        val plan = store.tasks.first().single()
        assertEquals("vps", plan.spec.workspaceId)
        assertEquals(ApprovalMode.AUTO, plan.spec.approval)
        assertEquals(model.id, plan.spec.presetId)
        val listed = auto.getValue(LIST_TASKS).execute(JsonObject(emptyMap()))
        val item = AgentJson.parseToJsonElement(listed.contentJson).jsonObject.getValue("tasks").jsonArray.single().jsonObject
        assertEquals(plan.id, item.getValue("id").jsonPrimitive.content)
        assertEquals(plan.revision, item.getValue("revision").jsonPrimitive.content)
        val later = tools("local", ApprovalMode.ASK).getValue(SCHEDULE_TASK)
        suspend fun change(action: String, snapshot: ScheduledTask? = null): ToolOutcomeStatus {
            val current = snapshot ?: store.tasks.first().single()
            return later.execute(buildJsonObject {
                put("action", action); put("id", current.id); put("revision", current.revision)
                if (action == "edit") put("title", "Rename")
            }).status
        }
        assertEquals(ToolOutcomeStatus.SUCCEEDED, change("edit"))
        assertEquals(plan.spec.copy(title = "Rename"), store.tasks.first().single().spec)
        assertEquals(ToolOutcomeStatus.FAILED, change("delete", plan))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, change("pause"))
        assertNull(store.tasks.first().single().nextAt)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, change("resume"))
        assertEquals(first, store.tasks.first().single().nextAt)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, change("run_now"))
        assertEquals(now, store.tasks.first().single().dueAt)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, change("delete"))
        assertTrue(store.tasks.first().isEmpty())
    }

    @Test fun onlyADurableCompleteBatchCanCrossWorkerWindows() = runTest {
        val store = repo.taskStore
        val task = store.save(null, spec, now)
        val run = checkNotNull(store.claim(task, first))
        val input = question(spec.instruction)
        val inbox = repo.startTaskQuestion(task, run.id, input, ReasoningLevel.AUTO, "phone")
        val command = ToolCall("cmd", "shell", "{}")
        val calls = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(command))
        repo.commitReply(inbox, calls)
        assertRejected { repo.parkTask(run.id, listOf(input, calls)) }
        val receipt = AgentMessage(role = MessageRole.TOOL, toolName = command.name, toolCallId = command.id,
            toolStatus = ToolOutcomeStatus.SUCCEEDED)
        assertTrue(repo.appendMessage(inbox, receipt))
        val firstWindow = listOf(input, calls, receipt)
        repo.parkTask(run.id, firstWindow)
        val parked = checkNotNull(store.run(run.id))
        val cursor = checkNotNull(parked.cursor)
        assertEquals(RunStatus.CONTINUING, parked.status)
        assertRejected { store.delete(checkNotNull(store.get(task.id))) }
        assertNull(store.claim(checkNotNull(store.get(task.id)), first + step))

        val next = repository(db)
        assertTrue(next.taskStore.recover(first + 1).isEmpty())
        assertTrue(next.recoverInterruptedRuns("lost").isEmpty())
        assertNull(next.taskStore.claimContinuation(task, run.id, "wrong"))
        val claims = List(3) { async { next.taskStore.claimContinuation(task, run.id, cursor) } }.awaitAll()
        assertEquals(run.id, claims.filterNotNull().single().id)
        assertEquals(firstWindow, next.resumeTaskQuestion(run.id, cursor))
        assertRejected { next.resumeTaskQuestion(run.id, cursor) }
        val newCalls = calls.copy(id = UUID.randomUUID().toString())
        val nextReceipt = receipt.copy(id = UUID.randomUUID().toString())
        next.commitReply(inbox, newCalls)
        next.appendMessage(inbox, nextReceipt)
        next.parkTask(run.id, firstWindow + newCalls + nextReceipt)
        val second = checkNotNull(next.taskStore.run(run.id)?.cursor)
        assertNotEquals(cursor, second)
        assertNull(next.taskStore.claimContinuation(task, run.id, cursor))
        assertTrue(next.taskStore.finish(run.id, RunStatus.STOPPED, "", first + 2))
        assertNull(next.taskStore.claimContinuation(task, run.id, second))
        assertEquals(1, next.getMessages(inbox).count { it.role == MessageRole.USER })
    }

    @Test fun uncertainSideEffectCannotBeQueuedAsCompletedWork() = runTest {
        val task = repo.taskStore.save(null, spec, now)
        val run = checkNotNull(repo.taskStore.claim(task, first))
        val input = question(spec.instruction)
        val inbox = repo.startTaskQuestion(task, run.id, input, ReasoningLevel.AUTO, "phone")
        val call = ToolCall("cmd", "shell", "{}")
        val request = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))
        val receipt = AgentMessage(role = MessageRole.TOOL, toolName = call.name, toolCallId = call.id,
            toolStatus = ToolOutcomeStatus.UNCONFIRMED)
        repo.commitReply(inbox, request)
        repo.appendMessage(inbox, receipt)
        assertRejected { repo.parkTask(run.id, listOf(input, request, receipt)) }
        val afterRestart = repository(db)
        assertEquals(run.id, afterRestart.taskStore.recover(first + 1).single().id)
        assertNull(afterRestart.taskStore.run(run.id)?.cursor)
        assertEquals(listOf(inbox), afterRestart.recoverInterruptedRuns("lost"))
        assertNull(afterRestart.taskStore.claim(task, first + step))
    }

    @Test fun backupTransfersTranscriptButDoesNotRestoreItsTaskLink() = runTest {
        val store = repo.taskStore
        val task = store.save(null, spec, now)
        val run = checkNotNull(store.claim(task, first))
        val result = repo.startTaskQuestion(task, run.id, question("Task transcript"), ReasoningLevel.AUTO, "task-space")
        repo.completeRun(result)
        store.finish(run.id, RunStatus.SUCCEEDED, "", first)
        val exported = repo.snapshotForBackup(includeSecrets = false)
        val otherDb = Room.inMemoryDatabaseBuilder(context, DalappDatabase::class.java).build()
        try {
            val other = repository(otherDb)
            other.restoreFromBackup(exported)
            assertEquals("Task transcript", other.getMessages(result).single().content)
            assertTrue(other.taskStore.tasks.first().isEmpty())
            assertTrue(other.taskStore.runs.first().isEmpty())
        } finally {
            otherDb.close()
        }
        val replacement = exported.conversations.single().copy(messages = listOf(question("Imported conversation")))
        repo.restoreFromBackup(exported.copy(conversations = listOf(replacement)))
        val detached = checkNotNull(store.get(task.id))
        assertNull(detached.conversationId)
        assertNull(store.runs.first().single().conversationId)
        val rerun = checkNotNull(store.claim(detached, first + step))
        assertNotEquals(result, repo.startTaskQuestion(detached, rerun.id, question("Next task"), ReasoningLevel.AUTO, "task-space"))
        assertEquals("Imported conversation", repo.getMessages(result).single().content)
    }

    @Test fun taskMigrationPreservesV8ConversationAndCreatesUsableTaskTables() = runTest {
        // Only the v8 conversations parent is touched by the new foreign keys. Exercise the
        // migration against that fixed SQL boundary, not a current database relabelled as v8.
        val sql = db.openHelper.writableDatabase
        sql.execSQL("DROP TABLE task_runs")
        sql.execSQL("DROP TABLE scheduled_tasks")
        sql.execSQL("DROP TABLE conversations")
        sql.execSQL("""CREATE TABLE conversations (
            id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, presetId TEXT, reasoningLevel TEXT NOT NULL,
            approvalMode TEXT NOT NULL, workspacePath TEXT NOT NULL, pinned INTEGER NOT NULL,
            createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL)""")
        sql.execSQL("""INSERT INTO conversations
            (id,title,presetId,reasoningLevel,approvalMode,workspacePath,pinned,createdAt,updatedAt)
            VALUES ('legacy','Legacy title',NULL,'AUTO','ASK','phone',0,12,34)""")
        DalappDatabase.scheduledTaskMigration.migrate(sql)
        assertEquals("Legacy title", repo.getConversation("legacy")?.title)
        assertTrue(repo.taskStore.tasks.first().isEmpty())
        val plan = repo.taskStore.save(null, spec, now)
        val run = checkNotNull(repo.taskStore.claim(plan, first))
        val inbox = repo.startTaskQuestion(plan, run.id, question("First scheduled turn"), ReasoningLevel.AUTO, "phone")
        repo.completeRun(inbox)
        repo.taskStore.finish(run.id, RunStatus.SUCCEEDED, "", first)
        repo.taskStore.delete(checkNotNull(repo.taskStore.get(plan.id)))
        assertTrue(repo.taskStore.runs.first().isEmpty())
        assertEquals("First scheduled turn", repo.getMessages(inbox).single().content)
    }

    private fun question(text: String) = AgentMessage(role = MessageRole.USER, content = text)

    private fun repository(database: DalappDatabase): DalappRepository {
        val root = context.cacheDir.resolve("tasks-${UUID.randomUUID()}")
        return DalappRepository(database, MarkdownMemoryRepository(root.resolve("memory"), database.memoryDao()),
            MarkdownSkillRepository(root.resolve("skills")), AppPreferencesStore(context), AttachmentStore(root.resolve("attachments")))
    }

    private suspend fun assertRejected(action: suspend () -> Any?) {
        assertTrue(runCatching { action() }.exceptionOrNull() is IllegalStateException)
    }

    private suspend fun assertInvalid(action: suspend () -> Any?) {
        assertTrue(runCatching { action() }.exceptionOrNull() is IllegalArgumentException)
    }
}
