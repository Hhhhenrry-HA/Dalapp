package com.henry.dalapp.env

import com.henry.dalapp.agent.*
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AssistantToolsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun ownerActionsFollowTheTriggerAndGroupInvitationsNeverUsePrivateDelegation() {
        val member = GroupMember("a", "A", "phone")
        val peer = GroupMember("b", "B", "server")
        val created = GroupEvent(profile = GroupProfile("Team", listOf(member, peer)))
        val question = GroupEvent(text = "Question", mentions = listOf(member.id))
        val thread = GroupThread("room", listOf(created, question))
        val direct = GroupTurn(GroupInput(thread, member.id, question.id))
        val relay = GroupTurn(GroupInput(thread.copy(events = listOf(created, question.copy(sender = peer))), member.id, question.id))
        val history = ConversationHistorySource(member.id, { emptyList() }, { listOf(thread) }) { emptyList() }
        val profile = UpdateProfileTool(ResidentProfile()) { _, _ -> error("Registration only") }
        val skill = SkillSaveTool({ null }) { _, _ -> error("Registration only") }
        fun names(group: GroupTurn?, interactive: Boolean = true, regenerating: Boolean = false) = conversationTools(history, profile, skill,
            listOf(TaskPlanTool), group, interactive, ownerTools = { listOf(createReadSkillTool { null }) }, regenerating = regenerating) {
            check(group == null && !regenerating)
            listOf(cancelContinuationsTool { false })
        }.map { it.definition.name }.toSet()
        val private = names(null)
        val owner = names(direct)
        assertTrue(CANCEL_CONTINUATIONS_TOOL in private && GROUP_REPLY !in private)
        assertEquals(private - CANCEL_CONTINUATIONS_TOOL, names(null, regenerating = true))
        assertEquals(private - CANCEL_CONTINUATIONS_TOOL + GROUP_REPLY, owner)
        val restricted = setOf(UpdateProfileTool.TOOL_NAME, SKILL_SAVE_TOOL_NAME, TASK_PLAN_TOOL_NAME, SKILL_READ_TOOL_NAME)
        assertTrue(owner.containsAll(restricted))
        assertEquals(owner - restricted, names(relay))
        assertEquals(private - restricted, names(null, interactive = false))
        assertEquals(owner, names(GroupTurn.idle(thread, member.id, remote = true)))
    }

    @Test fun textOnlyModelsDoNotRegisterOrLoadTools() {
        val workspace = LocalDirectoryWorkspace(temporary.newFolder())
        val registry = assembleAssistantTools(
            preset = ModelPreset(name = "plain", supportsTools = false),
            workspace = AssistantToolWorkspace.FilesOnly(workspace),
            delivery = DeliverResponseConfig(enabled = true),
            assistantTools = { error("Assistant tools must not be loaded") },
            serviceTools = { error("Service tools must not be loaded") },
            mcp = { error("MCP tools must not be loaded") },
        )
        assertTrue(registry.definitions().isEmpty())
    }

    @Test fun filesOnlyAndRoutedShareCoreToolsWithoutGivingTheModelAnAppShell() {
        val root = temporary.newFolder()
        val workspace = LocalDirectoryWorkspace(root)
        val memory = FileSpace.markdown(temporary.newFolder()) {}
        val preset = ModelPreset(name = "agent")
        val read: (String) -> com.henry.dalapp.agent.SkillDocument? = { null }
        val routed = TurnWorkspaces(workspace, LOCAL_WORKSPACE_ID, emptyList())
        val server = assembleAssistantTools(preset, AssistantToolWorkspace.FilesOnly(workspace), memory, readSkill = read)
        val phone = assembleAssistantTools(preset, AssistantToolWorkspace.Routed(routed), memory, readSkill = read)
        val shared = setOf(ToolNames.READ, ToolNames.WRITE, TASK_PLAN_TOOL_NAME, SKILL_READ_TOOL_NAME)
        val serverNames = server.definitions().map { it.name }.toSet()
        val phoneNames = phone.definitions().map { it.name }.toSet()
        assertTrue(serverNames.containsAll(shared))
        assertEquals(serverNames, phoneNames)
        assertFalse(ToolNames.SHELL in phoneNames)
        val serverRead = server.find(ToolNames.READ)!!.definition.parametersSchema.getValue("properties").jsonObject
        val phoneRead = phone.find(ToolNames.READ)!!.definition.parametersSchema.getValue("properties").jsonObject
        assertTrue("scope" in serverRead && "scope" in phoneRead)
        assertFalse("workspace" in serverRead)
        assertTrue("workspace" in phoneRead)
    }

    @Test fun deliveryNeedsExplicitEnabledConfigAndImagesNeedVisionAndSnapshot() {
        val workspace = AssistantToolWorkspace.FilesOnly(LocalDirectoryWorkspace(temporary.newFolder()))
        val snapshot = ImageSnapshot { _, _, _ -> error("Registration must not snapshot a file") }
        fun names(delivery: DeliverResponseConfig?, vision: Boolean, images: ImageSnapshot?) = assembleAssistantTools(
            ModelPreset(name = "agent", supportsVision = vision), workspace, images = images, delivery = delivery,
        ).definitions().map { it.name }.toSet()
        val inactive = names(null, vision = true, images = null)
        assertEquals(inactive, names(DeliverResponseConfig(enabled = false), vision = false, images = snapshot))
        assertFalse(ToolNames.READ_IMAGE in inactive)
        assertFalse(DeliverResponseProtocol.DELIVER_RESPONSE_TOOL in inactive)
        val active = names(DeliverResponseConfig(enabled = true), vision = true, images = snapshot)
        assertTrue(ToolNames.READ_IMAGE in active)
        assertTrue(DeliverResponseProtocol.DELIVER_RESPONSE_TOOL in active)
        assertTrue(SKILL_READ_TOOL_NAME !in inactive && SKILL_READ_TOOL_NAME !in active)
    }
}
