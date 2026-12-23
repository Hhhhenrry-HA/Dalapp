package com.henry.dalapp.feature.providers
import androidx.lifecycle.ViewModel
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.storage.DalappRepository
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
    fun uiState(ownerId: String? = null): Flow<ProvidersUiState> = session.observePresetScope(ownerId).map { scope ->
        ProvidersUiState(scope.profiles, scope.effectivePreset?.id)
    }

    suspend fun selectPreset(preset: ModelPreset, ownerId: String? = null) {
        session.selectPreset(preset, ownerId)
        // Wait for the saved service and the same destination's binding, not the active chat.
        checkNotNull(withTimeoutOrNull(5_000) {
            session.observePresetScope(ownerId).first { scope ->
                scope.storedPresetId == preset.id && scope.effectivePreset?.copy(updatedAt = preset.updatedAt) == preset
            }
        })
    }

    suspend fun saveProfile(profile: ProviderProfile, modelToSelect: String?, ownerId: String? = null) {
        repo.saveProviderProfile(profile)
        if (ownerId == null && modelToSelect == null) {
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

