package com.henry.dalapp.feature.providers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.ui.components.ModelCapabilityBadgesRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Holds unsaved connection details in memory across rotation, never in saved instance state. */
internal class ProviderEditorState : ViewModel() {
    var draft by mutableStateOf<ProviderProfile?>(null)
    var showModels by mutableStateOf(false)
    /** Set by the discard dialog; the detail screen validates and saves the connection. */
    var requestSave by mutableStateOf(false)
    /** Snapshot taken when the editor opened; null for a brand-new profile. */
    var original by mutableStateOf<ProviderProfile?>(null)

    fun open(profile: ProviderProfile, showModels: Boolean, saved: Boolean) {
        draft = profile
        original = if (saved) profile else null
        this.showModels = showModels
    }

    fun close() {
        draft = null
        original = null
    }

    /** A new profile counts as changed once the user typed anything or added a model. */
    val dirty: Boolean
        get() {
            val current = draft ?: return false
            val base = original ?: return current.baseUrl.isNotBlank() || current.apiKey.isNotBlank() ||
                current.name.isNotBlank() || current.models.isNotEmpty()
            return current != base
        }
}

@Composable
fun PresetsScreen(
    profiles: List<ProviderProfile>,
    activePresetId: String?,
    onBack: () -> Unit,
    onSelectPreset: suspend (ModelPreset) -> Unit,
    onSaveProfile: suspend (ProviderProfile, String?) -> Unit,
    onDeleteProfile: suspend (String) -> Unit,
    onFetchModels: suspend (ProviderProfile) -> Result<List<String>>,
    fleet: HostFleet,
    ownerId: String? = null,
) {
    val devices by fleet.devices.collectAsStateWithLifecycle()
    val servers by fleet.servers.collectAsStateWithLifecycle()
    val hostStorageFailed by fleet.storageFailed.collectAsStateWithLifecycle()
    val hostStorageReady by fleet.storageReady.collectAsStateWithLifecycle()
    val editor: ProviderEditorState = viewModel(key = if (ownerId == null) "default-model" else "assistant-model:$ownerId")
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var deletingProfile by remember(ownerId) { mutableStateOf<ProviderProfile?>(null) }
    var confirmDiscard by remember(ownerId) { mutableStateOf(false) }
    var saving by remember(ownerId) { mutableStateOf(false) }
    var saveFailed by remember(ownerId) { mutableStateOf(false) }
    val draft = editor.draft

    fun save(operation: suspend () -> Unit) {
        if (saving) return
        saving = true
        saveFailed = false
        focus.clearFocus()
        scope.launch {
            try {
                operation()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                saveFailed = true
            } finally {
                saving = false
            }
        }
    }

    fun leaveEditor() {
        confirmDiscard = false
        saveFailed = false
        editor.close()
    }

    fun back() {
        if (saving) return
        saveFailed = false
        focus.clearFocus()
        when {
            draft == null -> onBack()
            // Step back to the connection form of a profile that is still being set up.
            editor.showModels && editor.original == null -> editor.showModels = false
            editor.dirty -> confirmDiscard = true
            else -> leaveEditor()
        }
    }

    fun saveDraft(profile: ProviderProfile) = save {
        onSaveProfile(profile, null)
        leaveEditor()
    }

    // The app's navigation callback runs only after the profile is saved and the model is selected.
    BackHandler(enabled = draft != null || saving, onBack = ::back)
    if (draft != null) {
        val saved = profiles.firstOrNull { it.id == draft.id }
        val availability: (@Composable () -> Unit)? = if (saved == null) null else {
            { ProviderAvailabilityEntry(fleet, saved, enabled = !saving, hasDraft = editor.dirty) }
        }
        ProviderDetailScreen(
            draft = draft,
            showModels = editor.showModels,
            isSaved = saved != null,
            availability = availability,
            activePresetId = activePresetId,
            saving = saving,
            saveFailed = saveFailed,
            saveRequested = editor.requestSave,
            onSaveRequestHandled = { editor.requestSave = false },
            onChange = { editor.draft = it; saveFailed = false },
            onBack = ::back,
            onNext = { focus.clearFocus(); editor.showModels = true },
            dirty = editor.dirty,
            onEditConnection = { focus.clearFocus(); editor.showModels = false },
            onSaveOnly = ::saveDraft,
            onSaveAndUse = { profile, model ->
                save {
                    onSaveProfile(profile, model.id)
                    onSelectPreset(profile.toPreset(model))
                    leaveEditor()
                }
            },
            onFetchModels = onFetchModels,
        )
        if (confirmDiscard) {
            DiscardChangesDialog(
                canSave = draft.models.isNotEmpty() || saved != null,
                onKeepEditing = { confirmDiscard = false },
                onDiscard = ::leaveEditor,
                onSave = { confirmDiscard = false; editor.requestSave = true },
            )
        }
        return
    }

    val title = if (ownerId == null) R.string.providers_title else R.string.providers_choose_assistant_model
    ProvidersPage(title, ::back, backEnabled = !saving, saveFailed = saveFailed) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                AddProviderButton { editor.open(ProviderProfile(name = "", baseUrl = ""), showModels = false, saved = false) }
            }
            if (saving || saveFailed) item { SaveStatus(saving, saveFailed) }
            items(profiles, key = { it.id }) { profile ->
                ProviderPanel {
                    Text(profile.effectiveName(), style = MaterialTheme.typography.titleLarge)
                    if (profile.effectiveName() != profile.provider.label) {
                        Text(profile.provider.label, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (profile.models.isEmpty()) ProviderHint(R.string.providers_no_saved_model)
                    profile.models.forEach { model ->
                        Surface(
                            onClick = { save { onSelectPreset(profile.toPreset(model)) } },
                            enabled = !saving,
                            shape = MaterialTheme.shapes.medium,
                            color = if (model.id == activePresetId) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerLowest,
                            modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                ModelTitle(model, active = model.id == activePresetId)
                                ModelCapabilityBadgesRow(model)
                            }
                        }
                    }
                    FilledTonalButton(
                        onClick = { editor.open(profile, showModels = profile.models.isNotEmpty(), saved = true) },
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp),
                    ) { Text(stringResource(R.string.providers_manage_service)) }
                    TextButton(
                        onClick = { deletingProfile = profile },
                        enabled = !saving,
                        modifier = Modifier.sizeIn(minHeight = 48.dp),
                    ) { Text(stringResource(R.string.providers_delete_service)) }
                }
            }
        }
    }
    deletingProfile?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingProfile = null },
            title = { Text(stringResource(R.string.providers_delete_service)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.providers_delete_service_hint, target.effectiveName(), target.models.size))
                    if (!hostStorageReady) {
                        ProviderStatus(R.string.provider_host_storage_loading)
                    } else if (hostStorageFailed) {
                        ProviderStatus(R.string.provider_host_storage_failed, error = true)
                    } else {
                        ProviderRevocationImpact(target, devices.values, servers, includePhone = true)
                        if (target.models.any { it.id == activePresetId }) ProviderHint(R.string.provider_host_uses_current_model)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = hostStorageReady && !hostStorageFailed,
                    onClick = {
                        if (!fleet.storageReady.value || fleet.storageFailed.value) return@TextButton
                        deletingProfile = null
                        save { onDeleteProfile(target.id) }
                    },
                    modifier = Modifier.sizeIn(minHeight = 48.dp),
                ) {
                    Text(stringResource(R.string.providers_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingProfile = null }, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.providers_cancel))
                }
            },
        )
    }
}

@Composable
private fun DiscardChangesDialog(canSave: Boolean, onKeepEditing: () -> Unit, onDiscard: () -> Unit, onSave: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeepEditing,
        title = { Text(stringResource(R.string.providers_discard_title)) },
        text = { Text(stringResource(R.string.providers_discard_body)) },
        confirmButton = {
            if (canSave) {
                TextButton(onClick = onSave, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.providers_save_and_leave))
                }
            } else {
                TextButton(onClick = onKeepEditing, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.providers_keep_editing))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDiscard, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                Text(stringResource(R.string.providers_discard), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@Composable
private fun AddProviderButton(onClick: () -> Unit) {
    Button(onClick = onClick, modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)) {
        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
        Text(stringResource(R.string.providers_add_service))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProvidersPage(
    title: Int,
    onBack: () -> Unit,
    backEnabled: Boolean = true,
    saveFailed: Boolean = false,
    bottomBar: (@Composable () -> Unit)? = null,
    snackbarHostState: SnackbarHostState? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    val snackbar = snackbarHostState ?: remember { SnackbarHostState() }
    val saveFailureMessage = stringResource(R.string.providers_save_failed)
    LaunchedEffect(saveFailed) {
        if (saveFailed) snackbar.showSnackbar(saveFailureMessage, duration = SnackbarDuration.Long)
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { bottomBar?.invoke() },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(title)) },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = backEnabled, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.providers_back))
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.widthIn(max = 640.dp).fillMaxWidth()) { content(padding) }
        }
    }
}

@Composable
internal fun ProviderPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun ProviderHeading(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
}

@Composable
internal fun ProviderHint(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SaveStatus(saving: Boolean, saveFailed: Boolean) {
    if (saveFailed) {
        ProviderStatus(R.string.providers_save_failed, error = true)
    } else if (saving) {
        ProviderStatus(R.string.providers_saving)
    }
}

@Composable
internal fun ProviderStatus(text: Int, error: Boolean = false) {
    Surface(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.medium,
        color = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Text(stringResource(text), modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun ModelTitle(model: ProviderModel, active: Boolean) {
    Text(model.effectiveDisplayName(), style = MaterialTheme.typography.titleMedium)
    if (model.effectiveDisplayName() != model.modelId) {
        Text(model.modelId, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (active) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.providers_model_selected), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun ModelEditActions(model: ProviderModel, enabled: Boolean, onEdit: () -> Unit, onRemove: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IconButton(onClick = onEdit, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
            Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.providers_edit_model_named, model.effectiveDisplayName()))
        }
        IconButton(onClick = onRemove, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
            Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.providers_remove_model, model.effectiveDisplayName()))
        }
    }
}
