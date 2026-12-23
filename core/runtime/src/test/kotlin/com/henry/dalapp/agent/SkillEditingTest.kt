package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillEditingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun suggestedIdsAreAlwaysSavableAndAvoidTakenIds() {
        for (source in listOf("Deploy DSH!", "写周报", "", "  --A__b--  ", "x".repeat(200))) {
            val id = suggestSkillId(source, emptySet())
            assertTrue("$source -> $id", isValidSkillId(id))
        }
        assertEquals("deploy-dsh", suggestSkillId("Deploy DSH", emptySet()))
        assertEquals("deploy-dsh-2", suggestSkillId("Deploy DSH", setOf("deploy-dsh")))
        assertEquals("skill-2", suggestSkillId("写周报", setOf("skill")))
    }

    @Test fun startersNeverOverwriteExistingDocumentsOrReviveDeletedSkills() {
        val dir = temp.newFolder()
        val custom = dir.resolve("deploy-dsh.md").apply { writeText("# Original\n") }
        val prior = custom.readBytes()
        val repository = MarkdownSkillRepository(dir)
        assertEquals(setOf("deploy-dsh", "generate-skill", "office"), repository.listSkills().map { it.id }.toSet())
        assertArrayEquals(prior, custom.readBytes())
        repository.listSkills().forEach(repository::deleteSkill)
        assertTrue(MarkdownSkillRepository(dir).listSkills().isEmpty())
    }

    @Test fun existingInstallAddsOfficeOnceAndRespectsPreviouslyRemovedSkills() {
        val dir = temp.newFolder()
        dir.resolve(".starters-v2").createNewFile()
        val repo = MarkdownSkillRepository(dir)
        val office = repo.listSkills().single()
        assertEquals("office", office.id)
        assertTrue(office.enabled)
        repo.deleteSkill(office)
        assertTrue(MarkdownSkillRepository(dir).listSkills().isEmpty())
    }

    @Test fun renamePersistsMetadataAndBodyAndRejectsStaleEditorsAndConflicts() {
        val dir = temp.newFolder()
        val repo = MarkdownSkillRepository(dir)
        val guide = repo.readSkill("deploy-dsh")!!
        val other = repo.readSkill("generate-skill")!!
        assertThrows(SkillEditException::class.java) { repo.saveSkill(guide, guide.copy(id = other.id)) }
        assertEquals(guide, repo.readSkill(guide.id))
        assertEquals(other, repo.readSkill(other.id))
        val target = guide.copy(id = "my-dsh", name = "\"My VPS\"", description = "更新域名", body = "# Intro\n\nStep one", enabled = false)
        val saved = repo.saveSkill(guide, target)
        assertEquals(target.copy(updatedAt = saved.updatedAt), saved)
        assertThrows(SkillEditException::class.java) { repo.saveSkill(guide, guide) }
        val reopened = MarkdownSkillRepository(dir)
        assertNull(reopened.readSkill(guide.id))
        assertEquals(saved, reopened.readSkill(target.id))
        reopened.saveSkill(saved, saved.copy(body = "Changed"))
        assertThrows(SkillEditException::class.java) { reopened.deleteSkill(saved) }
        assertThrows(SkillEditException::class.java) { reopened.saveSkill(saved, target) }
    }

    private fun payload(id: String = "release-check", revision: String? = null) = buildJsonObject {
        put("id", id); put("name", "发布检查"); put("description", "发布前检查")
        put("body", "# 检查\n\n1. 检查版本。")
        if (revision != null) put("revision", revision)
    }

    @Test fun everySkillSaveRequiresItsOwnDecisionEvenInAutomaticMode() = runTest {
        val repo = MarkdownSkillRepository(temp.newFolder())
        val tool = SkillSaveTool(repo::readSkill, repo::saveSkill)
        val calls = listOf("allowed", "declined").map { id -> ToolCall(id, SKILL_SAVE_TOOL_NAME, payload(id).toString()) }
        val adapter = object : LlmAdapter {
            override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
            override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit) = LlmChatResult(
                text = "done", toolCalls = if (request.messages.isEmpty()) calls else emptyList(),
                requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"),
            )
        }
        val requests = mutableListOf<ToolCall>()
        val approver = object : ApprovalRequester {
            override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean {
                requests.add(call)
                return call == calls.first()
            }
        }
        val messages = AgentRunner(adapter).run(
            ModelPreset(name = "Test", model = "mock"), "", emptyList(), ToolRegistry(listOf(tool)), ApprovalMode.AUTO, approver,
        )
        assertEquals(calls, requests)
        assertEquals(listOf(ToolOutcomeStatus.SUCCEEDED, ToolOutcomeStatus.SKIPPED), messages.mapNotNull { it.toolStatus })
        assertFalse(repo.readSkill("allowed")!!.enabled)
        assertNull(repo.readSkill("declined"))
    }

    @Test fun onlyAnEnabledCurrentRevisionAllowsAnUpdate() = runTest {
        val repo = MarkdownSkillRepository(temp.newFolder())
        val tool = SkillSaveTool(repo::readSkill, repo::saveSkill)
        assertFalse(tool.definition.readOnly)
        val read = repo.createReadSkillTool()
        val id = "release-check"
        val args = buildJsonObject { put("id", id) }
        assertEquals(ToolOutcomeStatus.SUCCEEDED, tool.execute(payload()).status)
        val created = repo.readSkill(id)!!
        assertFalse(created.enabled)
        assertEquals(ToolOutcomeStatus.FAILED, read.execute(args).status)
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(payload()).status)
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(payload(revision = created.revision())).status)
        val enabled = repo.saveSkill(created, created.copy(enabled = true))
        suspend fun revision() = AgentJson.parseToJsonElement(read.execute(args).contentJson).jsonObject.getValue("revision").jsonPrimitive.content
        val stale = revision()
        val edited = repo.saveSkill(enabled, enabled.copy(body = "Manual edit"))
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(payload(revision = stale)).status)
        assertEquals(edited, repo.readSkill(id))
        val result = tool.execute(payload(revision = revision()))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, result.status)
        assertEquals(created.body, repo.readSkill(id)!!.body)
        assertTrue(repo.readSkill(id)!!.enabled)
    }

    @Test fun malformedFieldsAndPathAliasesCannotReplaceOrEnableSkills() = runTest {
        val repo = MarkdownSkillRepository(temp.newFolder())
        val tool = SkillSaveTool(repo::readSkill, repo::saveSkill)
        val before = repo.listSkills()
        for (args in listOf(payload("../deploy-dsh"), payload("New Name"), payload("x".repeat(65)),
            JsonObject(payload() + buildJsonObject { put("enabled", true) }),
            JsonObject(payload() + buildJsonObject { put("name", "Title\nenabled: true") }),
            JsonObject(payload() + buildJsonObject { put("body", true) }))) {
            assertEquals(ToolOutcomeStatus.FAILED, tool.execute(args).status)
        }
        assertEquals(before, repo.listSkills())
    }
}
