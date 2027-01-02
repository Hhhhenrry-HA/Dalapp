package com.henry.dalapp.mobile

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.*
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class SkillJourneyTest : OriginalScreenJourney() {
    // A valid Markdown document must not be truncated or rejected because
    // its newlines, quotes and backslashes expand inside the JNI envelope.
    @Test fun aFullSizeDocumentSurvivesEditingAndReopen() = runBlocking {
        val text = "x\"\\\n".repeat((1 shl 18) - 1) + "done"
        val saved = home(true).use { h ->
            val library = SkillBinding(AndroidResident { h }, null)
            // Starter documents belong to the owner. Deleting them must survive reopening.
            val starters = library.catalog().entries
            assertEquals(setOf("generate-skill", "deploy-dsh", "office"), starters.map { it.id }.toSet())
            for (starter in starters) {
                assertTrue(starter.enabled && library.open(starter).body.isNotBlank())
                library.delete(starter)
            }
            val draft = library.importMarkdown("sample.md", text)
            assertEquals(text, draft.body)
            val original = library.save(null, draft)
            val next = library.save(original, draft.copy(name = "改名后"))
            assertEquals("stale", assertThrows(HomeFailure::class.java) { runBlocking { library.delete(original) } }.code)
            next
        }
        home(false).use { h ->
            val library = SkillBinding(AndroidResident { h }, null)
            assertEquals(text, library.open(saved).body)
            library.delete(saved)
            assertTrue(library.catalog().entries.isEmpty())
        }
    }

    private fun ComponentActivity.skills() {
        icon(getString(R.string.composer_add_to_chat))
        button(getString(R.string.composer_skills))
    }

    // Generating a skill only extends the current draft. No model call or
    // durable instruction is authorized by navigating to the library.
    @Test fun theOwnerEnablesTheProposedSkillAndCanRevokeItAfterReopen() {
        val name = "小乐"
        val original = "已有草稿"
        val title = "核验年报"
        val hint = "查阅公开报告时使用"
        val instructions = "同时写出页码和引用来源"
        val userFact = "报告使用简体中文"
        val label = "审计员"
        var stage = 0
        fun reply(content: String) = frame(buildJsonObject { put("content", content) }, "stop")
        respond = { _ ->
            when (stage++) {
                0 -> tool("skill_save", buildJsonObject {
                    put("id", "report")
                    put("name", title)
                    put("description", hint)
                    put("body", instructions)
                })
                1 -> reply("已提议保存")
                2 -> tool("skill_read", buildJsonObject { put("id", "report") })
                3 -> reply("已核验")
                4 -> tool("update_profile", buildJsonObject { put("identity", label); put("user", userFact) })
                5 -> reply("已更新资料")
                else -> reply("再次核对完毕")
            }
        }
        fun system(index: Int) = Json.parseToJsonElement(calls[index].body).jsonObject.getValue("messages")
            .jsonArray.first { it.jsonObject.string("role") == "system" }.jsonObject.string("content")
        val friend = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create(name)
                models.saveProfile(ProviderProfile(name = "核验", baseUrl = "https://verify.invalid", apiKey = "sample",
                    models = listOf(ProviderModel(modelId = "reader", supportsReasoning = false))))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            val library = SkillBinding(resident, id)
            val before = runBlocking { library.catalog() }
            val prompt = before.generate
            screen(resident) {
                button(name)
                type(original)
                skills()
                button(getString(R.string.skills_generate))
                await { nodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.EditableText)?.text == original + "\n" + prompt
                } }
                assertTrue(calls.isEmpty())
                icon(getString(R.string.composer_send))
                button(getString(R.string.resident_review))
                await { has(title) && has(instructions) }
                assertEquals(before.entries, runBlocking { library.catalog().entries })
                button(getString(R.string.review_agree_change))
                await { has("已提议保存") }
                skills()
                button(title)
                await { has(instructions) }
                assertFalse(runBlocking { library.catalog().entries.single { it.id == "report" }.enabled })
                onBackPressedDispatcher.onBackPressed()
                icon(getString(R.string.skills_enable_switch, title))
                await { runBlocking { library.catalog().entries.single { it.id == "report" }.enabled } }
                onBackPressedDispatcher.onBackPressed()
                type("请查年报")
                icon(getString(R.string.composer_send))
                await { has("已核验") }
                assertTrue(hint in system(2))
                assertFalse(instructions in system(2))
                assertTrue(instructions in system(3))
            }
            id
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            val library = SkillBinding(resident, friend)
            screen(resident) {
                button(name)
                skills()
                await { has(getString(R.string.skills_active)) }
                onBackPressedDispatcher.onBackPressed()
                type("请更新我们的资料")
                icon(getString(R.string.composer_send))
                button(getString(R.string.resident_review))
                await { has(userFact) && has(label) }
                assertTrue(instructions in system(4))
                assertEquals("", runBlocking { resident.ownerProfile().body })
                button(getString(R.string.review_agree_change))
                await { has("已更新资料") }
                skills()
                icon(getString(R.string.skills_enable_switch, title))
                await { runBlocking { !library.catalog().entries.single { it.id == "report" }.enabled } }
            }
        }
        home(false).use { h ->
            screen(AndroidResident { h }) {
                button(name)
                type("请再核对")
                icon(getString(R.string.composer_send))
                await { has("再次核对完毕") }
                assertTrue(userFact in system(6) && label in system(6))
                assertFalse(instructions in system(6) || hint in system(6))
            }
        }
    }
}

internal class GroupProfileJourneyTest : OriginalScreenJourney() {
    // A group cannot publish an owner's private proposal, and no stale decision
    // may overwrite a newer profile or apply only half of a proposed change.
    @Test fun groupRefusalAndAnInterveningEditLeaveNoPartialChanges() {
        val name = "小乐"
        val title = "资料核对"
        val proposed = "仅供主人核对"
        val replacement = "主人在别处保存的档案"
        val role = "候选身份"
        respond = { upload ->
            val last = Json.parseToJsonElement(upload.body).jsonObject.getValue("messages").jsonArray.last().jsonObject
            if (last.string("role") == "tool") frame(buildJsonObject { put("content", "处理结束") }, "stop")
            else tool("update_profile", buildJsonObject { put("identity", role); put("user", proposed) })
        }
        val friend = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create(name)
                models.saveProfile(ProviderProfile(name = "核对", baseUrl = "https://verify.invalid", apiKey = "sample",
                    models = listOf(ProviderModel(modelId = "reader", supportsReasoning = false))))
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            val other = runBlocking { models.create("小宁") }
            val room = h.command(Command.CreateGroup(
                title, members = listOf(h.recipient(id), h.recipient(other)), moderated = false,
            )).jsonObject.number("id")
            screen(resident) {
                button(title)
                for (attempt in 1..2) {
                    type("@")
                    button(name)
                    type("更新资料$attempt")
                    icon(getString(R.string.composer_send))
                    button(getString(R.string.group_approval, name, getString(R.string.resident_review)))
                    await { has(proposed) && has(role) }
                    val tool = WireApprovalBoard.read(h.command(Command.Approvals)).tools.single()
                    val target = h.recipient(id)
                    val operation = tool.operation
                    val run = tool.run
                    if (attempt == 1) {
                        assertEquals("denied", assertThrows(HomeFailure::class.java) {
                            h.command(Command.Review(target, run, operation, approve = true))
                        }.code)
                        button(getString(R.string.resident_refuse))
                    } else {
                        runBlocking { resident.saveProfile(resident.ownerProfile(), replacement) }
                        assertEquals("stale", assertThrows(HomeFailure::class.java) {
                            h.command(Command.ApproveChange(target, run, operation))
                        }.code)
                    }
                    await { !WireGroupWork.read(h.command(Command.GroupActivity(room))).running && !has(proposed) }
                    if (attempt == 1) assertEquals("", runBlocking { resident.ownerProfile().body })
                }
            }
            assertFalse(h.command(Command.Posts(room)).toString().contains(proposed))
            id
        }
        home(false).use { h ->
            assertEquals("", h.command(Command.Profile(h.recipient(friend))).jsonObject.string("persona"))
            assertEquals(replacement, runBlocking { AndroidResident { h }.ownerProfile().body })
        }
    }
}
