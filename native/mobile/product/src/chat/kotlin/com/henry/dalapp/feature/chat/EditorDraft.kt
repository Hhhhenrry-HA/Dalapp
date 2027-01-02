package com.henry.dalapp.feature.chat

import com.henry.dalapp.contract.resident.*

import androidx.compose.runtime.*
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.storage.attachment
import com.henry.dalapp.storage.wireAttachment
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** The editor holds only its visible draft. The device store owns it across restarts. */
internal class EditorDraft(
    val address: String,
    val resident: AndroidResident,
    val scope: CoroutineScope,
    val owner: String? = null
) {
    var error by mutableStateOf<Int?>(null)
    var importing by mutableStateOf(false)
    var loading by mutableStateOf(true)
    private var value by mutableStateOf("")
    var text: String
        get() = value
        set(next) {
            value = next
            changed()
        }
    var files by mutableStateOf(emptyList<MessageAttachment>())
        private set
    var mentions by mutableStateOf(emptyList<String>())
        private set
    var everyone by mutableStateOf(false)
        private set
    private val gate = kotlinx.coroutines.sync.Mutex()
    private var saved: WireDraft? = null
    private var revision = 0L

    fun recipients(ids: List<String>, everyone: Boolean) {
        mentions = ids
        this.everyone = everyone
        changed(immediate = true)
    }
    private var pending: Job? = null
    private var restoring: Job? = null
    private var dirty = false

    init {
        restore()
    }

    fun discard() {
        restoring?.cancel()
        pending?.cancel()
        dirty = false
        detach()
    }

    private fun applySaved(prior: WireDraft?, staged: List<MessageAttachment>) {
        saved = prior
        mentions = prior?.group?.mentions.orEmpty()
        everyone = prior?.group?.everyone == true
        value = prior?.text.orEmpty()
        files = staged
    }

    fun restore() {
        restoring?.cancel()
        restoring = scope.launch {
            try {
                gate.withLock {
                    val (prior, staged) = resident.read {
                        val draft = command(Command.Draft(address)).takeUnless { it == JsonNull }?.let(WireDraft::read)
                        draft to draft?.files.orEmpty().map { it.attachment().copy(localPath = incoming(it.id).path) }
                    }
                    ensureActive()
                    applySaved(prior, staged)
                    loading = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.chatIssue()
            }
        }
    }

    private fun changed(immediate: Boolean = false) {
        revision++
        save(immediate)
    }

    private fun save(immediate: Boolean) {
        dirty = true
        val ticket = revision
        pending?.cancel()
        val text = value
        val attachments = files.map { it.wireAttachment() }
        val edit = WireGroupDraftEdit(text, attachments, mentions, everyone)
        pending = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (!immediate) delay(175)
                gate.withLock {
                    withContext(NonCancellable) {
                        saved = resident.read {
                            if (owner == null) {
                                command(Command.SaveGroupDraft(address, saved, edit))
                                    .takeUnless { it == JsonNull }?.let(WireDraft::read)
                            } else {
                                command(Command.Draft(address, WireDraft(text, attachments)))
                                null
                            }
                        }
                        if (ticket == revision) dirty = false
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ticket == revision) error = e.chatIssue()
            }
        }
    }

    fun insert(next: String) {
        text += next
    }
    suspend fun acceptShare(body: String, attachments: List<MessageAttachment>) = appendSaved {
        command(Command.AcceptShare(address, body, attachments.map { it.wireAttachment() }))
    }
    suspend fun recoverReply(run: Long, accept: Boolean) = appendSaved {
        command(Command.ReplyDraft(address, run, accept))
    }
    private suspend fun appendSaved(action: com.henry.dalapp.mobile.PhoneHome.() -> JsonElement) {
        restoring?.join()
        check(!loading && !importing)
        importing = true
        try {
            sending()
            gate.withLock {
                check(!dirty)
                val ticket = revision
                withContext(NonCancellable) {
                    val (next, staged) = resident.change {
                        val edit = action().takeUnless { it == JsonNull }?.let(WireDraft::read) ?: return@change null
                        edit to edit.files.map { it.attachment().copy(localPath = incoming(it.id).path) }
                    } ?: return@withContext
                    if (ticket == revision) applySaved(next, staged)
                    else saved = next
                }
            }
        } finally {
            importing = false
        }
    }
    suspend fun insertPrompt(prompt: String) {
        restoring?.join()
        check(!loading)
        insert(if (text.isEmpty() || text.endsWith('\n')) prompt else "\n$prompt")
        flush()
        sending()
    }
    suspend fun attachDocument(read: suspend () -> MessageAttachment) {
        restoring?.join()
        check(!loading)
        attach(listOf(read()))
        sending()
    }
    fun remove(id: String) {
        files = files.filterNot { it.id == id }
        changed(immediate = true)
    }
    fun attach(next: List<MessageAttachment>) {
        files += next
        changed(immediate = true)
    }
    fun flush() {
        if (dirty) save(immediate = true)
    }
    suspend fun sending() {
        val job = pending
        job?.join()
        if (dirty) {
            flush()
            pending?.join()
            check(!dirty)
        }
    }

    suspend fun sendGroup(action: suspend (WireDraft) -> Unit) {
        check(!loading && !importing)
        if (!dirty && saved?.group == null) save(immediate = true)
        val ticket = revision
        sending()
        gate.withLock {
            check(ticket == revision && !dirty && !importing)
            val snapshot = checkNotNull(saved)
            checkNotNull(snapshot.group)
            withContext(NonCancellable) {
                action(snapshot)
                saved = null
                if (revision == ticket) detach()
            }
        }
    }

    fun detach() {
        applySaved(null, emptyList())
    }
}
