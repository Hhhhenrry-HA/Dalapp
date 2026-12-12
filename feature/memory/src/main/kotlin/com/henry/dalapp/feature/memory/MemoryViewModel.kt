package com.henry.dalapp.feature.memory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.session.SettingsState
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.AppSettings
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.MemoryDocEntity
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch


/** 记忆与人设。记忆列表来自 Room，文件改动自动刷新。 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class MemoryViewModel(
    private val repo: DalappRepository,
    settingsState: SettingsState,
    private val messages: UiMessages,
) : ViewModel() {
    val settings: StateFlow<AppSettings> = settingsState.settings
    val memories: StateFlow<List<MemoryDocEntity>> =
        repo.observeMemories().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun savePersona(assistantName: String, personaPrompt: String) {
        viewModelScope.launch {
            repo.preferences.update {
                it.copy(
                    assistantName = assistantName.trim().ifBlank { "Dalapp" },
                    personaPrompt = personaPrompt.trim(),
                )
            }
            messages.toast("已更新身份与人设")
        }
    }

    suspend fun search(query: String): List<MemoryDocEntity> =
        if (query.isBlank()) memories.value else repo.memoryRepo.search(query)

    fun save(path: String, content: String) {
        if (path.isBlank()) return
        viewModelScope.launch {
            repo.memoryRepo.writeMemory(path, content)
            messages.toast("已保存记忆文件")
        }
    }

    fun delete(path: String) {
        viewModelScope.launch {
            repo.memoryRepo.deleteMemory(path)
            messages.toast("已删除记忆文件")
        }
    }
}

