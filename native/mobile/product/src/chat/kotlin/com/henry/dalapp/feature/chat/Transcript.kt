package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.ChatLocation
import com.henry.dalapp.mobile.number
import com.henry.dalapp.agent.*
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.markdown.CopyFeedback
import com.henry.dalapp.ui.markdown.MarkdownText
import com.henry.dalapp.ui.screens.ConversationAttachments
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal fun chatHeaderPadding(compact: Boolean) = if (compact) 0.dp else 2.dp

@Composable
internal fun BoxScope.Transcript(
    chat: LocalChat,
    title: String,
    history: List<AgentMessage>,
    question: PrivateTurn?,
    actions: MessageActions,
    canDelete: Boolean,
    mark: Long?,
    readThrough: (Long) -> Unit,
    names: Map<String, String>,
    openWork: (WorkHead) -> Unit,
) {
    val rows = remember(history) { groupReceipts(history) }
    val stream = chat.frame?.draft?.takeIf { chat.focusSeq == null }
    val speech = com.henry.dalapp.speech.LocalAudio.current
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val dragging by list.interactionSource.collectIsDraggedAsState()
    var reading by rememberSaveable(chat.address) { mutableStateOf(false) }
    val focused = chat.focusSeq
    ReadVisibleEnd(list, rows.lastOrNull()?.message?.id, mark, readThrough)
    val written = remember(chat.turns) { chat.turns.filter { it.wroteFiles }.associateBy { it.lines.first().id } }
    val exports = remember(chat.turns) { chat.turns.filter { it.exports.isNotEmpty() }.associateBy { it.lines.last().id } }
    val commissions = remember(chat.turns) { chat.turns.filter { it.hasHandoffs }.associateBy { it.lines.first().id } }
    val records = remember(chat.turns) { chat.turns.filter { it.historyDetails != null }.associateBy { it.lines.first().id } }
    val receipts = remember(chat.turns) { chat.turns.filter { it.audience != null }.associateBy { it.lines.last().id } }
    val owned = remember(chat.turns) { chat.turns.filter { it.root != null }.flatMap { it.lines }.map { it.id }.toSet() }
    val current = remember(question) { question?.lines.orEmpty().map { it.id }.toSet() }
    val repeatAt = remember(rows, current) { rows.lastOrNull { it.message.id in current }?.message?.id }
    LaunchedEffect(focused, chat.focusRequest) {
        if (focused != null) {
            reading = true
            val target = chat.turns.first { it.seq == focused }.lines.first().id
            list.scrollToItem(rows.indexOfFirst { it.message.id == target } + if (chat.hasEarlier) 1 else 0)
        } else reading = false
    }
    LaunchedEffect(dragging) { if (dragging) reading = true }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling, forward) ->
            if (!scrolling && !forward) reading = false
        }
    }
    LaunchedEffect(reading, focused) {
        if (!reading && focused == null) snapshotFlow {
            val layout = list.layoutInfo
            Triple(layout.totalItemsCount, layout.visibleItemsInfo.lastOrNull()?.size, layout.viewportEndOffset)
        }.distinctUntilChanged().collect { (count) -> list.jumpToTranscriptEnd(count - 1) }
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        state = list,
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (chat.hasEarlier) item("earlier") {
            TextButton({ scope.launch { chat.earlier() } }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.resident_earlier))
            }
        }
        items(rows, key = { it.message.id }) { row ->
            val msg = row.message
            val tail = row.batches.lastOrNull()?.outputs?.lastOrNull() ?: msg
            val deletable = canDelete && msg.id in owned
            val translating = chat.translating == msg.id
            if (!translating && msg.translation?.outcome == "sent") {
                LaunchedEffect(chat, msg.id, msg.content) { chat.followTranslation(msg) }
            }
            val canTranslate = msg.translateKey != null && chat.preset != null && chat.translating == null &&
                (msg.translation == null || msg.translation.outcome == "failed")
            when (msg.role) {
                MessageRole.USER -> ConversationIdentity(!msg.forwarded, null, "", msg.content, msg.attachments.isNotEmpty()) {
                    Column {
                        UserBubble(msg, actions, deletable, canTranslate, translating, { chat.translate(msg) }, chat)
                        written[msg.id]?.version?.let { WrittenVersions(chat, it) }
                        commissions[msg.id]?.version?.let { DelegationCards(chat, it, names, openWork) }
                    }
                }

                MessageRole.ASSISTANT -> ConversationIdentity(
                    false,
                    chat.owner,
                    title,
                    msg.content,
                    row.batches.isNotEmpty() || msg.thoughts.isNotEmpty()
                ) {
                    Column {
                        AssistantBlock(
                            msg, null, row.batches.isNotEmpty(), { menu ->
                                if (row.batches.isNotEmpty()) ToolHistory(row, menu)
                            }, actions, msg.id in current, deletable, canTranslate, translating, speech.player.active == msg.id,
                            { speech.play(msg, chat.owner, receipts[msg.id]?.speechDelivery()) }, { chat.translate(msg) }
                        )
                        receipts[msg.id]?.let { turn ->
                            ReleasedParts(chat.resident, TurnRef(chat.owner, checkNotNull(turn.version)), checkNotNull(turn.audience),
                                withoutBody = msg.takeIf { it.content.isBlank() })
                        }
                    }
                }

                MessageRole.CHECKPOINT -> CheckpointDividerCard(msg,
                    (chat.page?.checkpoint ?: chat.work?.checkpoint)?.number("through")) { seq ->
                    chat.stamp?.let { chat.locate(ChatLocation(seq, it.history)) }
                }

                MessageRole.NOTICE -> Text(msg.content)

                MessageRole.TOOL -> error("unpaired receipt")
            }
            exports[tail.id]?.let { turn ->
                ConversationAttachments(turn.exports, false, chat.resident, chat.owner, emptyMap(), load = chat::attachment)
            }
            records[msg.id]?.let { turn -> HistoryDetails(turn.seq, checkNotNull(turn.historyDetails)) }
            if (msg.id == repeatAt && actions.canRepeat && !actions.modal && actions.expandedId?.let(current::contains) != true) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    actions.recovery?.let { recovery ->
                        TextButton(onClick = { actions.repeat(resume = true) }) { Text(stringResource(recovery.actionLabel)) }
                    }
                    TextButton(onClick = { actions.repeat() }) {
                        Icon(Icons.Rounded.Refresh, null)
                        Text(stringResource(R.string.message_repeat))
                    }
                }
            }
        }
        if (stream != null) item(stream.id) {
            ConversationIdentity(false, chat.owner, title, stream.content, stream.thoughts.isNotEmpty()) {
                AssistantMessageBody(stream, null, {}, {})
            }
        }
        outgoingRows(chat.tray, actions, chat::retry, chat::discard, owned)
    }
    JumpToLatest(list, reading, {
        if (focused != null) chat.latest() else {
            reading = false
            scope.launch { list.jumpToTranscriptEnd(list.layoutInfo.totalItemsCount - 1) }
        }
    }, Modifier.align(Alignment.BottomCenter))
}

/** A route, a search result or an offscreen item is not a read receipt. */
@Composable
internal fun ReadVisibleEnd(list: LazyListState, key: Any?, mark: Long?, read: (Long) -> Unit) {
    if (key == null || mark == null || !LocalWindowInfo.current.isWindowFocused) return
    val notify by rememberUpdatedState(read)
    LaunchedEffect(list, key, mark) {
        snapshotFlow {
            val layout = list.layoutInfo
            !list.canScrollForward && layout.visibleItemsInfo.any {
                it.key == key && it.offset < layout.viewportEndOffset && it.offset + it.size > layout.viewportStartOffset
            }
        }.first { it }
        notify(mark)
    }
}
