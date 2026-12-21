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
    private val replica: ServerReplica,
) {
    private val services = ServerServices()
    data class Permissions(val memory: Long?, val tools: Map<String, Long>, val skills: Map<String, Long>,
                           val services: Map<String, Long>)
    fun permissions(config: ServerConfig) = Permissions(replica.accessGrant,
        config.mcps.mapValues { it.value.revision }, config.skills.mapValues { it.value.revision },
        config.services.mapValues { it.value.revision })

    suspend fun run(
        assistant: HostAssistant,
        config: ServerConfig,
        model: ModelPreset,
        run: com.henry.dalapp.host.HostRun,
        handoffs: ServerHandoffs,
        cancelContinuations: suspend () -> Boolean,
        approvals: ApprovalRequester,
        onToolStart: () -> Unit,
        onDraft: (AgentMessage) -> Unit,
        group: GroupTurn?,
        commit: suspend (AgentMessage) -> Unit,
    ): List<AgentMessage> {
        val id = assistant.id
        val history = if (group == null) store.history(id, run.journal)
            else group.history(store.groupWork(id, run.groupId, run.id))
        val question = history.last()
        check(question.role == MessageRole.USER || (run.journal.isEmpty() && question.isDelegationEvent))
        currentCoroutineContext().ensureActive()
        val workspace = store.files.directory(id, "workspace")
        val memory = store.files.directory(id, "memory")
        val shared = replica.access()
        currentCoroutineContext().ensureActive()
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
            val images = history.flatMap { it.attachments }.filterTo(mutableListOf()) { it.kind == AttachmentKind.IMAGE }
            val registry = assembleAssistantTools(
                preset = model,
                workspace = AssistantToolWorkspace.FilesOnly(workspacePort),
                memory = FileSpace.markdown(memory.toFile(), kind) {},
                shared = shared?.files,
                skills = if (skills.isEmpty()) null else AssistantSkillTools(read = { key -> skills.singleOrNull { it.id == key } }),
                assistantTools = { buildList {
                    add(commands.tool(workspace))
                    if (group != null) add(group.tool())
                    if (run.journal.isEmpty()) {
                        addAll(handoffs.tools())
                        add(cancelContinuationsTool(cancelContinuations))
                    }
                } },
                serviceTools = { services.tools(config, id, run, store, images) },
                mcp = { mcpTools },
            )
            // Reuse the admitted model so the same sharing lease also covers summary requests.
            val mediaAdapter = adapter.withGeneratedImages(store, id)
            val compression = ContextCompactor(mediaAdapter).newRun(ContextBudget.DEFAULT_THRESHOLD, model, {}, {})
            val base = DalappPrompts.buildSystemPrompt(profile, memoryDirectory(memory), supportsTools = model.supportsTools,
                home = DalappPrompts.Home.Server(sharedPending = shared?.pending == true), sharedDirectory = shared?.directory,
                skillCatalog = if (model.supportsTools) SkillActivationProjector.buildCatalogPrompt(skills) else "")

            val prompt = group?.prompt(base, model.supportsTools) ?: base
            return AgentRunner(mediaAdapter).run(model, prompt, history, registry, assistant.mode, approvals,
                conversationId = run.journal.ifEmpty { id },
                beforeRequest = { request ->
                    if (group == null) compression.prepareRequest(request, commit) else group.prepare(request, compression, commit)
                },
                onStreamDraft = onDraft, onEvent = { event ->
                    when (event) {
                        is AgentRunEvent.AssistantCommitted -> commit(event.message)
                        is AgentRunEvent.ToolStarted -> onToolStart()
                        is AgentRunEvent.ToolFinished -> {
                            commit(event.message)
                            event.message.attachments.filterTo(images) { it.kind == AttachmentKind.IMAGE }
                        }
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
