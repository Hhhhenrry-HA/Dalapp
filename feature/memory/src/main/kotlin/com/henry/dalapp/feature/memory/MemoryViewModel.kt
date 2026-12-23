package com.henry.dalapp.feature.memory

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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

internal enum class ProfileProblem { ReadFailed, SaveFailed, Conflict }
internal data class ProfileDraft<T : Any>(val base: T, val value: T)
internal data class ProfileEditorState<T : Any>(
    val saved: T? = null,
    val draft: ProfileDraft<T>? = null,
    val saving: Boolean = false,
    val problem: ProfileProblem? = null,
    val savedFeedback: Boolean = false,
) {
    val conflict: Boolean get() = draft != null && (draft.base != saved || problem == ProfileProblem.Conflict)
}

internal fun ProfileDraft<AssistantPersona>.replacement(expected: AssistantPersona) = AssistantPersona(
    name = if (value.name != base.name) value.name.trim() else expected.name,
    identity = if (value.identity != base.identity) value.identity else expected.identity,
    soul = if (value.soul != base.soul) value.soul else expected.soul,
)

/** Drafts compare only values owned by this editor. A conflicting replacement needs an exact reviewed snapshot. */
internal class ProfileEditor<T : Any>(
    private val scope: CoroutineScope,
    private val observe: () -> Flow<T>,
    private val replace: suspend (expected: T, replacement: T) -> T?,
    private val replacement: (ProfileDraft<T>, T) -> T,
) {
    private val state = MutableStateFlow(ProfileEditorState<T>())
    val profile = state.asStateFlow()
    private var observer: Job? = null

    fun load() {
        observer?.cancel()
        state.value = state.value.copy(problem = null)
        observer = scope.launch {
            try {
                observe().collect { saved ->
                    val current = state.value
                    val draft = current.draft?.takeUnless { !current.saving && it.value == saved }
                    state.value = current.copy(saved = saved, draft = draft, problem = current.problem.takeIf { draft != null },
                        savedFeedback = current.savedFeedback && current.saved == saved)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { state.value = state.value.copy(problem = ProfileProblem.ReadFailed) }
        }
    }

    fun edit(transform: (T) -> T) {
        val current = state.value
        val saved = current.saved ?: return
        if (current.saving || current.problem == ProfileProblem.ReadFailed) return
        val value = transform(current.draft?.value ?: saved)
        val draft = if (value == saved) null else ProfileDraft(current.draft?.base ?: saved, value)
        state.value = current.copy(draft = draft, savedFeedback = false,
            problem = current.problem.takeIf { it == ProfileProblem.Conflict && draft != null })
    }

    fun discard() {
        val current = state.value
        if (!current.saving) state.value = current.copy(draft = null, problem = current.problem.takeIf { it == ProfileProblem.ReadFailed })
    }

    fun save(reviewed: T?) {
        val current = state.value
        val draft = current.draft ?: return
        if (current.saving || current.problem == ProfileProblem.ReadFailed || (current.conflict && reviewed == null)) return
        state.value = current.copy(saving = true, problem = null)
        scope.launch {
            val expected = reviewed ?: draft.base
            try {
                val next = replacement(draft, expected)
                val committed = replace(expected, next)
                if (committed != null) {
                    state.value = ProfileEditorState(saved = committed, savedFeedback = true)
                    // Restart a streaming read so a queued pre-save emission cannot replace the receipt.
                    if (observer?.isActive == true) load()
                } else {
                    val latest = observe().first()
                    state.value = when {
                        latest == next -> ProfileEditorState(saved = latest, savedFeedback = true)
                        latest == expected -> state.value.copy(saved = latest, saving = false, problem = ProfileProblem.SaveFailed)
                        else -> state.value.copy(saved = latest, saving = false, problem = ProfileProblem.Conflict)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { state.value = state.value.copy(saving = false, problem = ProfileProblem.SaveFailed) }
        }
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
    internal val myProfile = ProfileEditor(viewModelScope, repo::observeMyProfile, { expected, next ->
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
    val persona = ProfileEditor(scope, { repo.observePersona(ownerId) }, { expected, next ->
        next.takeIf { repo.replacePersona(ownerId, expected, next) }
    }) { draft, expected -> draft.replacement(expected) }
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
