package com.henry.dalapp.session

import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.storage.ConversationSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** A removed explicit model must not silently reroute a private conversation to a different provider. */
fun ConversationSummary?.resolvePreset(presets: List<ModelPreset>, defaultId: String?): ModelPreset? {
    val bound = this?.takeIf { it.isAssistant }?.presetId
    return if (bound != null) presets.find { it.id == bound }
        else presets.find { it.id == defaultId } ?: presets.firstOrNull()
}

/** The active ID changes before the derived selection catches up; neither alone identifies ownership. */
fun selectedAssistant(activeId: String?, conversation: ConversationSummary?): ConversationSummary? =
    conversation?.takeIf { it.isAssistant && it.id == activeId }

fun ChatSession.currentAssistant(): ConversationSummary? =
    selectedAssistant(activeConversationId.value, selection.value.currentConversation)

fun ChatSession.observeAssistant(): Flow<ConversationSummary?> =
    combine(activeConversationId, selection) { id, value -> selectedAssistant(id, value.currentConversation) }
        .distinctUntilChanged()

/** Identity of one visit to an assistant editor. Re-selecting the same assistant does not revive old dialogs. */
class AssistantEditorScope(val ownerId: String) {
    fun isCurrent(scope: AssistantEditorScope?, activeAssistantId: String?): Boolean =
        this === scope && ownerId == activeAssistantId
}
