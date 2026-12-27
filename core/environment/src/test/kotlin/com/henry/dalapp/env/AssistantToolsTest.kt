package com.henry.dalapp.env

import com.henry.dalapp.agent.*
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
        fun names(entry: AssistantEntry) = entry.conversationTools(history, profile, skill,
            { listOf(TaskPlanTool) }, ownerTools = { listOf(createReadSkillTool { null }) }) {
            check(entry == AssistantEntry.Private || entry == AssistantEntry.FollowUp)
            listOf(cancelContinuationsTool { false })
        }.map { it.definition.name }.toSet()
        val private = names(AssistantEntry.Private)
        val owner = names(AssistantEntry.Group(direct))
        assertTrue(CANCEL_CONTINUATIONS_TOOL in private && GROUP_REPLY !in private)
        assertEquals(private - CANCEL_CONTINUATIONS_TOOL, names(AssistantEntry.Replacement))
        assertEquals(private - CANCEL_CONTINUATIONS_TOOL, owner)
        val restricted = setOf(UpdateProfileTool.TOOL_NAME, SKILL_SAVE_TOOL_NAME, TASK_PLAN_TOOL_NAME, SKILL_READ_TOOL_NAME)
        assertTrue(owner.containsAll(restricted))
        assertEquals(owner - restricted, names(AssistantEntry.Group(relay)))
        assertEquals(private - restricted, names(AssistantEntry.FollowUp))
        assertEquals(private - restricted - CANCEL_CONTINUATIONS_TOOL, names(AssistantEntry.Scheduled))
        assertTrue(names(AssistantEntry.Delegated(true)).isEmpty())
        assertEquals(owner, names(AssistantEntry.Group(GroupTurn.idle(thread, member.id, remote = true))))
    }

    @Test fun groupRouteUsesOnlyTheAdmittedMembersDeliveryAndModelCapabilities() {
        val speaker = GroupMember("a", "A", "phone")
        val peer = GroupMember("b", "B", "server")
        val profile = GroupEvent(profile = GroupProfile("Team", listOf(speaker, peer)))
        val invite = GroupEvent(sender = peer, text = "Check", mentions = listOf(speaker.id))
        val input = GroupInput(GroupThread("room", listOf(profile, invite)), speaker.id, invite.id)
        val files = LocalDirectoryWorkspace(temporary.newFolder())
        val hosts = listOf(TurnWorkspaces(files, LOCAL_WORKSPACE_ID, emptyList()))
        val preset = ModelPreset(name = "Tools")
        val config = DeliverResponseConfig(enabled = true, workRequirements = "Use metric units.")
        val routeNames = DeliverResponseProtocol.TOOL_NAMES + GROUP_REPLY
        for (host in hosts) {
            fun routes(turn: GroupTurn, model: ModelPreset = preset) = assembleAssistantTools(model, host,
                entry = AssistantEntry.Group(turn), delivery = config.copy(enabled = !turn.delivery.enabled))
                .definitions().map { it.name }.filter { it in routeNames }
            val active = GroupTurn(input, delivery = config)
            assertFalse(active.addressedByOwner)
            assertEquals(listOf(GROUP_REPLY), routes(GroupTurn(input)))
            assertEquals(DeliverResponseProtocol.TOOL_NAMES.toList(), routes(active))
            assertEquals(routes(active), routes(GroupTurn.idle(input.thread, speaker.id, remote = true, delivery = config)))
            assertTrue(routes(active, preset.copy(supportsTools = false)).isEmpty())
        }
    }

    @Test fun bothHostsRequireARealReturnChannelAndOnlyScheduledRunsReportTasks() {
        val files = LocalDirectoryWorkspace(temporary.newFolder())
        val hosts = listOf(TurnWorkspaces(files, LOCAL_WORKSPACE_ID, emptyList()))
        val report = com.henry.dalapp.tasks.REPORT_TASK
        val public = setOf(IMAGE_GENERATE_TOOL_NAME, GENERATE_SPEECH_TOOL, ToolNames.PRESENT)
        val expected = mapOf(
            AssistantEntry.Private to public,
            AssistantEntry.Replacement to public,
            AssistantEntry.FollowUp to public,
            AssistantEntry.Scheduled to public + report,
            AssistantEntry.Delegated(true) to setOf(IMAGE_GENERATE_TOOL_NAME),
            AssistantEntry.Delegated(false) to emptySet(),
        )
        fun tool(name: String) = object : AgentTool {
            override val definition = ToolDefinition(name, name, kotlinx.serialization.json.buildJsonObject {})
            override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject): ToolExecutionResult =
                error("Assembly must not execute a service")
        }
        for (host in hosts) for ((entry, allowed) in expected) {
            val registry = assembleAssistantTools(ModelPreset(name = "tools"), host, entry = entry,
                serviceTools = { listOf(tool(IMAGE_GENERATE_TOOL_NAME), tool(GENERATE_SPEECH_TOOL)) }, taskReport = tool(report))
            assertEquals(allowed, registry.definitions().map { it.name }.intersect(public + report))
        }
    }

    @Test fun bothHostsAcceptOnlyReleasedHandoffArtAsACompleteReplyWithoutText() = kotlinx.coroutines.test.runTest {
        val files = LocalDirectoryWorkspace(temporary.newFolder())
        val preset = ModelPreset(name = "agent", model = "mock")
        val image = MessageAttachment(name = "icon.png", mimeType = "image/png", localPath = "icon", kind = AttachmentKind.IMAGE)
        val handoff = AssistantEntry.Delegated(true)
        val hosts = listOf(TurnWorkspaces(files, LOCAL_WORKSPACE_ID, emptyList()))
        for (host in hosts) for ((entry, product) in listOf(
            handoff to image, handoff to image.copy(awaitingReview = true), handoff to null, AssistantEntry.Private to image,
        )) {
            val acceptsImageOnly = entry == handoff && product == image
            var generations = 0
            val draw = object : AgentTool {
                override val definition = ToolDefinition(IMAGE_GENERATE_TOOL_NAME, "draw", kotlinx.serialization.json.buildJsonObject {}, readOnly = false)
                override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject): ToolExecutionResult {
                    generations++
                    return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}", attachments = listOf(product ?: image),
                        privateToTurn = product == null)
                }
            }
            val registry = assembleAssistantTools(preset, host, entry = entry, serviceTools = { listOf(draw) })
            var requests = 0
            val adapter = object : LlmAdapter {
                override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
                override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                    val log = RequestLogEntry(provider = preset.provider, model = preset.model, url = "mock")
                    return when (++requests) {
                        1 -> LlmChatResult("Working", toolCalls = listOf(ToolCall("draw", IMAGE_GENERATE_TOOL_NAME, "{}")), requestLog = log)
                        2 -> LlmChatResult("", requestLog = log)
                        else -> LlmChatResult("Final text", requestLog = log)
                    }
                }
            }
            val rows = AgentRunner(adapter).run(preset, "", emptyList(), registry, ApprovalMode.AUTO, object : ApprovalRequester {
                override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = error("Unexpected approval")
            })
            val result = TurnConclusion(rows)
            assertEquals(1, generations)
            assertEquals(if (acceptsImageOnly) 2 else 3, requests)
            if (acceptsImageOnly) {
                assertNull(result.delegationFailure)
                assertEquals(listOf(image), result.images)
                assertTrue(result.answer.isEmpty())
                assertEquals(MessageRole.TOOL, rows.last().role)
            } else {
                assertEquals("Final text", result.answer)
                if (entry == handoff) assertTrue(result.images.isEmpty())
            }
        }
    }

    @Test fun textOnlyModelsDoNotRegisterOrLoadTools() {
        val workspace = LocalDirectoryWorkspace(temporary.newFolder())
        val registry = assembleAssistantTools(
            preset = ModelPreset(name = "plain", supportsTools = false),
            workspace = TurnWorkspaces(workspace, LOCAL_WORKSPACE_ID, emptyList()),
            entry = AssistantEntry.Private, delivery = DeliverResponseConfig(enabled = true),
            assistantTools = { error("Assistant tools must not be loaded") },
            serviceTools = { error("Service tools must not be loaded") },
            mcp = { error("MCP tools must not be loaded") },
        )
        assertTrue(registry.definitions().isEmpty())
    }

    @Test fun hostAssistantRunsCommandsInItsOwnWorkspaceOrAGrantedProjectUntilTheGrantIsRevoked() = kotlinx.coroutines.test.runTest {
        val phone = assembleAssistantTools(ModelPreset(name = "agent"),
            TurnWorkspaces(LocalDirectoryWorkspace(temporary.newFolder()), LOCAL_WORKSPACE_ID, emptyList()), entry = AssistantEntry.Private)
        assertNull(phone.find(ToolNames.SHELL))

        val ran = mutableListOf<Pair<String, String>>()
        fun shell(place: String) = object : ShellExecutionPort {
            override suspend fun prepareCommand(command: String, relativeWorkingDir: String, timeoutMs: Long) =
                PreparedCommand(relativeWorkingDir.ifEmpty { "." }) { ran += place to command; ShellExecResult(0, place, "") }
            override suspend fun openInteractiveTerminal(cols: Int, rows: Int) = error("Unexpected terminal")
        }
        val ownRoot = temporary.newFolder()
        val projectRoot = temporary.newFolder().also { it.resolve("README.md").writeText("project") }
        var granted = true
        val own = LocalDirectoryWorkspace(ownRoot, EnvironmentStatus(LOCAL_WORKSPACE_ID, "own", EnvironmentKind.SERVER_WORKSPACE, ownRoot.path, true))
        val project = RemoteTarget("repo", "dalapp", kind = EnvironmentKind.PROJECT_WORKSPACE, current = { granted }) {
            WorkspaceEndpoint(LocalDirectoryWorkspace(projectRoot,
                EnvironmentStatus("repo", "dalapp", EnvironmentKind.PROJECT_WORKSPACE, projectRoot.path, true)), shell("project"))
        }
        val host = assembleAssistantTools(ModelPreset(name = "agent"),
            TurnWorkspaces(own, LOCAL_WORKSPACE_ID, listOf(project), ownShell = shell("own")), entry = AssistantEntry.Private)
        val command = checkNotNull(host.find(ToolNames.SHELL))
        val targets = command.definition.parametersSchema.getValue("properties").jsonObject.getValue("workspace").jsonObject
        assertEquals(setOf(LOCAL_WORKSPACE_ID, "repo"), targets.getValue("enum").jsonArray.map { it.jsonPrimitive.content }.toSet())
        fun call(json: String) = kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject

        assertEquals(ToolOutcomeStatus.SUCCEEDED, command.execute(call("""{"command":"git status"}""")).status)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, command.execute(call("""{"command":"git status","workspace":"repo"}""")).status)
        val read = checkNotNull(host.find(ToolNames.READ)).execute(call("""{"path":"README.md","workspace":"repo"}"""))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, read.status)
        assertEquals(listOf("own" to "git status", "project" to "git status"), ran)

        // Approved before revocation, dispatched after: the folder is no longer reachable.
        val pending = command.prepare(call("""{"command":"git push","workspace":"repo"}"""))
        granted = false
        assertEquals(ToolOutcomeStatus.FAILED, pending().status)
        assertEquals(ToolOutcomeStatus.FAILED, command.execute(call("""{"command":"git log","workspace":"repo"}""")).status)
        assertEquals(2, ran.size)
    }

    @Test fun deliveryNeedsExplicitEnabledConfigAndImagesNeedVisionAndSnapshot() {
        val workspace = TurnWorkspaces(LocalDirectoryWorkspace(temporary.newFolder()), LOCAL_WORKSPACE_ID, emptyList())
        val snapshot = ImageSnapshot { _, _, _ -> error("Registration must not snapshot a file") }
        fun names(delivery: DeliverResponseConfig?, vision: Boolean, images: ImageSnapshot?) = assembleAssistantTools(
            ModelPreset(name = "agent", supportsVision = vision), workspace, images = images, delivery = delivery, entry = AssistantEntry.Private,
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
