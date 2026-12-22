package com.henry.dalapp.feature.chat.browser

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
internal fun BrowserWindow(owner: String?, content: @Composable () -> Unit) {
    if (owner == null || !remember { BrowserHost.supported() }) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface, content = content)
        return
    }
    val shown = BrowserHost.shown(owner)
    Box(Modifier.fillMaxSize()) {
        Surface(Modifier.fillMaxSize().then(if (shown != null) Modifier.clearAndSetSemantics { hideFromAccessibility() }
            else Modifier), color = MaterialTheme.colorScheme.surface, content = content)
        key(owner) { BrowserOverlay(owner, shown) }
    }
}

@Composable
private fun BrowserOverlay(owner: String, page: BrowserPage?) {
    val uploads = remember { BrowserUploads() }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uploads.selected(context, it) }
    DisposableEffect(uploads) { onDispose { uploads.cancel() } }
    val request = uploads.request
    if (request != null) {
        LaunchedEffect(request) { uploads.startPicker(request) { picker.launch(arrayOf("*/*")) } }
        if (request.selected != null) AlertDialog(
            onDismissRequest = { uploads.cancel() },
            title = { Text(BrowserCopy.upload) },
            text = { Text(BrowserCopy.uploadTo(request.origin)) },
            confirmButton = { TextButton(onClick = { uploads.approve(request) }) { Text(BrowserCopy.upload) } },
            dismissButton = { TextButton(onClick = { uploads.cancel() }) { Text(BrowserCopy.cancel) } },
        )
    }
    var toolbarHeight by remember { mutableIntStateOf(0) }
    if (page != null) Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
    AndroidView(
        factory = { BrowserViewport(it, owner, uploads) },
        modifier = Modifier.fillMaxSize().zIndex(if (page == null) -1f else 1f),
        update = { viewport ->
            viewport.toolbarHeight = toolbarHeight
            viewport.update(page)
        },
    )
    if (page != null) {
        BackHandler { BrowserHost.hide(page) }
        BrowserToolbar(page, Modifier.zIndex(2f).onSizeChanged { toolbarHeight = it.height })
    }
}

@Composable
private fun BrowserToolbar(page: BrowserPage, modifier: Modifier) {
    var origin by remember(page) { mutableStateOf<String?>(null) }
    LaunchedEffect(page) {
        while (BrowserHost.alive(page.view)) {
            origin = page.view.url?.siteOrigin()
            delay(250)
        }
    }
    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))) {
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
internal fun BrowserEntry(owner: String, onEnter: () -> Unit) {
    if (!remember { BrowserHost.supported() }) return
    val pages = BrowserHost.pages(owner)
    if (pages.isEmpty()) return
    val pending = pages.firstOrNull { it.control != null && !it.human }
    var menu by remember(owner) { mutableStateOf(false) }
    Box {
        TextButton(onClick = {
            onEnter()
            if (pending != null) BrowserHost.show(pending) else menu = true
        }) { Text(if (pending != null) BrowserCopy.requested else BrowserCopy.entry) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            pages.forEachIndexed { index, page ->
                DropdownMenuItem(text = { Text(BrowserCopy.viewPage(index + 1)) }, onClick = {
                    menu = false
                    BrowserHost.show(page)
                })
            }
            if (pages.size > 1 && pages.all { it.runId == pages.first().runId }) {
                DropdownMenuItem(text = { Text(BrowserCopy.closeAll) }, onClick = {
                    menu = false
                    BrowserHost.closeRunPages(owner, pages.first().runId)
                })
            }
        }
    }
}

internal object BrowserCopy {
    const val entry = "网页"
    const val requested = "有网页等待接管"
    const val close = "关闭页面"
    const val closeAll = "关闭本次任务的全部页面"
    const val page = "网页"
    const val localPage = "本地预览"
    const val back = "回到聊天"
    const val take = "接管"
    const val giveBack = "交还助手"
    const val decline = "拒绝接管"
    const val working = "助手正在操作"
    const val changedSite = "已阻止跨站跳转。请单独打开并授权目标网站；如需跨站登录，请另开临时登录页后接管。"
    const val changedAccess = "网站权限已更改，请重新打开。"
    const val staleApproval = "Page changed after preparation. Submit a new browser action for a fresh preview and any required confirmation."
    const val clearing = "正在清除网站数据，请稍后再试。"
    const val cancel = "取消"
    const val upload = "发送所选文件"
    const val saveError = "无法更改浏览器设置。请稍后重试。"
    const val unavailable = "当前设备的 WebView 不支持隔离浏览器。"
    const val noWindow = "请在前台打开此助手的聊天后重试。"
    const val localOnly = "此网页只允许查看，不能人工接管。"
    const val handoffPending = "网页已在等待接管或交还。"
    const val handoffDeclined = "用户没有接管网页。"
    const val closed = "网页已关闭，请重新打开。"
    fun viewPage(number: Int) = "查看网页 $number"
    fun uploadTo(origin: String) = "允许 $origin 访问所选的一个文件？"
}
