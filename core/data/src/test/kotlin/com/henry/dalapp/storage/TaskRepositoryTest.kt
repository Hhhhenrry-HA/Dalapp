package com.henry.dalapp.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolWorkspace
import com.henry.dalapp.env.CommandSession
import com.henry.dalapp.env.PreparedCommand
import com.henry.dalapp.env.SHELL_OUTPUT
import com.henry.dalapp.env.ShellExecResult
import com.henry.dalapp.env.ShellExecutionPort
import com.henry.dalapp.env.ToolNames
import com.henry.dalapp.env.createCommandTools
import com.henry.dalapp.env.SshEnvironmentConfig
import com.henry.dalapp.tasks.TaskTargetIssue
import com.henry.dalapp.tasks.TaskTargetUnavailable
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
import kotlinx.coroutines.flow.flowOf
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
    private lateinit var db: LocalDatabases
    private lateinit var repo: DalappRepository
    private val now = Instant.parse("2026-12-19T00:00:00Z").toEpochMilli()
    private val first = now + 60_000
    private val step = 900_000L
    private lateinit var ownerId: String
    private val spec get() = TaskSpec(
        title = "Report", kind = TaskKind.ASSISTANT, instruction = "Summarize notes", presetId = "test-model",
        timing = TaskTiming("2026-12-19T00:01:00", "UTC", TaskRepeat.INTERVAL, minutes = 15),
        assistantId = ownerId,
    )

    @Before fun setUp() = runTest {
        context = ApplicationProvider.getApplicationContext()
        db = memoryDatabases(context)
        repo = repository(db)
        ownerId = repo.ensureAssistant()
    }

    @After fun tearDown() = db.close()

    private fun taskDevice(owners: Set<String>) = SshEnvironmentConfig(
        id = "vps", name = "VPS", host = "server.invalid", username = "user",
        assistantHostKey = "SHA256:${"A".repeat(43)}", assistantIds = owners,
    )

    @Test fun modelPlansNeedALocalOwnerAndItsOwnDeviceGrant() = runTest {
        val store = repo.taskStore
        val dbSsh = db.services.sshEnvironmentDao()
        val other = repo.createAssistant("Other")
        val remote = spec.copy(workspaceId = "vps")
        suspend fun reject(issue: TaskTargetIssue, action: suspend () -> Unit) {
            assertEquals(issue, (runCatching { action() }.exceptionOrNull() as? TaskTargetUnavailable)?.issue)
        }
        reject(TaskTargetIssue.ASSISTANT_MISSING) { store.save(null, spec.copy(assistantId = null), now) }
        reject(TaskTargetIssue.ASSISTANT_MISSING) { store.save(null, spec.copy(assistantId = "missing"), now) }
        reject(TaskTargetIssue.DEVICE_MISSING) { store.save(null, remote, now) }
        dbSsh.upsert(taskDevice(setOf(other)).toEntity())
        reject(TaskTargetIssue.DEVICE_NOT_AUTHORIZED) { store.save(null, remote, now) }
        assertTrue(store.tasks.first().isEmpty())

        dbSsh.upsert(taskDevice(setOf(ownerId)).toEntity())
        val plan = store.save(null, remote, now)
        reject(TaskTargetIssue.DEVICE_NOT_AUTHORIZED) { store.save(plan, remote.copy(assistantId = other), now) }
        assertEquals(plan, store.get(plan.id))

        dbSsh.upsert(taskDevice(setOf(other)).toEntity())
        reject(TaskTargetIssue.DEVICE_NOT_AUTHORIZED) { store.runNow(plan, now) }
        val paused = store.setEnabled(plan, false, now)
        reject(TaskTargetIssue.DEVICE_NOT_AUTHORIZED) { store.setEnabled(paused, true, now) }
        assertEquals(paused, store.get(plan.id))
        val reminder = store.save(null, spec.copy(kind = TaskKind.REMINDER, presetId = null, assistantId = null), now)
        assertNull(reminder.spec.assistantId)
    }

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

    @Test fun inboxDraftsPreserveTextAndMentionsAndOnlyReadSelectedOwners() = runTest {
        val group = repo.groups.create(GroupProfile("Team", listOf(GroupMember(ownerId, "Owner", "Phone"))))
        val host = HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString())
        val unlisted = host.copy(assistant = UUID.randomUUID().toString())
        val ownerDraft = "  first line\nsecond line  "
        repo.saveDraft(LocalDraft(ownerId, ownerDraft, emptyList()))
        repo.groups.saveDraft(group, GroupDraft(everyone = true))
        HostedDraftStore(context, host).save(HostedDraft(text = "unsent", sending = "pending"))
        HostedDraftStore(context, unlisted).save(HostedDraft(text = "private"))
        val drafts = repo.observeInboxDrafts(context, flowOf(setOf(host)))
        assertEquals(mapOf(ownerId to InboxDraft(ownerDraft, false),
            "group:$group" to InboxDraft("", false, true), host.key to InboxDraft("unsent", false)), drafts.first())
        repo.groups.saveDraft(group, GroupDraft(replyTo = "reply only"))
        assertTrue("group:$group" !in drafts.first())
    }

    @Test fun historicalTaskReceiptsUseTheClaimedOwnerAndNotTheCurrentPlan() = runTest {
        val store = repo.taskStore
        val other = repo.createAssistant("Replacement")
        val plan = store.save(null, spec, now)
        val run = checkNotNull(store.claim(plan, first))
        assertTrue(store.observeInboxTaskReceipts().first().isEmpty())
        val journal = repo.startTaskQuestion(plan, run.id, question("scheduled question"), ReasoningLevel.AUTO)
        repo.completeRun(journal)
        assertTrue(store.finish(run.id, RunStatus.SUCCEEDED, "original result", first))
        store.save(checkNotNull(store.get(plan.id)), spec.copy(assistantId = other), first)

        val receipt = store.observeInboxTaskReceipts().first().single()
        assertEquals(run.id, receipt.runId)
        assertEquals(journal, receipt.journalId)
        assertEquals(ownerId, receipt.originatingAssistantId)
        assertEquals(ownerId, receipt.assistantId)
        assertEquals(TaskKind.ASSISTANT, receipt.kind)
        assertTrue(repo.getMessages(ownerId).isEmpty())
        repo.deleteConversation(ownerId)
        val retired = store.observeInboxTaskReceipts().first().single()
        assertNull(retired.assistantId)
        assertEquals(ownerId, retired.originatingAssistantId)
    }

    @Test fun reminderRemainsAReceiptWithoutNotificationOrAssistantAndAfterEditingThePlan() = runTest {
        val store = repo.taskStore
        val plan = store.save(null, spec.copy(kind = TaskKind.REMINDER, assistantId = null), now)
        val run = checkNotNull(store.claim(plan, first))
        assertTrue(store.finish(run.id, RunStatus.SUCCEEDED, "reminder content", first, notificationsEnabled = true))
        assertEquals(run.id, store.pendingNotices().single().first.id)
        store.noticeHandled(run.id)
        store.save(checkNotNull(store.get(plan.id)), spec, first)

        val receipt = store.observeInboxTaskReceipts().first().single()
        assertEquals(run.id, receipt.runId)
        assertTrue(receipt.isReminder)
        assertEquals("reminder content", receipt.detail)
        assertNull(receipt.assistantId)
        assertNull(receipt.originatingAssistantId)
        assertNull(receipt.journalId)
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
        store.finish(run2.id, RunStatus.FAILED, "", first + step, baseline = "unverified")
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
        val ownerHistory = store.runNow(store.save(null, spec, now), now)
        val originalRun = checkNotNull(store.claim(ownerHistory, now))
        val oldJournal = repo.startTaskQuestion(ownerHistory, originalRun.id, question("Previous owner"), ReasoningLevel.AUTO)
        repo.completeRun(oldJournal)
        store.finish(originalRun.id, RunStatus.SUCCEEDED, "", now)
        val reassigned = checkNotNull(store.get(ownerHistory.id))
        store.save(reassigned, spec.copy(assistantId = repo.createAssistant("Successor")), now)
        assertEquals(oldJournal, store.run(originalRun.id)?.conversationId)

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
        assertNull(store.run(originalRun.id))
        assertNull(repo.getConversation(oldJournal))
        store.finish(oldestActive.id, RunStatus.FAILED, "finished later", first + 102)
        assertEquals(oldestActive.id, store.observeInboxTaskReceipts().first().first().runId)
    }

    @Test fun taskJournalUsesItsOwnConversationAndDoesNotTouchDraftsOrSelection() = runTest {
        val store = repo.taskStore
        val personal = repo.createAssistant("Personal")
        val draft = LocalDraft(personal, "unsent personal draft", emptyList())
        repo.saveQuestion(personal, question("Personal"), "separate-model")
        repo.completeRun(personal)
        repo.preferences.update { it.copy(lastConversationId = personal) }
        repo.saveDraft(draft)
        val task = store.save(null, spec, now)
        val firstRun = checkNotNull(store.claim(task, first))
        val firstQuestion = question("Scheduled input")
        val result = repo.startTaskQuestion(task, firstRun.id, firstQuestion, ReasoningLevel.AUTO)
        assertNotEquals(personal, result)
        assertEquals(result, store.get(task.id)?.conversationId)
        assertEquals(result, store.runs.first().single().conversationId)
        assertTrue(repo.observeConversations().first().none { it.id == result })
        assertEquals(false, repo.observeTaskJournal(result).first()?.isAssistant)
        assertNull(repo.observeTaskJournal(personal).first())
        assertTrue(repo.searchMessages(firstQuestion.content).isEmpty())
        assertRejected { repo.deleteConversation(result) }
        assertRejected { repo.deleteTaskJournal(result) }
        assertRejected { repo.deleteTaskJournal(personal) }
        assertRejected { repo.startTaskQuestion(task, firstRun.id, question("Duplicate"), ReasoningLevel.AUTO) }
        val reply = AgentMessage(role = MessageRole.ASSISTANT, content = "Partial reply")
        repo.checkpointReply(result, reply)
        assertEquals(listOf(result), repo.recoverInterruptedRuns("interrupted"))
        store.finish(firstRun.id, RunStatus.INTERRUPTED, "", first)
        assertEquals(listOf(firstQuestion.id, reply.id), repo.getMessages(result).take(2).map { it.id })

        val current = checkNotNull(store.get(task.id))
        repo.saveDraft(LocalDraft(result, "not an editable chat", emptyList()))
        val secondRun = checkNotNull(store.claim(current, first + step))
        assertEquals(result, repo.startTaskQuestion(current, secondRun.id, question("Next input"), ReasoningLevel.AUTO))
        assertEquals(listOf(draft), repo.loadDrafts())
        assertEquals(personal, repo.preferences.current().lastConversationId)
        repo.completeRun(result)
        store.finish(secondRun.id, RunStatus.SUCCEEDED, "", first + step)
        assertEquals(listOf("Scheduled input", "Next input"), repo.getMessages(result).filter { it.role == MessageRole.USER }.map { it.content })

        repo.deleteTaskJournal(result)
        val detached = checkNotNull(store.get(task.id))
        assertNull(detached.conversationId)
        assertTrue(store.runs.first().all { it.conversationId == null })
        val thirdRun = checkNotNull(store.claim(detached, first + 2 * step))
        val replacement = repo.startTaskQuestion(detached, thirdRun.id, question("New inbox"), ReasoningLevel.AUTO)
        assertNotEquals(result, replacement)
        repo.completeRun(replacement)
        store.finish(thirdRun.id, RunStatus.SUCCEEDED, "", first + 2 * step)
        store.delete(checkNotNull(store.get(task.id)))
        assertTrue(store.tasks.first().isEmpty())
        assertTrue(store.runs.first().isEmpty())
        assertTrue(repo.getMessages(replacement).isEmpty())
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
        db.services.sshEnvironmentDao().upsert(taskDevice(setOf(ownerId)).toEntity())
        fun tools(selected: String, mode: ApprovalMode) = scheduleTools(controller, model, mode, { id ->
            (id ?: selected).takeIf { it in setOf("local", "vps") }?.let { ToolWorkspace(it, it) }
        }, ownerId) { Instant.ofEpochMilli(now) }.associateBy { it.definition.name }
        repo.updateConversation(ownerId) { it.copy(approvalMode = ApprovalMode.AUTO) }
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
        assertEquals(plan.spec.copy(title = "Rename", approval = ApprovalMode.ASK), store.tasks.first().single().spec)
        assertEquals(ToolOutcomeStatus.FAILED, change("delete", plan))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, change("pause"))
        assertNull(store.tasks.first().single().nextAt)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, change("resume"))
        assertEquals(first, store.tasks.first().single().nextAt)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, change("run_now"))
        assertEquals(now, store.tasks.first().single().dueAt)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, change("delete"))
        assertTrue(store.tasks.first().isEmpty())

        // The phone controller exposes every assistant's plans, unlike the per-lane server store.
        val foreign = store.save(null, spec.copy(assistantId = repo.createAssistant("Other")), now)
        val own = auto.getValue(LIST_TASKS).execute(JsonObject(emptyMap()))
        assertTrue(AgentJson.parseToJsonElement(own.contentJson).jsonObject.getValue("tasks").jsonArray.isEmpty())
        assertEquals(ToolOutcomeStatus.FAILED, change("delete", foreign))
        assertEquals(foreign, store.get(foreign.id))
    }

    @Test fun changingOwnerApprovalInvalidatesManualAndParkedWorkAndNeverWidensPlans() = runTest {
        val store = repo.taskStore
        val automatic = spec.copy(approval = ApprovalMode.AUTO)
        val denied = runCatching { store.save(null, automatic, now) }.exceptionOrNull()
        assertEquals(TaskTargetIssue.APPROVAL_CHANGED, (denied as? TaskTargetUnavailable)?.issue)
        repo.updateConversation(ownerId) { it.copy(approvalMode = ApprovalMode.AUTO) }
        val task = store.save(null, automatic, now)
        val other = store.save(null, spec, now)
        val queued = store.runNow(other, now)
        val run = checkNotNull(store.claim(task, first))
        val input = question(spec.instruction)
        val journal = repo.startTaskQuestion(task, run.id, input, ReasoningLevel.AUTO)
        val call = ToolCall("read", "read_file", "{}")
        val calls = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))
        val receipt = AgentMessage(role = MessageRole.TOOL, toolCallId = call.id, toolName = call.name, toolStatus = ToolOutcomeStatus.SUCCEEDED)
        repo.commitReply(journal, calls)
        repo.appendMessage(journal, receipt)
        repo.parkTask(run.id, listOf(input, calls, receipt))
        val cursor = checkNotNull(store.run(run.id)?.cursor)
        repo.updateConversation(ownerId) { it.copy(approvalMode = ApprovalMode.ASK) }
        assertEquals(RunStatus.STOPPED, store.run(run.id)?.status)
        assertNull(store.claimContinuation(task, run.id, cursor))
        assertNull(store.claim(queued, first))
        assertTrue(store.tasks.first().all { it.dueAt == null && it.spec.approval == ApprovalMode.ASK })
        repo.updateConversation(ownerId) { it.copy(approvalMode = ApprovalMode.AUTO) }
        val resumed = store.setEnabled(checkNotNull(store.get(task.id)), true, now)
        assertEquals(ApprovalMode.ASK, resumed.spec.approval)
        assertEquals(automatic.presetId, resumed.spec.presetId)
        repo.updateConversation(ownerId) { it.copy(title = "Renamed") }
        assertEquals(resumed, store.get(task.id))
    }

    @Test fun onlyADurableCompleteBatchCanCrossWorkerWindows() = runTest {
        val store = repo.taskStore
        val task = store.save(null, spec, now)
        val run = checkNotNull(store.claim(task, first))
        val input = question(spec.instruction)
        val inbox = repo.startTaskQuestion(task, run.id, input, ReasoningLevel.AUTO)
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

    @Test fun onlyThePairedConfirmedStoppedOutputCanContinue() = runTest {
        val task = repo.taskStore.save(null, spec, now)
        val run = checkNotNull(repo.taskStore.claim(task, first))
        val input = question(spec.instruction)
        val inbox = repo.startTaskQuestion(task, run.id, input, ReasoningLevel.AUTO)
        val request = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(ToolCall("out", SHELL_OUTPUT, "{}")))
        val receipt = AgentMessage(role = MessageRole.TOOL, toolName = SHELL_OUTPUT, toolCallId = "out",
            toolStatus = ToolOutcomeStatus.STOPPED, content = """{"command_id":"cmd","state":"stopped","terminationConfirmed":true,"outputRead":true}""")
        repo.commitReply(inbox, request)
        val turn = listOf(input, request, receipt)
        repo.appendMessage(inbox, receipt)
        repo.parkTask(run.id, turn)
        val cursor = checkNotNull(repo.taskStore.run(run.id)?.cursor)
        checkNotNull(repo.taskStore.claimContinuation(task, run.id, cursor))
        assertEquals(turn, repo.resumeTaskQuestion(run.id, cursor))
        val second = request.copy(id = UUID.randomUUID().toString())
        val extra = receipt.copy(id = UUID.randomUUID().toString(),
            content = """{"command_id":"cmd","state":"stopped","terminationConfirmed":false,"outputRead":true}""")
        repo.commitReply(inbox, second)
        assertTrue(repo.appendMessage(inbox, extra))
        assertRejected { repo.parkTask(run.id, turn + second + extra) }
    }

    @Test fun commandOutputSurvivesWorkerReplacementAndIsNeverReexecuted() = runTest {
        val fixture = parkOutput()
        val next = repository(db, fixture.root)
        assertTrue(next.taskStore.recover(first + 1).isEmpty())
        checkNotNull(next.taskStore.claimContinuation(fixture.task, fixture.runId, fixture.cursor))
        CommandSession().use { resumed ->
            val history = next.resumeTaskQuestion(fixture.runId, fixture.cursor, resumed)
            val tools = createCommandTools(noLaunch, resumed, "vps").associateBy { it.definition.name }
            val args = buildJsonObject { put("command_id", fixture.command); put("offset", 24000); put("limit_bytes", 6) }
            val result = tools.getValue(SHELL_OUTPUT).execute(args)
            assertEquals(ToolOutcomeStatus.FAILED, result.status) // exit 7 survives a successful page read
            val page = AgentJson.parseToJsonElement(result.contentJson).jsonObject
            assertEquals("中段", page.getValue("text").jsonPrimitive.content)
            assertEquals("7", page.getValue("exitCode").jsonPrimitive.content)
            assertEquals("24006", page.getValue("nextOffset").jsonPrimitive.content)
            assertTrue(fixture.outputFiles().isEmpty())
            // No new batch: publication must roll back its new file without losing the open session.
            assertRejected { next.parkTask(fixture.runId, history, resumed) }
            assertTrue(fixture.outputFiles().isEmpty())
            val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(ToolCall("out", SHELL_OUTPUT, args.toString())))
            val receipt = AgentMessage(role = MessageRole.TOOL, toolName = SHELL_OUTPUT, toolCallId = "out",
                toolStatus = result.status, content = result.contentJson)
            val inbox = checkNotNull(next.taskStore.run(fixture.runId)?.conversationId)
            next.commitReply(inbox, batch)
            next.appendMessage(inbox, receipt)
            next.parkTask(fixture.runId, history + batch + receipt, resumed)
        }
        assertEquals(1, fixture.outputFiles().size)
        assertTrue(next.taskStore.finish(fixture.runId, RunStatus.STOPPED, "", first + 2))
        assertTrue(fixture.outputFiles().isEmpty())
    }

    @Test fun retiringOneAssistantDiscardsOnlyItsOwnParkedOutput() = runTest {
        val firstOwner = ownerId
        val retired = parkOutput()
        ownerId = repo.createAssistant("Second owner")
        val retained = parkOutput(exitCode = 0)
        repo.deleteConversation(firstOwner)
        assertEquals(RunStatus.STOPPED, repo.taskStore.run(retired.runId)?.status)
        assertEquals(1, retained.outputFiles().size)
        checkNotNull(repo.taskStore.claimContinuation(retained.task, retained.runId, retained.cursor))
        CommandSession().use { resumed ->
            repo.resumeTaskQuestion(retained.runId, retained.cursor, resumed)
            val reader = createCommandTools(noLaunch, resumed, "vps").single { it.definition.name == SHELL_OUTPUT }
            val page = reader.execute(buildJsonObject {
                put("command_id", retained.command); put("offset", 24000); put("limit_bytes", 6)
            })
            assertEquals(ToolOutcomeStatus.SUCCEEDED, page.status)
            assertEquals("中段", AgentJson.parseToJsonElement(page.contentJson).jsonObject.getValue("text").jsonPrimitive.content)
        }
        assertTrue(retained.outputFiles().isEmpty())
    }

    @Test fun aChangedCommandArchiveCannotStartTheNextWindow() = runTest {
        val fixture = parkOutput()
        val file = fixture.outputFiles().single()
        java.io.RandomAccessFile(file, "rw").use { data ->
            data.seek(data.length() / 2)
            val byte = data.read()
            data.seek(data.length() / 2)
            data.write(byte xor 1)
        }
        val next = repository(db, fixture.root)
        checkNotNull(next.taskStore.claimContinuation(fixture.task, fixture.runId, fixture.cursor))
        CommandSession().use { commands ->
            assertRejected { next.resumeTaskQuestion(fixture.runId, fixture.cursor, commands) }
        }
        assertEquals(fixture.runId, repository(db, fixture.root).taskStore.recover(first + 2).single().id)
        assertTrue(fixture.outputFiles().isEmpty())
    }

    private data class Parked(val root: java.io.File, val task: ScheduledTask, val runId: String, val cursor: String, val command: String) {
        fun outputFiles() = checkNotNull(root.resolve("task-output").listFiles())
    }

    private val noLaunch = object : ShellExecutionPort {
        override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long): PreparedCommand =
            error("A continuation must not launch the command")
        override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Unexpected terminal")
    }

    private suspend fun parkOutput(exitCode: Int = 7): Parked {
        val task = repo.taskStore.save(null, spec, now)
        val run = checkNotNull(repo.taskStore.claim(task, first))
        val input = question(spec.instruction)
        val inbox = repo.startTaskQuestion(task, run.id, input, ReasoningLevel.AUTO)
        val shell = object : ShellExecutionPort by noLaunch {
            override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) =
                PreparedCommand(".") { ShellExecResult(exitCode, "a".repeat(24_000) + "中段" + "b".repeat(40_000), "stderr") }
        }
        val args = buildJsonObject { put("command", "work") }
        val call = ToolCall("cmd", ToolNames.SHELL, args.toString(), workspace = ToolWorkspace("vps", "Server"))
        val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))
        repo.commitReply(inbox, batch)
        return CommandSession().use { session ->
            val launch = createCommandTools(shell, session, "vps").single { it.definition.name == ToolNames.SHELL }.execute(args)
            val receipt = AgentMessage(role = MessageRole.TOOL, toolCallId = call.id, toolName = call.name,
                content = launch.contentJson, toolStatus = launch.status)
            repo.appendMessage(inbox, receipt)
            session.recorded(receipt)
            repo.parkTask(run.id, listOf(input, batch, receipt), session)
            val cursor = checkNotNull(repo.taskStore.run(run.id)?.cursor)
            val command = AgentJson.parseToJsonElement(receipt.content).jsonObject.getValue("command_id").jsonPrimitive.content
            Parked(checkNotNull(repo.attachmentStore.root.parentFile), task, run.id, cursor, command)
        }
    }

    @Test fun uncertainSideEffectCannotBeQueuedAsCompletedWork() = runTest {
        val task = repo.taskStore.save(null, spec, now)
        val run = checkNotNull(repo.taskStore.claim(task, first))
        val input = question(spec.instruction)
        val inbox = repo.startTaskQuestion(task, run.id, input, ReasoningLevel.AUTO)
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

    @Test fun backupDoesNotExportPlansRunsOrTheirJournals() = runTest {
        val store = repo.taskStore
        val task = store.save(null, spec, now)
        val run = checkNotNull(store.claim(task, first))
        val result = repo.startTaskQuestion(task, run.id, question("Task transcript"), ReasoningLevel.AUTO)
        repo.completeRun(result)
        store.finish(run.id, RunStatus.SUCCEEDED, "", first)
        val exported = repo.snapshotForBackup(includeSecrets = false)
        assertEquals(listOf(ownerId), exported.conversations.map { it.id })
        val otherDb = memoryDatabases(context)
        try {
            val other = repository(otherDb)
            other.restoreFromBackup(exported)
            assertTrue(other.getMessages(result).isEmpty())
            assertTrue(other.taskStore.tasks.first().isEmpty())
            assertTrue(other.taskStore.runs.first().isEmpty())
        } finally {
            otherDb.close()
        }
        repo.restoreFromBackup(exported)
        assertEquals(result, store.get(task.id)?.conversationId)
        assertEquals(result, store.runs.first().single().conversationId)
        assertEquals("Task transcript", repo.getMessages(result).single().content)
    }

    @Test fun retiringAnAssistantStopsItsContinuationButKeepsRemindersAndPastResults() = runTest {
        val owner = repo.ensureAssistant()
        val other = repo.createAssistant("Other")
        val store = repo.taskStore
        val task = store.save(null, spec.copy(assistantId = owner), now)
        val reminder = store.save(null, task.spec.copy(kind = TaskKind.REMINDER, presetId = null), now)
        val unrelated = store.save(null, spec.copy(assistantId = other), now)
        val queued = store.runNow(store.save(null, task.spec, now), now)
        val run = checkNotNull(store.claim(task, first))
        val input = question(spec.instruction)
        val inbox = repo.startTaskQuestion(task, run.id, input, ReasoningLevel.AUTO)
        val call = ToolCall("read", "read", "{}")
        val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))
        val receipt = AgentMessage(role = MessageRole.TOOL, toolName = call.name, toolCallId = call.id,
            toolStatus = ToolOutcomeStatus.SUCCEEDED)
        repo.commitReply(inbox, batch)
        repo.appendMessage(inbox, receipt)
        repo.parkTask(run.id, listOf(input, batch, receipt))
        val cursor = checkNotNull(store.run(run.id)?.cursor)

        repo.deleteConversation(owner)
        val paused = checkNotNull(store.get(task.id))
        assertNull(paused.dueAt)
        assertNull(store.get(queued.id)?.dueAt)
        assertNull(store.claim(queued, first))
        assertEquals(RunStatus.STOPPED, store.run(run.id)?.status)
        assertNull(store.claimContinuation(task, run.id, cursor))
        assertRejected { store.runNow(paused, first) }
        assertRejected { store.setEnabled(paused, true, first) }
        assertEquals(reminder, store.get(reminder.id))
        assertEquals(unrelated, store.get(unrelated.id))
        val reassigned = store.save(paused, paused.spec.copy(assistantId = other), first)
        assertNull(reassigned.conversationId)
        assertEquals(inbox, store.run(run.id)?.conversationId)
        assertEquals(listOf(input, batch, receipt), repo.getMessages(inbox))
    }

    @Test fun handoffProgressIsPrivateToItsIssuerAndCannotRestartAfterProcessLoss() = runTest {
        val caller = repo.ensureAssistant()
        val chen = repo.createAssistant("Chen")
        val ya = repo.createAssistant("Ya")
        val store = repo.delegations
        store.recover()
        val research = Delegation("one", caller, chen, "Chen", "Research", DelegationStatus.QUEUED)
        val icon = Delegation("two", caller, ya, "Ya", "Icon", DelegationStatus.QUEUED)
        assertTrue(repo.appendMessage(caller, question("Project and icon")))
        assertTrue(repo.appendMessage(caller, delegationBatch(research, icon)))
        val receipt = research.testReceipt()
        assertTrue(repo.appendMessage(caller, receipt, research))
        assertTrue(repo.appendMessage(caller, icon.testReceipt(), icon))
        assertTrue(store.start(research.id))
        assertTrue(store.start(icon.id))
        store.approval(icon.id, true)
        store.recover()
        assertEquals(DelegationStatus.APPROVAL, store.find(caller, icon.id)?.status)
        assertTrue(store.finish(research.id, DelegationStatus.SUCCEEDED, "answer"))
        assertNull(store.find(ya, research.id))
        assertTrue(store.observe(chen).first().isEmpty())

        val reopened = repository(db).delegations
        reopened.recover()
        val cards = reopened.observe(caller).first()
        assertEquals(research.copy(status = DelegationStatus.SUCCEEDED, detail = "answer", receiptId = receipt.id), cards[research.id])
        assertEquals(DelegationStatus.INTERRUPTED, cards[icon.id]?.status)
        assertTrue(!reopened.start(icon.id))
        assertTrue(!reopened.finish(icon.id, DelegationStatus.SUCCEEDED, "late"))
        repo.deleteConversation(chen)
        assertEquals(cards, reopened.observe(caller).first())
        repo.deleteConversation(caller)
        assertTrue(reopened.observe(caller).first().isEmpty())
    }

    @Test fun continuationUsesTheSameAdmissionGateAndWaitsForBusyIssuer() = runTest {
        val state = com.henry.dalapp.session.GenerationState()
        val active = checkNotNull(state.tryAcquireChatOperation("issuer"))
        val pending = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            state.acquireChatOperationWhenFree("issuer")
        }
        assertTrue(!pending.isCompleted)
        active()
        val continuation = pending.await()
        active() // A stale release must not unlock the newly acquired continuation.
        assertNull(state.tryAcquireChatOperation("issuer"))
        continuation()
        val restored = checkNotNull(state.tryAcquireBackupRestore())
        val delayedByRestore = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            state.acquireChatOperationWhenFree("issuer")
        }
        assertTrue(!delayedByRestore.isCompleted)
        restored()
        delayedByRestore.await().invoke()
    }

    @Test fun hostedHandoffSurvivesPhoneRestartAndOnlyItsOwnRunCanFinishItsCard() = runTest {
        val owner = repo.ensureAssistant()
        fun uuid() = java.util.UUID.randomUUID().toString()
        val assistantId = uuid()
        val first = com.henry.dalapp.host.HostedId(uuid(), assistantId)
        val other = com.henry.dalapp.host.HostedId(uuid(), assistantId)
        val item = Delegation(uuid(), owner, first.key, "Chen", "Research", DelegationStatus.QUEUED)
        repo.delegations.recover()
        assertTrue(repo.appendMessage(owner, question("Research")))
        assertTrue(repo.appendMessage(owner, delegationBatch(item)))
        assertTrue(repo.appendMessage(owner, item.testReceipt(), item))
        val reopened = repository(db)
        val store = reopened.delegations
        store.recover()
        val original = store.outstanding().single()
        assertEquals(first, com.henry.dalapp.host.HostedId.parse(original.targetId))
        val waiting = com.henry.dalapp.host.HostRun(item.id, "APPROVAL")
        store.reconcile(original.copy(targetId = other.key), waiting)
        assertEquals(DelegationStatus.QUEUED, store.find(owner, item.id)?.status)
        store.reconcile(original, waiting)
        assertEquals(DelegationStatus.APPROVAL, store.find(owner, item.id)?.status)
        reopened.deliverDelegationResults(owner)
        assertTrue(reopened.getMessages(owner).none { it.id == com.henry.dalapp.agent.delegationResultId(item.id) })
        store.reconcile(original, waiting.copy(status = "SUCCEEDED", detail = "done"))
        store.reconcile(original, waiting)
        assertTrue(store.outstanding().isEmpty())
        assertEquals("done", store.find(owner, item.id)?.detail)
        reopened.deliverDelegationResults(owner)
        reopened.deliverDelegationResults(owner)
        val resultId = com.henry.dalapp.agent.delegationResultId(item.id)
        assertEquals(resultId, reopened.getMessages(owner).last().id)
        assertEquals(1, reopened.getMessages(owner).count { it.id == resultId })
        assertEquals(DelegationStatus.SUCCEEDED, store.observe(owner, setOf(item.id)).first()[item.id]?.status)
    }

    private fun question(text: String) = AgentMessage(role = MessageRole.USER, content = text)

    private fun repository(database: LocalDatabases, root: java.io.File = context.cacheDir.resolve("tasks-${UUID.randomUUID()}")): DalappRepository {
        return DalappRepository(database, AssistantDirectories(root.resolve("assistants"), database.main.memoryDao()),
            root.resolve("skills"), AppPreferencesStore(context), AttachmentStore(root.resolve("attachments")))
    }

    private suspend fun assertRejected(action: suspend () -> Any?) {
        assertTrue(runCatching { action() }.exceptionOrNull() is IllegalStateException)
    }

    private suspend fun assertInvalid(action: suspend () -> Any?) {
        assertTrue(runCatching { action() }.exceptionOrNull() is IllegalArgumentException)
    }
}
