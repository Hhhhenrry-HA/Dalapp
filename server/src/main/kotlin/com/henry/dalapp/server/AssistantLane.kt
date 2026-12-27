package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.ClientDirectory
import com.henry.dalapp.host.ClientGrant
import com.henry.dalapp.host.HostModelGrant
import com.henry.dalapp.host.HostCompaction
import com.henry.dalapp.host.HostPortraitActions
import java.io.IOException
import java.util.Base64
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostHistoryActions
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostTask
import com.henry.dalapp.host.HostWire
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.host.phoneProposal
import com.henry.dalapp.host.HOST_COMPACT_ACTION
import com.henry.dalapp.host.HOST_CONTEXT_ACTION
import com.henry.dalapp.host.effectiveReasoning
import com.henry.dalapp.server.ServerEngine.Companion.APPROVAL
import com.henry.dalapp.server.ServerEngine.Companion.FAILED
import com.henry.dalapp.server.ServerEngine.Companion.INTERRUPTED
import com.henry.dalapp.server.ServerEngine.Companion.INTERRUPTED_DETAIL
import com.henry.dalapp.server.ServerEngine.Companion.RUNNING
import com.henry.dalapp.server.ServerEngine.Companion.STOPPED
import com.henry.dalapp.server.ServerEngine.Companion.SUCCEEDED
import com.henry.dalapp.server.ServerEngine.Companion.error
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** A lane owns a single assistant. Its mutex protects only the admission and commit boundaries;
 * never hold it across inference, a tool call, an approval wait, or an event subscription. */
internal class AssistantLane(
    profile: HostAssistant,
    private val store: ServerStore,
    private val scope: CoroutineScope,
    private val sharing: ServerSharing,
    private val turn: ServerTurn,
    private val lanes: Map<String, AssistantLane>,
    private val portraitStages: ServerPortraitStages,
    private val links: ServerFamilyLinks,
) {
    private val id = profile.id
    private val mutex = Mutex()
    private val tasks = ServerTasks(id, store, sharing)
    private val changes = MutableStateFlow(UUID.randomUUID().toString())
    // Accessed under the lane mutex. Stream drafts only wake transcript subscribers.
    private var contextRevision = 0L
    @Volatile var view: HostAssistant? = profile
        private set
    private var job: Job? = null
    // Intent to incur another model call belongs to this daemon lifetime. Durable outcomes live in the receipts.
    private data class ResumeGroup(val ids: List<String>, val identity: ContinuationIdentity, val grant: HostModelGrant,
        val origin: String, val permissions: ServerTurn.Permissions, val summaryGrant: HostModelGrant?)

    private fun HostAssistant.continuationIdentity(config: ServerConfig): ContinuationIdentity? {
        val main = config.preset(modelId)?.let { applyReasoning(it) } ?: return null
        return ContinuationIdentity.of(ResidentProfile(name, identity, soul, config.user, expression),
            main, mode, config.summaryPreset(main))
    }
    private val resumes = linkedMapOf<String, ResumeGroup>()
    private val activeWaiting = linkedSetOf<String>()
    @Volatile private var pendingContinuations = 0

    fun clientView(profile: HostAssistant): HostAssistant = profile.copy(pendingContinuations = pendingContinuations,
        active = profile.active?.let { if (it.isGroup) HostRun(it.id, RUNNING, groupId = it.groupId) else it })

    /** Holding the lane lock. A turn still finishing its own reply counts as one pending group. */
    private fun continuationsChanged() {
        val next = resumes.size + if (activeWaiting.isEmpty()) 0 else 1
        if (next != pendingContinuations) {
            pendingContinuations = next
            changed()
        }
    }
    private var stopRequested = false
    private var groupFiles: ServerGroupAttachments? = null
    private class PendingApproval(val owner: ServerRunApprovals, val answer: CompletableDeferred<ApprovalDecision>)
    private var pending: PendingApproval? = null
    @Volatile private var draft: AgentMessage? = null
    private var toolActivity: com.henry.dalapp.host.HostToolActivity? = null
    /** The executing turn's commands, readable without the lane lock. Cleared before the session closes. */
    @Volatile private var commands: com.henry.dalapp.env.CommandSession? = null
    private var planReceipt: AgentMessage? = null
    // Protected by the lane mutex. This contains only validated, outstanding calls from a
    // regeneration journal; it is not a streaming draft and is never passed to finishRun.
    private var regenerationTools: AgentMessage? = null

    private fun removeRegenerationTool(wireId: String) {
        regenerationTools = regenerationTools?.let { batch ->
            val remaining = batch.toolCalls.filterNot { it.wireId() == wireId }
            batch.copy(toolCalls = remaining).takeIf { remaining.isNotEmpty() }
        }
    }

    private fun transcriptChanged() { changes.value = UUID.randomUUID().toString() }
    private fun changed() {
        contextRevision++
        transcriptChanged()
    }
    private fun publish(next: HostAssistant?) {
        view = next
        changed()
    }

    /** If the last transaction failed, reconcile the durable state before exposing controls again.
     * Only the terminal record can be recovered here; the model and tools are never reissued. */
    private fun currentView(): HostAssistant? {
        val current = view ?: return null
        val run = current.active ?: return current
        if (job != null) return current
        val durable = checkNotNull(store.runState(id, run.id))
        if (durable.status == RUNNING || durable.status == APPROVAL) {
            store.finishRun(id, durable, INTERRUPTED, INTERRUPTED_DETAIL, requiresReview = durable.isOrdinaryPrivateReply)
        }
        return current.copy(active = null).also(::publish)
    }

    private val historyRequests = ServerHistoryRequests(id, store)

    suspend fun request(req: HostRequest): HostReply {
        if (req.action == com.henry.dalapp.host.HostHistoryActions.SEARCH) {
            if (view == null) return error("NOT_FOUND")
            return historyRequests.search(req)
        }
        if (req.action == com.henry.dalapp.host.HOST_TRANSLATE_ACTION) return translatePrivateMessage(
            req, id, store, sharing, turn, mutex, current = { currentView() }, changed = ::changed,
        )
        if (req.action == HOST_CONTEXT_ACTION || req.action == com.henry.dalapp.host.HOST_GROUP_CONTEXT) return context(req)
        if (req.action == "chat" || req.action == "delegationLog") return chat(req)
        if (req.action == "groupRun") return groupRun(req)
        if (req.action == com.henry.dalapp.host.HOST_COMMAND_TAIL) return commandTail(req)
        return mutex.withLock {
            val current = currentView() ?: return error("NOT_FOUND")
            when (req.action) {
                in com.henry.dalapp.host.HostHistoryActions.all -> historyRequests.request(clientView(current), req, changes.value,
                    launch = { question, operation, recovery ->
                        start(current, HostRun(req.runId, RUNNING, startedAt = System.currentTimeMillis()), "", req.modelGrant,
                            continuation = question, history = operation, userGrant = req.userGrant, expectedPolicy = req.compaction,
                             replyContinuation = recovery)
                    }, changed = { changed() })
                com.henry.dalapp.host.HOST_WORKSPACE_READ, com.henry.dalapp.host.HOST_WORKSPACE_WRITE ->
                    if (current.active != null && req.workspace?.op != com.henry.dalapp.host.WorkspaceAction.IMPORT_STATUS) error("BUSY")
                    else store.workspace(id, req)
                "upload" -> upload(req)
                "download" -> download(current, req)
                "tasks", "taskLog", "schedule", "pauseTask", "resumeTask", "deleteTask", com.henry.dalapp.host.RUN_TASK_NOW ->
                    tasks.request(current, req, System.currentTimeMillis())
                "handoff" -> store.handoffReply(id, req)
                "delegationRuns" -> delegationRuns(current, req)
                "cancelContinuations" -> {
                    cancelContinuations()
                    HostReply(true, assistants = listOf(clientView(current)))
                }
                com.henry.dalapp.host.HOST_PRIVATE_MEMORY_READ, com.henry.dalapp.host.HOST_PRIVATE_MEMORY_WRITE -> store.files.privateMemory(current, req)
                HostPortraitActions.READ, HostPortraitActions.STAGE, HostPortraitActions.DISCARD, HostPortraitActions.SAVE -> portraitRequest(current, req)
                "update" -> update(current, req)
                com.henry.dalapp.host.HOST_SELECT_MODEL -> selectModel(current, req)
                HOST_COMPACT_ACTION -> compact(current, req)
                "send" -> send(current, req)
                "groupSend" -> groupSend(current, req)
                com.henry.dalapp.host.HOST_GROUP_COMPACT -> groupCompact(current, req)
                com.henry.dalapp.host.HOST_GROUP_REPLICA_BEGIN, com.henry.dalapp.host.HOST_GROUP_REPLICA_PAGE,
                com.henry.dalapp.host.HOST_GROUP_REPLICA_COMMIT -> store.syncGroupReplica(id, req)
                "groupDelete" -> {
                    if (!validUuid(req.groupId)) return error("INVALID")
                    if (current.active?.groupId == req.groupId) return error("BUSY")
                    store.deleteGroup(id, req.groupId)
                    changed()
                    HostReply(true)
                }
                "approve" -> approve(current, req)
                com.henry.dalapp.host.HOST_GROUP_ATTACHMENT -> if (stopRequested || job?.isActive != true) error("STALE")
                    else groupFiles?.answer(req) ?: error("STALE")
                "run", "stop" -> runAction(current, req)
                else -> error("UNSUPPORTED")
            }
        }
    }

    /** Polled while a command step is open; never takes the lane lock, so it cannot queue behind a long write.
     * Owner devices only: usage clients never see command receipts, so they get no live output either. */
    private suspend fun commandTail(req: HostRequest): HostReply {
        if (req.itemId.isBlank() || req.itemId.length > 256) return error("INVALID")
        if (view?.active?.id != req.runId) return error("NOT_FOUND")
        val tail = commands?.tail(req.itemId) ?: return error("NOT_FOUND")
        return HostReply(true, commandTail = tail)
    }

    private fun runAction(current: HostAssistant, req: HostRequest, privateOnly: Boolean = false): HostReply {
        val active = current.active?.takeIf { it.id == req.runId }
        val run = active ?: store.runState(id, req.runId) ?: run {
            if (privateOnly || req.action != "stop" || !validUuid(req.groupId) || !validUuid(req.runId)) return error("NOT_FOUND")
            // The lane fences a delayed groupSend before acknowledging the stop, including across reboot.
            store.fenceGroupSend(id, req.runId)
            return HostReply(true, run = HostRun(req.runId, STOPPED, groupId = req.groupId))
        }
        if (privateOnly && !run.isOrdinaryPrivateReply || run.groupId != req.groupId || run.isGroup && req.action == "run") return error("NOT_FOUND")
        if (req.action == "stop") {
            resumes.remove(req.runId)
            continuationsChanged()
            if (active != null) {
                stopRequested = true
                toolActivity = null
                regenerationTools = null
                transcriptChanged()
                job?.cancel()
            }
        }
        return HostReply(true, run = if (req.action == "stop" && active == null) store.withRecoverableMedia(id, run) else run)
    }

    /** A connection is not a lease. Wait for the lane first, then order admission with revocation.
     * A long poll or a read-only transfer does not hold the directory monitor. */
    suspend fun clientRequest(req: HostRequest, clients: ClientDirectory, grant: ClientGrant): HostReply {
        val rights = grant.assistants.getValue(id)
        if (req.action == "chat") return chat(req, rights)
        return mutex.withLock {
            val current = currentView() ?: return error("NOT_FOUND")
            val result = if (req.action == "download") {
                if (!store.clientDelivery(id, checkNotNull(req.download))) return error("FILE_UNAVAILABLE")
                download(current, req)
            } else clients.whileCurrent(grant) {
                when (req.action) {
                    "send" -> send(current, req, grant)
                    "upload" -> upload(req, grant.id)
                    "approve" -> if (current.active?.allowsClientDecision() == true) approve(current, req) else error("STALE")
                    "run", "stop" -> runAction(current, req, privateOnly = true)
                    else -> error("FORBIDDEN")
                }
            } ?: return error("AUTH")
            store.clientReply(id, result, rights)
        }
    }

    /** A family delegation link may hand this assistant one task per run id and read only that run's
     * status. The recipient uses its own current model, approval mode, workspace and history. */
    suspend fun linkRequest(req: HostRequest, clients: ClientDirectory, grant: ClientGrant): HostReply = mutex.withLock {
        val current = currentView() ?: return error("NOT_FOUND")
        clients.whileCurrent(grant) {
            when (req.action) {
                com.henry.dalapp.host.FamilyLinkActions.DELEGATE -> linkDelegate(current, req, grant.id)
                com.henry.dalapp.host.FamilyLinkActions.STATUS -> {
                    val run = current.active?.takeIf { it.id == req.runId } ?: store.runState(id, req.runId)
                    if (run == null || store.linkRunClient(id, req.runId) != grant.id) error("NOT_FOUND")
                    else HostReply(true, run = run.linkResult())
                }
                else -> error("FORBIDDEN")
            }
        } ?: error("AUTH")
    }

    /** Removing a link stops the task it handed over here, as an owner stop would; its result has no reader left. */
    suspend fun stopLinkRun(client: String) {
        mutex.withLock {
            val current = currentView() ?: return
            val active = current.active ?: return
            if (store.linkRunClient(id, active.id) != client) return
            runAction(current, HostRequest("stop", runId = active.id, groupId = active.groupId))
        }
    }

    /** Same run id from the same link: report the existing run. Anything else under that id is refused. */
    private fun linkDelegate(current: HostAssistant, req: HostRequest, client: String): HostReply {
        val source = req.delegationSource ?: return error("INVALID")
        val title = req.delegationTitle
        if (!validUuid(req.runId) || req.text.isBlank() || req.text.length > MAX_LINK_TASK_CHARS ||
            title.isBlank() || title.length > 100 || title.any(Char::isISOControl)) return error("INVALID")
        if (source.device != DelegationDevice.HOST || source.delegationId != req.runId || source.imageReceiptDigest != null ||
            !validUuid(source.assistantId) || !ResidentProfile.validName(source.assistantName) ||
            source.assistantName != source.assistantName.trim()) return error("INVALID")
        if (store.groupKey(id, req.runId) != null || store.hasHistoryOperation(id, req.runId)) return error("INVALID")
        if (store.linkRunOwner(client, req.runId)?.let { it != id } == true) return error("INVALID")
        store.run(id, req.runId)?.let { previous ->
            if (store.linkRunClient(id, req.runId) != client || previous.question.role != MessageRole.USER ||
                previous.question.content != req.text || previous.question.delegationSource != source ||
                previous.state.issuer != source.assistantName || previous.state.delegationTitle != title) return error("INVALID")
            return HostReply(true, run = (current.active?.takeIf { it.id == req.runId } ?: previous.state).linkResult())
        }
        if (current.active != null) return error("BUSY")
        val reply = start(current, HostRun(req.runId, RUNNING, delegationTitle = title), req.text,
            sharing.config.grant(current.modelId), source = source, linkClient = client)
        return if (reply.ok) reply.copy(run = reply.run?.linkResult()) else reply
    }

    /** Only status and the returned text leave this host; never an approval preview or a tool call. */
    private fun HostRun.linkResult() = HostRun(id, status,
        if (status == RUNNING || status == APPROVAL) "" else detail.take(MAX_DELEGATION_DETAIL))

    private fun upload(req: HostRequest, client: String? = null): HostReply {
        if (store.runState(id, req.runId) != null || store.groupKey(id, req.runId) != null) return error("STALE")
        val upload = req.upload ?: return error("INVALID")
        val receipt = store.uploads.receive(id, req.runId, upload, client) ?: return error("INVALID_UPLOAD")
        return HostReply(true, upload = receipt)
    }

    private fun download(current: HostAssistant, req: HostRequest): HostReply {
        val file = req.download ?: return error("INVALID")
        if (file.attachmentId != null) {
            val chunk = store.generatedMediaChunk(id, file) ?: return error("FILE_UNAVAILABLE")
            return HostReply(true, file = chunk)
        }
        return if (current.active != null) error("BUSY") else store.download(id, file)
    }

    private fun cancelContinuations(): Boolean {
        if (resumes.isEmpty() && activeWaiting.isEmpty()) return false
        resumes.clear()
        activeWaiting.clear()
        continuationsChanged()
        return true
    }

    private fun delegationRuns(current: HostAssistant, req: HostRequest): HostReply {
        val after = req.after
        val before = req.before
        if (after != null && before != null || after != null && after < 1 || before != null && before < 1) {
            return error("CURSOR_INVALID")
        }
        val (runs, earlier, later) = store.delegationRuns(id, after, before)
        return HostReply(true, taskRuns = runs.map { run ->
            current.active?.takeIf { it.id == run.id }?.withoutApproval() ?: run
        }, firstSequence = runs.firstOrNull()?.startedAt ?: 0, lastSequence = runs.lastOrNull()?.startedAt ?: 0,
            hasEarlier = earlier, hasLater = later)
    }

    suspend fun delete(): HostReply {
        mutex.withLock {
            val current = currentView() ?: return error("NOT_FOUND")
            if (current.active != null || store.delegatedWorkActive(id)) return error("BUSY")
            store.retire(id)
            portraitStages.discardOwner(id)
            publish(null)
        }
        store.files.remove(id)
        store.uploads.discardOwner(id)
        return HostReply(true)
    }

    private suspend fun chat(req: HostRequest, client: com.henry.dalapp.host.ClientRights? = null): HostReply {
        val after = req.after
        val before = req.before
        if (after != null && before != null || req.waitMillis !in 0..HostWire.MAX_WAIT_MILLIS ||
            req.waitMillis > 0 && after == null) return error("INVALID")
        val delegation = req.action == "delegationLog"
        val journal = if (delegation) req.runId else ""
        if (delegation && !validUuid(journal)) return error("INVALID")
        if (req.waitMillis > 0 && req.changeToken == changes.value && after == store.tail(id, journal)) {
            // StateFlow rechecks the current value on subscription, including a racing commit or deletion.
            withTimeoutOrNull(req.waitMillis.toLong()) { changes.first { it != req.changeToken } }
        }
        return mutex.withLock {
            val current = currentView() ?: return error("NOT_FOUND")
            val active = current.active
            val run = if (delegation) {
                active?.takeIf { it.id == journal && it.issuer.isNotEmpty() }
                    ?: store.delegationRunState(id, journal) ?: return error("NOT_FOUND")
            } else null
            val epoch = if (delegation) null else store.readHistory { historyEpoch(id) }
            if (req.history?.epoch?.takeIf { it.isNotEmpty() }?.let { it != epoch } == true) return error("CURSOR_INVALID")
            val tail = store.tail(id, journal)
            if (delegation && tail == 0L) return error("NOT_FOUND")
            if (after != null && after !in 0..tail || before != null && before !in 1..(tail + 1)) return error("CURSOR_INVALID")
            val page = if (tail == 0L || after == tail || before == 1L) MessagePage(emptyList(), 0, 0, false, false)
                else store.page(id, after, before, tail, journal)
            // Capture the token first: a racing draft can cause an extra read but never a lost event.
            val token = changes.value
            val atTail = !page.later && before == null
            val liveChat = !delegation && atTail && !stopRequested && job?.isActive == true &&
                active?.journal == "" && (active.status == RUNNING || active.status == APPROVAL)
            val stream = draft.takeIf { atTail && active?.journal == journal }
            HostReply(true, assistants = listOf(clientView(current)), messages = page.rows, run = run,
                firstSequence = page.first, lastSequence = page.last, hasEarlier = page.earlier, hasLater = page.later,
                history = if (delegation) null else historyRequests.metadata(page.rows, active?.id), changeToken = token,
                draft = (stream ?: regenerationTools.takeIf { liveChat })?.displayDraft(),
                planReceipt = planReceipt.takeIf { liveChat },
                toolActivity = toolActivity?.takeIf { activity ->
                    liveChat && active?.status == RUNNING && active.id == activity.runId && activity.runningCallIds.isNotEmpty()
                }).let { if (client == null) it else store.clientReply(id, it, client) }
        }
    }

    private fun persistProfile(next: HostAssistant, portraits: Map<PortraitRef, ByteArray>? = null) {
        store.edit(next.copy(active = null), portraits)
        portraitStages.discardOwner(id) // Every other staged edit targeted an earlier revision.
        publish(next)
    }

    private fun portraitRequest(current: HostAssistant, req: HostRequest): HostReply {
        if (req.action == HostPortraitActions.READ) {
            val chunk = req.portrait ?: return error("INVALID")
            val length = chunk.length() ?: return error("INVALID")
            if (chunk.data != null || req.runId.isNotEmpty() || req.revision != 0L) return error("INVALID")
            val bytes = try { store.readPortrait(id, chunk.ref) }
            catch (_: IOException) { return error("FILE_UNAVAILABLE") }
            val block = bytes.copyOfRange(chunk.offset, chunk.offset + length)
            return HostReply(true, portrait = chunk.copy(data = Base64.getEncoder().encodeToString(block)))
        }
        val transfer = req.runId
        if ((transfer.isNotEmpty() || req.action != HostPortraitActions.SAVE) && !validUuid(transfer)) return error("INVALID")
        if (req.action == HostPortraitActions.DISCARD) {
            portraitStages.discard(id, transfer)
            return HostReply(true)
        }
        if (req.revision <= 0 || req.revision - 1 != current.revision || current.active != null) {
            portraitStages.discard(id, transfer)
            return error(if (req.revision <= 0) "INVALID" else if (req.revision - 1 != current.revision) "STALE" else "BUSY")
        }
        if (req.action == HostPortraitActions.STAGE) {
            if (req.portrait?.let { portraitStages.append(id, transfer, req.revision, it) } == true) return HostReply(true)
            portraitStages.discard(id, transfer)
            return error("INVALID_UPLOAD")
        }
        val uploads = if (transfer.isEmpty()) emptyMap() else portraitStages.take(id, transfer, req.revision)
            ?: return error("INVALID_UPLOAD")
        val edit = req.persona ?: return error("INVALID")
        if (!ResidentProfile.validName(edit.name) || edit.identity.length > MAX_PROFILE || edit.soul.length > MAX_PROFILE ||
            !edit.expression.valid()) return error("INVALID")
        val refs = edit.expression.portraits
        if (uploads.keys.any { it !in refs } || refs.any { it !in uploads && it !in current.expression.portraits }) {
            return error("INVALID_UPLOAD")
        }
        val next = current.copy(name = edit.name.trim(), identity = edit.identity, soul = edit.soul,
            expression = edit.expression, revision = req.revision)
        try { persistProfile(next, uploads) }
        catch (_: IOException) { return error("FILE_UNAVAILABLE") }
        return HostReply(true, assistants = listOf(clientView(next)))
    }

    private suspend fun savePersona(runId: String, before: ResidentProfile, next: ResidentProfile): Boolean = mutex.withLock {
        currentCoroutineContext().ensureActive()
        val current = view?.takeIf { it.active?.id == runId && !stopRequested && job?.isActive == true }
            ?: return@withLock false
        val saved = ResidentProfile(current.name, current.identity, current.soul, before.user, current.expression)
        if (saved != before || before.expression.withDescription(next.expression) != next.expression ||
            !next.expression.valid() || !ResidentProfile.validName(next.name) ||
            next.identity.length > MAX_PROFILE || next.soul.length > MAX_PROFILE) return@withLock false
        // USER has already been committed by the approving phone, never in this assistant's row.
        if (next.copy(user = before.user) != before) persistProfile(current.copy(
            name = next.name, identity = next.identity, soul = next.soul, expression = next.expression,
            revision = current.revision + 1,
        ))
        true
    }

    private fun selectModel(current: HostAssistant, req: HostRequest): HostReply {
        if (current.active != null) return error("BUSY")
        if (req.revision <= 0 || req.revision - 1 != current.revision) return error("STALE")
        val grant = req.modelGrant ?: return error("STALE")
        if (req.modelId.isBlank()) return error("INVALID")
        return sharing.withModelGrant(req.modelId, grant) {
            val next = current.copy(modelId = req.modelId, revision = req.revision,
                reasoningLevel = current.reasoningLevel.takeIf { current.modelId == req.modelId })
            persistProfile(next)
            HostReply(true, assistants = listOf(clientView(next)))
        } ?: error("STALE")
    }

    private fun update(current: HostAssistant, req: HostRequest): HostReply {
        if (current.active != null) return error("BUSY")
        if (!ServerEngine.validPersona(req)) return error("INVALID")
        if (req.revision != current.revision + 1 || current.modelId != req.modelId) return error("STALE")
        val model = sharing.config.preset(req.modelId)
        if (req.reasoningLevel != null && model == null) return error("MODEL_UNAVAILABLE")
        if (req.reasoningLevel != null && req.reasoningLevel != ReasoningLevel.OFF && model?.supportsReasoning != true) return error("INVALID")
        val next = current.copy(name = req.name.trim(), mode = req.mode, identity = req.identity,
            soul = req.soul, revision = req.revision, reasoningLevel = req.reasoningLevel ?: current.reasoningLevel)
        persistProfile(next)
        return HostReply(true, assistants = listOf(clientView(next)))
    }

    private fun HostAssistant.applyReasoning(preset: ModelPreset) =
        preset.copy(reasoningLevel = effectiveReasoning(preset.reasoningLevel, preset.supportsReasoning))

    private data class ContextSnapshot(val assistant: HostAssistant, val config: ServerConfig, val model: ModelPreset, val revision: Long)

    private suspend fun context(req: HostRequest): HostReply {
        val snapshot = mutex.withLock {
            val assistant = currentView() ?: return error("NOT_FOUND")
            val config = sharing.config
            if (assistant.modelId != req.modelId || req.modelGrant == null || config.grant(req.modelId) != req.modelGrant ||
                (req.revision != 0L && req.revision != assistant.revision)) return error("STALE")
            val model = config.preset(req.modelId) ?: return error("MODEL_UNAVAILABLE")
            ContextSnapshot(assistant, config, assistant.applyReasoning(model), contextRevision)
        }
        val (assistant, config, model, revision) = snapshot
        // Never hold the lane over disk reads. No chat, summary or tool execution here.
        val ref = if (req.action == com.henry.dalapp.host.HOST_GROUP_CONTEXT) req.groupRef ?: return error("INVALID") else null
        val group = ref?.let {
            val thread = store.authorizedGroup(id, it) ?: return error("STALE_GROUP_HISTORY")
            GroupTurn.idle(thread, HostedId(req.serverId, id).key, remote = true, delivery = req.groupDelivery ?: DeliverResponseConfig())
        }
        val value = try {
            val handoffs = ServerHandoffs(assistant, lanes, store, sharing, links)
            if (group == null) turn.context(assistant, config, model, store.history(id, ""), handoffs, req.userGrant)
            else turn.groupContext(assistant, config, model, group, handoffs, req.userGrant)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        return mutex.withLock {
            val latest = currentView() ?: return error("NOT_FOUND")
            if (ref != null && store.authorizedGroup(id, ref) == null) return error("STALE_GROUP_HISTORY")
            if (contextRevision != revision || sharing.config !== config) return error("STALE")
            HostReply(true, context = value?.copy(canCompact = value.canCompact && latest.active == null)
                ?: com.henry.dalapp.host.HostContext(null, ContextBudget.inputLimit(model),
                    config.compaction.trigger(model), false, compaction = config.compaction,
                    compactionAvailable = config.summaryPreset(model) != null))
        }
    }

    private fun compact(current: HostAssistant, req: HostRequest): HostReply {
        if (!validUuid(req.runId) || req.text.isNotEmpty() || req.modelGrant == null) return error("INVALID")
        if (store.groupKey(id, req.runId) != null || store.hasHistoryOperation(id, req.runId)) return error("INVALID")
        store.runState(id, req.runId)?.let { return if (it.compacting) HostReply(true, run = it) else error("INVALID") }
        if ((req.history?.epoch ?: HISTORY_INITIAL) != store.readHistory { historyEpoch(id) }) return error("STALE")
        if (current.active != null) return error("BUSY")
        if (current.modelId != req.modelId || current.revision != req.revision) return error("STALE")
        val config = sharing.config
        val model = config.preset(current.modelId) ?: return error("MODEL_UNAVAILABLE")
        if (config.grant(current.modelId) != req.modelGrant) return error("STALE")
        val history = store.history(id, "")
        if (!ContextBudget.canCompact(history, current.applyReasoning(model))) return error("NO_COMPACTION")
        val anchor = history.lastOrNull { it.role == MessageRole.USER || it.isDelegationEvent }
            ?: history.firstOrNull() ?: return error("NO_COMPACTION")
        val tail = store.tail(id, "")
        val run = HostRun(req.runId, RUNNING, compacting = true)
        val failure = sharing.admit(id, current.modelId, req.modelGrant, req.compaction, ServerSharing.Compression.MANUAL) { config, model ->
            scope.ensureActive()
            val preset = current.applyReasoning(model)
            store.beginCompaction(id, anchor.id, run)
            stopRequested = false
            publish(current.copy(active = run))
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                executeCompaction(current, config, preset, run, history, tail, checkNotNull(req.modelGrant), req.userGrant)
            }.also { job = it }
        }
        return failure ?: HostReply(true, run = run)
    }

    private fun groupCompact(current: HostAssistant, req: HostRequest): HostReply {
        val ref = req.groupRef ?: return error("INVALID")
        val grant = req.modelGrant ?: return error("INVALID")
        if (!validUuid(req.runId) || req.text.isNotEmpty() || store.hasHistoryOperation(id, req.runId)) return error("INVALID")
        val thread = store.authorizedGroup(id, ref) ?: return error("STALE_GROUP_HISTORY")
        val digest = ref.compactionDigest(req.groupDelivery)
        store.groupKey(id, req.runId)?.let { prior ->
            if (prior.groupId != thread.id || prior.digest != digest) return error("INVALID")
            val run = store.runState(id, req.runId) ?: return error("NOT_FOUND")
            return if (run.compacting) HostReply(true, run = run) else error("INVALID")
        }
        if (store.runState(id, req.runId) != null) return error("INVALID")
        if (current.active != null) return error("BUSY")
        if (current.revision != req.revision || current.modelId != req.modelId) return error("STALE")
        val group = GroupTurn.idle(thread, HostedId(req.serverId, id).key, remote = true, delivery = req.groupDelivery ?: DeliverResponseConfig())
        val history = group.history(store.groupWork(id, thread.id, ""))
        val model = sharing.config.preset(req.modelId) ?: return error("MODEL_UNAVAILABLE")
        if (!ContextBudget.canCompact(history, current.applyReasoning(model))) return error("NO_COMPACTION")
        val run = HostRun(req.runId, RUNNING, compacting = true, groupId = thread.id, startedAt = System.currentTimeMillis())
        val failure = try {
            sharing.admit(id, current.modelId, grant, req.compaction, ServerSharing.Compression.MANUAL) { config, admitted ->
                scope.ensureActive()
                store.beginGroupCompaction(id, ref, run, thread.events.last().id, digest)
                stopRequested = false
                publish(current.copy(active = run))
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    executeCompaction(current, config, current.applyReasoning(admitted), run, history, 0L, grant, req.userGrant, group, ref)
                }.also { job = it }
            }
        } catch (e: GroupReplicaRejected) { return error(e.reason) }
        return failure ?: HostReply(true, run = run)
    }

    private suspend fun executeCompaction(
        profile: HostAssistant, config: ServerConfig, preset: ModelPreset, run: HostRun,
        history: List<AgentMessage>, tail: Long, grant: HostModelGrant, userGrant: Long?,
        group: GroupTurn? = null, ref: com.henry.dalapp.host.HostGroupRef? = null,
    ) {
        var marker: AgentMessage? = null
        var detail = INTERRUPTED_DETAIL
        var status = INTERRUPTED
        val permissions = turn.permissions(config)
        val summaryId = checkNotNull(config.summaryPreset(preset)).id
        val summaryGrant = checkNotNull(config.grant(summaryId))
        try {
            mutex.withLock { currentCoroutineContext().ensureActive() }
            marker = turn.compact(profile, config, preset, run, history, ServerHandoffs(profile, lanes, store, sharing, links), group, userGrant)
            status = SUCCEEDED
            detail = when {
                marker == null -> "已保留最近一轮，暂时没有更早的内容可压缩。"
                marker.compaction?.skipped == true -> "摘要没有缩短上下文，已保留原文。"
                else -> "压缩完成，已保留最近一轮。"
            }
        } catch (_: CancellationException) {
            // Do not publish an unfinished checkpoint.
        } catch (failure: CompactionFailure) {
            status = FAILED
            detail = failure.reason
        } catch (_: Exception) {
            status = FAILED
            detail = "未能保存摘要，原对话已保留。"
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    val latest = checkNotNull(view)
                    try {
                        synchronized(sharing) {
                            if (stopRequested) { status = STOPPED; detail = "已停止，未应用摘要。" }
                            else if (job?.isActive != true || sharing.config.grant(profile.modelId) != grant ||
                                sharing.config.grant(summaryId) != summaryGrant || turn.permissions(sharing.config) != permissions ||
                                (if (ref == null) store.tail(id, "") != tail else store.authorizedGroup(id, ref) == null)) {
                                status = INTERRUPTED
                                detail = "压缩期间上下文或授权已变化，未应用摘要。"
                            }
                            store.publish(id, run.copy(status = status, detail = detail.take(MAX_DELEGATION_DETAIL)),
                                listOfNotNull(marker.takeIf { status == SUCCEEDED }), finished = true)
                        }
                        publish(latest.copy(active = null))
                    } catch (_: java.sql.SQLException) {
                        // currentView reconciles the original durable run without doing inference again.
                        changed()
                    } finally {
                        job = null
                        sharing.release(id)
                    }
                }
            }
        }
    }

    private fun send(current: HostAssistant, req: HostRequest, access: ClientGrant? = null): HostReply {
        val client = access?.id
        if (!validUuid(req.runId) || req.text.isBlank() && req.attachments.isEmpty() || req.text.length > com.henry.dalapp.host.HostWire.MAX_CHAT_CHARS) return error("INVALID")
        val source = req.delegationSource
        if (source != null && req.attachments.isNotEmpty()) return error("INVALID")
        if (req.delegationTitle.length > 100 || req.delegationTitle.any(Char::isISOControl) ||
            source == null && req.delegationTitle.isNotEmpty()) return error("INVALID")
        if (source != null && (source.device != DelegationDevice.PHONE || source.delegationId != req.runId ||
                !validUuid(source.assistantId) || !ResidentProfile.validName(source.assistantName) ||
                source.assistantName != source.assistantName.trim())) return error("INVALID")
        if (store.groupKey(id, req.runId) != null || store.hasHistoryOperation(id, req.runId)) return error("INVALID")
        store.run(id, req.runId)?.let { previous ->
            if (store.runClient(id, req.runId) != client || previous.state.compacting || previous.question.role != MessageRole.USER || previous.state.taskId.isNotEmpty() || previous.question.content != req.text ||
                previous.question.delegationSource != source || previous.state.issuer != source?.assistantName.orEmpty() ||
                previous.state.delegationTitle != req.delegationTitle ||
                !store.matchesIncoming(id, req.runId, previous.question, req.attachments)) {
                return error("INVALID")
            }
            return HostReply(true, run = current.active?.takeIf { it.id == req.runId } ?: previous.state)
        }
        if (source == null && (req.history?.epoch ?: HISTORY_INITIAL) != store.readHistory { historyEpoch(id) }) return error("STALE")
        if (current.active != null) return error("BUSY")
        if (current.modelId != req.modelId || current.mode != req.mode ||
            (client != null || req.revision != 0L) && req.revision != current.revision) return error("STALE")
        return start(current, HostRun(req.runId, RUNNING, delegationTitle = req.delegationTitle),
            req.text, req.modelGrant, source = source, incoming = req.attachments, userGrant = req.userGrant,
            expectedPolicy = req.compaction, access = access)
    }

    private fun groupSend(current: HostAssistant, req: HostRequest): HostReply {
        if (!validUuid(req.runId) || req.text.isNotEmpty() || req.task != null || req.delegationTitle.isNotEmpty()) return error("INVALID")
        if (store.hasHistoryOperation(id, req.runId)) return error("INVALID")
        val ref = req.groupRef ?: return error("INVALID")
        if (!validUuid(req.itemId) || !validUuid(ref.groupId)) return error("INVALID")
        val previous = store.groupKey(id, req.runId)
        if (previous != null && previous.groupId == null) return error("NOT_FOUND")
        val member = HostedId(req.serverId, id).key
        val thread = store.authorizedGroup(id, ref) ?: return error("STALE_GROUP_HISTORY")
        val input = thread.groupInput(member, req.itemId, req.attachments)
        input.validateFor(req.groupId, member, req.attachments)?.let { return error(it) }
        val digest = ref.sendDigest(req.itemId, req.attachments, req.groupDelivery)
        val group = ref.groupId
        if (previous != null) {
            if (previous.groupId != group || previous.digest != digest) return error("INVALID")
            return HostReply(true, run = current.active?.takeIf { it.id == req.runId }
                ?: checkNotNull(store.runState(id, req.runId)))
        }
        if (store.runState(id, req.runId) != null) return error("INVALID")
        if (current.active != null) return error("BUSY")
        if (current.modelId != req.modelId || current.mode != req.mode) return error("STALE")
        val indices = input.thread.events.withIndex().associate { (index, event) -> event.id to index }
        var index = 0
        for (anchor in store.groupAnchors(id, group)) {
            val next = indices[anchor] ?: return error("STALE_GROUP_HISTORY")
            if (next < index) return error("STALE_GROUP_HISTORY")
            index = next
        }
        val prepared = GroupTurn(input, req.attachments.map { it.attachment() }, delivery = req.groupDelivery ?: DeliverResponseConfig())
        if (store.groupQuestionUsed(id, prepared.question.id)) return error("STALE")
        return try {
            start(current, HostRun(req.runId, RUNNING, groupId = group, sharesGroupProgress = true, startedAt = System.currentTimeMillis()), "",
                req.modelGrant, group = prepared, groupDigest = digest, incoming = req.attachments, groupRef = ref, userGrant = req.userGrant, expectedPolicy = req.compaction)
        } catch (e: GroupReplicaRejected) {
            error(e.reason)
        }
    }

    private suspend fun groupRun(req: HostRequest): HostReply {
        val after = req.after ?: 0L
        if (!validUuid(req.groupId) || !validUuid(req.runId) || after < 0 || req.before != null ||
            req.waitMillis !in 0..HostWire.MAX_WAIT_MILLIS || req.waitMillis > 0 && req.changeToken.isEmpty()) return error("INVALID")
        if (req.waitMillis > 0 && changes.value == req.changeToken &&
            view?.active?.let { it.groupId == req.groupId && it.id == req.runId } == true) {
            withTimeoutOrNull(req.waitMillis.toLong()) { changes.first { it != req.changeToken } }
        }
        return mutex.withLock {
            val current = currentView() ?: return error("NOT_FOUND")
            val active = current.active?.takeIf { it.id == req.runId }
            val run = (active ?: store.runState(id, req.runId))?.takeIf { it.groupId == req.groupId }
                ?: return error("NOT_FOUND")
            if (!run.sharesGroupProgress) return HostReply(true, run = store.withRecoverableMedia(id, run), changeToken = changes.value)
            val tail = store.tail(id, run.journal)
            if (after > tail) return error("CURSOR_INVALID")
            val page = store.groupProgressPage(id, run, after, tail)
            val visible = if (page.hasLater) run.copy(groupOutput = null) else store.withRecoverableMedia(id, run)
            HostReply(true, run = visible, changeToken = changes.value, groupProgress = page.progress,
                groupAttachment = if (!page.hasLater && active != null && !stopRequested && job?.isActive == true) groupFiles?.request else null,
                lastSequence = page.through, hasLater = page.hasLater)
        }
    }

    /** No inference while waiting. All flagged peers in the same issuing turn must have a terminal receipt. */
    fun resumeDue() {
        if (!mutex.tryLock()) return
        try {
            if (resumes.isEmpty()) return
            val current = currentView() ?: return
            if (current.active != null) return
            synchronized(sharing) { resumeReady(current, sharing.config) }
        } finally { mutex.unlock() }
    }

    private fun resumeReady(current: HostAssistant, config: ServerConfig) {
        val iterator = resumes.entries.iterator()
        while (iterator.hasNext()) {
            val (issuingTurn, group) = iterator.next()
            // A profile/model/command change invalidates unattended admission, not delivery of the outcome.
            if (current.continuationIdentity(config) != group.identity || config.grant(current.modelId) != group.grant ||
                config.compaction.grant != group.summaryGrant || turn.permissions(config) != group.permissions) {
                iterator.remove()
                continuationsChanged()
                continue
            }
            if (group.ids.any { !checkNotNull(store.handoff(id, it)).terminal }) continue
            // Take the group before admission. Only a confirmed BUSY may put it back.
            iterator.remove()
            try {
                val original = checkNotNull(store.run(id, group.origin)).question
                check(original.role == MessageRole.USER && original.delegationSource == null)
                val reply = start(current, HostRun(UUID.randomUUID().toString(), RUNNING), "", group.grant,
                    continuation = delegationContinuationMessage(group.ids, original), origin = group.origin,
                    expected = group.permissions)
                if (reply.error == "BUSY") resumes[issuingTurn] = group
            } finally { continuationsChanged() }
            return
        }
    }

    suspend fun runDue(taskId: String, now: Long) {
        // A busy lane keeps one overdue occurrence. Admission skips missed repeats, never replays them.
        if (!mutex.tryLock()) return
        try {
            val current = currentView() ?: return
            if (current.active != null) return
            synchronized(sharing) {
                val task = store.task(id, taskId) ?: return
                if ((task.dueAt ?: return) > now) return
                val run = HostRun(UUID.randomUUID().toString(), RUNNING, taskId = task.id, taskTitle = task.title, startedAt = now)
                if (!task.kind.usesModel || !task.matches(current) ||
                    task.kind == com.henry.dalapp.tasks.TaskKind.CHECK && sharing.config.preset(task.modelId)?.supportsTools != true ||
                    start(current, run, task.instruction, sharing.config.grant(task.modelId), task).error == "MODEL_UNAVAILABLE") {
                    store.updateTask(id, task, task.pause())
                }
            }
        } finally { mutex.unlock() }
    }

    /** A tool can reserve only an idle peer. Never wait for a second lane or hold one over a model request. */
    fun reserve(target: HostAssistant, grant: HostModelGrant, item: DelegationHandoff, sender: String, task: String): ServerReservation? {
        if (target.id != id || target.active != null || !mutex.tryLock()) return null
        if (view != target || sharing.config.grant(target.modelId) != grant) {
            mutex.unlock()
            return null
        }
        return ServerReservation(item, release = { mutex.unlock() }) {
            val source = DelegationSource(item.id, item.ownerId, sender, DelegationDevice.SERVER)
            start(target, HostRun(item.id, RUNNING, delegationTitle = item.title), delegationText(item.title, task), grant,
                source = source, sender = item.ownerId)
        }
    }

    private fun start(current: HostAssistant, initial: HostRun, text: String, grant: HostModelGrant?,
        task: HostTask? = null, source: DelegationSource? = null, sender: String? = null,
        continuation: AgentMessage? = null, origin: String = initial.id,
        expected: ServerTurn.Permissions? = null, group: GroupTurn? = null, groupDigest: String? = null,
        incoming: List<com.henry.dalapp.host.HostAttachmentRef> = emptyList(), history: HistoryOperation? = null,
        groupRef: com.henry.dalapp.host.HostGroupRef? = null, userGrant: Long? = null,
        expectedPolicy: HostCompaction? = null, replyContinuation: ReplyContinuation? = null, access: ClientGrant? = null,
        linkClient: String? = null): HostReply {
        val client = access?.id
        // Only the host's authenticated grant can select a constrained turn. This copy goes to
        // the normal private journal and runner, but registers no tools or MCP sessions.
        val textOnly = access?.assistants?.getValue(id)?.textOnly == true
        if (textOnly && incoming.isNotEmpty()) return error("FORBIDDEN")
        if (incoming.isNotEmpty() && store.uploads.resolve(id, initial.id, incoming, client) == null) return error("FILE_UNAVAILABLE")
        check(continuation == null || task == null && source == null)
        check((group != null) == initial.isGroup && (groupDigest != null) == initial.isGroup)
        check(group == null || task == null && source == null && sender == null && continuation == null)
        val question = group?.question ?: continuation ?: AgentMessage(role = MessageRole.USER, content = text,
            delegationSource = source, attachments = incoming.map { it.attachment() })
        val run = initial.copy(issuer = source?.assistantName.orEmpty(), startedAt = when {
            source != null -> store.nextDelegationStart(id, System.currentTimeMillis())
            else -> initial.startedAt
        })
        val failure = sharing.admit(id, current.modelId, grant, expectedPolicy, requirePolicyMatch = client != null) { config, model ->
            scope.ensureActive()
            val permissions = turn.permissions(config)
            check(expected == null || expected == permissions)
            val questionToStore = if (continuation == null && task == null && source == null && history == null)
                store.withConversationNotice(id, config.serverId, question, group) else question
            if (group == null) store.begin(id, questionToStore, run, task, sender, incoming, history, replyContinuation, client, linkClient)
            else store.beginGroup(id, questionToStore, run, group.input.thread.events.last().id, checkNotNull(groupDigest),
                incoming, checkNotNull(groupRef), prelude = group.prelude(model))
            // Cleanup failure never turns a committed send into a failure. The bounded sweep will retry.
            if (incoming.isNotEmpty()) runCatching { store.uploads.discard(id, run.id, client) }
            groupFiles = group?.let { ServerGroupAttachments(id, run, it.input, store.uploads, mutex, ::transcriptChanged) }
            stopRequested = false
            publish(current.copy(active = run))
            // Enter try/finally now, even if stop/revoke arrives before the worker is dispatched.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val selected = if (textOnly) model.copy(supportsTools = false) else model
                execute(current, config, current.applyReasoning(selected), checkNotNull(grant), run, origin, permissions, group,
                    scheduled = task?.let { com.henry.dalapp.tasks.ScheduledExecution(it.spec(id), it.baseline, model) },
                    regenerating = history?.let { it.action == HostHistoryActions.REGENERATE || it.action == HostHistoryActions.RESUBMIT ||
                         it.action == HostHistoryActions.CONTINUE && it.variant.isNotEmpty() } == true,
                     userGrant = userGrant, groupRef = groupRef, replyContinuation = replyContinuation)
            }.also { job = it }
        }
        return failure ?: HostReply(true, run = run)
    }

    private fun approve(current: HostAssistant, req: HostRequest): HostReply {
        val approval = pending ?: return error("STALE")
        val run = current.active ?: return error("STALE")
        if (stopRequested || job?.isActive != true || run.status != APPROVAL || run.id != req.runId ||
            run.groupId != req.groupId || run.approvalId != req.approvalId) return error("STALE")
        if (req.guestPortraits.isNotEmpty() && run.approvalCall?.name != SEND_EXPRESSION) return error("INVALID")
        // A decline may carry one note for the model, delivered in the same decision. Scene consent has no receipt to carry it.
        if (req.text.isNotEmpty() && (req.approved || run.approvalCall?.name == SEND_EXPRESSION ||
                !ApprovalDecision.validNote(req.text))) return error("INVALID")
        val guests = if (req.approved) approval.owner.validate(req.guestPortraits) else null
        val proposal = if (req.approved) run.phoneProposal() else null
        val edit = req.phoneEdit
        if ((proposal == null) != (edit == null)) return error("INVALID")
        val next = run.withoutApproval().copy(status = RUNNING)
        synchronized(sharing) {
            if (job?.isActive != true) return error("STALE")
            if (proposal != null && edit?.saved == true) {
                val sync = sharing.acceptPhoneEdit(id, proposal, edit)
                if (!sync.ok) return sync
            }
            store.publish(id, next)
            publish(current.copy(active = next))
            pending = null
        }
        when {
            edit?.saved == false -> approval.answer.completeExceptionally(ApprovalSaveFailed())
            !req.approved -> approval.answer.complete(ApprovalDecision(false, req.text))
            guests == null -> approval.answer.completeExceptionally(ExpressionProblem(ExpressionProblem.PORTRAIT))
            else -> {
                approval.owner.accept(guests)
                approval.answer.complete(ApprovalDecision(true))
            }
        }
        return HostReply(true, run = next, revision = edit?.revision ?: 0L)
    }

    private suspend fun awaitApproval(owner: ServerRunApprovals, call: ToolCall, preview: String): ApprovalDecision {
        val answer = CompletableDeferred<ApprovalDecision>()
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            val current = checkNotNull(view)
            // Never ask for approval of an abbreviated command or a partial change set.
            val previewLimit = if (call.name == UpdateProfileTool.TOOL_NAME) HostWire.MAX_CHAT_CHARS else ApprovalLimits.MAX_PREVIEW_CHARS
            require(ApprovalLimits.fits(call, preview, previewLimit))
            val next = checkNotNull(current.active).copy(status = APPROVAL, approvalId = UUID.randomUUID().toString(),
                approvalCall = call, preview = preview)
            store.publish(id, next)
            pending = PendingApproval(owner, answer)
            publish(current.copy(active = next))
        }
        return answer.await()
    }

    private suspend fun execute(profile: HostAssistant, config: ServerConfig, model: ModelPreset, grant: HostModelGrant,
        admitted: HostRun, origin: String, permissions: ServerTurn.Permissions, group: GroupTurn?, regenerating: Boolean,
        userGrant: Long?, groupRef: com.henry.dalapp.host.HostGroupRef?, scheduled: com.henry.dalapp.tasks.ScheduledExecution?,
        replyContinuation: ReplyContinuation?) {
        var taskBaseline: String? = null
        val handoffs = ServerHandoffs(profile, lanes, store, sharing, links)
        val approvals = ServerRunApprovals(HostedId(config.serverId, id), group?.input?.thread?.profile?.members,
            group?.addressedByOwner == true, { guests ->
                groupRef != null && view?.active?.id == admitted.id && store.groupGuestsCurrent(id, groupRef, guests)
            }, ::awaitApproval)
        var status = INTERRUPTED
        var detail = INTERRUPTED_DETAIL
        val effects = TurnEffects()
        var yieldedToPeers = false
        var failedCheckpoint: AgentMessage? = null
        var groupOutput: GroupOutput? = null
        var interruptedReply: AgentMessage? = null
        var enteredModelTurn = false
        try {
            mutex.withLock { currentCoroutineContext().ensureActive() } // Admission has published the job and lease.
            val produced = turn.run(profile, config, model, admitted, handoffs, { mutex.withLock { cancelContinuations() } },
                { mutex.withLock { !effects.unconfirmed && activeWaiting.isNotEmpty() } }, approvals, { call, started ->
                mutex.withLock {
                    val key = call.wireId()
                    if (!started) removeRegenerationTool(key)
                    toolActivity?.let { activity ->
                        val ids = activity.runningCallIds
                        toolActivity = activity.copy(runningCallIds = if (started) ids + key else ids - key)
                        transcriptChanged()
                    }
                }
            }, { stream ->
                if (group == null) {
                    draft = stream
                    if (admitted.taskId.isEmpty()) transcriptChanged()
                }
            }, group, groupFiles, userGrant,
                scheduled = scheduled,
                schedules = tasks.forTurn(mutex, admitted.id, grant) { view?.takeIf { !stopRequested && job?.isActive == true } },
                replaceProfile = { before, next -> savePersona(admitted.id, before, next) },
                effects = effects, followingUp = admitted.id != origin, replyContinuation = replyContinuation,
                onModelTurn = { enteredModelTurn = true },
                onCommands = { commands = it },
                onInterruptedReply = { partial ->
                    check(interruptedReply == null && partial.expression != null && partial.validExpression() && partial.attachments.isNotEmpty())
                    interruptedReply = partial
                },
            ) { message, reviewedMedia ->
                // Do not discard a receipt just because stop arrived between execution and commit.
                withContext(NonCancellable) {
                    mutex.withLock {
                        val current = checkNotNull(view)
                        val active = checkNotNull(current.active)
                        val plan = TaskPlanTool.fromReceipt(message)
                        val run = if (plan == null) active else active.copy(
                            done = plan.steps.count { it.status == "completed" }, total = plan.steps.size,
                        )
                        val reservation = handoffs.match(message)
                        store.publish(id, run, listOf(message), handoffId = reservation?.item?.id, reviewedMedia = reviewedMedia)
                        if (plan != null && run.journal.isEmpty()) {
                            planReceipt = message
                            if (plan.handedBack && activeWaiting.isNotEmpty()) {
                                activeWaiting.clear()
                                continuationsChanged()
                            }
                        }
                        if (reservation != null) synchronized(sharing) {
                            val stopped = stopRequested || job?.isActive != true
                            if (stopped || !reservation.dispatch().ok) {
                                store.declineHandoff(id, reservation.item.id, stopped)
                            }
                            if (!stopped && reservation.item.resumeOnCompletion) {
                                activeWaiting += reservation.item.id
                                continuationsChanged()
                            }
                        }
                        handoffs.release()
                        when (message.role) {
                            MessageRole.ASSISTANT -> {
                                draft = null
                                val liveBatch = !stopRequested && run.journal.isEmpty() && message.toolCalls.isNotEmpty()
                                toolActivity = if (liveBatch)
                                    com.henry.dalapp.host.HostToolActivity(run.id, message.id, emptySet()) else null
                                regenerationTools = if (liveBatch && regenerating)
                                    AgentMessage(id = message.id, role = MessageRole.ASSISTANT, toolCalls = message.toolCalls,
                                        createdAt = message.createdAt) else null
                            }
                            MessageRole.TOOL -> {
                                message.toolCallId?.let { key ->
                                    removeRegenerationTool(key)
                                    toolActivity = toolActivity?.let { it.copy(runningCallIds = it.runningCallIds - key) }
                                }
                            }
                            else -> Unit
                        }
                        publish(current.copy(active = run))
                    }
                }
            }
            if (!effects.unconfirmed) {
                if (group != null) {
                    groupOutput = group.result(produced).takeIf { it.validFor(group.input) }
                    status = if (groupOutput == null) FAILED else SUCCEEDED
                    detail = if (groupOutput == null) "好友没有返回有效的群聊发言。" else ""
                } else {
                    val conclusion = TurnConclusion(produced)
                    when {
                        scheduled != null -> {
                            val result = scheduled.complete(produced, conclusion.answer)
                            status = result.status.name
                            detail = result.detail
                            taskBaseline = result.baseline
                        }
                        admitted.issuer.isNotEmpty() -> {
                            val failure = conclusion.delegationFailure
                            status = if (failure == null) SUCCEEDED else FAILED
                            detail = failure ?: conclusion.answer
                        }
                        conclusion.waitingForPeers -> {
                            yieldedToPeers = true
                            status = SUCCEEDED
                            detail = ""
                        }
                        else -> {
                            status = if (conclusion.hasReply) SUCCEEDED else FAILED
                            detail = if (conclusion.hasReply) conclusion.answer else "好友没有返回可读结果。"
                        }
                    }
                }
            }
        } catch (_: CancellationException) {
            // Distinguish a requested stop from revocation inside the commit boundary.
        } catch (failure: CompactionFailure) {
            if (!effects.unconfirmed) {
                failedCheckpoint = failure.marker
                status = FAILED
                detail = failure.reason
            }
        } catch (failure: com.henry.dalapp.agent.ExpressionProblem) {
            draft = null
            status = FAILED
            detail = failure.detail
        } catch (failure: UnfinishedGoal) {
            draft = null
            status = FAILED
            detail = failure.detail
        } catch (failure: IncompleteToolWork) {
            draft = null
            status = if (failure.unconfirmed) INTERRUPTED else FAILED
            detail = failure.detail
        } catch (failure: ProviderRequestException) {
            if (admitted.isOrdinaryPrivateReply && admitted.id == origin) {
                status = FAILED
                detail = when (failure.failureStatus) {
                    401, 403 -> "模型服务未授权，请检查模型设置。"
                    402 -> "模型服务余额不足，请检查模型设置。"
                    else -> failure.issue?.label ?: "好友未能完成请求，请核对模型服务或查看对话。"
                }
            } else if (!effects.unconfirmed) {
                status = FAILED
                detail = "好友未能完成请求，请核对模型服务或查看对话。"
            }
        } catch (failure: InterruptedReply) {
            // A partial stream never authorizes the provisional tool calls.
            if (!effects.unconfirmed && group != null && failure.issue == ReplyIssue.DELIVERY_REQUIRED) {
                status = FAILED
                detail = failure.issue.label
            } else if (!effects.unconfirmed) detail = if (admitted.isOrdinaryPrivateReply && admitted.id == origin) failure.issue.label
                else "模型没有返回完整回复。请核对已有结果后再决定是否重试。"
        } catch (_: Exception) {
            if (!effects.unconfirmed) { status = FAILED; detail = "好友未能完成请求，请核对模型服务或查看对话。" }
        } finally {
            handoffs.release()
            withContext(NonCancellable) {
                mutex.withLock {
                    approvals.release()
                    val latest = checkNotNull(view)
                    val active = checkNotNull(latest.active)
                    try {
                        // The last lease check and promotion must not straddle a revocation.
                        synchronized(sharing) {
                            // A cancelled in-flight tool without a receipt may already have changed its target.
                            val needsReview = effects.unconfirmed
                            val ordinary = active.isOrdinaryPrivateReply && admitted.id == origin
                            if (needsReview) {
                                if (status != INTERRUPTED) detail = INTERRUPTED_DETAIL
                                status = INTERRUPTED
                            } else if (stopRequested) {
                                status = STOPPED
                                detail = if (ordinary) "" else "已停止；已执行的操作不会撤销。"
                            } else if (job?.isActive != true) {
                                status = INTERRUPTED
                                detail = INTERRUPTED_DETAIL
                            } else if (yieldedToPeers && activeWaiting.isEmpty()) {
                                status = FAILED
                                detail = UnfinishedGoal().detail
                            }
                            val finished = active.copy(groupOutput = groupOutput.takeIf { status == SUCCEEDED })
                            val recovery = if (ordinary && !needsReview && job?.isActive == true &&
                                status in setOf(FAILED, INTERRUPTED)) {
                                effects.replyRecovery ?: replyContinuation?.recovery?.takeUnless { enteredModelTurn }
                            } else null
                            store.finishRun(id, finished, status, detail, draft, failedCheckpoint.takeIf { status == FAILED && recovery == null }, interruptedReply,
                                taskBaseline = taskBaseline.takeIf { status == SUCCEEDED || status == com.henry.dalapp.tasks.RunStatus.QUIET.name },
                                ordinary = ordinary, recovery = recovery, requiresReview = ordinary && needsReview)
                        }
                        if (status == SUCCEEDED && activeWaiting.isNotEmpty()) resumes[admitted.id] =
                            ResumeGroup(activeWaiting.toList(), checkNotNull(profile.continuationIdentity(config)),
                                grant, origin, permissions, config.compaction.grant)
                        publish(latest.copy(active = null))
                    } catch (_: java.sql.SQLException) {
                        // Keep admission closed until currentView can confirm or interrupt this exact run.
                        publish(latest.copy(active = active.withoutApproval().copy(status = RUNNING)))
                    } finally {
                        toolActivity = null
                        planReceipt = null
                        regenerationTools = null
                        draft = null
                        pending = null
                        groupFiles?.close()
                        groupFiles = null
                        job = null
                        activeWaiting.clear()
                        continuationsChanged()
                        sharing.release(id)
                    }
                }
            }
        }
    }
}

internal fun HostRun.withoutApproval() = copy(approvalId = "", approvalCall = null, preview = "")

internal val HostRun.isOrdinaryPrivateReply get() = !isGroup && taskId.isEmpty() && issuer.isEmpty() && !compacting

internal fun ServerStore.finishRun(
    owner: String, run: HostRun, status: String, detail: String,
    draft: AgentMessage? = null, failedCheckpoint: AgentMessage? = null, interruptedReply: AgentMessage? = null,
    taskBaseline: String? = null, ordinary: Boolean = run.isOrdinaryPrivateReply,
    recovery: ReplyRecovery? = null, requiresReview: Boolean = false,
) {
    check(interruptedReply == null || (status == STOPPED || status == INTERRUPTED) && !run.compacting)
    val retained = interruptedReply ?: draft?.takeIf { it.expression == null &&
        (it.content.isNotBlank() || recovery?.hasPrefix == true && it.thoughts.isNotEmpty()) }
        ?.copy(isStreaming = false, toolCalls = emptyList())
    val safeRecovery = recovery?.takeIf { ordinary && !requiresReview && (status == FAILED || status == INTERRUPTED) }
        ?.let { it.copy(hasPrefix = it.hasPrefix && retained != null && interruptedReply == null) }
    val notice = when {
        status == SUCCEEDED || status == com.henry.dalapp.tasks.RunStatus.QUIET.name || run.compacting -> null
        ordinary && failedCheckpoint != null -> null // The checkpoint already carries the failure.
        ordinary && status == STOPPED -> null
        else -> AgentMessage(role = MessageRole.NOTICE, content = detail, isError = status != STOPPED,
            recovery = safeRecovery, requiresReview = requiresReview)
    }
    publish(owner, run.copy(status = status, detail = detail.take(MAX_DELEGATION_DETAIL)),
        listOfNotNull(retained, failedCheckpoint, notice), finished = true, taskBaseline = taskBaseline)
}
