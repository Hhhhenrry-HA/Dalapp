package com.henry.dalapp.feature.memory

import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.storage.AssistantPersona
import com.henry.dalapp.storage.readPersona
import com.henry.dalapp.storage.readPortrait
import com.henry.dalapp.storage.replacePersona
import com.henry.dalapp.host.*
import kotlinx.coroutines.flow.flow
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
    private val vm: MemoryViewModel,
) {
    private val _memory = MutableStateFlow<MemoryBrowserPage?>(null)
    val memory = _memory.asStateFlow()
    private val _memoryFailed = MutableStateFlow(false)
    val memoryFailed = _memoryFailed.asStateFlow()
    val persona = ProfileEditor(scope, { flow { emit(fleet.readPersona(owner)) } }, ::replacePersona) { draft, expected ->
        draft.replacement(expected)
    }
    private var memoryJob: Job? = null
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
            vm.memorySaved()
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
            vm.memoryDeleted(deleted)
        }
    }

    suspend fun readPortrait(ref: PortraitRef) = fleet.readPortrait(owner, ref)

    private suspend fun replacePersona(
        expected: AssistantPersona, next: AssistantPersona, portraits: Map<String, ByteArray>,
    ): AssistantPersona? = fleet.replacePersona(owner, expected, next, portraits)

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

    private fun HostAssistant.persona() = AssistantPersona(name, identity, soul, expression)
}
