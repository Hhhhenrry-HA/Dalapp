package com.henry.dalapp.mobile

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireAccess
import com.henry.dalapp.contract.resident.WireClockChange
import com.henry.dalapp.contract.resident.WireTaskSignals
import com.henry.dalapp.feature.chat.TaskBinding
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.*
import com.henry.dalapp.taskLink
import com.henry.dalapp.taskLocation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class TaskJourneyTest : OriginalScreenJourney() {
    private fun ComponentActivity.center() {
        button(getString(R.string.home_me))
        button(getString(R.string.home_tasks))
    }

    private fun choose(selected: String, next: String) {
        await {
            val field = nodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.EditableText)?.text == selected
            } ?: return@await false
            generateSequence(field) { it.parent }.firstNotNullOfOrNull {
                it.config.getOrNull(SemanticsActions.OnClick)?.action
            }?.invoke() == true
        }
        button(next)
    }

    private fun fill(at: Int, value: String) {
        await {
            nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                .elementAtOrNull(at)?.invoke(AnnotatedString(value)) == true
        }
    }

    // A plan uses only the approved service, even with a different chat selection.
    // An old editor or a restart must not buy a second run or rewrite the first.
    @Test fun calendarApprovalAndHistorySurviveEditingAndReopen() {
        val title = "午后资料核验"
        val revised = "明日安排"
        val instruction = "核对拉萨资料"
        val answer = "拉萨资料齐全"
        val person = "记录员"
        val label = "计划专用"
        val provider = "工作"
        val reports = "核验专用资料"
        val scheduled = ProviderModel(modelId = "timer", displayName = label, supportsReasoning = false)
        val privateModel = ProviderModel(modelId = "chat", supportsReasoning = false)
        respond = { frame(buildJsonObject { put("content", answer) }, "stop") }
        val owner = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create(person)
                models.saveProfile(
                    ProviderProfile(
                        name = provider,
                        baseUrl = "https://work.invalid",
                        apiKey = "sample",
                        models = listOf(scheduled, privateModel)
                    )
                )
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single { it.model == "chat" })
                id
            }
            val personal = runBlocking { resident.workspaceProjects(id).single() }
            val project = h.command(Command.Project(h.recipient(id), reports)).jsonObject.string("id")
            screen(resident) {
                center()
                icon(getString(R.string.local_tasks_add))
                fill(0, title)
                choose(getString(R.string.local_tasks_kind_reminder), getString(R.string.local_tasks_kind_assistant))
                fill(1, instruction)
                choose(getString(R.string.task_owner_choose), person)
                choose(getString(R.string.task_space_choose), reports)
                choose(getString(R.string.local_tasks_choose_model), getString(R.string.local_tasks_option_qualified, label, provider))
                button(getString(R.string.local_tasks_save))
                icon(getString(R.string.local_tasks_actions))
                button(getString(R.string.local_tasks_run_now))
                await { has(instruction) }
                button(getString(R.string.local_tasks_run_now))
                button(getString(R.string.group_approval, title, getString(R.string.resident_review)))
                await { has(instruction) }
                assertTrue(calls.isEmpty())
                button(getString(R.string.resident_allow))
                await { calls.isNotEmpty() && has(getString(R.string.local_tasks_no_active)) }
                button(getString(R.string.local_tasks_history))
                await { has(answer) }
                button(getString(R.string.local_tasks_plans))
                button(getString(R.string.local_tasks_edit))
                fill(0, revised)
                fill(1, "整理第二份资料")
                choose(reports, personal.name)
                button(getString(R.string.local_tasks_save))
                await { has(revised) }
            }
            assertEquals("timer", Json.parseToJsonElement(calls.single().body).jsonObject.string("model"))
            assertTrue(calls.single().body.contains(instruction))
            assertTrue(calls.single().body.contains(project))
            assertFalse(calls.single().body.contains(personal.space.project))
            assertNull(runBlocking { resident.chat.page(id).latest })
            id
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                center()
                button(getString(R.string.local_tasks_history))
                button(getString(R.string.local_tasks_run_details))
                await { has(title) && has(answer) && has(instruction) }
                button(getString(R.string.local_tasks_plans))
                await { has(revised) }
            }
            val signals = WireTaskSignals.read(h.command(Command.TaskSignals(foreground = false)))
            val notified = signals.alerts.single().link
            val intent = Intent().setData(taskLocation(notified))
            assertEquals(notified, intent.taskLink())
            screen(resident, checkNotNull(intent.taskLink())) {
                await { has(title) && has(instruction) && has(answer) }
                assertFalse(has(revised))
            }
            assertEquals(privateModel.id, h.selection(owner).record)
            runBlocking {
                val binding = TaskBinding(resident)
                val plan = binding.calendars().single()
                val space = checkNotNull(plan.assistant?.workspace)
                val logged = binding.entries(false).entries.single()
                assertEquals(reports, checkNotNull(logged.workspace).name)
                assertNotEquals(logged.workspace, space)
                for (level in listOf(WireAccess.None, WireAccess.Write)) {
                    h.command(Command.SetProjectAccess(h.recipient(owner), space.id, level))
                    assertTrue(binding.calendars().single().assistant?.workspace_missing == true)
                    val rejected = runCatching { binding.change(plan, WireClockChange.Run("old-choice")) }
                    assertTrue(rejected.exceptionOrNull() is HomeFailure)
                }
            }
            assertEquals(1, calls.size)
        }
    }
}
