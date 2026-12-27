package com.henry.dalapp.desktop

import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import java.io.IOException
import java.nio.file.Path
import java.util.UUID

internal class Rejected(val code: String) : IOException()

internal fun failureHint(error: Exception, device: String = LOCAL_DEVICE) = when ((error as? Rejected)?.code) {
    "STALE", "COMPACTION_STALE" -> "好友或模型设置已变动，请核对后再试。"
    "BUSY" -> "好友正在忙，稍后再试。"
    "MODEL_UNAVAILABLE" -> "当前模型不可用，请在聊天里重新选择模型。"
    "AUTH", "UNSUPPORTED" -> "无法核对「$device」的身份或版本，请检查设备连接。"
    "FORBIDDEN" -> "请在管理手机上核对这台设备的使用权限。"
    "INVALID" -> "内容或附件不符合要求，请检查后再试。"
    "NOT_SAVED" -> "「$device」未接单。请在设备上打开 Dalapp，核对模型与运行状态后再发。"
    "NOT_FOUND" -> "未找到这段对话，请重新选择好友。"
    else -> "暂时无法连接「$device」，正在重连…"
}

/** One private chat on one home under one authorization. A late read predating a write can
 * neither dismiss the pending operation nor restore an old approval. */
internal class Conversation(
    val address: ChatAddress, private val scope: CoroutineScope,
    val rights: ClientRights, private val changed: () -> Unit,
) {
    val id get() = address.assistant
    val home get() = address.home
    private suspend fun rpc(request: HostRequest) = home.call(request)
    private var writer: Job? = null
    val watching get() = reader != null
    var pages = HostedChatPages()
        private set
    var verified = false
        private set
    var message = ""
        private set
    var draft = ""
    var selection = 0 to 0
    var paths = emptyList<Path>()
    var writing = false
        private set
    private var generation = 0L
    private var pending: HostRequest? = null
    private var stopping = false
    var canRetry = false
        private set
    val editable get() = !writing && pending == null
    val canAttach get() = editable && rights.canUpload
    val canStop get() = rights.stop && active?.let { it.id.isNotEmpty() && it.groupId.isEmpty() } == true
    val active get() = pages.head?.assistant?.active
    val actionable get() = verified && editable && !pages.hasLater
    private val chat = HostRequest("chat", assistantId = id)
    private var reader: Job? = null
    private var earlier = false
    private var reload = true
    private var connectionIssue = ""
    val hint get() = connectionIssue.ifEmpty { message }

    fun watch() {
        reader?.cancel()
        verified = false
        reader = scope.launch {
            while (isActive) {
                if (writing) { delay(120); continue }
                val stamp = generation
                try {
                    if (earlier && pages.hasEarlier && !reload) {
                        earlier = false
                        val reply = rpc(pages.readEarlierRequest(chat))
                        ensureActive()
                        if (stamp != generation) continue
                        pages = pages.prepend(reply)
                        changed()
                    }
                    val item = pending
                    val lookup = item?.let {
                        try { rpc(HostRequest("run", assistantId = id, runId = it.runId)).run.also { run -> check(run?.id == it.runId) } }
                        catch (error: Rejected) { if (error.code == "NOT_FOUND") null else throw error }
                    }
                    val latest = reload
                    val request = pages.tailRequest(chat, latest, verified && !pages.hasLater && item == null)
                    val reply = rpc(request.copy(waitMillis = minOf(request.waitMillis, 2_000)))
                    ensureActive()
                    if (stamp != generation) continue
                    pages = pages.acceptTail(reply, id, latest)
                    reload = false
                    verified = !pages.hasLater
                    connectionIssue = ""
                    if (verified && item != null) {
                        when (reconcileHostedAction(item, checkNotNull(pages.head).assistant, lookup, lookup == null)) {
                            HostedResolution.ACCEPTED -> accepted(item)
                            HostedResolution.CHECKED_MISSING -> if (!stopping) {
                                canRetry = true
                                message = "尚未确认，重试只会提交原来的操作。"
                            }
                            HostedResolution.UNKNOWN -> Unit
                        }
                    }
                    changed()
                    if (item != null && pending != null) delay(750) else if (verified) delay(55)
                } catch (e: Exception) {
                    ensureActive()
                    if (stamp != generation) continue
                    verified = false
                    if (e is Rejected && e.code == "CURSOR_INVALID") { reload = true; earlier = false; continue }
                    connectionIssue = failureHint(e, home.device)
                    changed()
                    delay(1_500)
                }
            }
        }
        changed()
    }

    fun pause() { reader?.cancel(); reader = null; verified = false }
    fun discard() {
        pause(); writer?.cancel()
        draft = ""; paths = emptyList(); pending = null; pages = HostedChatPages()
    }
    fun loadEarlier() { if (watching && pages.hasEarlier) { earlier = true; watch() } }

    /** A confirmed model change supersedes the last rejected send, never an outstanding submission. */
    fun modelConfirmed() { if (editable) message = "" }

    fun send(services: DesktopServices) {
        if (!rights.canSend || !rights.canUpload && paths.isNotEmpty()) return
        val owner = pages.head?.assistant ?: return
        val model = services.models.singleOrNull { it.id == owner.modelId } ?: return
        if (!actionable || active != null || draft.isBlank() && paths.isEmpty()) return
        if (draft.length > HostWire.MAX_CHAT_CHARS) { message = "消息太长，请分段发送。"; changed(); return }
        val request = HostRequest("send", assistantId = id, runId = UUID.randomUUID().toString(), text = draft,
            modelId = owner.modelId, modelGrant = model.grant, mode = owner.mode, revision = owner.revision,
            history = HostHistoryRequest(epoch = pages.epoch), userGrant = services.userGrant, compaction = services.compaction)
        submit(request, paths)
    }

    fun decide(run: HostRun, decision: com.henry.dalapp.agent.ApprovalDecision) {
        if (!rights.approve || !actionable || active != run || run.groupId.isNotEmpty() || run.status != "APPROVAL" || run.approvalId.isBlank()) return
        submit(HostRequest("approve", assistantId = id, runId = run.id, approvalId = run.approvalId, approved = decision.approved,
            text = decision.note))
    }

    fun stop(run: HostRun) {
        if (canStop && actionable && active == run) submit(HostRequest("stop", assistantId = id, runId = run.id))
    }

    fun retry() { if (verified && canRetry && !writing) pending?.let { submit(it) } }

    private fun accepted(request: HostRequest) {
        if (request.action == "send") { draft = ""; paths = emptyList(); selection = 0 to 0 }
        message = ""
        pending = null
        canRetry = false
        stopping = false
    }

    private fun submit(request: HostRequest, attachments: List<Path> = emptyList()) {
        generation++
        writing = true
        canRetry = false
        message = if (attachments.isEmpty()) "正在提交…" else "正在传送附件…"
        changed()
        writer = scope.launch {
            try {
                val item = if (attachments.isEmpty()) request else request.copy(attachments = home.files.upload(id, attachments, request.runId))
                pending = item
                val result = rpc(item)
                check(result.run?.id == item.runId)
                if (item.action == "stop") {
                    stopping = true
                    message = "正在停止…"
                } else accepted(item)
            } catch (e: Exception) {
                ensureActive()
                when {
                    pending == null -> message = "附件传送失败，消息未发送。请确认文件可读、未被占用，合计不超过 ${HostUpload.MAX_BATCH_BYTES / (1024 * 1024)} MB。"
                    e is Rejected -> { pending = null; message = failureHint(e, home.device) }
                    else -> message = "正在核对提交结果…"
                }
            } finally {
                writing = false
                verified = false
                if (reader != null && scope.isActive) watch() else changed()
            }
        }
    }
}
