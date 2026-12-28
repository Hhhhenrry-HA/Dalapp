package com.henry.dalapp.storage

import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ReasoningLevel
import kotlinx.coroutines.flow.StateFlow

/** Display storage keeps the owner's chat key, not another copy of its selection. */
interface PrivateModels {
    val changes: StateFlow<Long>
    suspend fun create(name: String): String
    suspend fun profiles(): List<ProviderProfile>
    suspend fun project(chat: ConversationSummary): ConversationSummary
    suspend fun choose(expected: ConversationSummary, preset: ModelPreset)
    suspend fun think(expected: ConversationSummary, level: ReasoningLevel)
}
