package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.ApprovalMode
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ToolExecutionResult
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostTask
import com.henry.dalapp.tasks.LIST_TASKS
import com.henry.dalapp.tasks.SCHEDULE_TASK
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerScheduleToolsTest {
    @get:Rule val folder = TemporaryFolder()

    private class Turn(val store: ServerStore) {
        private val provider = ProviderProfile(id = "service", name = "Test", models = listOf(
            ProviderModel(id = "selected", modelId = "model"), ProviderModel(id = "other", modelId = "other"),
        ))
        private val sharing = ServerSharing(store)
        val mutex = Mutex()
        val assistant = HostAssistant(UUID.randomUUID().toString(), "A", "selected", ApprovalMode.AUTO)
        var live = assistant.copy(active = HostRun(UUID.randomUUID().toString(), "RUNNING"))
        val tasks = ServerTasks(assistant.id, store, sharing)

        init {
            check(store.create(assistant))
            share(1)
        }

        fun share(revision: Long) {
            check(sharing.sync(HostRequest("sync", itemId = provider.id, provider = provider, revision = revision)).ok)
        }

        fun tools() = serverScheduleTools(live, checkNotNull(sharing.config.preset(live.modelId)),
            tasks.forTurn(mutex, checkNotNull(live.active).id, checkNotNull(sharing.config.grant(live.modelId))) { live })
            .associateBy { it.definition.name }

        fun saved() = store.tasks(assistant.id).single()
    }

    private val create = buildJsonObject {
        put("action", "create"); put("title", "Report"); put("instruction", "Summarize changes")
        put("start", "2099-01-01T09:00"); put("zone", "Asia/Shanghai"); put("repeat", "daily")
    }

    private fun change(action: String, task: HostTask) = buildJsonObject {
        put("action", action); put("id", task.id); put("revision", task.revision.toString())
        if (action == "edit") put("title", "Renamed")
    }

    private fun ToolExecutionResult.receipt(): JsonObject {
        assertEquals(ToolOutcomeStatus.SUCCEEDED, status)
        return AgentJson.parseToJsonElement(contentJson).jsonObject
    }

    @Test fun `server tools use the owning lane's schedules and preserve omitted fields and revisions`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val turn = Turn(store)
            val tools = turn.tools()
            val write = tools.getValue(SCHEDULE_TASK)
            val list = tools.getValue(LIST_TASKS)
            assertFalse(list.requiresApproval(ApprovalMode.ASK))
            assertTrue(write.requiresApproval(ApprovalMode.ASK))
            assertFalse(write.requiresApproval(ApprovalMode.AUTO))
            val prepared = write.prepare(create)
            assertFalse(prepared.requiresExplicitApproval)
            assertTrue(store.tasks(turn.assistant.id).isEmpty())
            val preview = checkNotNull(prepared.preview)
            assertEquals(JsonPrimitive(turn.assistant.modelId), preview["modelId"])
            assertEquals(JsonPrimitive("auto"), preview["approval"])
            assertEquals(create["instruction"], preview["instruction"])
            assertFalse("notice" in preview)
            val receipt = prepared().receipt()
            assertFalse("notificationsEnabled" in receipt)
            val initial = turn.saved()
            assertTrue(initial.matches(turn.assistant))
            assertNotNull(initial.nextAt)
            val peer = turn.assistant.copy(id = UUID.randomUUID().toString())
            assertTrue(store.create(peer))
            val foreign = initial.copy(id = UUID.randomUUID().toString())
            assertTrue(store.createTask(peer.id, foreign))
            val listed = list.execute(JsonObject(emptyMap())).receipt().getValue("tasks").jsonArray.single()
            assertEquals(receipt["task"], listed)
            assertEquals(JsonPrimitive(initial.id), listed.jsonObject["id"])
            assertNotNull(write.prepare(change("delete", foreign)).failure)
            write.execute(change("edit", initial)).receipt()
            val edited = turn.saved()
            assertEquals(initial.copy(title = "Renamed", revision = initial.revision + 1), edited)
            assertNotNull(write.prepare(change("pause", initial)).failure)
            write.execute(change("pause", edited)).receipt()
            assertEquals(edited.pause(), turn.saved())
            val resume = write.prepare(change("resume", turn.saved()))
            assertTrue(resume.requiresExplicitApproval)
            resume().receipt()
            val resumed = turn.saved()
            assertFalse(resumed.paused)
            assertNotNull(resumed.nextAt)
            assertEquals(JsonPrimitive(initial.id), write.execute(change("delete", resumed)).receipt()["deletedId"])
            assertTrue(store.tasks(turn.assistant.id).isEmpty())
            assertEquals(listOf(foreign), store.tasks(peer.id))
        }
    }

    @Test fun `hosted schedules reject phone features and caller-selected authority before prompting`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val turn = Turn(store)
            val write = turn.tools().getValue(SCHEDULE_TASK)
            for ((key, value) in mapOf("kind" to "reminder", "workspace" to "local", "notice" to "none",
                "modelId" to "other", "approval" to "ask", "assistantId" to "peer", "title" to "bad\ntitle")) {
                val invalid = JsonObject(create + (key to JsonPrimitive(value)))
                assertNotNull(write.prepare(invalid).failure)
            }
            assertTrue(store.tasks(turn.assistant.id).isEmpty())
            val check = JsonObject(create + ("kind" to JsonPrimitive("check")))
            val textOnly = serverScheduleTools(turn.live,
                com.henry.dalapp.agent.ModelPreset(id = turn.live.modelId, name = "Text", supportsTools = false), null)
                .single { it.definition.name == SCHEDULE_TASK }
            assertNotNull(textOnly.prepare(check).failure)
            assertNotNull(write.prepare(JsonObject(create + ("kind" to JsonPrimitive("release")))).failure)
            write.execute(check).receipt()
            val initial = turn.saved()
            assertEquals(com.henry.dalapp.tasks.TaskKind.CHECK, initial.kind)
            val run = write.prepare(change("run_now", initial))
            assertFalse(run.requiresExplicitApproval)
            run().receipt()
            val queued = turn.saved()
            assertNotNull(queued.manualAt)
            assertEquals(initial.nextAt, queued.nextAt)
            assertEquals(queued.manualAt, queued.dueAt)
            assertEquals(ToolOutcomeStatus.FAILED, run().status)
            assertEquals(ToolOutcomeStatus.FAILED, write.execute(change("run_now", queued)).status)
            assertEquals(queued, turn.saved())
            write.execute(change("pause", queued)).receipt()
            val paused = turn.saved()
            assertNull(paused.dueAt)
            val manual = write.prepare(change("run_now", paused))
            assertTrue(manual.requiresExplicitApproval)
            manual().receipt()
            assertTrue(turn.saved().paused)
            assertNotNull(turn.saved().manualAt)
        }
    }

    @Test fun `an intervening manual change or replaced turn invalidates a pending schedule write`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val turn = Turn(store)
            val write = turn.tools().getValue(SCHEDULE_TASK)
            write.execute(create).receipt()
            val initial = turn.saved()
            val edit = write.prepare(change("edit", initial))
            turn.mutex.withLock {
                assertTrue(turn.tasks.request(turn.live, HostRequest("pauseTask", task = initial), System.currentTimeMillis()).ok)
            }
            assertEquals(ToolOutcomeStatus.FAILED, edit().status)
            assertEquals(initial.pause(), turn.saved())
            val remove = write.prepare(change("delete", turn.saved()))
            val waiting = turn.mutex.withLock {
                val pending = async(start = CoroutineStart.UNDISPATCHED) { remove() }
                assertFalse(pending.isCompleted)
                turn.live = turn.live.copy(active = HostRun(UUID.randomUUID().toString(), "RUNNING"))
                pending
            }
            assertEquals(ToolOutcomeStatus.FAILED, waiting.await().status)
            assertEquals(initial.pause(), turn.saved())
        }
    }

    @Test fun `a replacement grant cannot reuse approval and resuming previews the current model and mode`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val turn = Turn(store)
            val old = turn.tools().getValue(SCHEDULE_TASK)
            old.execute(create).receipt()
            val first = turn.saved()
            val pending = old.prepare(create)
            turn.share(2)
            assertEquals(ToolOutcomeStatus.FAILED, pending().status)
            assertEquals(first.pause(), turn.saved())
            val renewed = turn.tools().getValue(SCHEDULE_TASK)
            assertTrue(renewed.prepare(change("edit", turn.saved())).requiresExplicitApproval)
            val next = turn.assistant.copy(modelId = "other", mode = ApprovalMode.ASK)
            store.edit(next)
            turn.live = next.copy(active = HostRun(UUID.randomUUID().toString(), "RUNNING"))
            val resume = turn.tools().getValue(SCHEDULE_TASK).prepare(change("resume", turn.saved()))
            val preview = checkNotNull(resume.preview)
            assertEquals(JsonPrimitive(next.modelId), preview["modelId"])
            assertEquals(JsonPrimitive("ask"), preview["approval"])
            assertEquals(first.pause().pause().copy(mode = ApprovalMode.ASK), turn.saved())
            resume().receipt()
            assertTrue(turn.saved().matches(next))
            assertEquals(first.instruction, turn.saved().instruction)
        }
    }
}
