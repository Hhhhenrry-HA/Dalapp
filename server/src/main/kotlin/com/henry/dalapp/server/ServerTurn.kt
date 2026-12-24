package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.AssistantToolWorkspace
import com.henry.dalapp.env.CommandSession
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.LOCAL_WORKSPACE_ID
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.assembleAssistantTools
import com.henry.dalapp.env.isFileStagingPath
import com.henry.dalapp.host.HostAssistant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import com.henry.dalapp.env.conversationTools
import com.henry.dalapp.env.GroupFileSnapshot
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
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

    suspend fun translate(owner: String, text: String, model: ModelPreset): String =
        adapter.streamChat(messageTranslationRequest(text, model, owner)).text.trim()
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
        awaitingDelegations: suspend () -> Boolean,
        approvals: ApprovalRequester,
        onActivity: suspend (ToolCall, Boolean) -> Unit,
        onDraft: (AgentMessage) -> Unit,
        group: GroupTurn?,
        groupFiles: ServerGroupAttachments?,
        userGrant: Long?,
        schedules: ServerScheduleAccess,
        replaceProfile: suspend (ResidentProfile, ResidentProfile) -> Boolean,
        onInterruptedReply: suspend (AgentMessage) -> Unit,
        commit: suspend (AgentMessage, Set<String>) -> Unit,
    ): List<AgentMessage> {
        val id = assistant.id
        val regeneration = store.regenerationHistory(id, run.id)
        val history = if (group == null) regeneration ?: store.history(id, run.journal)
            else group.history(store.groupWork(id, run.groupId, run.id)).dropLast(1) + store.history(id, run.journal).first()
        val question = history.last()
        check(question.role == MessageRole.USER || (run.journal.isEmpty() && question.isDelegationEvent))
        return withInput(assistant, config, model, run, history, handoffs, cancelContinuations, group,
            regeneration = regeneration != null, currentAttachments = question.attachments,
            groupFiles = groupFiles, schedules = schedules, guests = approvals as? GuestPortraits,
            replaceProfile = replaceProfile, userGrant = userGrant) { input, registry, images ->
            val mediaAdapter = adapter.withGeneratedImages(store, id, run.id.takeIf { run.isGroup }.orEmpty())
            val compression = compaction(mediaAdapter, config, model)
            AgentRunner(mediaAdapter).run(model, input.systemPrompt, history, registry, assistant.mode, approvals,
                conversationId = input.conversationId, awaitingDelegations = awaitingDelegations,
                contextRevisions = if (run.journal.isEmpty() && group == null) emptyMap() else null,
                beforeRequest = { request ->
                    val save: suspend (AgentMessage) -> Unit = { commit(it, emptySet()) }
                    if (group == null) compression.prepareRequest(request, save) else group.prepare(request, compression, save)
                },
                onStreamDraft = onDraft, onEvent = { event ->
                    when (event) {
                        is AgentRunEvent.AssistantCommitted -> commit(event.message, emptySet())
                        is AgentRunEvent.AssistantInterrupted -> onInterruptedReply(event.message)
                        is AgentRunEvent.ToolStarted -> onActivity(event.call, true)
                        is AgentRunEvent.ParallelCompleted -> onActivity(event.call, false)
                        is AgentRunEvent.WorkFinished -> commit(event.message, emptySet())
                        is AgentRunEvent.ToolFinished -> {
                            commit(event.message, event.reviewedMedia)
                            event.message.attachments.filterTo(images) { it.kind == AttachmentKind.IMAGE }
                        }
                        else -> Unit // Request logs contain provider details and are not chat records.
                    }
                })
        }
    }

    suspend fun context(
        assistant: HostAssistant, config: ServerConfig, model: ModelPreset, history: List<AgentMessage>, handoffs: ServerHandoffs,
        userGrant: Long?,
    ): com.henry.dalapp.host.HostContext {
        val run = com.henry.dalapp.host.HostRun("", ServerEngine.RUNNING)
        val receipts = conversationUsage(history)
        // The idle estimate excludes the attachment reader; the composer prices it with its draft.
        val estimate = try {
            withTimeoutOrNull(6_000) {
                withInput(assistant, config, model, run, history, handoffs, { false }, null, userGrant = userGrant) { input, _, _ ->
                    ContextProjection.project(input)
                }
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        val available = config.summaryPreset(model) != null
        return com.henry.dalapp.host.HostContext(estimate?.tokens, ContextBudget.inputLimit(model),
            config.compaction.trigger(model), available && estimate != null && ContextBudget.canCompact(history, model),
            receipts.lastInput, estimate?.source == InputSource.REPORTED, receipts.cache,
            compaction = config.compaction, compactionAvailable = available)
    }

    suspend fun groupContext(
        assistant: HostAssistant, config: ServerConfig, model: ModelPreset, group: GroupTurn, handoffs: ServerHandoffs,
        userGrant: Long?,
    ): com.henry.dalapp.host.HostContext? = withTimeoutOrNull(6_000) {
        val groupId = group.input.thread.id
        val run = com.henry.dalapp.host.HostRun("estimate", ServerEngine.RUNNING, groupId = groupId)
        val history = group.history(store.groupWork(assistant.id, groupId, ""))
        withInput(assistant, config, model, run, history, handoffs, { false }, group, userGrant = userGrant) { input, _, _ ->
            com.henry.dalapp.host.groupContextSnapshot(input, config.compaction, config.summaryPreset(model) != null)
        }
    }

    suspend fun compact(
        assistant: HostAssistant, config: ServerConfig, model: ModelPreset, run: com.henry.dalapp.host.HostRun,
        history: List<AgentMessage>, handoffs: ServerHandoffs, group: GroupTurn?, userGrant: Long?,
    ): AgentMessage? = withInput(assistant, config, model, run, history, handoffs, { false }, group, userGrant = userGrant) { input, _, _ ->
        val compression = compaction(adapter.withGeneratedImages(store, assistant.id), config, model)
        if (group == null) compression.prepare(input, manual = true) else group.prepare(input, compression) { }
    }

    private fun compaction(adapter: LlmAdapter, config: ServerConfig, model: ModelPreset) =
        ContextCompactor(adapter).newRun(config.compaction.percent, config.summaryPreset(model), {}, {})

    private suspend fun <T> withInput(
        assistant: HostAssistant, config: ServerConfig, model: ModelPreset, run: com.henry.dalapp.host.HostRun,
        history: List<AgentMessage>, handoffs: ServerHandoffs, cancelContinuations: suspend () -> Boolean,
        group: GroupTurn?, regeneration: Boolean = false, currentAttachments: List<MessageAttachment> = emptyList(),
        userGrant: Long? = null, groupFiles: ServerGroupAttachments? = null, schedules: ServerScheduleAccess? = null,
        guests: GuestPortraits? = null,
        replaceProfile: suspend (ResidentProfile, ResidentProfile) -> Boolean = { _, _ -> error("No active turn") },
        use: suspend (LlmChatRequest, ToolRegistry, MutableList<MessageAttachment>) -> T,
    ): T {
        val id = assistant.id
        currentCoroutineContext().ensureActive()
        val workspace = store.files.directory(id, "workspace")
        val (memory, personalMemory) = store.files.memory(id)
        val shared = replica.access()
        currentCoroutineContext().ensureActive()
        val kind = EnvironmentKind.SERVER_WORKSPACE
        val workspacePort = LocalDirectoryWorkspace(workspace.toFile(), EnvironmentStatus(
            LOCAL_WORKSPACE_ID, kind.labelZh, kind, workspace.toString(), true,
        ))
        val profile = ResidentProfile(assistant.name, assistant.identity, assistant.soul, config.user, assistant.expression)
        val interactive = run.taskId.isEmpty() && run.issuer.isEmpty() && history.lastOrNull()?.isDelegationEvent != true
        val skills = config.skills.values.mapNotNull { it.item }.filter { it.enabled }.associateByTo(linkedMapOf()) { it.id }
        val readSkill: (String) -> SkillDocument? = skills::get
        val sessions = mutableListOf<ServerMcpSession>()
        val commandSession = CommandSession()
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
                workspace = AssistantToolWorkspace.FilesOnly(workspacePort, commandSession),
                memory = personalMemory,
                shared = shared?.files,
                readSkill = readSkill,
                assistantTools = { buildList {
                    addAll(commands.tools(workspace, commandSession))
                    if (run.issuer.isEmpty()) addAll(conversationTools(
                        store.conversationHistory(id, config.serverId),
                        UpdateProfileTool(profile, canEditUser = config.userRevision > 0 && userGrant == config.userRevision, replace = replaceProfile),
                        SkillSaveTool(readSkill) { _, saved ->
                            // The phone committed this proposal before releasing the approval.
                            if (saved.enabled) skills[saved.id] = saved
                            saved
                        },
                        serverScheduleTools(assistant, model, schedules), group, interactive, regenerating = regeneration,
                    ) {
                        if (run.journal.isEmpty()) handoffs.tools() + cancelContinuationsTool(cancelContinuations)
                        else emptyList()
                    })
                } },
                serviceTools = { services.tools(config, id, run, store, images) },
                mcp = { mcpTools },
                workProducts = run.issuer.isEmpty(),
                groupFile = group?.let { GroupFileSnapshot { name, mime, bytes -> store.saveGroupFile(id, run.id, name, mime, bytes) } },
                turnAttachmentTool = store.turnAttachmentTool(id, run, currentAttachments, group?.input, groupFiles),
            )
            if (model.supportsTools) {
                registry.enableExpression(profile, group, services.expression(config, assistant, run, store, guests), interactive)
            }
            val base = DalappPrompts.buildSystemPrompt(profile, memoryDirectory(memory), supportsTools = model.supportsTools,
                home = DalappPrompts.Home.Server(sharedPending = shared?.pending == true), sharedDirectory = shared?.directory,
                tools = registry.definitions(), delegated = run.issuer.isNotEmpty(),
                skillCatalog = if (model.supportsTools) SkillActivationProjector.buildCatalogPrompt(skills.values.toList()) else "")

            val prompt = group?.prompt(base, model.supportsTools) ?: base
            val input = LlmChatRequest(model, prompt, history, registry.definitions(), run.journal.ifEmpty { id })
            return use(input, registry, images)
        } finally {
            try {
                commandSession.close()
                withContext(NonCancellable) { commandSession.awaitClosed() }
            } finally {
                sessions.forEach { it.close() }
            }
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
