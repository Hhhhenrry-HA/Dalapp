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
import androidx.lifecycle.viewmodel.compose.viewModel
import com.henry.dalapp.agent.ModelPreset
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.ui.components.ModelCapabilityBadgesRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Holds unsaved connection details in memory across rotation, never in saved instance state. */
internal class ProviderEditorState : ViewModel() {
    var draft by mutableStateOf<ProviderProfile?>(null)
    var showModels by mutableStateOf(false)

    fun open(profile: ProviderProfile, showModels: Boolean) {
        draft = profile
        this.showModels = showModels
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
) {
    val editor: ProviderEditorState = viewModel()
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var deletingProfile by remember { mutableStateOf<ProviderProfile?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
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

    fun back() {
        if (saving) return
        saveFailed = false
        if (draft == null) {
            onBack()
        } else if (editor.showModels) {
            focus.clearFocus()
            editor.showModels = false
        } else {
            editor.draft = null
        }
    }

    // The app's navigation callback runs only after the profile is saved and the model is selected.
    BackHandler(enabled = draft != null || saving, onBack = ::back)
    if (draft != null) {
        val saved = profiles.any { it.id == draft.id }
        ProviderDetailScreen(
            draft = draft,
            showModels = editor.showModels,
            isSaved = saved,
            activePresetId = activePresetId,
            saving = saving,
            saveFailed = saveFailed,
            onChange = { editor.draft = it; saveFailed = false },
            onBack = ::back,
            onNext = { focus.clearFocus(); editor.showModels = true },
            onSaveOnly = { profile ->
                save {
                    onSaveProfile(profile, null)
                    editor.draft = null
                }
            },
            onSaveAndUse = { profile, model ->
                save {
                    onSaveProfile(profile, model.id)
                    onSelectPreset(profile.toPreset(model))
                    editor.draft = null
                }
            },
            onFetchModels = onFetchModels,
        )
        return
    }

    ProvidersPage(R.string.providers_title, ::back, backEnabled = !saving, saveFailed = saveFailed) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (profiles.isEmpty()) {
                item {
                    ProviderPanel {
                        ProviderHeading(R.string.providers_empty_title)
                        ProviderHint(R.string.providers_empty_hint)
                        AddProviderButton { editor.open(ProviderProfile(name = "", baseUrl = ""), showModels = false) }
                    }
                }
            } else {
                item {
                    ProviderHint(R.string.providers_list_hint)
                }
                item {
                    AddProviderButton { editor.open(ProviderProfile(name = "", baseUrl = ""), showModels = false) }
                }
            }
            if (saving || saveFailed) item { SaveStatus(saving, saveFailed) }
            items(profiles, key = { it.id }) { profile ->
                ProviderPanel {
                    Text(profile.effectiveName(), style = MaterialTheme.typography.titleLarge)
                    Text(profile.provider.label, style = MaterialTheme.typography.bodyMedium)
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
                                ProviderHint(R.string.providers_use_and_chat)
                            }
                        }
                    }
                    FilledTonalButton(
                        onClick = { editor.open(profile, showModels = profile.models.isNotEmpty()) },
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
            text = { Text(stringResource(R.string.providers_delete_service_hint, target.effectiveName(), target.models.size)) },
            confirmButton = {
                TextButton(
                    onClick = {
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
    content: @Composable (PaddingValues) -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    val saveFailureMessage = stringResource(R.string.providers_save_failed)
    LaunchedEffect(saveFailed) {
        if (saveFailed) snackbar.showSnackbar(saveFailureMessage, duration = SnackbarDuration.Long)
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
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
