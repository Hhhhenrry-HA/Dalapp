package com.henry.dalapp.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.henry.dalapp.designsystem.R
import com.henry.dalapp.ui.markdown.MarkdownText
import kotlinx.coroutines.launch

/** What the owner of a document reports after a save attempt. The draft stays on screen unless it was saved. */
fun interface DocumentSave {
    /** [original] is the text the edit started from, so the owner can refuse to overwrite a newer copy. */
    suspend fun save(original: String, draft: String): Boolean
}

/**
 * One full-screen page for reading and editing a long text: memory, persona fields, group notices.
 * It opens in reading mode with rendered Markdown. Editing replaces the whole page, never a dialog.
 * [header] carries owner-specific metadata such as a memory path; its changes count through [headerDirty].
 */
@Composable
fun DocumentPage(
    title: String,
    text: String,
    onBack: () -> Unit,
    onSave: DocumentSave?,
    failure: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    startEditing: Boolean = false,
    canSave: (String) -> Boolean = { true },
    headerDirty: Boolean = false,
    onDiscard: () -> Unit = {},
    /** Replaces the built-in edit action when the owner edits elsewhere, e.g. a skill with metadata. */
    readActions: (@Composable RowScope.() -> Unit)? = null,
    header: @Composable ColumnScope.(editing: Boolean, saving: Boolean) -> Unit = { _, _ -> },
) {
    var editing by rememberSaveable { mutableStateOf(startEditing && onSave != null) }
    var original by rememberSaveable { mutableStateOf(text) }
    var draft by rememberSaveable { mutableStateOf(text) }
    var preview by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by rememberSaveable { mutableStateOf(false) }
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val dirty = editing && (draft != original || headerDirty)
    val leave = {
        when {
            saving -> Unit
            preview -> preview = false
            dirty -> confirmDiscard = true
            editing && !startEditing -> { editing = false; failed = false }
            else -> onBack()
        }
    }
    BackHandler(onBack = leave)
    val canSubmit = onSave != null && !saving && (dirty || startEditing) && canSave(draft)
    fun save() {
        if (!canSubmit || saving) return
        confirmDiscard = false
        saving = true
        failed = false
        scope.launch {
            try {
                if (onSave.save(original, draft)) {
                    original = draft
                    preview = false
                    editing = false
                } else failed = true
            } finally { saving = false }
        }
    }
    val heading = if (dirty) stringResource(R.string.document_dirty, title) else title
    SubPageScaffold(title = heading, onBack = leave, actions = {
        if (!editing) readActions?.invoke(this)
        if (onSave != null && !editing) TextButton(onClick = { original = text; draft = text; failed = false; editing = true }) {
            Text(stringResource(R.string.document_edit))
        }
        if (editing) {
            TextButton(enabled = !saving, onClick = { preview = !preview }) {
                Text(stringResource(if (preview) R.string.document_edit else R.string.document_preview))
            }
            TextButton(enabled = canSubmit, onClick = ::save) {
                Text(stringResource(if (saving) R.string.document_saving else R.string.document_save))
            }
        }
    }) { padding ->
        Column(
            modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().dalappPageWidth()
                .verticalScroll(rememberScrollState()).padding(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!preview) header(editing, saving)
            val content = if (preview) draft else text
            if (failed) Text(failure, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
            if (editing && !preview) {
                // The field grows with the text; the page, not the field, scrolls.
                val minHeight = (LocalConfiguration.current.screenHeightDp * 0.55f).dp
                OutlinedTextField(draft, { if (!saving) { draft = it; failed = false } }, Modifier.fillMaxWidth().heightIn(min = minHeight),
                    readOnly = saving, placeholder = { Text(stringResource(R.string.document_body)) },
                    textStyle = MaterialTheme.typography.bodyLarge)
            } else if (content.isBlank()) {
                Text(stringResource(if (preview || onSave == null) R.string.document_blank else R.string.document_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else androidx.compose.foundation.text.selection.SelectionContainer {
                MarkdownText(content, Modifier.fillMaxWidth())
            }
        }
    }
    if (confirmDiscard) AlertDialog(
        onDismissRequest = { confirmDiscard = false },
        title = { Text(stringResource(R.string.document_discard_title)) },
        text = { Text(stringResource(R.string.document_discard_body)) },
        confirmButton = { TextButton(onClick = {
            confirmDiscard = false
            failed = false
            onDiscard()
            if (startEditing) onBack() else { draft = original; editing = false }
        }) { Text(stringResource(R.string.document_discard), color = MaterialTheme.colorScheme.error) } },
        dismissButton = {
            androidx.compose.foundation.layout.Row {
                TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.document_keep)) }
                TextButton(enabled = canSubmit, onClick = ::save) { Text(stringResource(R.string.document_save)) }
            }
        },
    )
}

/** Read-only results can be opened over a message without changing its list position. */
@Composable
fun DocumentReader(title: String, text: String, onClose: () -> Unit) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onClose,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        DocumentPage(title, text, onClose, onSave = null, failure = "")
    }
}
