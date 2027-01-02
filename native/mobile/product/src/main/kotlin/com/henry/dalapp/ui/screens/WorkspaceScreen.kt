package com.henry.dalapp.ui.screens

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.henry.dalapp.R
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.contract.resident.WireCode
import com.henry.dalapp.contract.resident.WireEntryKey
import com.henry.dalapp.contract.resident.WireFolderEntry
import com.henry.dalapp.contract.resident.WireWorkspaceChoice
import com.henry.dalapp.contract.resident.WireFolderListing
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun WorkspaceScreen(
    resident: AndroidResident,
    owner: String,
    ownerName: String,
    onBack: () -> Unit,
    onQuote: suspend (String) -> Unit,
    onAttach: suspend (Uri) -> Unit,
) {
    var selected by remember(owner) { mutableStateOf<WireWorkspaceChoice?>(null) }
    var load by remember { mutableIntStateOf(0) }
    val projects by produceState<Result<List<WireWorkspaceChoice>>?>(null, owner, load) {
        value = null
        value = try {
            Result.success(resident.workspaceProjects(owner))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    val choices = projects?.getOrNull().orEmpty()
    val project = selected ?: choices.singleOrNull()
    if (project == null) {
        SubPageScaffold(stringResource(R.string.workspace_title_for_assistant, ownerName), onBack) { padding ->
            LazyColumn(Modifier.dalappPageWidth().fillMaxSize().padding(padding).padding(DalappSpacing.Page)) {
                when {
                    projects == null -> item { CircularProgressIndicator() }
                    choices.isEmpty() -> item {
                        Text(stringResource(if (projects?.isFailure == true) R.string.workspace_load_failed else R.string.tool_workspace_unavailable))
                        TextButton({ load++ }) { Text(stringResource(R.string.workspace_retry)) }
                    }
                    else -> {
                        item { Text(stringResource(R.string.ws_choose)) }
                        items(choices, key = { it.space.project }) { option ->
                            TextButton({ selected = option }) {
                                Text(option.name)
                                if (!option.writable) Text(stringResource(R.string.ws_read_only), Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                }
            }
        }
        return
    }
    key(resident, owner, project) {
        val binding = remember { WorkspaceBinding(resident, owner, project) }
        val leave = {
            if (selected != null) { selected = null; load++ } else onBack()
            Unit
        }
        WorkspaceContent(binding, if (choices.size == 1) ownerName else "$ownerName · ${project.name}", leave, onQuote, onAttach)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceContent(
    binding: WorkspaceBinding,
    ownerName: String,
    onBack: () -> Unit,
    onQuote: suspend (String) -> Unit,
    onAttach: suspend (Uri) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var currentDir by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }
    var refreshTick by remember { mutableIntStateOf(0) }
    var issue by remember { mutableStateOf<Int?>(null) }
    var form by remember { mutableStateOf<FileForm?>(null) }
    var deletingTarget by remember { mutableStateOf<WireFolderEntry?>(null) }
    var pendingDeletion by remember { mutableStateOf<WireFolderEntry?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf<WireFolderEntry?>(null) }
    var opened by remember { mutableStateOf<Pair<WireFolderEntry, String>?>(null) }
    var preview by remember { mutableStateOf<WireFolderEntry?>(null) }
    var delivering by remember { mutableStateOf<WireFolderEntry?>(null) }
    var openExternal by remember { mutableStateOf<WireFolderEntry?>(null) }
    var destination by remember { mutableStateOf<WireEntryKey?>(null) }
    val writable = binding.project.writable
    val listState = rememberLazyListState()
    var listing by remember(currentDir, searchQuery, refreshTick) { mutableStateOf<WireFolderListing?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadFailed by remember { mutableStateOf(false) }
    var offset by remember(currentDir, searchQuery, refreshTick) { mutableIntStateOf(0) }
    val directory = listing?.directory
    LaunchedEffect(currentDir, searchQuery, refreshTick, offset) {
        loadFailed = false
        loading = true
        try {
            if (searchQuery.isNotBlank() && offset == 0) delay(250)
            val page = binding.list(currentDir, searchQuery, offset)
            val before = listing
            if (before == null) listing = page
            else if (before.directory != page.directory || before.stamp != page.stamp) refreshTick++
            else listing = page.copy(entries = before.entries + page.entries)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            loadFailed = true
        } finally {
            loading = false
        }
    }

    fun perform(failure: Int, action: suspend () -> Unit) {
        scope.launch {
            try { action() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue = failure }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val dir = destination
        destination = null
        if (uri == null || dir == null) return@rememberLauncherForActivityResult
        importing = true
        perform(R.string.workspace_import_failed) {
            val path = try {
                binding.import(context, dir, uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = when (e.bindingCode()) {
                    WireCode.Budget.wireName -> R.string.owner_input_too_large
                    WireCode.Stale.wireName, WireCode.Missing.wireName, WireCode.Denied.wireName -> R.string.workspace_import_changed
                    else -> throw e
                }
                return@perform
            } finally { importing = false }
            refreshTick++
            snackbar.showSnackbar(context.getString(R.string.ws_imported, path))
        }
    }
    issue?.let { WorkspaceError(it) { issue = null; refreshTick++ } }
    val modal = form != null || deletingTarget != null || issue != null || opened != null ||
        delivering != null || openExternal != null || destination != null || preview != null
    LaunchedEffect(pendingDeletion, modal, deleting, lifecycle) {
        val item = pendingDeletion ?: return@LaunchedEffect
        if (modal || deleting) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val result = snackbar.showSnackbar(
                context.getString(R.string.ws_pending, item.path),
                actionLabel = context.getString(R.string.ws_undo),
                duration = SnackbarDuration.Long,
            )
            if (pendingDeletion != item) return@repeatOnLifecycle
            if (result == SnackbarResult.ActionPerformed) pendingDeletion = null
            else {
                deleting = true
                perform(R.string.ws_delete_failed) {
                    try { binding.remove(item) }
                    finally { pendingDeletion = null; deleting = false; refreshTick++ }
                }
            }
        }
    }

    fun onDirectoryChange(dir: String) {
        opening = null
        openExternal = null
        currentDir = dir
        searchQuery = ""
        scope.launch { listState.scrollToItem(0) }
    }
    fun back() {
        when {
            searchQuery.isNotBlank() -> searchQuery = ""
            currentDir.isNotEmpty() -> onDirectoryChange(currentDir.substringBeforeLast('/', ""))
            else -> onBack()
        }
    }
    BackHandler(onBack = ::back)
    fun quoteAndLeave(entry: WireFolderEntry) = perform(R.string.ws_changed) { onQuote(binding.quote(entry)) }
    val attach: (Uri) -> Unit = { uri ->
        scope.launch {
            try { onAttach(uri) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { issue = e.attachmentIssue(R.string.ws_open_failed) }
        }
    }
    preview?.let { entry ->
        DocumentTextDialog(entry.name, { binding.original(entry) }) { preview = null }
    }
    delivering?.let { entry ->
        FileDeliveryDialog(entry.name, { binding.stage(context, entry) }, onAttach = attach) { delivering = null }
    }
    openExternal?.let { entry -> key(entry) {
        val actions = rememberFileDeliveryActions(
            name = entry.name,
            load = { binding.stage(context, entry) },
            onAttach = attach,
            onFinished = { if (openExternal == entry) openExternal = null },
        )
        LaunchedEffect(entry) { actions.open() }
    } }
    LaunchedEffect(opening) {
        val item = opening ?: return@LaunchedEffect
        try {
            val text = binding.text(item)
            if (opening != item) return@LaunchedEffect
            if (text == null) openExternal = item else opened = item to text
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            issue = R.string.ws_open_failed
        } finally {
            if (opening == item) opening = null
        }
    }
    opened?.let { (item, text) ->
        WorkspaceEditor(binding, item, text, { opened = null }, ::quoteAndLeave) { refreshTick++ }
        return
    }
    form?.let { request ->
        if (directory != null) key(request) {
            WorkspaceForm(request, directory, binding, { form = null }) { form = null; refreshTick++ }
        }
    }
    deletingTarget?.let { target ->
        WorkspaceDelete(target, { deletingTarget = null }) {
            pendingDeletion = target
            deletingTarget = null
        }
    }
    val entries = listing?.entries.orEmpty().filterNot { it.key == pendingDeletion?.key }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar, Modifier.imePadding()) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.workspace_title_for_assistant, ownerName), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    DalappIconButton(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.ws_back), ::back)
                },
                actions = {
                    if (writable && directory != null) {
                        DalappIconButton(Icons.Rounded.FileUpload, stringResource(R.string.ws_import), {
                            try {
                                destination = directory
                                picker.launch(arrayOf("*/*"))
                            } catch (_: ActivityNotFoundException) {
                                destination = null
                                issue = R.string.workspace_import_failed
                            }
                        }, enabled = !importing && destination == null)
                        DalappIconButton(Icons.Rounded.CreateNewFolder, stringResource(R.string.ws_new_folder), { form = FileForm(FileAction.Folder) })
                        DalappIconButton(Icons.Rounded.Add, stringResource(R.string.ws_new_file), { form = FileForm(FileAction.File) })
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.dalappPageWidth().fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = DalappSpacing.Page, end = DalappSpacing.Page, bottom = DalappSpacing.Section),
            verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium),
        ) {
            item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { opening = null; openExternal = null; searchQuery = it },
                    label = { Text(stringResource(R.string.ws_search)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (searchQuery.isBlank()) {
                item {
                    val dirs = currentDir.split('/').filter { it.isNotBlank() }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Small),
                    ) {
                        FilterChip(selected = dirs.isEmpty(), onClick = { onDirectoryChange("") }, label = { Text(stringResource(R.string.ws_root)) })
                        dirs.forEachIndexed { index, segment ->
                            FilterChip(
                                selected = index == dirs.lastIndex,
                                onClick = { onDirectoryChange(dirs.take(index + 1).joinToString("/")) },
                                label = { Text(segment) },
                            )
                        }
                    }
                }
            }
            when {
                loadFailed -> item {
                    Text(stringResource(R.string.workspace_load_failed), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { refreshTick++ }) { Text(stringResource(R.string.workspace_retry)) }
                }
                listing == null -> item { CircularProgressIndicator() }
                entries.isEmpty() -> item {
                    Box(Modifier.fillMaxWidth().padding(DalappSpacing.Page), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(if (searchQuery.isNotBlank()) R.string.ws_none else R.string.ws_empty),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                else -> {
                    items(entries, key = { it.key.id }) { item ->
                        val rel = item.path
                        val isDir = item.directory
                        val rowShape = RoundedCornerShape(16.dp)
                        val busyEntryPath = opening?.path ?: openExternal?.path
                        Surface(
                            shape = rowShape,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(rowShape)
                                .combinedClickable(
                                    enabled = busyEntryPath != rel,
                                    role = Role.Button,
                                    onClickLabel = if (isDir) null else stringResource(DesignR.string.delivery_open_file),
                                    onLongClickLabel = if (isDir) null else stringResource(DesignR.string.delivery_workspace_action),
                                    onClick = {
                                        openExternal = null
                                        if (isDir) {
                                            opening = null
                                            onDirectoryChange(rel)
                                        } else {
                                            opening = item
                                        }
                                    },
                                    onLongClick = if (isDir) null else {
                                        {
                                            opening = null
                                            openExternal = null
                                            delivering = item
                                        }
                                    },
                                ),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (isDir) Icons.Rounded.Folder else Icons.Rounded.Description,
                                    contentDescription = null,
                                    tint = if (isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (searchQuery.isNotBlank()) rel else item.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = if (isDir) FontWeight.Medium else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = if (isDir) stringResource(R.string.ws_count, item.child_count) else formatBytes(item.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (busyEntryPath == rel) {
                                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                }
                                var showActions by remember { mutableStateOf(false) }
                                Box {
                                    DalappIconButton(Icons.Rounded.MoreVert, stringResource(R.string.ws_actions, item.name), { showActions = true })
                                    DropdownMenu(expanded = showActions, onDismissRequest = { showActions = false }) {
                                        if (!isDir) {
                                            if (hasDocumentPreview(item.name)) DropdownMenuItem(
                                                text = { Text(stringResource(R.string.document_read_text)) },
                                                onClick = {
                                                    showActions = false
                                                    opening = null
                                                    openExternal = null
                                                    preview = item
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(DesignR.string.delivery_workspace_action)) },
                                                onClick = {
                                                    showActions = false
                                                    opening = null
                                                    openExternal = null
                                                    delivering = item
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.ws_quote)) },
                                                onClick = { showActions = false; quoteAndLeave(item) },
                                            )
                                        }
                                        if (writable) {
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.ws_rename)) },
                                                onClick = { showActions = false; form = FileForm(FileAction.Rename, item) },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(R.string.workspace_move)) },
                                                onClick = { showActions = false; form = FileForm(FileAction.Move, item) },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(stringResource(if (item.empty_first) R.string.ws_empty_first else R.string.ws_delete)) },
                                                enabled = pendingDeletion == null && !item.empty_first,
                                                onClick = {
                                                    showActions = false
                                                    deletingTarget = item
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val next = listing?.next
                    if (next != null) item {
                        TextButton({ offset = next }, enabled = !loading) {
                            Text(stringResource(R.string.ws_next))
                        }
                    }
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
    else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}
