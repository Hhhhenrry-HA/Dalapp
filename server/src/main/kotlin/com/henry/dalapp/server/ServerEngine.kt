package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.EnvironmentKind
import com.henry.dalapp.env.EnvironmentStatus
import com.henry.dalapp.env.LOCAL_WORKSPACE_ID
import com.henry.dalapp.env.LocalDirectoryWorkspace
import com.henry.dalapp.env.isFileStagingPath
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostWire
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

internal class ServerEngine(
    private val store: ServerStore,
    private val scope: CoroutineScope,
    private val adapter: LlmAdapter,
    private val mcpFactory: ServerMcpFactory = TlsServerMcpFactory,
) {
    private val mutex = Mutex()
    // Written under the mutex; read lock-free by skill_read so revocation applies to the next read.
    @Volatile private var config = store.config()
    private val assistants = store.all().associateBy { it.assistant.id }.toMutableMap()
    private data class Approval(val id: String, val preview: String, val answer: CompletableDeferred<Boolean>)
    private class Live(val runId: String, val model: ModelPreset) {
        lateinit var job: Job
        var approval: Approval? = null
        var stopRequested = false
        var mcps: Map<String, McpServerConfig> = emptyMap()
        @Volatile var draft: AgentMessage? = null
    }
    private val live = mutableMapOf<String, Live>()

    init {
        // Never re-run a stored prompt or revive a pending approval on a new daemon process.
        for (record in assistants.values.toList()) if (record.active != null) {
            persist(ended(record, INTERRUPTED, "运行被中断。没有回执的操作需要先核对。"))
        }
    }

    suspend fun request(req: HostRequest): HostReply = mutex.withLock {
        if (req.action == "ping") return@withLock authenticatedReply()
        if (req.serverId != config.serverId || !validUuid(req.token)) return@withLock error("AUTH")
        if (req.action == "pair" && config.token.isEmpty()) {
            change(config.copy(token = req.token))
        }
        if (!java.security.MessageDigest.isEqual(config.token.toByteArray(), req.token.toByteArray())) {
            return@withLock error("AUTH")
        }
        if (req.action == "pair") return@withLock authenticatedReply()
        val reply = when (req.action) {
            "list" -> authenticatedReply().copy(assistants = assistants.values.map(::view))
            "create" -> create(req)
            "sync" -> sync(req)
            "user" -> syncUser(req)
            "skill" -> syncSkill(req)
            "mcp" -> syncMcp(req)
            "chat", "update", "delete", "send", "run", "approve", "stop" -> {
                val record = assistants[req.assistantId] ?: return@withLock error("NOT_FOUND")
                when (req.action) {
                    "chat" -> HostReply(true, assistants = listOf(view(record)), messages = record.history +
                        listOfNotNull(live[record.assistant.id]?.draft?.takeIf { draft -> record.history.lastOrNull()?.id != draft.id }))
                    "update" -> update(record, req)
                    "delete" -> delete(record)
                    "send" -> start(record, req)
                    "run" -> record.runs[req.runId]?.let { HostReply(true, run = viewRun(record, it.state)) } ?: error("NOT_FOUND")
                    "approve" -> approve(record, req)
                    else -> stop(record, req)
                }
            }
            else -> error("UNSUPPORTED")
        }
        if (reply.ok) reply.copy(serverId = config.serverId) else reply
    }

    private fun authenticatedReply() = HostReply(true, serverId = config.serverId, protocols = ProviderType.entries.map { it.name })
    private fun view(record: AssistantRecord) = record.assistant.copy(active = record.active?.let { viewRun(record, it) })
    private fun viewRun(record: AssistantRecord, run: HostRun): HostRun {
        val pending = live[record.assistant.id]?.takeIf { it.runId == run.id }?.approval
        return if (run.status == APPROVAL && pending != null) run.copy(approvalId = pending.id, preview = pending.preview) else run
    }
    private fun persist(record: AssistantRecord) { store.save(record); assistants[record.assistant.id] = record }
    private fun change(next: ServerConfig) { store.save(next); config = next }

    private fun create(req: HostRequest): HostReply {
        val id = req.assistantId.ifEmpty { UUID.randomUUID().toString() }
        if (!validUuid(id)) return error("INVALID")
        assistants[id]?.let { return HostReply(true, assistants = listOf(view(it))) }
        if (store.hasRecord(id)) return error("NOT_FOUND")
        if (!validPersona(req)) return error("INVALID")
        if (preset(req.modelId) == null) return error("MODEL_UNAVAILABLE")
        val assistant = HostAssistant(id, req.name.trim(), req.modelId, req.mode, identity = req.identity, soul = req.soul)
        persist(AssistantRecord(assistant))
        return HostReply(true, assistants = listOf(assistant))
    }

    private fun update(record: AssistantRecord, req: HostRequest): HostReply {
        if (record.activeId != null) return error("BUSY")
        if (!validPersona(req)) return error("INVALID")
        // Permit persona edits even when the originally selected model was revoked.
        if (record.assistant.modelId != req.modelId && preset(req.modelId) == null) return error("MODEL_UNAVAILABLE")
        val assistant = record.assistant.copy(name = req.name.trim(), modelId = req.modelId,
            mode = req.mode, identity = req.identity, soul = req.soul)
        persist(record.copy(assistant = assistant))
        return HostReply(true, assistants = listOf(assistant))
    }

    private fun delete(record: AssistantRecord): HostReply {
        if (record.activeId != null) return error("BUSY")
        val id = record.assistant.id
        store.save(AssistantRecord(HostAssistant(id, "", ""), deleted = true))
        assistants.remove(id)
        store.cleanFiles(id)
        return HostReply(true)
    }

    private fun sync(req: HostRequest): HostReply {
        val item = req.itemId
        val previous = config.providers[item]
        val provider = req.provider
        if (item.isBlank() || item.length > 256 || req.revision <= 0 || provider?.id?.let { it != item } == true) return error("INVALID")
        if (previous != null && req.revision <= previous.revision) {
            return if (req.revision == previous.revision && previous.provider == provider) synced(previous.revision)
            else error("STALE").copy(revision = previous.revision)
        }
        if (provider != null && (provider.models.any { it.id.isBlank() || it.modelId.isBlank() } ||
                provider.models.map { it.id }.toSet().size != provider.models.size)) return error("INVALID")
        change(config.copy(providers = config.providers + (item to ProviderRevision(req.revision, provider))))
        // Revoke the in-memory execution snapshot too; permissions are not carried into later requests.
        for (entry in live.values) if (entry.model.providerProfileId == item && preset(entry.model.id) != entry.model) {
            entry.job.cancel(CancellationException("Model configuration changed"))
        }
        return synced(req.revision)
    }

    private fun syncUser(req: HostRequest): HostReply {
        if (req.revision <= 0 || req.text.length > MAX_PROFILE) return error("INVALID")
        if (req.revision <= config.userRevision) {
            return if (req.revision == config.userRevision && req.text == config.user) synced(config.userRevision)
            else error("STALE").copy(revision = config.userRevision)
        }
        change(config.copy(user = req.text, userRevision = req.revision))
        return synced(req.revision)
    }

    private fun syncSkill(req: HostRequest): HostReply = syncItem(req, config.skills,
        { HostWire.json.decodeFromString<SkillDocument>(it) },
        { it.id == req.itemId && isValidSkillId(it.id) && it.name.isNotBlank() && it.body.isNotBlank() && it.body.length <= MAX_PROFILE * 4 },
    ) { change(config.copy(skills = it)) }

    private fun syncMcp(req: HostRequest): HostReply = syncItem(req, config.mcps,
        { HostWire.json.decodeFromString<McpServerConfig>(it) },
        { it.id == req.itemId && validMcp(it) },
    ) { next ->
        change(config.copy(mcps = next))
        // Like providers: a changed or revoked endpoint/credential must not stay usable by a running turn.
        val now = next[req.itemId]?.item?.takeIf { it.enabled }
        for (entry in live.values) if (entry.mcps[req.itemId]?.let { it != now } == true) {
            entry.job.cancel(CancellationException("MCP configuration changed"))
        }
    }

    /** Blank text is a durable tombstone. The same revision is idempotent only with identical content. */
    private fun <T> syncItem(
        req: HostRequest,
        current: Map<String, ItemRevision<T>>,
        decode: (String) -> T,
        valid: (T) -> Boolean,
        save: (Map<String, ItemRevision<T>>) -> Unit,
    ): HostReply {
        if (req.itemId.isBlank() || req.itemId.length > 256 || req.revision <= 0 || req.text.length > MAX_ITEM) return error("INVALID")
        val item = if (req.text.isEmpty()) null else try { decode(req.text) } catch (_: IllegalArgumentException) { return error("INVALID") }
        if (item != null && !valid(item)) return error("INVALID")
        val previous = current[req.itemId]
        if (previous != null && req.revision <= previous.revision) {
            return if (req.revision == previous.revision && previous.item == item) synced(previous.revision)
            else error("STALE").copy(revision = previous.revision)
        }
        save(current + (req.itemId to ItemRevision(req.revision, item)))
        return synced(req.revision)
    }

    private fun preset(id: String): ModelPreset? = config.providers.values.mapNotNull { row ->
        row.provider?.let { profile -> profile.models.singleOrNull { it.id == id }?.let(profile::toPreset) }
    }.singleOrNull()

    private fun start(record: AssistantRecord, req: HostRequest): HostReply {
        val id = record.assistant.id
        if (!validUuid(req.runId) || req.text.isBlank() || req.text.length > MAX_QUESTION || req.issuer.length > 256) return error("INVALID")
        record.runs[req.runId]?.let { previous ->
            val question = record.history.firstOrNull { it.id == previous.questionId }
            return if (question?.content == req.text && previous.state.issuer == req.issuer) HostReply(true, run = viewRun(record, previous.state))
            else error("INVALID")
        }
        if (req.modelId.isNotEmpty() && (req.modelId != record.assistant.modelId || req.mode != record.assistant.mode)) return error("STALE")
        if (record.active != null || live.size >= MAX_ACTIVE) return error("BUSY")
        val model = preset(record.assistant.modelId) ?: return error("MODEL_UNAVAILABLE")
        val question = AgentMessage(role = MessageRole.USER, content = req.text)
        val run = HostRun(req.runId, RUNNING, issuer = req.issuer)
        val accepted = record.copy(history = record.history + question, activeId = req.runId,
            runs = record.runs + (req.runId to StoredRun(run, question.id)))
        persist(accepted)
        val entry = Live(req.runId, model)
        entry.mcps = config.mcps.mapNotNull { (key, row) -> row.item?.takeIf { it.enabled }?.let { key to it } }.toMap()
        live[id] = entry
        val profile = ResidentProfile(record.assistant.name, record.assistant.identity, record.assistant.soul, config.user)
        // Enter the body's try/finally before cancellation is possible, then suspend at its first lock.
        entry.job = scope.launch(start = CoroutineStart.UNDISPATCHED) { execute(accepted, profile, entry) }
        return HostReply(true, run = run)
    }

    private fun approve(record: AssistantRecord, req: HostRequest): HostReply {
        val run = record.active ?: return error("STALE")
        val entry = live[record.assistant.id] ?: return error("STALE")
        val pending = entry.approval ?: return error("STALE")
        if (entry.stopRequested || !entry.job.isActive || run.id != req.runId || pending.id != req.approvalId) return error("STALE")
        val next = run.copy(status = RUNNING, approvalId = "", preview = "")
        persist(record.withRun(next))
        entry.approval = null
        pending.answer.complete(req.approved)
        return HostReply(true, run = next)
    }

    private fun stop(record: AssistantRecord, req: HostRequest): HostReply {
        val run = record.runs[req.runId]?.state ?: return error("NOT_FOUND")
        if (record.activeId != req.runId) return HostReply(true, run = run)
        val entry = live[record.assistant.id] ?: return error("STALE")
        entry.stopRequested = true
        entry.job.cancel()
        // Final state is committed by the run itself once it has left the tool/approval boundary.
        return HostReply(true, run = run)
    }

    private suspend fun execute(initial: AssistantRecord, profile: ResidentProfile, entry: Live) {
        val id = initial.assistant.id
        val model = entry.model
        var status = INTERRUPTED
        var detail = "运行被中断。没有回执的操作需要先核对。"
        val sessions = mutableListOf<ServerMcpSession>()
        try {
            val workspace = mutex.withLock { store.files(id, "workspace") }
            val memory = store.files(id, "memory")
            val tools = LocalDirectoryWorkspace(workspace.toFile(), EnvironmentStatus(
                LOCAL_WORKSPACE_ID, "服务器工作区", EnvironmentKind.LOCAL_LINUX, workspace.toString(), true,
            ))
            val directory = memoryDirectory(memory)
            val skills = config.skills.values.mapNotNull { it.item }.filter { it.enabled }
            val registry = ToolRegistry(if (model.supportsTools) {
                tools.createTools(LocalDirectoryWorkspace(memory.toFile()).files) + TaskPlanTool +
                    listOfNotNull(createReadSkillTool { key -> config.skills[key]?.item }.takeIf { skills.isNotEmpty() }) +
                    entry.mcps.values.flatMap { server ->
                        // An unreachable server only removes its own tools from this run.
                        val session = mcpFactory.open(server).also(sessions::add)
                        try { session.tools() } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                    }
            } else emptyList())
            val guarded = object : LlmAdapter by adapter {
                override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                    mutex.withLock { check(preset(model.id) == model) }
                    return adapter.streamChat(request, onDraft)
                }
            }
            val produced = AgentRunner(guarded).run(model,
                DalappPrompts.buildSystemPrompt(profile, directory, supportsTools = model.supportsTools,
                    skillCatalog = if (model.supportsTools) SkillActivationProjector.buildCatalogPrompt(skills) else ""),
                initial.history, registry, initial.assistant.mode, object : ApprovalRequester {
                    override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = awaitApproval(id, entry, call)
                    override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject) =
                        awaitApproval(id, entry, call, preview)
                }, conversationId = id, onStreamDraft = { entry.draft = it }, onEvent = { event ->
                    when (event) {
                        is AgentRunEvent.AssistantCommitted -> append(id, event.message) { entry.draft = null }
                        is AgentRunEvent.ToolFinished -> append(id, event.message)
                        else -> Unit // Request logs can contain provider details; never store them as conversation rows.
                    }
                })
            val answer = produced.lastOrNull { it.role == MessageRole.ASSISTANT }?.let {
                DeliverResponseProtocol.readableText(it, ToolReceipts(produced))
            }.orEmpty()
            when {
                produced.any { it.toolStatus == ToolOutcomeStatus.UNCONFIRMED } -> Unit
                answer.isBlank() -> { status = FAILED; detail = "助手没有返回可读结果。" }
                else -> { status = SUCCEEDED; detail = answer }
            }
        } catch (_: CancellationException) {
            // Status is derived under the lock from the exact cancellation request, not a transient approval.
        } catch (_: InterruptedReply) {
            // The provider stream did not commit a complete reply. Do not reissue it.
        } catch (_: Exception) {
            status = if (mutex.withLock { assistants.getValue(id).history.lastOrNull()?.toolCalls?.isNotEmpty() } == true) INTERRUPTED else FAILED
            if (status == FAILED) detail = "助手未能完成请求，请核对模型服务或查看对话。"
        } finally {
            for (session in sessions) session.close()
            withContext(NonCancellable) {
                mutex.withLock {
                    val latest = assistants.getValue(id)
                    val stopped = entry.stopRequested
                    persist(ended(latest, if (stopped) STOPPED else status,
                        if (stopped) "已停止；已执行的操作不会撤销。" else detail, entry.draft))
                    live.remove(id)
                }
            }
        }
    }

    private suspend fun append(id: String, message: AgentMessage, committed: () -> Unit = {}) = mutex.withLock {
        val record = assistants.getValue(id)
        val run = checkNotNull(record.active)
        val progress = if (message.toolName == TASK_PLAN_TOOL_NAME && message.toolStatus == ToolOutcomeStatus.SUCCEEDED) {
            (runCatching { AgentJson.parseToJsonElement(message.content) }.getOrNull() as? JsonObject)?.let(TaskPlanTool::steps)
        } else null
        val next = record.copy(history = record.history + message)
        persist(if (progress == null) next else next.withRun(run.copy(done = progress.count { it.status == "completed" }, total = progress.size)))
        committed()
    }

    private suspend fun awaitApproval(id: String, entry: Live, call: ToolCall, preview: JsonObject? = null): Boolean {
        val pending = Approval(UUID.randomUUID().toString(),
            "${call.name}\n${preview?.toString() ?: call.argumentsJson}".take(16_384), CompletableDeferred())
        mutex.withLock {
            val record = assistants.getValue(id)
            val run = checkNotNull(record.active)
            persist(record.withRun(run.copy(status = APPROVAL)))
            entry.approval = pending
        }
        return pending.answer.await()
    }

    private fun ended(record: AssistantRecord, status: String, detail: String, draft: AgentMessage? = null): AssistantRecord {
        val run = checkNotNull(record.active)
        val retained = draft?.takeIf { it.content.isNotBlank() && record.history.none { row -> row.id == it.id } }
            ?.copy(isStreaming = false, toolCalls = emptyList())
        val notice = if (status != SUCCEEDED) AgentMessage(role = MessageRole.NOTICE, content = detail, isError = status != STOPPED) else null
        return record.withRun(run.copy(status = status, detail = detail, approvalId = "", preview = ""))
            .copy(activeId = null, history = record.history + listOfNotNull(retained, notice))
    }

    private fun AssistantRecord.withRun(run: HostRun) = copy(runs = runs + (run.id to runs.getValue(run.id).copy(state = run)))
    private fun validPersona(req: HostRequest) = ResidentProfile.validName(req.name) && req.identity.length <= MAX_PROFILE && req.soul.length <= MAX_PROFILE
    private fun synced(revision: Long) = HostReply(true, revision = revision)

    companion object {
        private const val MAX_PROFILE = 64 * 1024
        private const val MAX_ITEM = 1024 * 1024
        private const val MAX_QUESTION = 512 * 1024
        private const val MAX_ACTIVE = 32
        internal const val RUNNING = "RUNNING"
        internal const val APPROVAL = "APPROVAL"
        internal const val SUCCEEDED = "SUCCEEDED"
        internal const val FAILED = "FAILED"
        internal const val STOPPED = "STOPPED"
        internal const val INTERRUPTED = "INTERRUPTED"
        internal fun error(code: String) = HostReply(false, error = code)
    }
}

private fun memoryDirectory(root: java.nio.file.Path): MemoryDirectory {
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
