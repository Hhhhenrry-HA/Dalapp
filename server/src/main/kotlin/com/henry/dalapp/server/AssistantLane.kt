package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.CommandScope
import com.henry.dalapp.host.HostCommands
import com.henry.dalapp.host.HostModelGrant
import com.henry.dalapp.host.HostAssistant
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostRun
import com.henry.dalapp.host.HostTask
import com.henry.dalapp.host.HostWire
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
import kotlinx.serialization.json.JsonObject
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
) {
    private val id = profile.id
    private val mutex = Mutex()
    private val tasks = ServerTasks(id, store, sharing)
    private val changes = MutableStateFlow(UUID.randomUUID().toString())
    @Volatile var view: HostAssistant? = profile
        private set
    private var job: Job? = null
    private var stopRequested = false
    private var pending: CompletableDeferred<Boolean>? = null
    @Volatile private var draft: AgentMessage? = null

    private fun changed() { changes.value = UUID.randomUUID().toString() }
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
            store.finishRun(id, durable, INTERRUPTED, INTERRUPTED_DETAIL)
        }
        return current.copy(active = null).also(::publish)
    }

    suspend fun request(req: HostRequest): HostReply {
        if (req.action == "chat") return chat(req)
        if (req.action == "commands") return changeCommands(req.commands ?: return error("INVALID"))
        return mutex.withLock {
            val current = currentView() ?: return error("NOT_FOUND")
            when (req.action) {
                "download" -> if (current.active != null) error("BUSY")
                    else store.download(id, req.download ?: return error("INVALID"))
                "tasks", "taskLog", "schedule", "pauseTask", "resumeTask", "deleteTask" ->
                    tasks.request(current, req, System.currentTimeMillis())
                "handoff" -> {
                    val item = store.handoff(id, req.runId) ?: return error("NOT_FOUND")
                    HostReply(true, run = HostRun(item.id, item.status, item.detail))
                }
                "update" -> update(current, req)
                "send" -> send(current, req)
                "approve" -> approve(current, req)
                "run", "stop" -> {
                    val active = current.active?.takeIf { it.id == req.runId }
                    val run = active ?: store.runState(id, req.runId) ?: return error("NOT_FOUND")
                    if (req.action == "stop" && active != null) {
                        stopRequested = true
                        job?.cancel()
                    }
                    HostReply(true, run = run)
                }
                else -> error("UNSUPPORTED")
            }
        }
    }

    private suspend fun changeCommands(grant: HostCommands): HostReply {
        val revoke = grant.scope == CommandScope.OFF
        if (grant.revision <= 0 || revoke && grant.approval != ApprovalMode.ASK) return error("INVALID")
        fun reject(current: HostAssistant): HostReply? = when {
            current.commands == grant -> HostReply(true, assistants = listOf(current))
            current.commands.revision + 1 != grant.revision -> error("STALE")
            current.active != null && !revoke -> error("BUSY")
            else -> null
        }
        if (!revoke) {
            val root = mutex.withLock {
                val current = currentView() ?: return error("NOT_FOUND")
                reject(current)?.let { return it }
                store.files.directory(id, "workspace")
            }
            // A probe uses the requested namespace and a fixed no-op. It cannot act on model input.
            if (!turn.commands.available(grant.scope, root)) return error("ISOLATION_UNAVAILABLE")
        }
        return mutex.withLock {
            val current = currentView() ?: return error("NOT_FOUND")
            reject(current)?.let { return it }
            val profile = current.copy(commands = grant, active = null)
            store.edit(profile)
            val active = current.active?.let {
                stopRequested = true
                job?.cancel()
                it.withoutApproval().copy(status = RUNNING)
            }
            val next = profile.copy(active = active)
            publish(next)
            HostReply(true, assistants = listOf(next))
        }
    }

    suspend fun delete(): HostReply {
        mutex.withLock {
            val current = currentView() ?: return error("NOT_FOUND")
            if (current.active != null || store.delegatedWorkActive(id)) return error("BUSY")
            store.retire(id)
            publish(null)
        }
        store.files.remove(id)
        return HostReply(true)
    }

    private suspend fun chat(req: HostRequest): HostReply {
        val after = req.after
        val before = req.before
        if (after != null && before != null || req.waitMillis !in 0..HostWire.MAX_WAIT_MILLIS ||
            req.waitMillis > 0 && after == null) return error("INVALID")
        if (req.waitMillis > 0 && req.changeToken == changes.value && after == store.tail(id)) {
            // StateFlow rechecks the current value on subscription, including a racing commit or deletion.
            withTimeoutOrNull(req.waitMillis.toLong()) { changes.first { it != req.changeToken } }
        }
        return mutex.withLock {
            val current = currentView() ?: return error("NOT_FOUND")
            val tail = store.tail(id)
            if (after != null && after !in 0..tail || before != null && before !in 1..(tail + 1)) return error("CURSOR_INVALID")
            val page = if (tail == 0L || after == tail || before == 1L) MessagePage(emptyList(), 0, 0, false, false)
                else store.page(id, after, before, tail)
            // Capture the token first: a racing draft can cause an extra read but never a lost event.
            HostReply(true, assistants = listOf(current), messages = page.rows,
                firstSequence = page.first, lastSequence = page.last, hasEarlier = page.earlier, hasLater = page.later,
                changeToken = changes.value, draft = if (page.later || before != null || current.active?.taskId?.isNotEmpty() == true)
                    null else draft?.displayDraft())
        }
    }

    private fun update(current: HostAssistant, req: HostRequest): HostReply {
        if (current.active != null) return error("BUSY")
        if (!ServerEngine.validPersona(req)) return error("INVALID")
        if (current.modelId != req.modelId && sharing.config.preset(req.modelId) == null) return error("MODEL_UNAVAILABLE")
        if (req.revision != current.revision + 1) return error("STALE")
        val next = current.copy(name = req.name.trim(), modelId = req.modelId, mode = req.mode, identity = req.identity,
            soul = req.soul, revision = req.revision)
        store.edit(next)
        publish(next)
        return HostReply(true, assistants = listOf(next))
    }

    private fun send(current: HostAssistant, req: HostRequest): HostReply {
        if (!validUuid(req.runId) || req.text.isBlank() || req.text.length > 512 * 1024) return error("INVALID")
        val source = req.delegationSource
        if (source != null && (source.device != DelegationDevice.PHONE || source.delegationId != req.runId ||
                !validUuid(source.assistantId) || !ResidentProfile.validName(source.assistantName) ||
                source.assistantName != source.assistantName.trim())) return error("INVALID")
        store.run(id, req.runId)?.let { previous ->
            if (previous.state.taskId.isNotEmpty() || previous.question.content != req.text ||
                previous.question.delegationSource != source || previous.state.issuer != source?.assistantName.orEmpty()) {
                return error("INVALID")
            }
            return HostReply(true, run = current.active?.takeIf { it.id == req.runId } ?: previous.state)
        }
        if (current.active != null) return error("BUSY")
        if (current.modelId != req.modelId || current.mode != req.mode || current.commands != req.commands) return error("STALE")
        return start(current, HostRun(req.runId, RUNNING), req.text, req.modelGrant, source = source)
    }

    suspend fun runDue(taskId: String, now: Long) {
        // A busy lane keeps one overdue occurrence. Admission skips missed repeats, never replays them.
        if (!mutex.tryLock()) return
        try {
            val current = currentView() ?: return
            if (current.active != null) return
            synchronized(sharing) {
                val task = store.task(id, taskId) ?: return
                if (task.paused || (task.nextAt ?: return) > now) return
                val run = HostRun(UUID.randomUUID().toString(), RUNNING, taskId = task.id, taskTitle = task.title, startedAt = now)
                if (!task.matches(current) || start(current, run, task.instruction, sharing.config.grant(task.modelId), task).error == "MODEL_UNAVAILABLE") {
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
            start(target, HostRun(item.id, RUNNING), delegationText(item.title, task), grant,
                source = source, sender = item.ownerId)
        }
    }

    private fun start(current: HostAssistant, initial: HostRun, text: String, grant: HostModelGrant?,
        task: HostTask? = null, source: DelegationSource? = null, sender: String? = null): HostReply {
        val question = AgentMessage(role = MessageRole.USER, content = text, delegationSource = source)
        val run = initial.copy(issuer = source?.assistantName.orEmpty())
        val failure = sharing.admit(id, current.modelId, grant) { config, model ->
            scope.ensureActive()
            store.begin(id, question, run, task, sender)
            stopRequested = false
            publish(current.copy(active = run))
            // Enter try/finally now, even if stop/revoke arrives before the worker is dispatched.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { execute(current, config, model, run) }.also { job = it }
        }
        return failure ?: HostReply(true, run = run)
    }

    private fun approve(current: HostAssistant, req: HostRequest): HostReply {
        val answer = pending ?: return error("STALE")
        val run = current.active ?: return error("STALE")
        if (stopRequested || job?.isActive != true || run.id != req.runId || run.approvalId != req.approvalId) return error("STALE")
        val next = run.withoutApproval().copy(status = RUNNING)
        store.publish(id, next)
        publish(current.copy(active = next))
        pending = null
        answer.complete(req.approved)
        return HostReply(true, run = next)
    }

    private val approvals = object : ApprovalRequester {
        override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition) = awaitApproval(call, "")
        override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject) =
            awaitApproval(call, preview.toString())
    }

    private suspend fun awaitApproval(call: ToolCall, preview: String): Boolean {
        val answer = CompletableDeferred<Boolean>()
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            val current = checkNotNull(view)
            // Never ask for approval of an abbreviated command or a partial change set.
            require(preview.length <= 64 * 1024 && call.argumentsJson.length <= 128 * 1024)
            val next = checkNotNull(current.active).copy(status = APPROVAL, approvalId = UUID.randomUUID().toString(),
                approvalCall = call, preview = preview)
            store.publish(id, next)
            pending = answer
            publish(current.copy(active = next))
        }
        return answer.await()
    }

    private suspend fun execute(profile: HostAssistant, config: ServerConfig, model: ModelPreset, admitted: HostRun) {
        val handoffs = ServerHandoffs(profile, lanes, store, sharing)
        var status = INTERRUPTED
        var detail = INTERRUPTED_DETAIL
        var toolStarted = false
        var unconfirmed = false
        var failedCheckpoint: AgentMessage? = null
        try {
            mutex.withLock { currentCoroutineContext().ensureActive() } // Admission has published the job and lease.
            val produced = turn.run(profile, config, model, admitted, handoffs, approvals, { toolStarted = true }, { stream ->
                draft = stream
                if (admitted.taskId.isEmpty()) changed()
            }) { message ->
                // Do not discard a receipt just because stop arrived between execution and commit.
                withContext(NonCancellable) {
                    mutex.withLock {
                        val current = checkNotNull(view)
                        val run = checkNotNull(current.active).progress(message)
                        val reservation = handoffs.match(message)
                        store.publish(id, run, listOf(message), handoffId = reservation?.item?.id)
                        if (reservation != null && !stopRequested && job?.isActive == true) {
                            if (!reservation.dispatch().ok) unconfirmed = true
                        }
                        handoffs.release()
                        when (message.role) {
                            MessageRole.ASSISTANT -> draft = null
                            MessageRole.TOOL -> {
                                toolStarted = false
                                if (message.toolStatus == ToolOutcomeStatus.UNCONFIRMED) unconfirmed = true
                            }
                            else -> Unit
                        }
                        publish(current.copy(active = run))
                    }
                }
            }
            val answer = produced.lastOrNull { it.role == MessageRole.ASSISTANT }?.let {
                DeliverResponseProtocol.readableText(it, ToolReceipts(produced))
            }.orEmpty()
            when {
                unconfirmed -> Unit
                answer.isBlank() -> { status = FAILED; detail = "助手没有返回可读结果。" }
                else -> { status = SUCCEEDED; detail = answer }
            }
        } catch (_: CancellationException) {
            // Distinguish a requested stop from revocation inside the commit boundary.
        } catch (failure: CompactionFailure) {
            if (!unconfirmed && !toolStarted) {
                failedCheckpoint = failure.marker
                status = FAILED
                detail = failure.reason
            }
        } catch (_: InterruptedReply) {
            // A partial stream never authorizes the provisional tool calls.
        } catch (_: Exception) {
            if (!unconfirmed && !toolStarted) { status = FAILED; detail = "助手未能完成请求，请核对模型服务或查看对话。" }
        } finally {
            handoffs.release()
            withContext(NonCancellable) {
                mutex.withLock {
                    val latest = checkNotNull(view)
                    val active = checkNotNull(latest.active)
                    // A cancelled in-flight tool without a receipt may already have changed its target.
                    if (unconfirmed || toolStarted && pending == null) {
                        status = INTERRUPTED
                        detail = INTERRUPTED_DETAIL
                    } else if (stopRequested) {
                        status = STOPPED
                        detail = "已停止；已执行的操作不会撤销。"
                    } else if (job?.isActive != true) {
                        status = INTERRUPTED
                        detail = INTERRUPTED_DETAIL
                    }
                    try {
                        store.finishRun(id, active, status, detail, draft, failedCheckpoint.takeIf { status == FAILED })
                        publish(latest.copy(active = null))
                    } catch (_: java.sql.SQLException) {
                        // Keep admission closed until currentView can confirm or interrupt this exact run.
                        publish(latest.copy(active = active.withoutApproval().copy(status = RUNNING)))
                    } finally {
                        draft = null
                        pending = null
                        job = null
                        sharing.release(id)
                    }
                }
            }
        }
    }
}

internal fun HostRun.withoutApproval() = copy(approvalId = "", approvalCall = null, preview = "")

private fun HostRun.progress(message: AgentMessage): HostRun {
    if (message.toolName != TASK_PLAN_TOOL_NAME || message.toolStatus != ToolOutcomeStatus.SUCCEEDED) return this
    val value = AgentJson.parseToJsonElement(message.content) as? JsonObject ?: return this
    val steps = TaskPlanTool.steps(value) ?: return this
    return copy(done = steps.count { it.status == "completed" }, total = steps.size)
}

internal fun ServerStore.finishRun(
    owner: String, run: HostRun, status: String, detail: String,
    draft: AgentMessage? = null, failedCheckpoint: AgentMessage? = null,
) {
    val retained = draft?.takeIf { it.content.isNotBlank() }?.copy(isStreaming = false, toolCalls = emptyList())
    val notice = if (status == SUCCEEDED) null else AgentMessage(role = MessageRole.NOTICE, content = detail, isError = status != STOPPED)
    publish(owner, run.copy(status = status, detail = detail.take(MAX_DELEGATION_DETAIL)),
        listOfNotNull(retained, failedCheckpoint, notice), finished = true)
}
