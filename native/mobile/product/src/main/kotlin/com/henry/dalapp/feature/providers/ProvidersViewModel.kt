package com.henry.dalapp.feature.providers

import androidx.lifecycle.ViewModel
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.mobile.*
import com.henry.dalapp.session.UiMessages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class ProvidersUiState(
    val profiles: List<ProviderProfile> = emptyList(),
    val activePresetId: String? = null,
    val selectionRevision: Long = 0,
)

private const val CHAT_MISSING = "这位助手的模型设置暂时无法读取，请回到原私聊重新打开。"

class ProvidersViewModel(
    private val models: AssistantModels,
    private val messages: UiMessages,
) : ViewModel() {
    fun uiState(ownerId: String? = null): Flow<ProvidersUiState> = models.changes.map {
        try {
            val (profiles, selected) = models.directory(ownerId)
            ProvidersUiState(profiles, selected?.record, selected?.revision ?: 0)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            messages.toast(if (failure is HomeFailure && failure.code == "missing") CHAT_MISSING else READ_FAILED)
            ProvidersUiState()
        }
    }

    suspend fun saveProfile(profile: ProviderProfile) = models.saveProfile(profile)

    suspend fun selectPreset(profile: ProviderProfile, model: ProviderModel, owner: String, expected: Long) {
        models.saveAndChoose(profile, model, owner, expected)
    }

    suspend fun deleteProfile(profile: ProviderProfile) = models.deleteProfile(profile)

    suspend fun fetchModels(profile: ProviderProfile): Result<List<String>> = try {
        Result.success(models.fetch(profile))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}
