package com.henry.dalapp.feature.memory

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.session.AssistantEditorScope
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.session.currentAssistant
import com.henry.dalapp.session.observeAssistant
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.MemoryDocEntity
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal enum class ResidentProfileProblem { ReadFailed, SaveFailed, Conflict }

internal data class ResidentProfileDraft(val base: ResidentProfile, val value: ResidentProfile) {
    fun replacement(expected: ResidentProfile) = ResidentProfile(
        name = if (value.name != base.name) value.name else expected.name,
        identity = if (value.identity != base.identity) value.identity else expected.identity,
        soul = if (value.soul != base.soul) value.soul else expected.soul,
        user = if (value.user != base.user) value.user else expected.user,
    ).normalized()
}

internal data class ResidentProfileEditorState(
    val saved: ResidentProfile? = null,
    val draft: ResidentProfileDraft? = null,
    val saving: Boolean = false,
    val problem: ResidentProfileProblem? = null,
) {
    val conflict: Boolean get() = draft != null && (draft.base != saved || problem == ResidentProfileProblem.Conflict)
}

internal data class MemoryEditorState(
    val scope: AssistantEditorScope? = null,
    val profile: ResidentProfileEditorState = ResidentProfileEditorState(),
    val memories: List<MemoryDocEntity>? = null,
    val memoryReadFailed: Boolean = false,
)

/** Each selection opens a new editor scope; delayed callbacks keep their original scope. */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class MemoryViewModel(
    private val repo: DalappRepository,
    private val session: ChatSession,
    internal val messages: UiMessages,
) : ViewModel() {
    internal val assistant = session.observeAssistant()
        .stateIn(viewModelScope, SharingStarted.Eagerly, session.currentAssistant())
    private val _editor = MutableStateFlow(MemoryEditorState())
    internal val editor = _editor.asStateFlow()
    private var profileObserver: Job? = null
    private var memoryObserver: Job? = null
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
        repo.sharedMemory.saveIfCurrent(path, content, original).also { if (it) messages.toast("已保存共享记忆") }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { false }

    internal fun deleteShared(expected: MemoryDocEntity) {
        viewModelScope.launch {
            val deleted = try { repo.sharedMemory.deleteIfCurrent(expected) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            messages.toast(if (deleted) "已删除共享记忆" else "未能删除，请核对最新内容后重试。")
        }
    }

    init {
        observeShared()
        viewModelScope.launch {
            assistant.map { it?.id }.distinctUntilChanged().collect { ownerId ->
                profileObserver?.cancel()
                memoryObserver?.cancel()
                val scope = ownerId?.let(::AssistantEditorScope)
                _editor.value = MemoryEditorState(scope)
                if (scope != null) {
                    observeProfile(scope)
                    observeMemories(scope)
                }
            }
        }
    }

    internal fun isCurrent(scope: AssistantEditorScope): Boolean =
        scope.isCurrent(_editor.value.scope, session.currentAssistant()?.id)

    private fun update(scope: AssistantEditorScope, transform: (MemoryEditorState) -> MemoryEditorState) {
        if (isCurrent(scope)) _editor.value = transform(_editor.value)
    }

    private fun updateProfile(scope: AssistantEditorScope, transform: (ResidentProfileEditorState) -> ResidentProfileEditorState) =
        update(scope) { it.copy(profile = transform(it.profile)) }

    internal fun retryResidentProfile(scope: AssistantEditorScope) {
        if (!isCurrent(scope) || _editor.value.profile.problem != ResidentProfileProblem.ReadFailed) return
        updateProfile(scope) { it.copy(problem = null) }
        observeProfile(scope)
    }

    private fun observeProfile(scope: AssistantEditorScope) {
        profileObserver?.cancel()
        profileObserver = viewModelScope.launch {
            try {
                repo.observeProfile(scope.ownerId).collect { saved ->
                    updateProfile(scope) { state ->
                        val draft = state.draft?.takeUnless { !state.saving && it.value == saved }
                        state.copy(saved = saved, draft = draft, problem = state.problem.takeIf { draft != null })
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { updateProfile(scope) { it.copy(problem = ResidentProfileProblem.ReadFailed) } }
        }
    }

    private fun observeMemories(scope: AssistantEditorScope) {
        memoryObserver?.cancel()
        memoryObserver = viewModelScope.launch {
            try {
                repo.observeMemories(scope.ownerId).collect { docs ->
                    update(scope) { it.copy(memories = docs, memoryReadFailed = false) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { update(scope) { it.copy(memories = null, memoryReadFailed = true) } }
        }
    }

    internal fun retryMemories(scope: AssistantEditorScope) {
        if (!isCurrent(scope) || !_editor.value.memoryReadFailed) return
        update(scope) { it.copy(memoryReadFailed = false) }
        observeMemories(scope)
    }

    internal fun editResidentProfile(scope: AssistantEditorScope, transform: (ResidentProfile) -> ResidentProfile) =
        updateProfile(scope) { state ->
            val saved = state.saved ?: return@updateProfile state
            if (state.saving || state.problem == ResidentProfileProblem.ReadFailed) return@updateProfile state
            val value = transform(state.draft?.value ?: saved)
            val draft = if (value == saved) null else ResidentProfileDraft(state.draft?.base ?: saved, value)
            state.copy(draft = draft, problem = state.problem.takeIf { it == ResidentProfileProblem.Conflict && draft != null })
        }

    internal fun discardResidentProfileDraft(scope: AssistantEditorScope) = updateProfile(scope) { state ->
        if (state.saving) state else state.copy(draft = null, problem = state.problem.takeIf { it == ResidentProfileProblem.ReadFailed })
    }

    /** A reviewed snapshot is passed only after the user explicitly chooses to replace it. */
    internal fun saveResidentProfile(scope: AssistantEditorScope, reviewed: ResidentProfile?) {
        if (!isCurrent(scope)) return
        val state = _editor.value.profile
        val draft = state.draft ?: return
        if (state.saving || state.problem == ResidentProfileProblem.ReadFailed || (state.conflict && reviewed == null)) return
        updateProfile(scope) { it.copy(saving = true, problem = null) }
        viewModelScope.launch {
            if (!isCurrent(scope)) return@launch
            val expected = reviewed ?: draft.base
            try {
                // This CAS covers the private fields and the shared user field together.
                val replaced = repo.replaceProfile(scope.ownerId, expected, draft.replacement(expected))
                if (!isCurrent(scope)) return@launch
                if (replaced) {
                    updateProfile(scope) { ResidentProfileEditorState() }
                    observeProfile(scope)
                    messages.toast("已保存常驻资料")
                } else {
                    updateProfile(scope) { it.copy(saving = false, problem = ResidentProfileProblem.Conflict) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                updateProfile(scope) { it.copy(saving = false, problem = ResidentProfileProblem.SaveFailed) }
            }
        }
    }

    internal suspend fun search(scope: AssistantEditorScope, query: String): List<MemoryDocEntity>? {
        if (!isCurrent(scope)) return null
        return repo.memoryFor(scope.ownerId).search(query).takeIf { isCurrent(scope) }
    }

    internal suspend fun save(scope: AssistantEditorScope, path: String, content: String, original: String?): Boolean = try {
        if (!isCurrent(scope)) false
        else repo.memoryFor(scope.ownerId).saveIfCurrent(path, content, original).also { saved ->
            if (saved && isCurrent(scope)) messages.toast("已保存记忆文件")
        }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { false } // Keep the draft and report the failure in the dialog.

    internal fun delete(scope: AssistantEditorScope, expected: MemoryDocEntity) {
        if (!isCurrent(scope)) return
        viewModelScope.launch {
            if (!isCurrent(scope)) return@launch
            val deleted = try {
                repo.memoryFor(scope.ownerId).deleteIfCurrent(expected)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            if (isCurrent(scope)) messages.toast(if (deleted) "已删除记忆文件" else "未能删除，请核对最新内容后重试。")
        }
    }
}
