package com.henry.dalapp.feature.chat

import androidx.compose.runtime.*
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.mobile.AndroidResident
import com.henry.dalapp.storage.ResidentJson
import kotlinx.coroutines.*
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
    var group by mutableStateOf<JsonObject?>(null)
        private set
    fun recipients(selection: JsonObject) {
        group = selection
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
        value = ""
        files = emptyList()
    }

    fun restore() {
        restoring = scope.launch {
            try {
                val prior = resident.read { command("draft") { put("address", address) } as? JsonObject }
                if (prior != null) {
                    group = prior["group"] as? JsonObject
                    value = prior.getValue("text").jsonPrimitive.content
                    val attachments = Json.decodeFromJsonElement<List<MessageAttachment>>(prior.getValue("files"))
                    files = resident.read { attachments.map { it.copy(localPath = incoming(it.id).path) } }
                }
                loading = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.chatIssue()
            }
        }
    }

    private fun changed(immediate: Boolean = false) {
        group = group?.let { selection ->
            JsonObject(selection + ("request" to JsonPrimitive(java.util.UUID.randomUUID().toString())))
        }
        save(immediate)
    }

    private fun save(immediate: Boolean) {
        dirty = true
        pending?.cancel()
        val edit = buildJsonObject {
            put("text", value)
            group?.let { put("group", it) }
            put("files", ResidentJson.encodeToJsonElement(files))
        }
        pending = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (!immediate) delay(175)
                withContext(NonCancellable) {
                    resident.read {
                        command("draft") {
                            put("address", address)
                            put("edit", edit)
                        }
                    }
                }
                ensureActive()
                dirty = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.chatIssue()
            }
        }
    }

    fun insert(next: String) {
        text += next
    }
    suspend fun acceptShare(body: String, attachments: List<MessageAttachment>) = appendSaved {
        command("accept_share") {
            put("address", address)
            put("text", body)
            put("files", ResidentJson.encodeToJsonElement(attachments))
        }
    }
    suspend fun recoverReply(run: Long, accept: Boolean) = appendSaved {
        command("reply_draft") {
            put("address", address)
            put("run", run)
            put("accept", accept)
        }
    }
    private suspend fun appendSaved(action: com.henry.dalapp.mobile.PhoneHome.() -> JsonElement) {
        restoring?.join()
        check(!loading && !importing)
        importing = true
        try {
            sending()
            val (next, staged) = resident.change {
                val edit = action() as? JsonObject ?: return@change null
                val items = Json.decodeFromJsonElement<List<MessageAttachment>>(edit.getValue("files"))
                edit to items.map { it.copy(localPath = incoming(it.id).path) }
            } ?: return
            value = next.getValue("text").jsonPrimitive.content
            group = next["group"] as? JsonObject
            files = staged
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
        if (pending?.isActive == true) pending?.join()
        if (dirty) {
            flush()
            pending?.join()
            check(!dirty)
        }
    }
    fun detach() {
        files = emptyList()
        value = ""
        group = null
    }
}
