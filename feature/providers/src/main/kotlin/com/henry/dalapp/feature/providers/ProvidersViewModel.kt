package com.henry.dalapp.feature.providers
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.storage.DalappRepository
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull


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
) : ViewModel() {
    val uiState: StateFlow<ProvidersUiState> = combine(session.providerProfiles, session.selection) { profiles, sel ->
        ProvidersUiState(profiles, sel.activePreset?.id)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ProvidersUiState())

    suspend fun selectPreset(preset: ModelPreset) {
        session.selectPreset(preset)
        // The active selection is rebuilt from Room and DataStore on separate flows.
        // Make sure chat sees the newly persisted connection before returning to it.
        checkNotNull(withTimeoutOrNull(5_000) {
            session.selection.first { state -> state.activePreset?.copy(updatedAt = preset.updatedAt) == preset }
        })
    }

    suspend fun saveProfile(profile: ProviderProfile, modelToSelect: String?) {
        repo.saveProviderProfile(profile)
        if (modelToSelect == null) {
            val firstModelId = profile.models.firstOrNull()?.id ?: return
            repo.preferences.update { settings ->
                if (settings.defaultPresetId == null) settings.copy(defaultPresetId = firstModelId) else settings
            }
        }
    }

    suspend fun deleteProfile(profileId: String) {
        repo.deleteProviderProfile(profileId)
    }

    suspend fun fetchModels(profile: ProviderProfile): Result<List<String>> {
        val probe = ModelPreset(
            name = profile.effectiveName(),
            provider = profile.provider,
            baseUrl = profile.baseUrl.trim().ifBlank { profile.provider.defaultBaseUrl },
            apiKey = profile.apiKey.trim(),
            modelListAuth = profile.modelListAuth,
        )
        return try {
            Result.success(llmClient.fetchModels(probe))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

