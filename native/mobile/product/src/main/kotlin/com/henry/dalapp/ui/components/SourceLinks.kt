package com.henry.dalapp.ui.components

import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.R

private val citation = Regex("""\[#([1-9][0-9]*)(?:-([1-9][0-9]*))?\]""")

/** Links are navigation hints, never authority to read a conversation.
 * A range opens the beginning so the owner can read forward in context. */
@Composable
internal fun SourceLinks(text: String, fallback: Long? = null, enabled: Boolean = true, open: (Long) -> Unit) {
    val links = remember(text, fallback) {
        citation.findAll(text).mapNotNull { match ->
            val from = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val through = match.groups[2]?.value?.toLongOrNull()
            from to through
        }.distinct().toList().ifEmpty { listOfNotNull(fallback?.let { it to null }) }
    }
    if (links.isNotEmpty()) LazyRow {
        items(links) { (seq, through) ->
            TextButton({ open(seq) }, enabled = enabled) {
                Text(if (through == null) stringResource(R.string.memory_view_source, seq)
                    else stringResource(R.string.memory_view_range, seq, through))
            }
        }
    }
}
