package com.henry.dalapp.mobile

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** A single display in the original review. No Phone, approval callback, or file handle. */
internal class ReviewPreview(val ref: ReviewRef) {
    private var page by mutableStateOf<StaticPage?>(null)
    private var closed = false
    private var invalid by mutableStateOf(false)

    fun close() {
        closed = true
        page?.close()
    }

    @Composable fun ColumnScope.Content(file: FileEdit) {
        Text(file.path, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.panel_preview_note), style = MaterialTheme.typography.bodyMedium)
        LaunchedEffect(this@ReviewPreview) {
            val prepared = StaticPage.prepare(file.after)
            if (!closed) {
                page = prepared
                invalid = prepared == null
            }
        }
        val current = page
        when {
            invalid || current?.failed == true -> Problem(R.string.panel_preview_unavailable)
            current == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> with(current) { Content() }
        }
    }
}
