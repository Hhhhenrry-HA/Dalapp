package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Milestone2ContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `skill frontmatter roundtrip preserves name description enabled and body`() {
        val original = SkillDocument(
            id = "deploy-check",
            name = "发布检查",
            description = "发版前逐项核对构建与回滚点",
            body = "# 清单\n- 跑单测\n- 打 tag",
            enabled = false,
        )
        val formatted = SkillMarkdownCodec.format(original)
        val parsed = SkillMarkdownCodec.parse("deploy-check", formatted)
        assertEquals(original.id, parsed.id)
        assertEquals(original.name, parsed.name)
        assertEquals(original.description, parsed.description)
        assertEquals(original.enabled, parsed.enabled)
        assertEquals(original.body, parsed.body)
    }

    @Test
    fun `skill activation requires paired succeeded skill_read receipt after active checkpoint`() {
        val history = listOf(
            AgentMessage(role = MessageRole.USER, content = "先用 old-skill"),
            AgentMessage(
                role = MessageRole.ASSISTANT,
                toolCalls = listOf(ToolCall(id = "c0", name = SKILL_READ_TOOL_NAME, argumentsJson = """{"id":"old-skill"}""")),
            ),
            AgentMessage(
                role = MessageRole.TOOL,
                toolCallId = "c0",
                toolName = SKILL_READ_TOOL_NAME,
                toolStatus = ToolOutcomeStatus.SUCCEEDED,
                content = """{"ok":true,"id":"old-skill"}""",
            ),
            AgentMessage(role = MessageRole.CHECKPOINT, content = "压缩摘要"),
            AgentMessage(role = MessageRole.USER, content = "现在开始新任务"),
            // 助手仅口头提及或失败调用不应算激活
            AgentMessage(
                role = MessageRole.ASSISTANT,
                content = "我已启用 fake-skill",
                toolCalls = listOf(
                    ToolCall(id = "c1", name = SKILL_READ_TOOL_NAME, argumentsJson = """{"id":"failed-skill"}"""),
                    ToolCall(id = "c2", providerId = "call_real", name = SKILL_READ_TOOL_NAME, argumentsJson = """{"id":"shell-ops"}"""),
                ),
            ),
            AgentMessage(
                role = MessageRole.TOOL,
                toolCallId = "c1",
                toolName = SKILL_READ_TOOL_NAME,
                toolStatus = ToolOutcomeStatus.FAILED,
                content = """{"ok":false,"error":"disabled"}""",
            ),
            AgentMessage(
                role = MessageRole.TOOL,
                toolCallId = "call_real",
                toolName = SKILL_READ_TOOL_NAME,
                toolStatus = ToolOutcomeStatus.SUCCEEDED,
                content = """{"ok":true,"id":"shell-ops","instructions":"step 1"}""",
            ),
        )

        val active = SkillActivationProjector.activeSkillIds(history)
        assertEquals(setOf("shell-ops"), active)
    }

    @Test
    fun `markdown skill repository seeds defaults and enforces enabled flag on skill_read`() = runTest {
        val dir = tempFolder.newFolder("skills")
        val repo = MarkdownSkillRepository(dir)
        val seeded = repo.listSkills()
        assertTrue(seeded.any { it.id == "shell-ops" })

        val readTool = repo.createReadSkillTool()
        val okRes = readTool.execute(buildJsonObject { put("id", JsonPrimitive("shell-ops")) })
        assertEquals(ToolOutcomeStatus.SUCCEEDED, okRes.status)

        val disabled = repo.readSkill("shell-ops")!!.copy(enabled = false)
        repo.saveSkill(disabled)
        val failRes = readTool.execute(buildJsonObject { put("id", JsonPrimitive("shell-ops")) })
        assertEquals(ToolOutcomeStatus.FAILED, failRes.status)
    }

    @Test
    fun `mcp response parser handles both json and streamable sse payloads`() {
        val jsonBody = """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"search"}]}}"""
        val parsedJson = McpHttpClient.parseRpcResponseBody(jsonBody, "application/json")
        assertTrue(parsedJson["result"] != null)

        val sseBody = """
            event: message
            data: {"jsonrpc":"2.0","method":"notifications/progress","params":{"progress":1}}

            event: message
            data: {"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"hello mcp"}]}}
        """.trimIndent()
        val parsedSse = McpHttpClient.parseRpcResponseBody(sseBody, "text/event-stream; charset=utf-8")
        val text = parsedSse["result"]!!.jsonObject["content"]!!.toString()
        assertTrue(text.contains("hello mcp"))
        assertEquals("my_github_mcp", McpHttpClient.slugify("My GitHub MCP!"))
        assertFalse(McpHttpClient.slugify("   ").isBlank())
    }
}
