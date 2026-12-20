package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.AssistantSkillTools
import com.henry.dalapp.env.AssistantToolWorkspace
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.FileSpace
import com.henry.dalapp.env.LOCAL_WORKSPACE_ID
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.assembleAssistantTools
import com.henry.dalapp.env.isFileStagingPath
import com.henry.dalapp.host.HostAssistant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** The model/tool boundary. The caller owns admission, durability, approvals and cancellation. */
internal class ServerTurn(
    private val store: ServerStore,
    private val adapter: LlmAdapter,
    private val mcpFactory: ServerMcpFactory,
    val commands: ServerCommandFactory,
) {
    suspend fun run(
        assistant: HostAssistant,
        config: ServerConfig,
        model: ModelPreset,
        run: com.henry.dalapp.host.HostRun,
        handoffs: ServerHandoffs,
        approvals: ApprovalRequester,
        onToolStart: () -> Unit,
        onDraft: (AgentMessage) -> Unit,
        commit: suspend (AgentMessage) -> Unit,
    ): List<AgentMessage> {
        val id = assistant.id
        val history = store.history(id, run.journal)
        val question = history.last()
        check(question.role == MessageRole.USER)
        currentCoroutineContext().ensureActive()
        val workspace = store.files.directory(id, "workspace")
        val memory = store.files.directory(id, "memory")
        val kind = EnvironmentKind.SERVER_WORKSPACE
        val workspacePort = LocalDirectoryWorkspace(workspace.toFile(), EnvironmentStatus(
            LOCAL_WORKSPACE_ID, kind.labelZh, kind, workspace.toString(), true,
        ))
        val profile = ResidentProfile(assistant.name, assistant.identity, assistant.soul, config.user)
        val skills = config.skills.values.mapNotNull { it.item }.filter { it.enabled }
        val sessions = mutableListOf<ServerMcpSession>()
        try {
            val mcpTools = if (model.supportsTools) config.mcps.values.mapNotNull { it.item }.filter { it.enabled }.flatMap { server ->
                currentCoroutineContext().ensureActive()
                val session = mcpFactory.open(server).also(sessions::add)
                try { session.tools() } catch (e: CancellationException) { throw e } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    emptyList() // Isolate discovery failures to the unreachable endpoint.
                }
            } else emptyList()
            val registry = assembleAssistantTools(
                preset = model,
                workspace = AssistantToolWorkspace.FilesOnly(workspacePort),
                memory = FileSpace.markdown(memory.toFile(), kind) {},
                skills = if (skills.isEmpty()) null else AssistantSkillTools(read = { key -> skills.singleOrNull { it.id == key } }),
                assistantTools = { buildList {
                    commands.tool(assistant.commands, workspace)?.let { add(it) }
                    if (run.taskId.isEmpty() && question.delegationSource == null) addAll(handoffs.tools())
                } },
                mcp = { mcpTools },
            )
            // Reuse the admitted model so the same sharing lease also covers summary requests.
            val compression = ContextCompactor(adapter).newRun(ContextBudget.DEFAULT_THRESHOLD, model, {}, {})
            return AgentRunner(adapter).run(model,
                DalappPrompts.buildSystemPrompt(profile, memoryDirectory(memory), supportsTools = model.supportsTools,
                    skillCatalog = if (model.supportsTools) SkillActivationProjector.buildCatalogPrompt(skills) else ""),
                history, registry, assistant.mode, approvals, conversationId = run.journal.ifEmpty { id },
                beforeRequest = { request -> compression.prepareRequest(request, commit) },
                onStreamDraft = onDraft, onEvent = { event ->
                    when (event) {
                        is AgentRunEvent.AssistantCommitted -> commit(event.message)
                        is AgentRunEvent.ToolStarted -> onToolStart()
                        is AgentRunEvent.ToolFinished -> commit(event.message)
                        else -> Unit // Request logs contain provider details and are not chat records.
                    }
                })
        } finally {
            sessions.forEach { it.close() }
        }
    }
}

private fun memoryDirectory(root: Path): MemoryDirectory {
    val files = Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && it.fileName.toString().endsWith(".md", ignoreCase = true) }
            .map { root.relativize(it).joinToString("/") }.filter { !isFileStagingPath(it) }.toList()
    }
    return MemoryDirectory.from(files) { path ->
        Files.newInputStream(root.resolve(path), NOFOLLOW_LINKS).use { input ->
            MemoryDescription.parse(input.readNBytes(4 * MemoryDescription.headerLimit).decodeToString())
        }
    }
}
