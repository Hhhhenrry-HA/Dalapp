package com.henry.dalapp.feature.memory

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.henry.dalapp.agent.MemoryDescription
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.host.HOST_MEMORY_MAX_QUERY_LENGTH
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.MemoryDocEntity
import com.henry.dalapp.ui.components.*


// -----------------------------------------------------------------------------
// 1. 记忆与人设页（纯文本 Markdown + SQLite 全文索引）
// -----------------------------------------------------------------------------

@Composable
private fun ResidentProfileFields(profile: ResidentProfile, onEdit: (((ResidentProfile) -> ResidentProfile) -> Unit)?, showUser: Boolean) {
    val readOnly = onEdit == null
    val invalidName = !ResidentProfile.validName(profile.normalized().name)
    if (showUser) {
        Text("主人档案 · 手机助手共用", style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(
            value = profile.user,
            onValueChange = { value -> onEdit?.invoke { it.copy(user = value) } },
            label = { Text("我的资料") },
            readOnly = readOnly,
            minLines = 3,
            maxLines = 6,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Text("这位助手的人设", style = MaterialTheme.typography.labelLarge)
    OutlinedTextField(
        value = profile.name,
        onValueChange = { value -> onEdit?.invoke { it.copy(name = value) } },
        label = { Text("助手名称") },
        isError = invalidName,
        supportingText = if (!readOnly) { {
            Text(if (invalidName) "请输入不超过 ${ResidentProfile.MAX_NAME_LENGTH} 个字符的单行名称" else "清空后恢复默认名称")
        } } else null,
        readOnly = readOnly,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = profile.identity,
        onValueChange = { value -> onEdit?.invoke { it.copy(identity = value) } },
        label = { Text("助手身份") },
        readOnly = readOnly,
        minLines = 3,
        maxLines = 6,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = profile.soul,
        onValueChange = { value -> onEdit?.invoke { it.copy(soul = value) } },
        label = { Text("性格与风格") },
        readOnly = readOnly,
        minLines = 3,
        maxLines = 6,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun MemoryAndPersonaScreen(
    vm: MemoryViewModel, onBack: () -> Unit, sharedOnly: Boolean = false,
    hosted: HostedId? = null, fleet: HostFleet? = null,
) {
    val coroutineScope = rememberCoroutineScope()
    val remote = remember(hosted, fleet, vm) {
        hosted?.let { HostedMemoryEditor(it, requireNotNull(fleet), coroutineScope, vm.messages) }
    }
    LaunchedEffect(remote) { remote?.loadProfile(); remote?.loadMemories() }
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val editor by vm.editor.collectAsStateWithLifecycle()
    val shared by vm.shared.collectAsStateWithLifecycle()
    val sharedFailed by vm.sharedFailed.collectAsStateWithLifecycle()
    val remoteProfile = remote?.profile?.collectAsStateWithLifecycle()?.value
    val remoteMemory = remote?.memory?.collectAsStateWithLifecycle()?.value
    val remoteFailed = remote?.memoryFailed?.collectAsStateWithLifecycle()?.value == true
    val scope = editor.scope?.takeIf { remote == null && !sharedOnly && vm.isCurrent(it) && assistant?.id == it.ownerId }
    val canViewPrivate = scope != null || remote != null
    var showShared by remember(hosted) { mutableStateOf(false) }
    val viewingShared = showShared || !canViewPrivate
    val privateRemote = if (viewingShared) null else remote
    key(hosted, scope, viewingShared) {
        AssistantMemoryAndPersonaScreen(
            assistantName = if (remote == null) assistant?.title.orEmpty()
                else remoteProfile?.saved?.name.orEmpty().ifBlank { "服务器助手" },
            profileEditor = remoteProfile ?: if (scope != null) editor.profile else ResidentProfileEditorState(),
            memories = when {
                viewingShared -> shared?.let(::MemoryBrowserPage)
                remote != null -> remoteMemory
                else -> editor.memories?.let(::MemoryBrowserPage)
            },
            memoryReadFailed = when {
                viewingShared -> sharedFailed
                remote != null -> remoteFailed
                else -> editor.memoryReadFailed
            },
            onRetryMemories = {
                if (viewingShared) vm.observeShared()
                else if (remote != null) remote.loadMemories()
                else vm.retryMemories(checkNotNull(scope))
            },
            onSearchMemories = { query, after ->
                when {
                    viewingShared -> MemoryBrowserPage(vm.searchShared(query))
                    remote != null -> remote.list(query, after)
                    else -> vm.search(checkNotNull(scope), query)?.let(::MemoryBrowserPage)
                }
            },
            onReadMemory = { doc -> privateRemote?.read(doc) ?: doc },
            onEditProfile = { change -> if (remote != null) remote.editProfile(change) else scope?.let { vm.editResidentProfile(it, change) } },
            onSaveProfile = { reviewed -> if (remote != null) remote.saveProfile(reviewed) else scope?.let { vm.saveResidentProfile(it, reviewed) } },
            onDiscardProfileDraft = { if (remote != null) remote.discardProfile() else scope?.let(vm::discardResidentProfileDraft) },
            onRetryProfile = { if (remote != null) remote.loadProfile() else scope?.let(vm::retryResidentProfile) },
            onSaveMemory = { path, content, original ->
                when {
                    viewingShared -> vm.saveShared(path, content, original)
                    remote != null -> remote.save(path, content, original)
                    else -> vm.save(checkNotNull(scope), path, content, original)
                }
            },
            onDeleteMemory = {
                if (viewingShared) vm.deleteShared(it)
                else if (remote != null) remote.delete(it)
                else vm.delete(checkNotNull(scope), it)
            },
            showShared = viewingShared,
            canViewPrivate = canViewPrivate,
            hostedProfile = remote != null,
            remoteDocuments = privateRemote != null,
            sharedCount = shared?.size,
            onChangeMemoryScope = { showShared = it },
            onBack = onBack,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AssistantMemoryAndPersonaScreen(
    assistantName: String,
    profileEditor: ResidentProfileEditorState,
    memories: MemoryBrowserPage?,
    memoryReadFailed: Boolean,
    onRetryMemories: () -> Unit,
    onSearchMemories: suspend (String, String?) -> MemoryBrowserPage?,
    onReadMemory: suspend (MemoryDocEntity) -> MemoryDocEntity,
    onEditProfile: ((ResidentProfile) -> ResidentProfile) -> Unit,
    onSaveProfile: (ResidentProfile?) -> Unit,
    onDiscardProfileDraft: () -> Unit,
    onRetryProfile: () -> Unit,
    onSaveMemory: suspend (String, String, String?) -> Boolean,
    onDeleteMemory: (MemoryDocEntity) -> Unit,
    showShared: Boolean,
    canViewPrivate: Boolean,
    hostedProfile: Boolean,
    remoteDocuments: Boolean,
    sharedCount: Int?,
    onChangeMemoryScope: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    var discardProfile by remember { mutableStateOf(false) }
    var reviewedProfile by remember { mutableStateOf<ResidentProfile?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var searchResult by remember(searchQuery, memories) { mutableStateOf<MemoryBrowserPage?>(null) }
    var morePage by remember(searchQuery, memories) { mutableStateOf<MemoryBrowserPage?>(null) }
    var searchFailed by remember(searchQuery, memories) { mutableStateOf(false) }
    var searchRetry by remember { mutableStateOf(0) }
    val currentPage = morePage ?: if (searchQuery.isBlank()) memories else searchResult
    val displayedMemories = currentPage?.entries
    var pageRequested by remember(searchQuery, memories) { mutableStateOf<String?>(null) }
    val paging = pageRequested != null
    var pageFailed by remember(searchQuery, memories) { mutableStateOf(false) }
    LaunchedEffect(searchQuery, memories, pageRequested) {
        val cursor = pageRequested ?: return@LaunchedEffect
        try {
            val next = checkNotNull(onSearchMemories(searchQuery, cursor))
            morePage = next.copy(entries = ((currentPage?.entries ?: emptyList()) + next.entries).distinctBy { it.path })
            pageRequested = null
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { pageFailed = true; pageRequested = null }
    }
    var editingDoc by remember { mutableStateOf<MemoryEdit?>(null) }
    var pendingDelete by remember { mutableStateOf<MemoryDocEntity?>(null) }
    var opening by remember { mutableStateOf<Pair<MemoryDocEntity, Boolean>?>(null) }
    var openFailed by remember { mutableStateOf(false) }
    LaunchedEffect(opening) {
        val (doc, delete) = opening ?: return@LaunchedEffect
        try {
            val current = onReadMemory(doc)
            if (delete) pendingDelete = current else editingDoc = MemoryEdit(current.path, current.body, isNew = false)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { openFailed = true }
        finally { opening = null }
    }
    val openDoc: (MemoryDocEntity, Boolean) -> Unit = { doc, delete ->
        if (opening == null) {
            openFailed = false
            opening = doc to delete
        }
    }
    val profileDirty = profileEditor.draft != null
    val leave: () -> Unit = {
        if (!profileEditor.saving) {
            if (profileDirty) discardProfile = true else onBack()
        }
    }
    val newMemory: () -> Unit = { editingDoc = MemoryEdit("notes/preference.md", "# 我的偏好\n", isNew = true) }
    BackHandler(enabled = profileDirty || profileEditor.saving, onBack = leave)

    LaunchedEffect(searchQuery, memories, searchRetry) {
        if (searchQuery.isBlank() || memories == null) return@LaunchedEffect
        searchFailed = false
        try {
            searchResult = onSearchMemories(searchQuery, null)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { searchFailed = true }
    }

    SubPageScaffold(
        title = if (canViewPrivate) "记忆与人设" else "共享记忆",
        onBack = leave,
        actions = {
            DalappIconButton(Icons.Rounded.Add, "新建记忆", newMemory, enabled = memories != null)
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .dalappPageWidth()
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(DalappSpacing.Page),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            if (canViewPrivate) item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                        Text("正在编辑：$assistantName", style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.semantics { heading() })
                        Text(
                            if (hostedProfile) "名称、身份和风格仅属于这位服务器助手。我的资料由手机管理，仅在单独授权后同步。"
                            else "已保存的资料会发给所选模型，请勿填写不愿发送的敏感信息。我的资料由手机助手共用，只有单独授权的服务器能收到。名称、身份和风格只属于这位助手。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val profile = profileEditor.draft?.value ?: profileEditor.saved
                        val readFailed = profileEditor.problem == ResidentProfileProblem.ReadFailed
                        if (profile != null) {
                            ResidentProfileFields(profile, onEditProfile.takeUnless { profileEditor.saving }, showUser = !hostedProfile)
                            if (profileEditor.problem == ResidentProfileProblem.SaveFailed) {
                                Text("保存失败，草稿已保留。请重试。", color = MaterialTheme.colorScheme.error)
                            }
                            if (profileEditor.conflict && !readFailed && !profileEditor.saving) {
                                Text("已保存的资料发生变化，你的草稿仍保留。请查看已保存的资料后再决定是否替换。", color = MaterialTheme.colorScheme.error)
                                Button(onClick = { reviewedProfile = profileEditor.saved }) { Text("查看已保存的资料") }
                            } else if (!readFailed) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
                                ) {
                                    Button(enabled = profileDirty && !profileEditor.saving && ResidentProfile.validName(profile.normalized().name), onClick = { onSaveProfile(null) }) {
                                        Text(if (profileEditor.saving) "保存中…" else "保存资料")
                                    }
                                    if (profileDirty && !profileEditor.saving) {
                                        Text("未保存", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        } else if (!readFailed) {
                            Text("正在读取资料…")
                        }
                        if (readFailed) {
                            Text("无法读取已保存的资料，请重试。", color = MaterialTheme.colorScheme.error)
                            Button(onClick = onRetryProfile) { Text("重新读取") }
                        }
                    }
                }
            }

            item {
                Text(if (showShared) "共享记忆" else "私有记忆", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                if (canViewPrivate) Row(horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                    FilledTonalButton(onClick = { onChangeMemoryScope(true) }, enabled = !showShared) {
                        Text("共享记忆${sharedCount?.let { " · $it" }.orEmpty()}")
                    }
                    FilledTonalButton(onClick = { onChangeMemoryScope(false) }, enabled = showShared) { Text("私有记忆") }
                }
                Text(if (showShared) "属于主人，各助手可查阅和维护；VPS 需授权同步。" else "仅属于这位助手，其他助手不会自动获得。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("目录只列路径和介绍。助手需要时才会用工具查阅正文。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { if (!remoteDocuments || it.length <= HOST_MEMORY_MAX_QUERY_LENGTH) searchQuery = it },
                    label = { Text("搜索记忆") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (opening != null || openFailed) item {
                Text(if (openFailed) "无法读取记忆文件。请检查连接或文件大小，再试一次。" else "正在打开记忆文件…",
                    color = if (openFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (memoryReadFailed || searchFailed) {
                item {
                    Text(if (memoryReadFailed) "无法读取记忆。" else "搜索失败，请重试。", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { if (memoryReadFailed) onRetryMemories() else searchRetry++ }) { Text("重试") }
                }
            } else if (displayedMemories == null) {
                item { Text(if (memories == null) "正在读取记忆…" else "正在搜索…") }
            } else if (displayedMemories.isEmpty() && currentPage?.next == null) {
                item {
                    if (searchQuery.isBlank()) {
                        Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
                            Text(
                                text = "还没有记忆文件。可以把偏好、常用信息记成 Markdown。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FilledTonalButton(onClick = newMemory) { Text("新建记忆") }
                        }
                    } else {
                        Text(
                            text = "没有匹配的记忆。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                items(displayedMemories, key = { it.path }) { doc ->
                    Surface(
                        onClick = { openDoc(doc, false) },
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(doc.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                                Text(
                                    doc.path,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    MemoryDescription.parse(doc.body) ?: doc.body.take(120).replace('\n', ' '),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            DalappIconButton(Icons.Rounded.DeleteOutline, "删除记忆 ${doc.title}", { openDoc(doc, true) })
                        }
                    }
                }
            }
            currentPage?.next?.let { next -> item {
                TextButton(enabled = !paging, onClick = {
                    pageRequested = next
                    pageFailed = false
                }) { Text(if (paging) "正在加载…" else if (pageFailed) "加载失败，点击重试" else "加载更多") }
            } }
        }
    }

    pendingDelete?.let { doc ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除记忆？") },
            text = { Text("将删除${if (showShared) "共享记忆" else "$assistantName 的私有记忆"} ${doc.path}，无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteMemory(doc)
                        pendingDelete = null
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }

    reviewedProfile?.let { reviewed ->
        AlertDialog(
            onDismissRequest = { reviewedProfile = null },
            title = { Text("已保存的资料") },
            text = {
                DalappDialogBody {
                    Text("下方是 $assistantName 已保存的资料。只替换草稿中改过的项目，其余内容保留。")
                    ResidentProfileFields(reviewed, onEdit = null, showUser = !hostedProfile)
                    TextButton(onClick = { onDiscardProfileDraft(); reviewedProfile = null }) {
                        Text("舍弃草稿，载入已保存的资料")
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = profileDirty && !profileEditor.saving && profileEditor.problem != ResidentProfileProblem.ReadFailed,
                    onClick = { onSaveProfile(reviewed); reviewedProfile = null },
                ) { Text("用草稿替换") }
            },
            dismissButton = { TextButton(onClick = { reviewedProfile = null }) { Text("继续编辑") } },
        )
    }

    if (discardProfile) {
        AlertDialog(
            onDismissRequest = { discardProfile = false },
            title = { Text("常驻资料未保存") },
            text = { Text("现在离开会丢失尚未保存的资料改动。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDiscardProfileDraft()
                        discardProfile = false
                        onBack()
                    },
                ) { Text("放弃更改") }
            },
            dismissButton = {
                TextButton(onClick = { discardProfile = false }) { Text("继续编辑") }
            },
        )
    }

    editingDoc?.let { edit ->
        var pathDraft by remember(edit) { mutableStateOf(edit.path) }
        val originalDescription = remember(edit) { MemoryDescription.parse(edit.body).orEmpty() }
        val originalText = remember(edit) { MemoryDescription.body(edit.body) }
        var descriptionDraft by remember(edit) { mutableStateOf(originalDescription) }
        var bodyDraft by remember(edit) { mutableStateOf(originalText) }
        val validDescription = MemoryDescription.valid(descriptionDraft)
        var discardEdit by remember(edit) { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        var saving by remember(edit) { mutableStateOf(false) }
        var failed by remember(edit) { mutableStateOf(false) }
        val editDirty = pathDraft != edit.path || descriptionDraft != originalDescription || bodyDraft != originalText
        val closeEdit: () -> Unit = {
            if (!saving) {
                if (editDirty) discardEdit = true else editingDoc = null
            }
        }
        AlertDialog(
            onDismissRequest = closeEdit,
            properties = DialogProperties(dismissOnClickOutside = !editDirty),
            title = { Text(if (edit.isNew) "新建 Markdown 记忆" else "编辑 Markdown 记忆") },
            text = {
                DalappDialogBody {
                    OutlinedTextField(
                        value = pathDraft,
                        onValueChange = { pathDraft = it; failed = false },
                        label = { Text("相对路径 (.md)") },
                        supportingText = if (!edit.isNew) { { Text("已有记忆不能改路径") } } else null,
                        readOnly = !edit.isNew || saving,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = descriptionDraft,
                        onValueChange = { descriptionDraft = it; failed = false },
                        readOnly = saving,
                        label = { Text("目录介绍（可选）") },
                        singleLine = true,
                        isError = !validDescription,
                        supportingText = {
                            Text(when {
                                descriptionDraft.length > MemoryDescription.MAX_LENGTH -> "最多 ${MemoryDescription.MAX_LENGTH} 个字符"
                                !validDescription -> "请使用单行文字，不含制表符或 -->"
                                else -> "会随目录发给模型。只写主题，细节留在正文。"
                            })
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = bodyDraft,
                        onValueChange = { bodyDraft = it },
                        readOnly = saving,
                        label = { Text("Markdown 内容") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (failed) {
                        Text(if (edit.isNew) "未保存，请检查路径或换一个未使用的文件名。"
                            else "未保存，原文可能已更新。请先复制草稿，再重新打开核对。",
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !saving && pathDraft.isNotBlank() && validDescription,
                    onClick = {
                        saving = true
                        scope.launch {
                            try {
                                val markdown = MemoryDescription.compose(descriptionDraft, bodyDraft, edit.body)
                                failed = !onSaveMemory(pathDraft, markdown, if (edit.isNew) null else edit.body)
                                if (!failed) editingDoc = null
                            } finally {
                                saving = false
                            }
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = closeEdit, enabled = !saving) { Text("取消") }
            },
        )
        if (discardEdit) {
            AlertDialog(
                onDismissRequest = { discardEdit = false },
                title = { Text("放弃对记忆的修改？") },
                text = { Text("${pathDraft.ifBlank { edit.path }} 的改动尚未保存。") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            discardEdit = false
                            editingDoc = null
                        },
                    ) { Text("放弃更改") }
                },
                dismissButton = {
                    TextButton(onClick = { discardEdit = false }) { Text("继续编辑") }
                },
            )
        }
    }
}

/** 记忆编辑对话框的初始内容；只有新建时允许填写路径。 */
private data class MemoryEdit(val path: String, val body: String, val isNew: Boolean)

