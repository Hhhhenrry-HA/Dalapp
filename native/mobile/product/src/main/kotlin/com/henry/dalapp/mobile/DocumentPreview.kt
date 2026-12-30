package com.henry.dalapp.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.henry.dalapp.R
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Hints for Android's picker and preview affordance. Only the byte parser
// determines whether a file can actually be read.
private val documentTypes = mapOf(
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "pdf" to "application/pdf",
)

internal fun documentMime(name: String, kind: String = "") =
    documentTypes[kind] ?: documentTypes[name.substringAfterLast('.', "").lowercase()]

internal fun hasDocumentPreview(name: String, mime: String = "") =
    documentMime(name) != null || mime.substringBefore(';').trim().lowercase() in documentTypes.values

@Composable
internal fun DocumentTextButton(name: String, load: suspend () -> ByteArray) {
    var open by remember(name) { mutableStateOf(false) }
    TextButton({ open = true }) { Text(stringResource(R.string.document_read_text)) }
    if (open) DocumentTextDialog(name, load) { open = false }
}

// Keep large documents out of saved instance state and Markdown renderers.
// Bound each text layout, including documents with a single very long line.
private fun blocks(text: String) = buildList {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 2048, text.length)
        if (end < text.length) {
            if (text[end - 1].isHighSurrogate()) end--
            val line = (end - 1 downTo start + 1024).firstOrNull { text[it] == '\n' }
            if (line != null) end = line + 1
        }
        add(text.substring(start, end))
        start = end
    }
}

@Composable
internal fun DocumentTextDialog(name: String, load: suspend () -> ByteArray, dismiss: () -> Unit) {
    Dialog(onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        var pages by remember { mutableStateOf<List<String>?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            try {
                val raw = load()
                pages = withContext(Dispatchers.Default) {
                    blocks(NativeBinding.documentText(raw).decodeToString(throwOnInvalidSequence = true))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            }
        }
        SubPageScaffold(name.substringAfterLast('/'), dismiss) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding).dalappPageWidth(), contentPadding = PaddingValues(DalappSpacing.Page)) {
                val content = pages
                when {
                    failed -> item { Text(stringResource(R.string.document_read_error), color = MaterialTheme.colorScheme.error) }
                    content == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    else -> items(content) { body -> SelectionContainer { Text(body) } }
                }
            }
        }
    }
}
