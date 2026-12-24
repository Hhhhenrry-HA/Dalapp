package com.henry.dalapp.feature.memory

import com.henry.dalapp.designsystem.R as DesignR
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.ResidentProfile
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.storage.AssistantPersona
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.ui.components.DalappSpacing
import com.henry.dalapp.ui.components.DocumentPage
import com.henry.dalapp.ui.components.SubPageScaffold
import com.henry.dalapp.ui.components.dalappPageWidth
import kotlinx.coroutines.launch

/** The same phone-owned text is used regardless of which assistant, if any, is open. */
@Composable
fun MyProfileScreen(vm: MemoryViewModel, onBack: () -> Unit, header: @Composable () -> Unit = {}) {
    val editor = vm.myProfile
    LaunchedEffect(editor) { editor.load() }
    val state by editor.profile.collectAsStateWithLifecycle()
    var reading by rememberSaveable { mutableStateOf(false) }
    val saved = state.saved
    if (reading && saved != null) {
        DocumentPage(
            title = stringResource(R.string.profile_my_context), text = saved, onBack = { reading = false },
            subtitle = stringResource(R.string.profile_my_scope),
            failure = stringResource(R.string.profile_save_failed),
            canSave = { it.length <= ResidentProfile.MAX_FIELD_LENGTH },
            onSave = { original, draft -> editor.commit(original, draft) },
        )
        return
    }
    SubPageScaffold(title = stringResource(R.string.profile_my_title), onBack = onBack) { padding ->
        Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
            .padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
            header()
            ProfileRows {
                ProfileRow(stringResource(R.string.profile_my_context), summary(saved, state.readFailed),
                    enabled = saved != null) { reading = true }
            }
            if (state.readFailed) TextButton(onClick = editor::load) { Text(stringResource(R.string.memory_retry)) }
        }
    }
}

@Composable
fun SharedMemoryScreen(vm: MemoryViewModel, onBack: () -> Unit) {
    LaunchedEffect(vm) { vm.observeShared() }
    val memories by vm.shared.collectAsStateWithLifecycle()
    val failed by vm.sharedFailed.collectAsStateWithLifecycle()
    MemoryBrowserScreen(
        isShared = true, memories = memories?.let { MemoryBrowserPage(it) }, memoryReadFailed = failed,
        onRetryMemories = vm::observeShared,
        onSearchMemories = { query, _ -> MemoryBrowserPage(vm.searchShared(query)) },
        onSaveMemory = vm::saveShared, onDeleteMemory = vm::deleteShared, onBack = onBack,
    )
}

private enum class PersonaField { IDENTITY, SOUL }

/**
 * 好友设定: one row per field. Long fields open the shared document page; private memory is a sibling page of the friend profile.
 * Local callers supply the stable assistant ID. Hosted callers supply a HostedId and its fleet.
 */
@Composable
fun PersonaScreen(
    vm: MemoryViewModel,
    ownerId: String,
    onBack: () -> Unit,
    hosted: HostedId? = null,
    fleet: HostFleet? = null,
    expressionTools: FriendPersonaTools? = null,
) {
    require(ownerId.isNotBlank())
    require(hosted == null || ownerId == hosted.assistant || ownerId == hosted.key)
    key(vm, ownerId, hosted, fleet) {
        val scope = rememberCoroutineScope()
        val remote = remember { hosted?.let { HostedMemoryEditor(it, requireNotNull(fleet), scope, vm) } }
        val local = remember { if (hosted == null) vm.localEditor(ownerId, scope) else null }
        val editor = remote?.persona ?: checkNotNull(local).persona
        LaunchedEffect(editor) { editor.load() }
        val state by editor.profile.collectAsStateWithLifecycle()
        val saved = state.saved
        var field by rememberSaveable { mutableStateOf<PersonaField?>(null) }
        var expression by remember { mutableStateOf<ExpressionSection?>(null) }
        var renaming by rememberSaveable { mutableStateOf(false) }
        val openedExpression = expression
        val opened = field
        if (openedExpression != null && saved != null) {
            key(openedExpression) {
                val portraits = remember { PortraitDraft { ref -> if (remote != null) remote.readPortrait(ref) else checkNotNull(local).readPortrait(ref) } }
                FriendExpressionPage(openedExpression, saved, editor, hosted != null, expressionTools, portraits) { expression = null }
            }
        } else if (opened != null && saved != null) {
            key(opened) {
                val identity = opened == PersonaField.IDENTITY
                DocumentPage(
                    title = stringResource(if (identity) DesignR.string.persona_identity else DesignR.string.persona_soul),
                    text = if (identity) saved.identity else saved.soul,
                    subtitle = stringResource(if (identity) R.string.profile_persona_identity_hint else R.string.profile_persona_soul_hint),
                    onBack = { field = null },
                    failure = stringResource(R.string.profile_save_failed),
                    canSave = { it.length <= ResidentProfile.MAX_FIELD_LENGTH },
                    onSave = { original, draft ->
                        val base = if (identity) saved.copy(identity = original) else saved.copy(soul = original)
                        editor.commit(base, if (identity) base.copy(identity = draft) else base.copy(soul = draft))
                    },
                )
            }
        } else SubPageScaffold(title = stringResource(R.string.profile_persona_heading), onBack = onBack) { padding ->
            Column(Modifier.dalappPageWidth().fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(DalappSpacing.Page), verticalArrangement = Arrangement.spacedBy(DalappSpacing.Page)) {
                Text(stringResource(R.string.profile_persona_scope), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                ProfileRows {
                    ProfileRow(stringResource(DesignR.string.persona_name), summary(saved?.name, state.readFailed),
                        enabled = saved != null) { renaming = true }
                    ProfileRow(stringResource(ExpressionSection.GENDER.title), summary(saved?.expression?.gender, state.readFailed),
                        enabled = saved != null) { expression = ExpressionSection.GENDER }
                    val voice = saved?.expression?.let { voiceSummary(it.voice, expressionTools?.fishFavorites.orEmpty()) }
                    ProfileRow(stringResource(ExpressionSection.VOICE.title), summary(voice, state.readFailed),
                        enabled = saved != null) { expression = ExpressionSection.VOICE }
                    val appearance = saved?.expression?.let {
                        it.appearance.takeIf(String::isNotBlank) ?: it.portraits.takeIf { refs -> refs.isNotEmpty() }?.let { refs ->
                            stringResource(R.string.friend_portrait_count, refs.size)
                        }
                    }.orEmpty().takeIf { saved != null }
                    ProfileRow(stringResource(ExpressionSection.APPEARANCE.title), summary(appearance, state.readFailed),
                        enabled = saved != null) { expression = ExpressionSection.APPEARANCE }
                    ProfileRow(stringResource(DesignR.string.persona_identity), summary(saved?.identity, state.readFailed),
                        enabled = saved != null) { field = PersonaField.IDENTITY }
                    ProfileRow(stringResource(DesignR.string.persona_soul), summary(saved?.soul, state.readFailed),
                        enabled = saved != null) { field = PersonaField.SOUL }
                }
                ProfileRows {
                    val permissions = saved?.expression?.let {
                        stringResource(R.string.friend_media_summary, permissionLabel(it.images), permissionLabel(it.speech))
                    }
                    ProfileRow(stringResource(ExpressionSection.MEDIA.title), summary(permissions, state.readFailed),
                        enabled = saved != null) { expression = ExpressionSection.MEDIA }
                }
                if (state.readFailed) TextButton(onClick = editor::load) { Text(stringResource(R.string.memory_retry)) }
            }
        }
        if (openedExpression == null && renaming && saved != null) { RenameDialog(saved, onClose = { renaming = false }) { editor.commit(saved, it) } }
    }
}

/** Private memory only. Persona lives on its own page; both are reachable from the friend profile. */
@Composable
fun PrivateMemoryScreen(
    vm: MemoryViewModel,
    ownerId: String,
    onBack: () -> Unit,
    hosted: HostedId? = null,
    fleet: HostFleet? = null,
) {
    require(ownerId.isNotBlank())
    require(hosted == null || ownerId == hosted.assistant || ownerId == hosted.key)
    key(vm, ownerId, hosted, fleet) {
        val scope = rememberCoroutineScope()
        val local = remember { if (hosted == null) vm.localEditor(ownerId, scope) else null }
        val remote = remember { hosted?.let { HostedMemoryEditor(it, requireNotNull(fleet), scope, vm) } }
        val memories by (remote?.memory ?: checkNotNull(local).memory).collectAsStateWithLifecycle()
        val failed by (remote?.memoryFailed ?: checkNotNull(local).memoryFailed).collectAsStateWithLifecycle()
        val loadMemory = { if (remote != null) remote.loadMemories() else checkNotNull(local).loadMemories() }
        LaunchedEffect(Unit) { loadMemory() }
        MemoryBrowserScreen(
            isShared = false, memories = memories, memoryReadFailed = failed, onRetryMemories = loadMemory,
            onSearchMemories = { query, after -> if (remote != null) remote.list(query, after) else checkNotNull(local).list(query) },
            onReadMemory = { doc -> if (remote != null) remote.read(doc) else doc },
            onSaveMemory = { path, content, original ->
                if (remote != null) remote.save(path, content, original) else checkNotNull(local).save(path, content, original)
            },
            onDeleteMemory = { if (remote != null) remote.delete(it) else checkNotNull(local).delete(it) },
            onBack = onBack, remoteDocuments = remote != null,
        )
    }
}

@Composable
private fun RenameDialog(saved: AssistantPersona, onClose: () -> Unit, save: suspend (AssistantPersona) -> Boolean) {
    var name by rememberSaveable { mutableStateOf(saved.name) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val valid = ResidentProfile.validEditedName(name, saved.name)
    AlertDialog(onDismissRequest = { if (!saving) onClose() }, title = { Text(stringResource(DesignR.string.persona_name)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
            OutlinedTextField(name, { name = it; failed = false }, Modifier.fillMaxWidth(), singleLine = true, readOnly = saving,
                isError = !valid, supportingText = if (valid) null else ({
                    Text(stringResource(DesignR.string.assistant_name_limit, ResidentProfile.DISPLAY_NAME_UNITS / 2, ResidentProfile.DISPLAY_NAME_UNITS))
                }))
            if (failed) Text(stringResource(R.string.profile_save_failed), color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        TextButton(enabled = valid && !saving, onClick = {
            saving = true
            scope.launch {
                try { if (save(saved.copy(name = name))) onClose() else failed = true } finally { saving = false }
            }
        }) { Text(stringResource(if (saving) R.string.profile_saving else R.string.memory_save)) }
    }, dismissButton = { TextButton(onClick = onClose, enabled = !saving) { Text(stringResource(R.string.memory_cancel)) } })
}

@Composable
private fun summary(value: String?, failed: Boolean) = when {
    failed -> stringResource(R.string.profile_read_failed)
    value == null -> stringResource(R.string.profile_loading)
    value.isBlank() -> stringResource(R.string.profile_not_set)
    else -> value.lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString(" ")
}

@Composable
private fun ProfileRows(content: @Composable () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) { Column { content() } }
}

@Composable
private fun ProfileRow(title: String, detail: String, enabled: Boolean = true, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(detail, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        trailingContent = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick),
    )
}
