package com.henry.dalapp.feature.providers
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.SettingsState
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.DalappRepository
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch


/** 供应商与模型。 */
data class ProvidersUiState(
    val profiles: List<ProviderProfile> = emptyList(),
    val activePresetId: String? = null,
)

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class ProvidersViewModel(
    private val repo: DalappRepository,
    private val llmClient: DirectLlmClient,
    private val session: ChatSession,
    private val settingsState: SettingsState,
    private val messages: UiMessages,
) : ViewModel() {
    val uiState: StateFlow<ProvidersUiState> = combine(session.providerProfiles, session.selection) { profiles, sel ->
        ProvidersUiState(profiles, sel.activePreset?.id)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ProvidersUiState())

    fun selectPreset(preset: ModelPreset) {
        viewModelScope.launch { session.selectPreset(preset) }
    }

    fun saveProfile(profile: ProviderProfile, preferredDefaultModelId: String? = null) {
        viewModelScope.launch {
            repo.saveProviderProfile(profile)
            val fallbackId = preferredDefaultModelId ?: profile.models.firstOrNull()?.id
            if (fallbackId != null && (preferredDefaultModelId != null || settingsState.settings.value.defaultPresetId == null)) {
                repo.preferences.update { it.copy(defaultPresetId = fallbackId) }
            }
            messages.toast("已保存供应商「${profile.effectiveName()}」")
        }
    }

    fun deleteProfile(profileId: String) {
        viewModelScope.launch {
            repo.deleteProviderProfile(profileId)
            messages.toast("已删除供应商预设")
        }
    }

    suspend fun fetchModels(profile: ProviderProfile): Result<List<String>> = runCatching {
        val probe = ModelPreset(
            name = profile.effectiveName(),
            provider = profile.provider,
            baseUrl = profile.baseUrl.trim().ifBlank { profile.provider.defaultBaseUrl },
            apiKey = profile.apiKey.trim(),
            modelListAuth = profile.modelListAuth,
        )
        llmClient.fetchModels(probe)
    }
}

