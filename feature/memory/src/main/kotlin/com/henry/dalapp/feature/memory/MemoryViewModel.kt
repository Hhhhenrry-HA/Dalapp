package com.henry.dalapp.feature.memory

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.MemoryDocEntity
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class ResidentProfileProblem { ReadFailed, SaveFailed, Conflict }

data class ResidentProfileDraft(val base: ResidentProfile, val value: ResidentProfile)

data class ResidentProfileEditorState(
    val saved: ResidentProfile? = null,
    val draft: ResidentProfileDraft? = null,
    val saving: Boolean = false,
    val problem: ResidentProfileProblem? = null,
) {
    val conflict: Boolean get() = draft != null && (draft.base != saved || problem == ResidentProfileProblem.Conflict)
}

/** 记忆与人设。记忆列表来自 Room，文件改动自动刷新。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class MemoryViewModel(
    private val repo: DalappRepository,
    private val messages: UiMessages,
) : ViewModel() {
    private val _profileEditor = MutableStateFlow(ResidentProfileEditorState())
    val profileEditor = _profileEditor.asStateFlow()
    val memories: StateFlow<List<MemoryDocEntity>> =
        repo.observeMemories().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var profileObserver: Job? = null

    init { observeResidentProfile() }

    fun retryResidentProfile() {
        val state = _profileEditor.value
        if (state.problem != ResidentProfileProblem.ReadFailed) return
        _profileEditor.value = state.copy(problem = null)
        observeResidentProfile()
    }

    private fun observeResidentProfile() {
        profileObserver?.cancel()
        profileObserver = viewModelScope.launch {
            try {
                repo.preferences.residentProfiles.collect { saved ->
                    val state = _profileEditor.value
                    val draft = state.draft?.takeUnless { !state.saving && it.value == saved }
                    _profileEditor.value = state.copy(saved = saved, draft = draft, problem = state.problem.takeIf { draft != null })
                }
            } catch (_: IOException) {
                _profileEditor.value = _profileEditor.value.copy(problem = ResidentProfileProblem.ReadFailed)
            }
        }
    }

    fun editResidentProfile(transform: (ResidentProfile) -> ResidentProfile) {
        val state = _profileEditor.value
        val saved = state.saved ?: return
        if (state.saving) return
        val value = transform(state.draft?.value ?: saved)
        val draft = if (value == saved) null else ResidentProfileDraft(state.draft?.base ?: saved, value)
        val problem = state.problem.takeIf { it == ResidentProfileProblem.ReadFailed || it == ResidentProfileProblem.Conflict && draft != null }
        _profileEditor.value = state.copy(draft = draft, problem = problem)
    }

    fun discardResidentProfileDraft() {
        val state = _profileEditor.value
        if (!state.saving) _profileEditor.value = state.copy(draft = null, problem = state.problem.takeIf { it == ResidentProfileProblem.ReadFailed })
    }

    /** A reviewed snapshot is passed only after the user explicitly chooses to replace it. */
    fun saveResidentProfile(reviewed: ResidentProfile?) {
        val state = _profileEditor.value
        val draft = state.draft ?: return
        if (state.saving || state.problem == ResidentProfileProblem.ReadFailed) return
        _profileEditor.value = state.copy(saving = true, problem = null)
        viewModelScope.launch {
            val replacement = draft.value.normalized()
            try {
                val replaced = repo.preferences.replaceResidentProfile(reviewed ?: draft.base, replacement)
                val current = _profileEditor.value
                if (replaced) {
                    _profileEditor.value = current.copy(saved = replacement, draft = null, saving = false, problem = null)
                    observeResidentProfile()
                    messages.toast("已保存常驻资料")
                } else {
                    _profileEditor.value = current.copy(saving = false, problem = current.problem ?: ResidentProfileProblem.Conflict)
                }
            } catch (_: IOException) {
                val current = _profileEditor.value
                _profileEditor.value = current.copy(saving = false, problem = current.problem ?: ResidentProfileProblem.SaveFailed)
            }
        }
    }

    suspend fun search(query: String): List<MemoryDocEntity> =
        if (query.isBlank()) memories.value else repo.memoryRepo.search(query)

    suspend fun save(path: String, content: String, original: String?): Boolean = try {
        repo.memoryRepo.saveIfCurrent(path, content, original).also { if (it) messages.toast("已保存记忆文件") }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        false // The dialog stays open with the draft and shows the failure.
    }

    fun delete(expected: MemoryDocEntity) {
        viewModelScope.launch {
            val deleted = try {
                repo.memoryRepo.deleteIfCurrent(expected)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            messages.toast(if (deleted) "已删除记忆文件" else "未能删除，请核对最新内容后重试。")
        }
    }
}

