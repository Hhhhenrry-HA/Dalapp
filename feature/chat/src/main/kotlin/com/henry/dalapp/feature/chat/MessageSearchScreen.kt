package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.storage.MessageSearchHit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Render an already-authorized result. Only the app's search route can initiate a query. */
@Composable
fun SearchHitCard(
    hit: MessageSearchHit,
    query: String,
    destination: String,
    sender: String?,
    onClick: () -> Unit,
) {
    val dateFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    val highlight = MaterialTheme.colorScheme.primary
    val snippet = remember(hit.content, query) { snippetAround(hit.content, query) }
    val annotated = remember(snippet, query, highlight) {
        buildAnnotatedString {
            var start = 0
            while (true) {
                val idx = snippet.indexOf(query, start, ignoreCase = true)
                if (idx < 0 || query.isEmpty()) {
                    append(snippet.substring(start))
                    break
                }
                append(snippet.substring(start, idx))
                withStyle(SpanStyle(color = highlight, fontWeight = FontWeight.Bold)) {
                    append(snippet.substring(idx, idx + query.length))
                }
                start = idx + query.length
            }
        }
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(hit.conversationTitle, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(destination, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val date = dateFmt.format(Date(hit.createdAt))
            val author = when {
                hit.delegated -> stringResource(R.string.chat_search_delegated, date)
                hit.role == MessageRole.USER.name -> stringResource(R.string.chat_search_self, date)
                sender != null -> stringResource(R.string.chat_search_named_author, sender, date)
                else -> stringResource(R.string.chat_search_assistant, date)
            }
            Text(
                author, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(annotated, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun snippetAround(content: String, query: String): String {
    val idx = content.indexOf(query, ignoreCase = true)
    val start = if (idx <= 40) 0 else idx - 30
    val end = (start + 400).coerceAtMost(content.length)
    return buildString {
        if (start > 0) append('…')
        append(content.substring(start, end).replace('\n', ' ').replace('\r', ' '))
        if (end < content.length) append('…')
    }
}
