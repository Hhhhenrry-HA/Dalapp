package com.henry.dalapp.feature.chat.browser

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay

@Composable
internal fun BrowserWindow(
    chat: BrowserChat?,
    label: @Composable (String) -> String? = { null },
    content: @Composable () -> Unit,
) {
    if (chat == null || !remember { BrowserHost.supported() }) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface, content = content)
        return
    }
    val shown = BrowserHost.shown(chat)
    Box(Modifier.fillMaxSize()) {
        Surface(Modifier.fillMaxSize().then(if (shown != null) Modifier.clearAndSetSemantics { hideFromAccessibility() }
            else Modifier), color = MaterialTheme.colorScheme.surface, content = content)
        key(chat) { BrowserOverlay(chat, shown, shown?.let { label(it.owner) }) }
    }
}

@Composable
private fun BrowserOverlay(chat: BrowserChat, page: BrowserPage?, requester: String?) {
    val uploads = remember { BrowserUploads() }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uploads.selected(context, it) }
    DisposableEffect(uploads) { onDispose { uploads.cancel() } }
    val request = uploads.request
    if (request != null && request.page === page) {
        LaunchedEffect(request) { uploads.startPicker(request) { picker.launch(arrayOf("*/*")) } }
        if (request.selected != null) AlertDialog(
            onDismissRequest = { uploads.cancel() },
            title = { Text(BrowserCopy.upload) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (requester != null) Text(requester, style = MaterialTheme.typography.titleSmall)
                    Text(BrowserCopy.uploadTo(request.origin))
                }
            },
            confirmButton = { TextButton(onClick = { uploads.approve(request) }) { Text(BrowserCopy.upload) } },
            dismissButton = { TextButton(onClick = { uploads.cancel() }) { Text(BrowserCopy.cancel) } },
        )
    }
    var toolbarHeight by remember { mutableIntStateOf(0) }
    if (page != null) Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {}
    val surface = MaterialTheme.colorScheme.surface.copy(alpha = 1f).toArgb()
    AndroidView(
        factory = { BrowserViewport(it, chat, uploads) },
        modifier = Modifier.fillMaxSize().zIndex(if (page == null) -1f else 1f)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
        update = { viewport ->
            viewport.backdrop = surface
            viewport.toolbarHeight = toolbarHeight
            viewport.update(page)
        },
    )
    if (page != null) {
        BackHandler { BrowserHost.hide(page) }
        BrowserToolbar(page, requester, Modifier.zIndex(2f).onSizeChanged { toolbarHeight = it.height })
    }
}

@Composable
private fun BrowserToolbar(page: BrowserPage, requester: String?, modifier: Modifier) {
    var origin by remember(page) { mutableStateOf<String?>(null) }
    LaunchedEffect(page) {
        while (BrowserHost.alive(page.view)) {
            origin = page.view.url?.siteOrigin()
            delay(250)
        }
    }
    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        if (requester != null) Text(requester, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(origin ?: if (page.local) BrowserCopy.localPage else BrowserCopy.page,
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (page.rendered.blockedNavigations > 0) {
            Text(BrowserCopy.changedSite, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { BrowserHost.hide(page) }) { Text(if (page.human) BrowserCopy.close else BrowserCopy.back) }
            if (!page.human && page.control == null) {
                TextButton(onClick = { BrowserHost.close(page.view) }) { Text(BrowserCopy.close) }
            }
            when {
                page.human -> TextButton(onClick = { BrowserHost.giveBack(page) }) { Text(BrowserCopy.giveBack) }
                page.control != null -> TextButton(onClick = { BrowserHost.decline(page) }) { Text(BrowserCopy.decline) }
                page.working -> Text(BrowserCopy.working, style = MaterialTheme.typography.bodySmall)
            }
            if (page.interactive && !page.human) {
                TextButton(onClick = { BrowserHost.take(page) }, enabled = !page.working && origin != null) {
                    Text(BrowserCopy.take)
                }
            }
        }
    }
}

@Composable
internal fun BrowserEntry(chat: BrowserChat, onEnter: () -> Unit, label: @Composable (String) -> String? = { null }) {
    if (!remember { BrowserHost.supported() }) return
    val pages = BrowserHost.pages(chat)
    if (pages.isEmpty()) return
    val pending = pages.filter { it.control != null && !it.human }
    var menu by remember(chat) { mutableStateOf(false) }
    Box {
        TextButton(onClick = {
            onEnter()
            if (pages.size == 1 && pending.isNotEmpty()) BrowserHost.show(pages.first()) else menu = true
        }) {
            Column {
                Text(if (pending.isNotEmpty()) BrowserCopy.requested else BrowserCopy.entry)
                Text(BrowserCopy.keepChatOpen, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            for ((runId, tabs) in pages.groupBy { it.runId }) {
                val owner = tabs.first().owner
                val requester = label(owner)
                tabs.forEachIndexed { index, page ->
                    val title = BrowserCopy.viewPage(index + 1)
                    val origin = page.view.url?.siteOrigin()
                    DropdownMenuItem(text = {
                        Column {
                            if (requester != null) Text(requester, style = MaterialTheme.typography.labelMedium)
                            Text(if (page in pending) "$title · ${BrowserCopy.requested}" else title)
                            if (origin != null) Text(origin, style = MaterialTheme.typography.bodySmall)
                        }
                    }, onClick = {
                        menu = false
                        BrowserHost.show(page)
                    })
                }
                if (tabs.size > 1) DropdownMenuItem(text = {
                    Column {
                        if (requester != null) Text(requester, style = MaterialTheme.typography.labelMedium)
                        Text(BrowserCopy.closeAll)
                    }
                }, onClick = {
                    menu = false
                    BrowserHost.closeRunPages(owner, runId)
                })
            }
        }
    }
}

internal object BrowserCopy {
    const val entry = "网页"
    const val requested = "有网页等待接管"
    const val keepChatOpen = "网页工作需要留在此聊天"
    const val leaveTitle = "离开这个聊天？"
    const val leaveDetails = "离开会关闭这个聊天中的网页，并中断尚未完成的网页操作。"
    const val leaveChat = "离开聊天"
    const val stayInChat = "留在聊天"
    const val close = "关闭页面"
    const val closeAll = "关闭本次任务的全部页面"
    const val page = "网页"
    const val localPage = "本地预览"
    const val back = "回到聊天"
    const val take = "接管"
    const val giveBack = "交还好友"
    const val decline = "拒绝接管"
    const val working = "好友正在操作"
    const val changedSite = "已阻止跨站跳转。请单独打开并授权目标网站；如需跨站登录，请另开临时登录页后接管。"
    const val changedAccess = "网站权限已更改，请重新打开。"
    const val staleApproval = "Page changed after preparation. Submit a new browser action for a fresh preview and any required confirmation."
    const val clearing = "正在清除网站数据，请稍后再试。"
    const val cancel = "取消"
    const val upload = "发送所选文件"
    const val saveError = "无法更改浏览器设置。请稍后重试。"
    const val unavailable = "当前设备的 WebView 不支持隔离浏览器。"
    const val noWindow = "请在前台打开这位好友的聊天后重试。"
    const val localOnly = "此网页只允许查看，不能人工接管。"
    const val handoffPending = "网页已在等待接管或交还。"
    const val handoffDeclined = "用户没有接管网页。"
    const val closed = "网页已关闭，请重新打开。"
    fun viewPage(number: Int) = "查看网页 $number"
    fun uploadTo(origin: String) = "允许 $origin 访问所选的一个文件？"
}
