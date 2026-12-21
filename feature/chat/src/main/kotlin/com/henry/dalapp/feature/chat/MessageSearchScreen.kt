package com.henry.dalapp.feature.chat

import com.henry.dalapp.ui.components.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.henry.dalapp.storage.ConversationSummary
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.storage.MessageSearchHit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


// ---------- 全文搜索 ----------

@Composable
fun MessageSearchScreen(
    conversations: List<ConversationSummary>,
    onSearch: suspend (String) -> List<MessageSearchHit>,
    onOpenConversation: (String) -> Unit,
    onOpenHit: (MessageSearchHit) -> Unit,
    onBack: () -> Unit,
    onlyMessages: Boolean = false,
) {
    var query by remember { mutableStateOf("") }
    val trimmed = query.trim()
    var hits by remember(trimmed) { mutableStateOf<List<MessageSearchHit>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var failed by remember(trimmed) { mutableStateOf(false) }
    var attempt by remember(trimmed) { mutableStateOf(0) }
    val focusRequester = remember { FocusRequester() }
    val titleMatches = remember(conversations, trimmed) {
        if (trimmed.isEmpty()) emptyList() else conversations.filter { it.title.contains(trimmed, ignoreCase = true) }
    }

    // 用户是专门来搜的，进页就聚焦弹键盘
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    LaunchedEffect(trimmed, attempt) {
        searching = false
        if (trimmed.isEmpty()) return@LaunchedEffect
        delay(250)
        searching = true
        try {
            failed = false
            hits = onSearch(trimmed)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            searching = false
        }
    }

    SubPageScaffold("搜索聊天记录", onBack) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(if (onlyMessages) "搜消息内容" else "搜对话标题或消息内容") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = { if (searching) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) },
                singleLine = true,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
            Spacer(Modifier.height(10.dp))
            val results = hits
            when {
                trimmed.isEmpty() -> Unit
                failed -> androidx.compose.material3.TextButton(onClick = { attempt++ }) { Text("搜索失败，点击重试") }
                results != null && results.isEmpty() && titleMatches.isEmpty() -> EmptyHint("没有匹配的记录")
                else -> LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    if (titleMatches.isNotEmpty()) {
                        item(key = "h:titles") { SearchSectionHeader("对话") }
                        items(titleMatches, key = { "c:" + it.id }) { conv ->
                            Surface(
                                onClick = { onOpenConversation(conv.id) },
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = conv.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                                )
                            }
                        }
                    }
                    if (!results.isNullOrEmpty()) {
                        item(key = "h:messages") { SearchSectionHeader("消息") }
                        items(results, key = { "m:" + it.messageId }) { hit ->
                            SearchHitCard(hit, trimmed) { onOpenHit(hit) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchSectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp),
    )
}

@Composable
private fun EmptyHint(text: String) {
    Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SearchHitCard(hit: MessageSearchHit, query: String, onClick: () -> Unit) {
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    hit.conversationTitle,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val author = when {
                    hit.delegated -> R.string.chat_search_delegated
                    hit.role == MessageRole.USER.name -> R.string.chat_search_self
                    else -> R.string.chat_search_assistant
                }
                Text(
                    stringResource(author, dateFmt.format(Date(hit.createdAt))),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(annotated, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun snippetAround(content: String, query: String): String {
    val flat = content.replace('\n', ' ')
    val idx = flat.indexOf(query, ignoreCase = true)
    if (idx <= 40) return flat
    return "…" + flat.substring(idx - 30)
}

