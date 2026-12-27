package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.AssistantEntry
import com.henry.dalapp.env.CommandSession
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.LOCAL_WORKSPACE_ID
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.TurnWorkspaces
import com.henry.dalapp.env.assembleAssistantTools
import com.henry.dalapp.env.isFileStagingPath
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.tasks.ScheduledExecution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import com.henry.dalapp.env.conversationTools
import com.henry.dalapp.env.GroupFileSnapshot
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Path

/** The model/tool boundary. The caller owns admission, durability, approvals and cancellation. */
internal class ServerTurn(
    private val store: ServerStore,
    private val adapter: LlmAdapter,
    private val mcp: ServerMcp,
    private val commands: ServerCommands,
    private val replica: ServerReplica,
    private val projects: ServerProjects,
) {
    private val services = ServerServices()

    suspend fun translate(owner: String, text: String, model: ModelPreset): String =
        adapter.streamChat(messageTranslationRequest(text, model, owner)).text.trim()
    data class Permissions(val memory: Long?, val tools: Map<String, Long>, val skills: Map<String, Long>,
                           val services: Map<String, Long>, val userRevision: Long)
    fun permissions(config: ServerConfig) = Permissions(replica.accessGrant,
        config.mcps.mapValues { it.value.revision }, config.skills.mapValues { it.value.revision },
        config.services.mapValues { it.value.revision }, config.userRevision)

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
        scheduled: ScheduledExecution?,
        replaceProfile: suspend (ResidentProfile, ResidentProfile) -> Boolean,
        effects: TurnEffects, followingUp: Boolean, replyContinuation: ReplyContinuation?,
        onModelTurn: () -> Unit, onInterruptedReply: suspend (AgentMessage) -> Unit,
        onCommands: (CommandSession?) -> Unit = {},
        commit: suspend (AgentMessage, Set<String>) -> Unit,
    ): List<AgentMessage> {
        val id = assistant.id
        val regeneration = if (group == null) store.regenerationHistory(id, run.id) else null
        val journal = replyContinuation?.history ?: regeneration ?: store.history(id, run.journal)
        val history = if (group == null) journal
            else group.history(store.groupWork(id, run.groupId, run.id)).dropLast(1) + journal
        val question = if (group != null) journal.first()
            else replyContinuation?.question ?: regeneration?.last { it.role == MessageRole.USER } ?: journal.last()
        check(if (followingUp) run.journal.isEmpty() && question.isDelegationResume else question.role == MessageRole.USER)
        return withInput(assistant, config, model, run, history, handoffs, cancelContinuations, group,
            executing = true, regeneration = regeneration != null, followingUp = followingUp, currentAttachments = question.attachments,
            groupFiles = groupFiles, schedules = schedules, scheduled = scheduled, guests = approvals as? GuestPortraits,
            replaceProfile = replaceProfile, userGrant = userGrant, onCommands = onCommands) { input, registry, images ->
            val mediaAdapter = adapter.withGeneratedImages(store, id, run.id.takeIf { run.isGroup }.orEmpty())
            val compression = compaction(mediaAdapter, config, model)
            onModelTurn()
            AgentRunner(mediaAdapter).run(model, input.systemPrompt, history, registry, scheduled?.approval ?: assistant.mode, approvals,
                conversationId = input.conversationId, awaitingDelegations = awaitingDelegations, effects = effects,
                replyContinuation = replyContinuation,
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
                            images.addAll(event.message.referenceImages(group != null))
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
            com.henry.dalapp.host.groupContextSnapshot(input, config.compaction, config.summaryPreset(model) != null,
                prelude = group.prelude(model))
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
        group: GroupTurn?, executing: Boolean = false, regeneration: Boolean = false, followingUp: Boolean = false,
        currentAttachments: List<MessageAttachment> = emptyList(),
        userGrant: Long? = null, groupFiles: ServerGroupAttachments? = null, schedules: ServerScheduleAccess? = null,
        guests: GuestPortraits? = null, scheduled: ScheduledExecution? = null,
        replaceProfile: suspend (ResidentProfile, ResidentProfile) -> Boolean = { _, _ -> error("No active turn") },
        onCommands: (CommandSession?) -> Unit = {},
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
        ), links = serverPlatform.workspace.fileLinks)
        val profile = ResidentProfile(assistant.name, assistant.identity, assistant.soul, config.user, assistant.expression)
        val entry = when {
            group != null -> AssistantEntry.Group(group)
            run.issuer.isNotEmpty() -> AssistantEntry.Delegated(store.canReturnHandoffImages(id, run))
            run.taskId.isNotEmpty() -> AssistantEntry.Scheduled
            regeneration -> AssistantEntry.Replacement
            followingUp -> AssistantEntry.FollowUp
            else -> AssistantEntry.Private
        }
        val skills = config.skills.values.mapNotNull { it.item }.filter { it.enabled }.associateByTo(linkedMapOf()) { it.id }
        val readSkill: (String) -> SkillDocument? = skills::get
        val sessions = mutableListOf<ServerMcpSession>()
        val commandSession = CommandSession()
        try {
            // Only an executing turn exposes live command output; readers lose it before the session closes.
            if (executing) onCommands(commandSession)
            val mcpTools = mcp.tools(model, executing, config.mcps, sessions)
            val images = history.flatMapTo(mutableListOf()) { it.referenceImages(group != null) }
            val snapshots = if (model.canReadWorkspaceImages) ServerImageSnapshot(store, id, run.id) else null
            val ownShell = commands.shell.open(workspace, emptyList())
            val routed = TurnWorkspaces(workspacePort, LOCAL_WORKSPACE_ID, projects.targets(id), commandSession,
                ownShell, commands.shellNote)
            val registry = assembleAssistantTools(
                preset = model,
                workspace = routed,
                images = snapshots,
                preview = snapshots?.let(::ServerSlidePreview),
                memory = personalMemory,
                shared = shared?.files,
                readSkill = readSkill,
                assistantTools = { buildList {
                    add(commands.runtimeTool(ownShell, commandSession))
                    addAll(entry.conversationTools(
                        store.conversationHistory(id, config.serverId),
                        UpdateProfileTool(profile, canEditUser = config.userRevision > 0 && userGrant == config.userRevision, replace = replaceProfile),
                        SkillSaveTool(readSkill) { _, saved ->
                            // The phone committed this proposal before releasing the approval.
                            if (saved.enabled) skills[saved.id] = saved
                            saved
                        },
                        { serverScheduleTools(assistant, model, schedules) },
                    ) { handoffs.tools() + cancelContinuationsTool(cancelContinuations) })
                } },
                serviceTools = { services.tools(config, id, run, store, entry.imageReferences { images }) },
                mcp = { mcpTools },
                entry = entry,
                taskReport = scheduled?.report,
                groupFile = group?.let { GroupFileSnapshot { name, mime, bytes -> store.saveGroupFile(id, run.id, name, mime, bytes) } },
                turnAttachmentTool = store.turnAttachmentTool(id, run, currentAttachments, group?.input, groupFiles),
            )
            if (model.supportsTools) {
                registry.enableExpression(profile, services.expression(config, assistant, run, store, guests), entry.interactive)
            }
            val definitions = registry.definitions()
            val base = DalappPrompts.buildSystemPrompt(profile, memoryDirectory(memory), supportsTools = model.supportsTools,
                workspaceSummary = routed.description,
                home = serverPlatform.home(sharedPending = shared?.pending == true), sharedDirectory = shared?.directory,
                tools = definitions, handoff = (entry as? AssistantEntry.Delegated)?.drawing(model, profile, definitions),
                skillCatalog = if (model.supportsTools) SkillActivationProjector.buildCatalogPrompt(skills.values.toList()) else "")

            val prompt = group?.prompt(base, model.supportsTools) ?: (base + scheduled?.context().orEmpty())
            val input = LlmChatRequest(model, prompt, history, definitions, run.journal.ifEmpty { id })
            return use(input, registry, images)
        } finally {
            if (executing) onCommands(null)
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
    val files = checkNotNull(memoryPaths(root) { it.endsWith(".md", ignoreCase = true) && !isFileStagingPath(it) })
    return MemoryDirectory.from(files) { path ->
        val parts = path.split('/')
        serverPlatform.workspace.atDirectory(root, parts.dropLast(1)) { directory ->
            val leaf = Path.of(parts.last())
            directory.checked(leaf)
            directory.openReadChannel(leaf).use { channel ->
                val header = java.nio.channels.Channels.newInputStream(channel).readNBytes(4 * MemoryDescription.headerLimit)
                MemoryDescription.parse(header.decodeToString())
            }
        }
    }
}
