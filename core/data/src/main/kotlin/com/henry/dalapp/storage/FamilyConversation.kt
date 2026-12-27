package com.henry.dalapp.storage

import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** All state here belongs to one process, registration and friend. No local journal or model is
 * involved. A pending write is identified by its original run even when the page is closed. */
data class FamilyThread(
    val pages: HostedChatPages = HostedChatPages(), val verified: Boolean = false,
    val draft: String = "", val attachment: FamilyAttachment? = null,
    val writing: Boolean = false, val pending: Boolean = false, val retry: Boolean = false,
    val stopping: Boolean = false, val issue: String? = null, val model: String? = null,
) {
    val active get() = pages.head?.assistant?.active
    val editable get() = !writing && !pending
    val actionable get() = editable && verified && !pages.hasLater
    override fun toString() = "FamilyThread"
}

class FamilyConversation internal constructor(
    val assistantId: String, val rights: ClientRights, private val rpc: suspend (HostRequest) -> HostReply,
) {
    private val current = MutableStateFlow(FamilyThread())
    val state = current.asStateFlow()
    private val chat = HostRequest("chat", assistantId = assistantId)
    private val observer = Mutex()
    private var retired = false
    private var generation = 0L
    private var earlier = false
    private var pending: HostRequest? = null
    private var catalog: DesktopServices? = null

    @Synchronized internal fun services(view: DesktopServices) {
        catalog = view
        val snapshot = current.value
        current.value = snapshot.copy(model = model(snapshot.pages)?.displayName)
    }

    private fun model(pages: HostedChatPages) = catalog?.models?.singleOrNull { it.id == pages.head?.assistant?.modelId }

    @Synchronized internal fun retire() {
        retired = true
        generation++
        catalog = null
        pending = null
        current.value = FamilyThread()
    }

    @Synchronized fun edit(text: String) {
        if (!retired && rights.canSend && current.value.editable && text.length <= HostWire.MAX_CHAT_CHARS)
            current.value = current.value.copy(draft = text, issue = null)
    }

    @Synchronized fun attach(file: FamilyAttachment?) {
        if (!retired && rights.canUpload && current.value.editable)
            current.value = current.value.copy(attachment = file, issue = null)
    }

    @Synchronized fun earlier() { if (!retired && current.value.pages.hasEarlier) earlier = true }

    private data class Read(val stamp: Long, val thread: FamilyThread, val action: HostRequest?, val prepend: Boolean)

    /** A long poll can race a user decision. Its result is never evidence for a later write. */
    suspend fun follow() = observer.withLock {
        try {
            while (currentCoroutineContext().isActive) {
                val read = synchronized(this) {
                    if (retired) return@withLock
                    Read(generation, current.value, pending, earlier && current.value.pages.hasEarlier)
                }
                if (read.thread.writing) { delay(100); continue }
                try {
                    val pages = read.thread.pages
                    val item = read.action
                    val receipt = item?.let {
                        try {
                            val found = rpc(HostRequest("run", assistantId = assistantId, runId = it.runId)).run
                            check(found?.id == it.runId)
                            found
                        } catch (e: HostFailure) { if (e.code == "NOT_FOUND") null else throw e }
                    }
                    val latest = pages.head == null && pages.history.isEmpty()
                    val request = if (read.prepend) pages.readEarlierRequest(chat) else
                        pages.tailRequest(chat, latest, read.thread.verified && !pages.hasLater && item == null)
                    val reply = rpc(request.copy(waitMillis = minOf(request.waitMillis, 2_000)))
                    currentCoroutineContext().ensureActive()
                    synchronized(this) {
                        if (read.stamp != generation) return@synchronized
                        if (read.prepend) {
                            current.value = current.value.copy(pages = pages.prepend(reply))
                            earlier = false
                        } else {
                            val next = pages.acceptTail(reply, assistantId, latest)
                            val snapshot = current.value
                            var result = snapshot.copy(pages = next, verified = !next.hasLater, model = model(next)?.displayName,
                                issue = snapshot.issue.takeUnless { it == "OFFLINE" })
                            if (item != null && !next.hasLater) {
                                val owner = checkNotNull(next.head).assistant
                                when (reconcileHostedAction(item, owner, receipt, receipt == null)) {
                                    HostedResolution.ACCEPTED -> result = accepted(result, item)
                                    HostedResolution.CHECKED_MISSING -> if (!snapshot.stopping) result = result.copy(retry = true)
                                    HostedResolution.UNKNOWN -> Unit
                                }
                            }
                            current.value = result
                        }
                    }
                    if (item != null) delay(600) else if (!reply.hasLater) delay(60)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    val code = (e as? HostFailure)?.code
                    synchronized(this) {
                        if (generation == read.stamp) {
                            if (code == "CURSOR_INVALID") {
                                earlier = false
                                current.value = current.value.copy(pages = HostedChatPages(), verified = false, model = null)
                            } else current.value = current.value.copy(verified = false, issue = code ?: "OFFLINE")
                        }
                    }
                    if (code != "CURSOR_INVALID") delay(1_500)
                }
            }
        } finally { synchronized(this) { current.value = current.value.copy(verified = false) } }
    }

    suspend fun send() = submit { snapshot ->
        val owner = snapshot.pages.head?.assistant ?: return@submit null
        val selected = model(snapshot.pages) ?: return@submit null
        if (!rights.canSend || !snapshot.actionable || snapshot.active != null || snapshot.draft.isBlank() && snapshot.attachment == null)
            return@submit null
        HostRequest("send", assistantId = assistantId, runId = UUID.randomUUID().toString(), text = snapshot.draft,
            modelId = selected.id, modelGrant = selected.grant, mode = owner.mode, revision = owner.revision,
            history = HostHistoryRequest(epoch = snapshot.pages.epoch), compaction = catalog?.compaction)
    }

    suspend fun decide(run: HostRun, allow: Boolean) = submit { snapshot ->
        if (!rights.approve || !snapshot.actionable || snapshot.active != run || run.status != "APPROVAL" ||
            run.approvalId.isBlank() || run.approvalCall == null) return@submit null
        HostRequest("approve", assistantId = assistantId, runId = run.id, approvalId = run.approvalId, approved = allow)
    }

    suspend fun stop(run: HostRun) = submit { snapshot ->
        if (!rights.stop || !snapshot.actionable || snapshot.active != run || run.id.isBlank()) return@submit null
        HostRequest("stop", assistantId = assistantId, runId = run.id)
    }

    suspend fun retry() = submit { snapshot -> pending.takeIf { snapshot.verified && snapshot.retry } }

    private fun accepted(snapshot: FamilyThread, item: HostRequest): FamilyThread {
        pending = null
        val next = snapshot.copy(pending = false, retry = false, stopping = false, issue = null)
        return if (item.action == "send") next.copy(draft = "", attachment = null) else next
    }

    private suspend fun submit(build: (FamilyThread) -> HostRequest?) {
        val (request, file) = synchronized(this) {
            val snapshot = current.value
            if (retired || snapshot.writing) return
            val request = build(snapshot) ?: return
            generation++
            current.value = snapshot.copy(writing = true, retry = false, issue = null)
            request to snapshot.attachment.takeIf { request.action == "send" && request.attachments.isEmpty() }
        }
        try {
            val item = if (file == null) request else request.copy(attachments = file.upload(assistantId, request.runId, rpc))
            synchronized(this) {
                if (retired) return
                pending = item
                current.value = current.value.copy(pending = true)
            }
            val reply = rpc(item)
            check(reply.run?.id == item.runId)
            synchronized(this) {
                if (retired) return
                current.value = if (item.action == "stop") current.value.copy(stopping = true) else accepted(current.value, item)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            synchronized(this) {
                if (retired) return
                if (pending == null) current.value = current.value.copy(issue = "UPLOAD")
                else if (e is HostFailure) {
                    pending = null
                    current.value = current.value.copy(pending = false, issue = e.code)
                }
                // No receipt: keep this exact operation for a lookup, never an automatic resend.
            }
        } finally {
            synchronized(this) { current.value = current.value.copy(writing = false, verified = false) }
        }
    }

    internal suspend fun download(request: HostFileRequest): HostFileChunk {
        synchronized(this) { check(!retired && rights.files) }
        val chunk = rpc(HostRequest("download", assistantId = assistantId, download = request)).file
        synchronized(this) { check(!retired) }
        return checkNotNull(chunk)
    }
}
