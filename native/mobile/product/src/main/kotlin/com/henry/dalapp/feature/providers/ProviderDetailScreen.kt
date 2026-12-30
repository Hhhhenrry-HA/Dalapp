package com.henry.dalapp.feature.providers

import com.henry.dalapp.R

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.ModelListAuth
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.ui.components.ModelCapabilityBadgesRow
import com.henry.dalapp.ui.components.SecretField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.henry.dalapp.agent.ApiHttpRisk
import java.net.URI

@Composable
internal fun ProviderDetailScreen(
    draft: ProviderProfile,
    showModels: Boolean,
    isSaved: Boolean,
    activePresetId: String?,
    saving: Boolean,
    saveFailed: Boolean,
    dirty: Boolean,
    saveRequested: Boolean,
    onSaveRequestHandled: () -> Unit,
    onChange: (ProviderProfile) -> Unit,
    onBack: () -> Unit,
    onEditConnection: () -> Unit,
    onNext: () -> Unit,
    onSaveOnly: (ProviderProfile) -> Unit,
    onSaveAndUse: ((ProviderProfile, ProviderModel) -> Unit)?,
    onFetchModels: suspend (ProviderProfile) -> Result<List<String>>,
    onSuggest: suspend (List<String>) -> List<ProviderModel>,
) {
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var fetchJob by remember { mutableStateOf<Job?>(null) }
    var fetchNotice by remember { mutableStateOf<Int?>(null) }
    var remoteModels by remember { mutableStateOf<List<String>?>(null) }
    var addingModel by remember { mutableStateOf(false) }
    var editingModel by remember { mutableStateOf<ProviderModel?>(null) }
    var invalidAddress by remember { mutableStateOf(false) }

    fun withValidConnection(onValid: (ProviderProfile) -> Unit) {
        val profile = draft.normalizedConnection()
        invalidAddress = !validServiceAddress(profile.baseUrl)
        if (!invalidAddress) onValid(profile)
    }

    fun saveOnly() = withValidConnection(onSaveOnly)

    LaunchedEffect(saveRequested) {
        if (saveRequested) {
            onSaveRequestHandled()
            saveOnly()
        }
    }

    fun fetch() = withValidConnection { profile ->
        fetchNotice = null
        focus.clearFocus()
        fetchJob?.cancel()
        fetchJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val ids = onFetchModels(profile).getOrThrow().filter(String::isNotBlank).distinct()
                val available = ids.filterNot(draft.models.map { it.modelId }.toSet()::contains)
                when {
                    ids.isEmpty() -> fetchNotice = R.string.providers_fetch_empty
                    available.isEmpty() -> fetchNotice = R.string.providers_fetch_all_added
                    else -> remoteModels = available
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fetchNotice = modelListFailure(e)
            } finally {
                fetchJob = null
            }
        }
        fetchJob?.start()
    }

    fun goBack() {
        fetchJob?.cancel()
        onBack()
    }

    fun changeConnection(profile: ProviderProfile) {
        invalidAddress = false
        fetchNotice = null
        onChange(profile)
    }

    val fetched = remoteModels
    val edited = editingModel
    when {
        fetched != null -> {
            RemoteModelPicker(fetched, onBack = { remoteModels = null }) { ids ->
                onChange(draft.copy(models = draft.models + onSuggest(ids)))
                remoteModels = null
            }
            return
        }
        addingModel -> {
            ManualModelEditor(draft.models.map { it.modelId }.toSet(), onBack = { addingModel = false }) { id, alias ->
                val added = onSuggest(listOf(id)).single().withAlias(alias)
                focus.clearFocus()
                onChange(draft.copy(models = draft.models + added))
                addingModel = false
            }
            return
        }
        edited != null -> {
            ModelMetadataEditor(edited, draft.models.filterNot { it.id == edited.id }.map { it.modelId }.toSet(), onBack = { editingModel = null }) { updated ->
                onChange(draft.copy(models = draft.models.map { if (it.id == updated.id) updated else it }))
                editingModel = null
            }
            return
        }
    }

    val fetching = fetchJob != null
    val snackbar = remember { SnackbarHostState() }
    val removedMessage = stringResource(R.string.providers_model_removed)
    val undoLabel = stringResource(R.string.providers_undo)
    val canSave = !saving && !fetching && if (isSaved) dirty else draft.models.isNotEmpty()
    BackHandler(enabled = showModels && !saving, onBack = ::goBack)
    ProvidersPage(
        title = when {
            !showModels -> R.string.providers_step_connection
            onSaveAndUse == null -> R.string.providers_manage_models
            else -> R.string.providers_step_models
        },
        onBack = ::goBack,
        backEnabled = !saving,
        saveFailed = saveFailed,
        snackbarHostState = snackbar,
        bottomBar = if (showModels) {
            { SaveBar(dirty = dirty && !saving, enabled = canSave, onSave = ::saveOnly) }
        } else null,
    ) { padding ->
        key(showModels) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = padding,
            ) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().providersContentPadding(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SaveStatus(saving, saveFailed)
                        ProviderHint(if (onSaveAndUse == null) R.string.providers_manage_hint else R.string.provider_host_local)
                        if (showModels) {
                            fetchNotice?.let { notice -> ProviderStatus(notice, error = notice != R.string.providers_fetch_all_added) }
                            if (invalidAddress) ProviderStatus(R.string.providers_address_invalid, error = true)
                            if (fetching) ProviderStatus(R.string.providers_fetching)
                            FilledTonalButton(onClick = ::fetch, enabled = !saving && !fetching, modifier = providerActionModifier) {
                                Text(stringResource(if (fetchNotice == null) R.string.providers_fetch else R.string.providers_fetch_retry))
                            }
                            OutlinedButton(onClick = { addingModel = true }, enabled = !saving && !fetching, modifier = providerActionModifier) {
                                Text(stringResource(R.string.providers_add_manual))
                            }
                            TextButton(
                                onClick = { fetchJob?.cancel(); onEditConnection() },
                                enabled = !saving,
                                modifier = providerActionModifier,
                            ) { Text(stringResource(R.string.providers_edit_connection)) }
                            if (draft.models.isEmpty()) ProviderHint(R.string.providers_models_needed)
                            else if (onSaveAndUse != null) ProviderHint(R.string.providers_tap_to_use)
                        } else {
                            ConnectionForm(draft, invalidAddress, enabled = !saving, onChange = ::changeConnection)
                            Button(onClick = { withValidConnection { onNext() } }, enabled = !saving, modifier = providerActionModifier) {
                                Text(stringResource(if (onSaveAndUse == null) R.string.providers_manage_next else R.string.providers_continue))
                            }
                        }
                    }
                }
                if (showModels) {
                    items(draft.models, key = { it.id }) { model ->
                        ModelChoiceCard(
                            model = model,
                            active = model.id == activePresetId,
                            enabled = !saving && !fetching,
                            onUse = if (onSaveAndUse == null) null else ({ withValidConnection { onSaveAndUse(it, model) } }),
                            onEdit = { editingModel = model },
                            onRemove = {
                                val before = draft
                                onChange(draft.copy(models = draft.models.filterNot { it.id == model.id }))
                                scope.launch {
                                    val result = snackbar.showSnackbar(
                                        removedMessage.format(model.effectiveDisplayName()), undoLabel, duration = SnackbarDuration.Short,
                                    )
                                    if (result == SnackbarResult.ActionPerformed) onChange(before)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

internal val providerActionModifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)

/** "Use" is an explicit button so editing or removing can never save and leave by accident. */
@Composable
private fun ModelChoiceCard(
    model: ProviderModel,
    active: Boolean,
    enabled: Boolean,
    onUse: (() -> Unit)?,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val name = model.effectiveDisplayName()
    Surface(
        shape = MaterialTheme.shapes.large,
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.providersContentPadding().fillMaxWidth(),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ModelTitle(model, active)
                ModelCapabilityBadgesRow(model)
            }
            if (onUse != null && !active) {
                FilledTonalButton(
                    onClick = onUse,
                    enabled = enabled,
                    modifier = Modifier.sizeIn(minHeight = 48.dp).semantics {
                        contentDescription = "保存并使用「$name」"
                    },
                ) { Text(stringResource(R.string.providers_use_model)) }
            }
            Box {
                IconButton(onClick = { menu = true }, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.providers_model_actions, name))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.providers_edit_model)) },
                        leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                        onClick = { menu = false; onEdit() },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.providers_remove), color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
                        onClick = { menu = false; onRemove() },
                    )
                }
            }
        }
    }
}

@Composable
private fun SaveBar(dirty: Boolean, enabled: Boolean, onSave: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 3.dp) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                if (dirty) stringResource(R.string.providers_unsaved) else "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = onSave, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 112.dp, minHeight = 48.dp)) {
                Text(stringResource(R.string.providers_save))
            }
        }
    }
}

@Composable
private fun ConnectionForm(
    draft: ProviderProfile,
    invalidAddress: Boolean,
    enabled: Boolean,
    onChange: (ProviderProfile) -> Unit,
) {
    val focus = LocalFocusManager.current
    var showTypes by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { focus.clearFocus(); showTypes = true },
            enabled = enabled,
            modifier = providerActionModifier,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.providers_type), style = MaterialTheme.typography.labelMedium)
                Text(draft.provider.label, style = MaterialTheme.typography.bodyLarge)
            }
            Icon(Icons.Rounded.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded = showTypes, onDismissRequest = { showTypes = false }) {
            ProviderType.entries.forEach { candidate ->
                DropdownMenuItem(
                    text = { Text(candidate.label) },
                    onClick = {
                        if (candidate != draft.provider) {
                            val address = draft.baseUrl.takeUnless { it.trim() == draft.provider.defaultBaseUrl }.orEmpty()
                            onChange(draft.copy(provider = candidate, baseUrl = address, modelListAuth = defaultListAuth(candidate, address)))
                        }
                        showTypes = false
                    },
                    trailingIcon = if (candidate == draft.provider) {
                        { Icon(Icons.Rounded.Check, contentDescription = stringResource(R.string.providers_model_selected)) }
                    } else null,
                    modifier = Modifier.sizeIn(minHeight = 48.dp),
                )
            }
        }
    }
    OutlinedTextField(
        value = draft.baseUrl,
        onValueChange = { address ->
            val auth = if (defaultListAuth(draft.provider, draft.baseUrl) == draft.modelListAuth) {
                defaultListAuth(draft.provider, address)
            } else draft.modelListAuth
            onChange(draft.copy(baseUrl = address, modelListAuth = auth))
        },
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        label = { Text(stringResource(R.string.providers_address)) },
        placeholder = { Text(draft.provider.defaultBaseUrl) },
        supportingText = { Text(stringResource(if (invalidAddress) R.string.providers_address_invalid else R.string.providers_address_hint)) },
        isError = invalidAddress,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
    if (!invalidAddress) {
        val warning = when (ApiHttpRisk.of(draft.baseUrl)) {
            ApiHttpRisk.NETWORK -> R.string.providers_http_network
            ApiHttpRisk.LOOPBACK -> R.string.providers_http_loopback
            null -> null
        }
        if (warning != null) Text(stringResource(warning), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    SecretField(label = stringResource(R.string.providers_key), value = draft.apiKey, onChange = { if (enabled) onChange(draft.copy(apiKey = it)) })
    OutlinedTextField(
        value = draft.name,
        onValueChange = { onChange(draft.copy(name = it)) },
        enabled = enabled,
        label = { Text(stringResource(R.string.providers_name)) },
        modifier = Modifier.fillMaxWidth(),
    )
    draft.provider.nativeModelListAuthLabel?.let { nativeLabel ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ProviderHint(R.string.providers_list_auth)
            for ((value, label) in listOf(
                ModelListAuth.BEARER to stringResource(R.string.providers_list_auth_bearer),
                ModelListAuth.NATIVE to stringResource(R.string.providers_list_auth_native, nativeLabel),
            )) {
                if (value == draft.modelListAuth) {
                    FilledTonalButton(onClick = { onChange(draft.copy(modelListAuth = value)) }, enabled = enabled, modifier = providerActionModifier) {
                        Icon(Icons.Rounded.Check, contentDescription = stringResource(R.string.providers_model_selected))
                        Text(label)
                    }
                } else {
                    OutlinedButton(onClick = { onChange(draft.copy(modelListAuth = value)) }, enabled = enabled, modifier = providerActionModifier) {
                        Text(label)
                    }
                }
            }
        }
    }
}

private fun ProviderProfile.normalizedConnection() = copy(
    name = name.trim(),
    baseUrl = baseUrl.trim().ifBlank { provider.defaultBaseUrl },
    apiKey = apiKey.trim(),
)

private fun validServiceAddress(address: String): Boolean {
    val uri = try {
        URI(address)
    } catch (_: java.net.URISyntaxException) {
        return false
    }
    return uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrEmpty() && uri.userInfo == null &&
        (uri.port == -1 || uri.port in 1..65_535)
}

private fun defaultListAuth(provider: ProviderType, address: String): ModelListAuth =
    if (provider != ProviderType.GOOGLE_VERTEX && provider.nativeModelListAuthLabel != null &&
        address.trim().trimEnd('/').let { it.isEmpty() || it == provider.defaultBaseUrl }
    ) ModelListAuth.NATIVE else ModelListAuth.BEARER

private fun modelListFailure(error: Exception): Int = when (error) {
    is java.net.SocketTimeoutException -> R.string.providers_fetch_timeout
    is javax.net.ssl.SSLException -> R.string.providers_fetch_tls
    is java.io.IOException -> R.string.providers_fetch_offline
    else -> R.string.providers_fetch_failed
}
