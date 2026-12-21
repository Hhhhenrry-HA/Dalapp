package com.henry.dalapp.feature.memory

import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.host.*
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.MemoryDocEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class MemoryBrowserPage(val entries: List<MemoryDocEntity>, val next: String? = null, val revision: Long = 0)

/** Bound to a single stable server/assistant pair, never the currently selected phone assistant. */
internal class HostedMemoryEditor(
    private val owner: HostedId,
    private val fleet: HostFleet,
    private val scope: CoroutineScope,
    private val messages: UiMessages,
) {
    private val _memory = MutableStateFlow<MemoryBrowserPage?>(null)
    val memory = _memory.asStateFlow()
    private val _memoryFailed = MutableStateFlow(false)
    val memoryFailed = _memoryFailed.asStateFlow()
    private val _profile = MutableStateFlow(ResidentProfileEditorState())
    val profile = _profile.asStateFlow()
    private var memoryJob: Job? = null
    private var profileJob: Job? = null
    private var memoryRevision = 0L

    fun loadMemories() {
        memoryJob?.cancel()
        _memoryFailed.value = false
        memoryJob = scope.launch {
            try { _memory.value = list("").copy(revision = ++memoryRevision) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { _memory.value = null; _memoryFailed.value = true }
        }
    }

    suspend fun list(query: String, after: String? = null): MemoryBrowserPage {
        val page = privateMemory(HostPrivateMemoryRequest(HostPrivateMemoryOperation.LIST, query.trim(), afterPath = after))
        val next = page.next
        check(next == null || hostedMemoryPath(next) && (after == null || next > after))
        check(page.entries.zipWithNext().all { (a, b) -> a.path < b.path })
        return MemoryBrowserPage(page.entries.map {
            check(hostedMemoryPath(it.path) && (after == null || it.path > after) && (next == null || it.path <= next))
            MemoryDocEntity(path = it.path, title = it.title, body = it.preview, updatedAt = 0, scope = owner.key)
        }, next)
    }

    suspend fun read(doc: MemoryDocEntity): MemoryDocEntity {
        check(doc.scope == owner.key)
        val body = checkNotNull(privateMemory(HostPrivateMemoryRequest(HostPrivateMemoryOperation.OPEN, path = doc.path)).document)
        check(hostedMemoryDocument(body))
        return doc.copy(body = body)
    }

    suspend fun save(path: String, content: String, original: String?): Boolean {
        val markdown = path.trim().let { if (it.endsWith(".md", ignoreCase = true)) it else "$it.md" }
        if (!hostedMemoryPath(markdown) || !hostedMemoryDocument(content)) return false
        return try {
            privateMemory(HostPrivateMemoryRequest(HostPrivateMemoryOperation.SAVE, path = markdown, original = original, content = content))
            loadMemories()
            messages.toast("已保存记忆文件")
            true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    fun delete(expected: MemoryDocEntity) {
        if (expected.scope != owner.key) return
        scope.launch {
            val deleted = try {
                privateMemory(HostPrivateMemoryRequest(HostPrivateMemoryOperation.DELETE, path = expected.path, original = expected.body))
                true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            loadMemories()
            messages.toast(if (deleted) "已删除记忆文件" else "未能删除，请核对最新内容后重试。")
        }
    }

    fun loadProfile() {
        profileJob?.cancel()
        _profile.value = _profile.value.copy(problem = null)
        profileJob = scope.launch {
            try {
                val saved = assistant().profile()
                _profile.value = _profile.value.copy(saved = saved)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { _profile.value = _profile.value.copy(problem = ResidentProfileProblem.ReadFailed) }
        }
    }

    fun editProfile(transform: (ResidentProfile) -> ResidentProfile) {
        val state = _profile.value
        val saved = state.saved ?: return
        if (state.saving || state.problem == ResidentProfileProblem.ReadFailed) return
        val value = transform(state.draft?.value ?: saved).copy(user = "")
        _profile.value = state.copy(draft = if (value == saved) null else ResidentProfileDraft(state.draft?.base ?: saved, value),
            problem = state.problem.takeIf { value != saved && it == ResidentProfileProblem.Conflict })
    }

    fun discardProfile() {
        val state = _profile.value
        if (!state.saving) _profile.value = state.copy(draft = null, problem = state.problem.takeIf { it == ResidentProfileProblem.ReadFailed })
    }

    fun saveProfile(reviewed: ResidentProfile?) {
        val state = _profile.value
        val draft = state.draft ?: return
        if (state.saving || state.problem == ResidentProfileProblem.ReadFailed || (state.conflict && reviewed == null)) return
        _profile.value = state.copy(saving = true, problem = null)
        profileJob = scope.launch {
            try {
                val current = assistant()
                val expected = reviewed ?: draft.base
                if (current.profile() != expected) {
                    _profile.value = state.copy(saved = current.profile(), problem = ResidentProfileProblem.Conflict)
                    return@launch
                }
                val next = draft.replacement(expected)
                val reply = request("update") {
                    copy(name = next.name, identity = next.identity, soul = next.soul, modelId = current.modelId,
                        mode = current.mode, revision = current.revision + 1)
                }
                _profile.value = when {
                    reply.ok -> ResidentProfileEditorState(saved = reply.assistants.single { it.id == owner.assistant }.profile())
                    reply.error == "STALE" -> state.copy(saved = assistant().profile(), problem = ResidentProfileProblem.Conflict)
                    else -> state.copy(problem = ResidentProfileProblem.SaveFailed)
                }
                if (reply.ok) messages.toast("已保存常驻资料")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { _profile.value = state.copy(problem = ResidentProfileProblem.SaveFailed) }
        }
    }

    private suspend fun assistant(): HostAssistant = request(HOST_PRIVATE_MEMORY_READ) {
        copy(privateMemory = HostPrivateMemoryRequest(HostPrivateMemoryOperation.PERSONA))
    }.also { check(it.ok) }.assistants.single { it.id == owner.assistant }

    private suspend fun privateMemory(input: HostPrivateMemoryRequest): HostPrivateMemoryReply {
        val write = input.operation in setOf(HostPrivateMemoryOperation.SAVE, HostPrivateMemoryOperation.DELETE)
        val reply = request(if (write) HOST_PRIVATE_MEMORY_WRITE else HOST_PRIVATE_MEMORY_READ) { copy(privateMemory = input) }
        check(reply.ok)
        return checkNotNull(reply.privateMemory)
    }

    private suspend fun request(action: String, fields: HostRequest.() -> HostRequest): HostReply {
        val device = checkNotNull(fleet.devices.value.values.singleOrNull { it.paired && it.serverId == owner.server })
        return fleet.request(device.sshId, HostRequest(action, serverId = owner.server, assistantId = owner.assistant).fields())
    }

    private fun HostAssistant.profile() = ResidentProfile(name, identity, soul, user = "")
}
