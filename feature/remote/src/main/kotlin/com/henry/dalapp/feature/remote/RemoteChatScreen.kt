package com.henry.dalapp.feature.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.rememberCoroutineScope
import com.henry.dalapp.ui.components.JumpToLatest
import com.henry.dalapp.ui.components.jumpToTranscriptEnd
import kotlinx.coroutines.launch
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.henry.dalapp.dsh.DshApproval
import com.henry.dalapp.dsh.DshEntry
import com.henry.dalapp.dsh.DshLinkStatus
import com.henry.dalapp.dsh.DshModelCatalog
import com.henry.dalapp.dsh.DshModelRef
import com.henry.dalapp.dsh.DshPending
import com.henry.dalapp.dsh.DshQuestionAnswer
import com.henry.dalapp.dsh.DshTranscriptView
import com.henry.dalapp.dsh.DshTurnEndReason
import com.henry.dalapp.ui.chat.ChatNotice
import com.henry.dalapp.ui.chat.GeneratingIndicator
import com.henry.dalapp.ui.components.DalappIconButton
import com.henry.dalapp.ui.chat.ThoughtCard
import com.henry.dalapp.ui.chat.ToolApprovalCard
import com.henry.dalapp.ui.chat.ToolCallChip
import com.henry.dalapp.ui.chat.ToolChipStatus
import com.henry.dalapp.ui.chat.UserMessageBubble
import com.henry.dalapp.ui.markdown.MarkdownText

/** 远程模式的聊天页。内容全部来自远程电脑；本页只显示与转发操作。 */
@Composable
fun RemoteChatScreen(
    state: RemoteConnectionState,
    onOpenDrawer: () -> Unit,
    onNewSession: () -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onRetrySend: (String) -> Unit,
    onDiscardSend: (String) -> Unit,
    onSelectModel: (DshModelRef) -> Unit,
    onLoadOlder: () -> Unit,
    onAnswerApproval: (eventId: String, allow: Boolean) -> Unit,
    onAnswerQuestions: (eventId: String, answers: List<DshQuestionAnswer>) -> Unit,
    onReLogin: () -> Unit,
) {
    val chat = state.chat
    var input by rememberSaveable(chat?.sessionId) { mutableStateOf("") }
    var showModels by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        RemoteTopBar(
            title = chat?.transcript?.title ?: if (chat != null) RemoteCopy.UNTITLED else state.connection.name,
            // 未打开会话时标题已是连接名，不再重复
            subtitle = if (chat != null) state.connection.name else null,
            status = state.status,
            onOpenDrawer = onOpenDrawer,
            onNewSession = onNewSession,
        )
        LinkBanner(state.status, onReLogin)

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                chat == null -> EmptyRemote(connectionName = state.connection.name, onNewSession = onNewSession)
                chat.error != null -> Box(Modifier.padding(16.dp)) { ChatNotice(chat.error, isError = true) }
                !chat.transcript.loaded -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                else -> key(chat.sessionId) {
                    Transcript(
                        view = chat.transcript,
                        outgoing = chat.outgoing,
                        loadingOlder = chat.loadingOlder,
                        running = state.chatRunning,
                        viewportKey = state.chatPending.size,
                        onLoadOlder = onLoadOlder,
                        onRetrySend = onRetrySend,
                        onDiscardSend = onDiscardSend,
                    )
                }
            }
        }

        if (chat != null) {
            state.chatPending.forEach { pending ->
                when (pending) {
                    is DshPending.Approval -> ToolApprovalCard(
                        title = "请求执行工具：${pending.toolName}",
                        detail = pending.reason,
                        onApprove = { onAnswerApproval(pending.eventId, true) },
                        onDecline = { onAnswerApproval(pending.eventId, false) },
                    )
                    is DshPending.Questions -> QuestionsCard(pending) { onAnswerQuestions(pending.eventId, it) }
                }
            }
            RemoteComposer(
                text = input,
                onTextChange = { input = it },
                modelName = chat.transcript.nextModel?.let { ref -> state.catalog?.nameOf(ref) ?: ref.model },
                running = state.chatRunning,
                enabled = chat.transcript.loaded && chat.error == null,
                onOpenModels = { showModels = true },
                onSend = {
                    onSend(input.trim())
                    input = ""
                },
                onStop = onStop,
            )
        }
    }

    if (showModels) {
        val catalog = state.catalog
        ModelSheet(
            catalog = catalog,
            selected = chat?.transcript?.nextModel,
            onSelect = { onSelectModel(it); showModels = false },
            onDismiss = { showModels = false },
        )
    }
}

@Composable
private fun RemoteTopBar(
    title: String,
    subtitle: String?,
    status: DshLinkStatus,
    onOpenDrawer: () -> Unit,
    onNewSession: () -> Unit,
) {
    val statusColor = when (status) {
        DshLinkStatus.Connected -> MaterialTheme.colorScheme.primary
        DshLinkStatus.Connecting, is DshLinkStatus.Reconnecting -> MaterialTheme.colorScheme.tertiary
        DshLinkStatus.Unauthorized -> MaterialTheme.colorScheme.error
    }
    val statusLabel = when (status) {
        DshLinkStatus.Connected -> "已连接"
        DshLinkStatus.Connecting -> "连接中"
        is DshLinkStatus.Reconnecting -> "重连中"
        DshLinkStatus.Unauthorized -> "登录已失效"
    }
    // 未连接好时把状态写成文字，不只靠颜色；已连接时只在状态点上提供无障碍描述
    val connected = status == DshLinkStatus.Connected
    val statusText = listOfNotNull(subtitle, statusLabel.takeIf { !connected })
        .joinToString(" · ")
        .ifEmpty { null }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onOpenDrawer) { Icon(Icons.Rounded.Menu, contentDescription = "打开侧栏") }
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(statusColor)
                        .then(if (connected) Modifier.semantics { contentDescription = statusLabel } else Modifier),
                )
                if (statusText != null) {
                    Spacer(Modifier.width(5.dp))
                    Text(
                        statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        TextButton(onClick = onNewSession) { Text("新会话") }
    }
}

/** 连接状况横幅：正常时不显示。 */
@Composable
private fun LinkBanner(status: DshLinkStatus, onReLogin: () -> Unit) {
    when (status) {
        DshLinkStatus.Connected, DshLinkStatus.Connecting -> Unit
        is DshLinkStatus.Reconnecting -> Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("连接中断，正在重连…电脑上的任务不受影响", style = MaterialTheme.typography.bodySmall)
            }
        }
        DshLinkStatus.Unauthorized -> Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "登录已失效，需要电脑上的新登录地址",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onReLogin) { Text("重新登录") }
            }
        }
    }
}

@Composable
private fun EmptyRemote(connectionName: String, onNewSession: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("正在使用「$connectionName」", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.size(8.dp))
        Text(
            "从侧栏打开一个会话，或新建一个。对话在电脑上运行，离开这里也会继续。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(16.dp))
        Button(onClick = onNewSession) { Text("新会话") }
    }
}

@Composable
private fun Transcript(
    view: DshTranscriptView,
    outgoing: List<OutgoingMessage>,
    loadingOlder: Boolean,
    running: Boolean,
    /** 列表下方卡片的变化（审批/提问出现或收起），变了就重新贴底。 */
    viewportKey: Int,
    onLoadOlder: () -> Unit,
    onRetrySend: (String) -> Unit,
    onDiscardSend: (String) -> Unit,
) {
    val itemCount = view.entries.size + outgoing.size
    val lastIndex = itemCount - 1 + if (view.hasOlder || loadingOlder) 1 else 0
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = lastIndex.coerceAtLeast(0))
    val scope = rememberCoroutineScope()
    val lastEntry = view.entries.lastOrNull()
    val tail = (lastEntry as? DshEntry.Assistant)?.let { it.text.length + it.reasoning.length + it.toolCalls.size } ?: 0
    // 是否跟随最新内容：只由用户自己的滑动改变（滑到底部重新跟随）。
    // 审批卡片出现/收起会改变可视区高度，所以不能拿「当前是否接近底部」临时判断。
    var follow by remember { mutableStateOf(true) }
    // Prepending older pages must not make an old reply look new.
    val latestReply = (view.entries.lastOrNull { it is DshEntry.Assistant } as? DshEntry.Assistant)
        ?.takeIf { it.text.isNotBlank() }?.let { it.seq to it.text.length }
    var seenReply by remember { mutableStateOf(latestReply) }
    var seenThrough by remember { mutableStateOf(lastEntry?.seq) }
    LaunchedEffect(follow, latestReply, lastEntry?.seq) {
        if (follow) {
            seenReply = latestReply
            seenThrough = lastEntry?.seq
        }
    }
    val unread = !follow && latestReply != null && latestReply != seenReply &&
        (seenThrough?.let { latestReply.first >= it } ?: true)
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .collect { (scrolling, canScrollForward) -> if (scrolling) follow = !canScrollForward }
    }
    LaunchedEffect(itemCount, lastIndex, tail, viewportKey) {
        if (follow && itemCount > 0) listState.jumpToTranscriptEnd(lastIndex)
    }
    // 用户往上翻到顶时加载更早的（内容不满一屏时用顶部按钮）
    val atTop by remember { derivedStateOf { listState.firstVisibleItemIndex == 0 } }
    LaunchedEffect(atTop, follow, view.hasOlder) {
        if (atTop && !follow && view.hasOlder) onLoadOlder()
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (view.hasOlder || loadingOlder) {
                item(key = "older") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (loadingOlder) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        else TextButton(onClick = onLoadOlder) { Text("加载更早的消息") }
                    }
                }
            }
            items(view.entries, key = { "e${it.seq}-${(it as? DshEntry.Assistant)?.live}" }) { entry ->
                when (entry) {
                    is DshEntry.User -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                        UserMessageBubble(text = entry.text, onClick = {})
                    }
                    is DshEntry.Assistant -> RemoteAssistant(entry, view, running)
                    is DshEntry.TurnEnded -> ChatNotice(
                        text = when (entry.reason) {
                            DshTurnEndReason.ABORTED -> "已停止"
                            DshTurnEndReason.ERROR -> "出错了" + (entry.detail?.let { "：$it" } ?: "")
                            DshTurnEndReason.MAX_TOKENS -> "回复达到长度上限"
                            DshTurnEndReason.BLOCKED -> "这一轮被拦下，没有继续"
                        },
                        isError = entry.reason == DshTurnEndReason.ERROR,
                    )
                }
            }
            items(outgoing, key = { "o${it.requestId}" }) { message ->
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                    UserMessageBubble(text = message.text, onClick = {})
                    if (message.failed == null) {
                        Text("发送中…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text(message.failed, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        Row {
                            TextButton(onClick = { onDiscardSend(message.requestId) }) { Text("放弃") }
                            TextButton(onClick = { onRetrySend(message.requestId) }) { Text("重试") }
                        }
                    }
                }
            }
        }
        JumpToLatest(
            list = listState,
            modifier = Modifier.align(Alignment.BottomCenter),
            unread = unread,
            onBottom = {
                scope.launch {
                    listState.jumpToTranscriptEnd(lastIndex)
                    follow = true
                }
            },
        )
    }
}

@Composable
private fun RemoteAssistant(entry: DshEntry.Assistant, view: DshTranscriptView, running: Boolean) {
    val clipboard = LocalClipboardManager.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (entry.reasoning.isNotBlank()) {
            ThoughtCard(text = entry.reasoning, streaming = entry.live && entry.text.isEmpty(), key = "r${entry.seq}")
        }
        if (entry.text.isNotBlank()) MarkdownText(markdown = entry.text)
        entry.toolCalls.forEach { call ->
            val result = view.toolResults[call.id]
            val status = when {
                result != null -> if (result.isError) ToolChipStatus.FAILED else ToolChipStatus.SUCCEEDED
                view.approvals[call.id] == DshApproval.REJECTED -> ToolChipStatus.REJECTED
                view.approvals[call.id] == DshApproval.ASKED -> ToolChipStatus.AWAITING_APPROVAL
                entry.live || running -> ToolChipStatus.RUNNING
                else -> ToolChipStatus.UNCONFIRMED
            }
            ToolCallChip(key = call.id.ifBlank { "t${entry.seq}" }, name = call.name, arguments = call.arguments, status = status, result = result?.text)
        }
        if (entry.live && entry.text.isEmpty() && entry.reasoning.isEmpty() && entry.toolCalls.isEmpty()) GeneratingIndicator()
        if (!entry.live && entry.text.isNotBlank()) {
            DalappIconButton(Icons.Rounded.ContentCopy, "复制", { clipboard.setText(AnnotatedString(entry.text)) })
        }
    }
}

/** DSH 的提问：每题单选/多选，可附自己的回答。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuestionsCard(pending: DshPending.Questions, onSubmit: (List<DshQuestionAnswer>) -> Unit) {
    val selected = remember(pending.eventId) { mutableStateMapOf<String, List<String>>() }
    val custom = remember(pending.eventId) { mutableStateMapOf<String, String>() }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        tonalElevation = 3.dp,
    ) {
        Column(
            modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            pending.questions.forEach { q ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    q.header?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
                    Text(q.question, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    q.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        q.options.forEach { option ->
                            val current = selected[q.id].orEmpty()
                            val isOn = option.label in current
                            FilterChip(
                                selected = isOn,
                                onClick = {
                                    selected[q.id] = when {
                                        q.multiSelect && isOn -> current - option.label
                                        q.multiSelect -> current + option.label
                                        isOn -> emptyList()
                                        else -> listOf(option.label)
                                    }
                                },
                                label = { Text(option.label) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = custom[q.id].orEmpty(),
                        onValueChange = { custom[q.id] = it },
                        placeholder = { Text("其他回答（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            val ready = pending.questions.all { q -> selected[q.id].orEmpty().isNotEmpty() || custom[q.id].orEmpty().isNotBlank() }
            Button(
                onClick = {
                    onSubmit(pending.questions.map { q -> DshQuestionAnswer(q.id, selected[q.id].orEmpty(), custom[q.id]) })
                },
                enabled = ready,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("提交回答") }
        }
    }
}

@Composable
private fun RemoteComposer(
    text: String,
    onTextChange: (String) -> Unit,
    modelName: String?,
    running: Boolean,
    enabled: Boolean,
    onOpenModels: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            TextField(
                value = text,
                onValueChange = onTextChange,
                placeholder = { Text("发消息给远程 AI") },
                enabled = enabled,
                maxLines = 6,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onOpenModels, enabled = enabled) {
                    Text(modelName ?: "选择模型", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.weight(1f))
                if (running) {
                    FilledIconButton(onClick = onStop) { Icon(Icons.Rounded.Stop, contentDescription = "停止") }
                }
                FilledIconButton(onClick = onSend, enabled = enabled && text.isNotBlank()) {
                    Icon(Icons.Rounded.ArrowUpward, contentDescription = "发送")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelSheet(
    catalog: DshModelCatalog?,
    selected: DshModelRef?,
    onSelect: (DshModelRef) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("远程 AI 的模型", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "从下一条消息起生效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (catalog == null) {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else if (catalog.groups.all { it.models.isEmpty() }) {
                Text("电脑上还没有配置模型。", modifier = Modifier.padding(vertical = 16.dp))
            } else {
                catalog.groups.filter { it.models.isNotEmpty() }.forEach { group ->
                    Text(
                        group.name,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                    )
                    group.models.forEach { model ->
                        val isSelected = model.ref == selected
                        Surface(
                            onClick = { onSelect(model.ref) },
                            shape = RoundedCornerShape(14.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                model.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}
