package com.henry.dalapp.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.henry.dalapp.storage.GroupDraft
import kotlinx.coroutines.Job

/** An open editor is a write buffer, not the durable owner of the group draft. */
internal class GroupComposer(val groupId: String, private val isManaging: () -> Boolean) {
    var input by mutableStateOf(TextFieldValue())
    var value by mutableStateOf(GroupDraft())
    var loaded by mutableStateOf(false)
    var loadFailed by mutableStateOf(false)
    var saveFailed by mutableStateOf(false)
    var committing by mutableStateOf(false)
    var importing by mutableStateOf(false)
    var sending by mutableStateOf(false)
    var readers = 0
    var work: Job? = null
    var persisted = GroupDraft()
    var disposed = false
    val files get() = value.attachments
    val canEdit get() = loaded && !sending && !committing && !disposed && !isManaging()
    val canImport get() = canEdit && !importing

    fun apply(next: GroupDraft) {
        value = next
        if (input.text != next.text) input = TextFieldValue(next.text, TextRange(next.text.length))
    }
}
