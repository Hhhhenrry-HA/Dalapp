package com.henry.dalapp.mobile

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class ModelDirectoryJourneyTest : OriginalScreenJourney() {
    private fun ComponentActivity.services() {
        button(getString(R.string.home_me))
        button(getString(R.string.assistant_drawer_settings))
        button(getString(R.string.resident_services))
    }

    // Adding from either entry must not re-enable access to images/tools on a
    // saved model or redirect a private chat to a different billable model.
    @Test fun addingModelsKeepsExplicitSwitchesAndThePrivateSelection() {
        val chosen = ProviderModel(modelId = "gpt-6", supportsVision = false, supportsTools = false,
            supportsReasoning = false, reasoningLevel = ReasoningLevel.OFF)
        val manual = "relay/deepseek-v4-pro"
        val alias = "长文整理"
        val flash = "relay/deepseek-v4-flash"
        val unknown = "other"
        respondGet = {
            """{"data":[{"id":"gpt-6"},{"id":"$manual"},{"id":"$flash"},{"id":"$unknown"}]}"""
        }
        val id = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create("小苏")
                models.saveProfile(ProviderProfile(name = "服务", baseUrl = "https://work.invalid",
                    apiKey = "sample", models = listOf(chosen)))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            screen(resident) {
                services()
                button(getString(R.string.providers_manage_service))
                button(getString(R.string.providers_add_manual))
                type(manual)
                await {
                    nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }
                        .elementAtOrNull(1)?.invoke(AnnotatedString(alias)) == true
                }
                button(getString(R.string.providers_add_model))
                button(getString(R.string.providers_fetch))
                button(getString(R.string.providers_pick_all))
                button(getString(R.string.providers_add_picked, 2))
                assertEquals(listOf(chosen), runBlocking { models.directory(id).first.single().models })
                button(getString(R.string.providers_save))
                await { has(getString(R.string.providers_title)) && has(alias) }
            }
            id
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val (profiles, selected) = runBlocking { models.directory(id) }
            assertEquals(chosen.id, selected?.record)
            val saved = profiles.single().models
            assertEquals(chosen, saved.single { it.id == chosen.id })
            with(saved.single { it.modelId == manual }) {
                assertEquals(alias, displayName)
                assertTrue(!supportsVision && supportsReasoning && supportsTools)
            }
            with(saved.single { it.modelId == flash }) {
                assertTrue(supportsVision && supportsReasoning && supportsTools)
            }
            with(saved.single { it.modelId == unknown }) {
                assertTrue(!supportsVision && !supportsReasoning && !supportsTools)
            }
            screen(resident) {
                services()
                await { has(alias) }
            }
            assertTrue(calls.single().url.endsWith("/models"))
        }
    }
}
