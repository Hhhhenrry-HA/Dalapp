package com.henry.dalapp.agent

import com.henry.dalapp.speech.TtsProvider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FriendProfileTurnTest {
    private val description = FriendExpression(gender = "女", appearance = "银发\n灰色眼睛")
    private val configured = description.copy(
        voice = VoiceBinding(TtsProvider.FISH_AUDIO, "private-voice-id"),
        portraits = listOf(PortraitRef("b".repeat(64), "image/png", 512)),
        images = MediaPermission.ALLOW,
        speech = MediaPermission.DENY,
    )

    @Test fun modelGetsOnlyOwnDescriptionOnEitherHostWithOrWithoutTools() {
        val expected = buildJsonObject {
            put(UpdateProfileTool.GENDER, description.gender)
            put(UpdateProfileTool.APPEARANCE, description.appearance)
        }
        for (home in listOf(DalappPrompts.Home.Phone, DalappPrompts.Home.Server())) {
            for (supportsTools in listOf(false, true)) {
                fun prompt(expression: FriendExpression) = DalappPrompts.buildSystemPrompt(
                    ResidentProfile(expression = expression), home = home, supportsTools = supportsTools, isFirstRun = true,
                )
                // Non-text settings must have no observable effect on the prompt, even at first run.
                val modelPrompt = prompt(configured)
                assertEquals(prompt(description), modelPrompt)
                val data = modelPrompt.lineSequence().single { it.startsWith('{') }
                assertEquals(expected, Json.parseToJsonElement(data).jsonObject)
                assertEquals(prompt(FriendExpression()), prompt(configured.withDescription(FriendExpression())))
            }
        }
    }

    @Test fun preparedDiffReviewsExactTextAndNeverEditsAttachmentsVoiceOrPermissions() = runTest {
        val initial = ResidentProfile(name = "A", expression = configured)
        var stored = initial
        val tool = UpdateProfileTool(initial, canEditUser = false) { before, next ->
            (before == stored).also { if (it) stored = next }
        }
        val change = tool.prepare(buildJsonObject {
            put(UpdateProfileTool.GENDER, "自定义")
            put(UpdateProfileTool.APPEARANCE, "")
        })
        assertEquals(initial, stored)
        assertEquals(buildJsonObject {
            put(UpdateProfileTool.BEFORE, buildJsonObject {
                put(UpdateProfileTool.GENDER, description.gender)
                put(UpdateProfileTool.APPEARANCE, description.appearance)
            })
            put(UpdateProfileTool.GENDER, "自定义")
            put(UpdateProfileTool.APPEARANCE, "")
        }, change.preview)
        assertTrue(tool.requiresApproval(ApprovalMode.AUTO))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, change.invoke().status)
        val updated = initial.copy(expression = configured.copy(gender = "自定义", appearance = ""))
        assertEquals(updated, stored)

        val rename = tool.prepare(buildJsonObject { put(UpdateProfileTool.NAME, "B") })
        assertEquals(ToolOutcomeStatus.SUCCEEDED, rename.invoke().status)
        assertEquals(updated.copy(name = "B"), stored)

        val stale = tool.prepare(buildJsonObject { put(UpdateProfileTool.APPEARANCE, "金发") })
        val manual = stored.copy(expression = stored.expression.copy(appearance = "黑发", speech = MediaPermission.ASK))
        stored = manual
        assertEquals(ToolOutcomeStatus.FAILED, stale.invoke().status)
        assertEquals(manual, stored)
    }

    @Test fun rejectsInvalidDescriptionAndNonTextSettingsBeforeApproval() = runTest {
        val tool = UpdateProfileTool(ResidentProfile(expression = configured)) { _, _ -> error("Unexpected save") }
        val invalid = listOf(
            UpdateProfileTool.GENDER to "\n",
            UpdateProfileTool.GENDER to "x".repeat(FriendExpression.MAX_GENDER + 1),
            UpdateProfileTool.APPEARANCE to "x".repeat(FriendExpression.MAX_APPEARANCE + 1),
            "voice" to "another-voice-id",
            "portraits" to "another-image",
            "images" to "ALLOW",
            "speech" to "ALLOW",
        )
        for ((key, value) in invalid) {
            val arguments = buildJsonObject { put(key, value); put(UpdateProfileTool.IDENTITY, "also trying to change identity") }
            assertEquals(ToolOutcomeStatus.FAILED, tool.prepare(arguments).failure?.status)
        }
    }
}
