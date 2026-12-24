package com.henry.dalapp.feature.memory

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.AssistantPersona
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.MemoryDocEntity
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class ProfileDraft<T : Any>(val base: T, val value: T)
internal data class ProfileEditorState<T : Any>(val saved: T? = null, val readFailed: Boolean = false)

internal fun ProfileDraft<AssistantPersona>.replacement(expected: AssistantPersona) = AssistantPersona(
    name = if (value.name != base.name) value.name.trim() else expected.name,
    identity = if (value.identity != base.identity) value.identity else expected.identity,
    soul = if (value.soul != base.soul) value.soul else expected.soul,
    expression = if (value.expression != base.expression) value.expression else expected.expression,
)

/**
 * Each document page edits from the snapshot it opened. A save replaces only what that page changed and
 * only while the stored value still equals the snapshot; otherwise it fails and the page keeps the draft.
 */
internal class ProfileEditor<T : Any>(
    private val scope: CoroutineScope,
    private val observe: () -> Flow<T>,
    private val replace: suspend (expected: T, replacement: T, portraits: Map<String, ByteArray>) -> T?,
    private val replacement: (ProfileDraft<T>, T) -> T,
) {
    private val state = MutableStateFlow(ProfileEditorState<T>())
    val profile = state.asStateFlow()
    private var observer: Job? = null

    fun load() {
        observer?.cancel()
        state.value = state.value.copy(readFailed = false)
        observer = scope.launch {
            try { observe().collect { state.value = ProfileEditorState(saved = it) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { state.value = state.value.copy(readFailed = true) }
        }
    }

    suspend fun refresh(): T? = try {
        observe().first().also { state.value = ProfileEditorState(saved = it) }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }

    suspend fun commit(base: T, value: T, portraits: Map<String, ByteArray> = emptyMap()): Boolean {
        if (value == base) return true
        val next = replacement(ProfileDraft(base, value), base)
        val committed = try { replace(base, next, portraits) ?: observe().first().takeIf { it == next } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            ?: return false
        state.value = ProfileEditorState(saved = committed)
        // Restart a streaming read so a queued pre-save emission cannot replace the receipt.
        if (observer?.isActive == true) load()
        return true
    }
}

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class MemoryViewModel(
    private val repo: DalappRepository,
    internal val messages: UiMessages,
    private val application: Application,
) : ViewModel() {
    internal val myProfile = ProfileEditor(viewModelScope, repo::observeMyProfile, { expected, next, _ ->
        next.takeIf { repo.replaceMyProfile(expected, next) }
    }) { draft, _ -> draft.value }

    internal fun localEditor(ownerId: String, scope: CoroutineScope) = LocalMemoryEditor(ownerId, repo, scope, ::memorySaved, ::memoryDeleted)

    internal fun memorySaved(shared: Boolean = false) = messages.toast(application.getString(
        if (shared) R.string.memory_shared_saved else R.string.memory_saved,
    ))

    internal fun memoryDeleted(deleted: Boolean, shared: Boolean = false) = messages.toast(application.getString(when {
        !deleted -> R.string.memory_delete_failed
        shared -> R.string.memory_shared_deleted
        else -> R.string.memory_deleted
    }))

    private var sharedObserver: Job? = null
    private val _shared = MutableStateFlow<List<MemoryDocEntity>?>(null)
    internal val shared = _shared.asStateFlow()
    private val _sharedFailed = MutableStateFlow(false)
    internal val sharedFailed = _sharedFailed.asStateFlow()

    internal fun observeShared() {
        sharedObserver?.cancel()
        _sharedFailed.value = false
        sharedObserver = viewModelScope.launch {
            try {
                repo.sharedMemory.observeAll().collect { _shared.value = it }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { _shared.value = null; _sharedFailed.value = true }
        }
    }

    internal suspend fun searchShared(query: String) = repo.sharedMemory.search(query)
    internal suspend fun saveShared(path: String, content: String, original: String?): Boolean = try {
        repo.sharedMemory.saveIfCurrent(path, content, original).also { if (it) memorySaved(shared = true) }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { false }

    internal fun deleteShared(expected: MemoryDocEntity) {
        viewModelScope.launch {
            val deleted = try { repo.sharedMemory.deleteIfCurrent(expected) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            memoryDeleted(deleted, shared = true)
        }
    }
}

/** A visit owns its coroutine scope and a fixed ID. It cannot follow a change in the active chat. */
internal class LocalMemoryEditor(
    private val ownerId: String,
    private val repo: DalappRepository,
    private val scope: CoroutineScope,
    private val onSaved: (Boolean) -> Unit,
    private val onDeleted: (Boolean, Boolean) -> Unit,
) {
    val persona = ProfileEditor(scope, { repo.observePersona(ownerId) }, { expected, next, portraits ->
        next.takeIf { repo.replacePersona(ownerId, expected, next, portraits) }
    }) { draft, expected -> draft.replacement(expected) }
    suspend fun readPortrait(ref: PortraitRef) = repo.readPortrait(ownerId, ref)

    private var memoryObserver: Job? = null
    private val _memory = MutableStateFlow<MemoryBrowserPage?>(null)
    val memory = _memory.asStateFlow()
    private val _failed = MutableStateFlow(false)
    val memoryFailed = _failed.asStateFlow()

    fun loadMemories() {
        memoryObserver?.cancel()
        _failed.value = false
        memoryObserver = scope.launch {
            try {
                repo.observeMemories(ownerId).collect { _memory.value = MemoryBrowserPage(it) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { _memory.value = null; _failed.value = true }
        }
    }

    suspend fun list(query: String) = MemoryBrowserPage(repo.memoryFor(ownerId).search(query))

    suspend fun save(path: String, content: String, original: String?): Boolean = try {
        repo.memoryFor(ownerId).saveIfCurrent(path, content, original).also { if (it) onSaved(false) }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { false }

    fun delete(expected: MemoryDocEntity) {
        scope.launch {
            val deleted = try { repo.memoryFor(ownerId).deleteIfCurrent(expected) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            onDeleted(deleted, false)
        }
    }
}
