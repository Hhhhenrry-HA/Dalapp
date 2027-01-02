package com.henry.dalapp.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.WireFolderEntry
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class EditorExit { LIST, QUOTE }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceEditor(
    binding: WorkspaceBinding,
    selected: WireFolderEntry,
    original: String,
    close: () -> Unit,
    quote: (WireFolderEntry) -> Unit,
    saved: () -> Unit,
) {
    var entry by remember { mutableStateOf(selected) }
    var fileOriginalContent by remember { mutableStateOf(original) }
    var fileDraftContent by remember { mutableStateOf(original) }
    var isEditingFile by remember { mutableStateOf(false) }
    var requestedExit by remember { mutableStateOf<EditorExit?>(null) }
    var isSaving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val openedPath = entry.path
    val hasUnsaved = isEditingFile && fileDraftContent != fileOriginalContent
    fun finishFileExit(exit: EditorExit) {
        requestedExit = null
        if (exit == EditorExit.QUOTE) quote(entry) else close()
    }
    fun requestFileExit(exit: EditorExit) {
        if (isSaving) return
        if (hasUnsaved) requestedExit = exit else finishFileExit(exit)
    }
    BackHandler { requestFileExit(EditorExit.LIST) }
    if (failed) WorkspaceError(R.string.ws_save_failed) { failed = false }
    requestedExit?.let { exit ->
        AlertDialog(
            onDismissRequest = { requestedExit = null },
            title = { Text(stringResource(R.string.ws_unsaved_title)) },
            text = { Text(stringResource(if (exit == EditorExit.QUOTE) R.string.ws_unsaved_quote else R.string.ws_unsaved_leave)) },
            confirmButton = { Button({ finishFileExit(exit) }) { Text(stringResource(R.string.ws_discard)) } },
            dismissButton = { TextButton({ requestedExit = null }) { Text(stringResource(R.string.ws_keep)) } },
        )
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = openedPath.substringAfterLast('/'),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // “未保存”单独放最前，路径只显示所在目录，截断时不会被挤掉。
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (hasUnsaved) {
                                Text(
                                    text = stringResource(R.string.ws_unsaved),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 1,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                text = stringResource(R.string.ws_location, openedPath.substringBeforeLast('/', "").ifEmpty { stringResource(R.string.ws_root) }),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                    }
                },
                navigationIcon = {
                    DalappIconButton(
                        Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.ws_back_list),
                        { requestFileExit(EditorExit.LIST) }, enabled = !isSaving,
                    )
                },
                actions = {
                    DalappIconButton(
                        icon = Icons.AutoMirrored.Rounded.Chat,
                        label = stringResource(R.string.ws_quote),
                        onClick = { requestFileExit(EditorExit.QUOTE) },
                        enabled = !isSaving,
                    )
                    DalappIconButton(
                            icon = Icons.Rounded.ContentCopy,
                            label = stringResource(R.string.ws_copy),
                            onClick = {
                                clipboard.setText(AnnotatedString(if (isEditingFile) fileDraftContent else fileOriginalContent))
                            },
                        )
                    if (isEditingFile) {
                        DalappIconButton(
                            icon = Icons.Rounded.Save,
                            label = stringResource(R.string.ws_save),
                            enabled = !isSaving,
                            onClick = {
                                if (!isSaving) {
                                    isSaving = true
                                    scope.launch {
                                        try {
                                            entry = binding.edit(entry, fileDraftContent)
                                            fileOriginalContent = fileDraftContent
                                            isEditingFile = false
                                            saved()
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Exception) {
                                            failed = true
                                        } finally {
                                            isSaving = false
                                        }
                                    }
                                }
                            },
                        )
                    } else if (binding.project.writable) {
                        DalappIconButton(Icons.Rounded.Edit, stringResource(R.string.ws_edit), { isEditingFile = true })
                    }
                },
            )
        },
    ) { padding ->
        if (isEditingFile) {
            OutlinedTextField(
                value = fileDraftContent,
                onValueChange = { if (!isSaving) fileDraftContent = it },
                readOnly = isSaving,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(12.dp),
            )
        } else {
            val lines = remember(fileOriginalContent) { fileOriginalContent.split('\n') }
            SelectionContainer {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    itemsIndexed(lines) { idx, line ->
                        Row(modifier = Modifier.padding(vertical = 1.dp)) {
                            Text(
                                text = (idx + 1).toString().padStart(4, ' '),
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        }
    }
}
