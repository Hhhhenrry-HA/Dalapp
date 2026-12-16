package com.henry.dalapp.feature.providers

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.ModelCapabilitiesInference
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
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.SSLException

@Composable
internal fun ProviderDetailScreen(
    draft: ProviderProfile,
    showModels: Boolean,
    isSaved: Boolean,
    activePresetId: String?,
    saving: Boolean,
    saveFailed: Boolean,
    onChange: (ProviderProfile) -> Unit,
    onBack: () -> Unit,
    onNext: () -> Unit,
    onSaveOnly: (ProviderProfile) -> Unit,
    onSaveAndUse: (ProviderProfile, ProviderModel) -> Unit,
    onFetchModels: suspend (ProviderProfile) -> Result<List<String>>,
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
                onChange(draft.copy(models = draft.models + ids.map { ModelCapabilitiesInference.inferProviderModel(it) }))
                remoteModels = null
            }
            return
        }
        addingModel -> {
            ManualModelEditor(draft.models.map { it.modelId }.toSet(), onBack = { addingModel = false }) { added ->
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
    BackHandler(enabled = showModels && !saving, onBack = ::goBack)
    ProvidersPage(
        title = if (showModels) R.string.providers_step_models else R.string.providers_step_connection,
        onBack = ::goBack,
        backEnabled = !saving,
        saveFailed = saveFailed,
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
                        if (showModels) {
                            ProviderHint(R.string.providers_models_hint)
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
                                onClick = { fetchJob?.cancel(); onBack() },
                                enabled = !saving,
                                modifier = providerActionModifier,
                            ) { Text(stringResource(R.string.providers_edit_connection)) }
                            ProviderHint(if (draft.models.isEmpty()) R.string.providers_models_needed else R.string.providers_models_ready)
                        } else {
                            ConnectionForm(draft, invalidAddress, enabled = !saving, onChange = ::changeConnection)
                            Button(onClick = { withValidConnection { onNext() } }, enabled = !saving, modifier = providerActionModifier) {
                                Text(stringResource(R.string.providers_continue))
                            }
                        }
                    }
                }
                if (showModels) {
                    items(draft.models, key = { it.id }) { model ->
                        Column(Modifier.providersContentPadding()) {
                            ProviderPanel {
                                ModelTitle(model, active = model.id == activePresetId)
                                ModelCapabilityBadgesRow(model)
                                Button(
                                    onClick = { withValidConnection { onSaveAndUse(it, model) } },
                                    enabled = !saving && !fetching,
                                    modifier = providerActionModifier,
                                ) { Text(stringResource(R.string.providers_save_and_chat)) }
                                ModelEditActions(
                                    model = model,
                                    enabled = !saving && !fetching,
                                    onEdit = { editingModel = model },
                                    onRemove = { onChange(draft.copy(models = draft.models.filterNot { it.id == model.id })) },
                                )
                            }
                        }
                    }
                }
                if (isSaved) {
                    item {
                        Column(Modifier.providersContentPadding()) {
                            TextButton(onClick = ::saveOnly, enabled = !saving && !fetching, modifier = providerActionModifier) {
                                Text(stringResource(R.string.providers_save_only))
                            }
                        }
                    }
                }
            }
        }
    }
}

internal val providerActionModifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)

@Composable
private fun ConnectionForm(
    draft: ProviderProfile,
    invalidAddress: Boolean,
    enabled: Boolean,
    onChange: (ProviderProfile) -> Unit,
) {
    val focus = LocalFocusManager.current
    var showTypes by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }

    ProviderHint(R.string.providers_connection_hint)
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
    ProviderHint(R.string.providers_type_hint)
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
    SecretField(label = stringResource(R.string.providers_key), value = draft.apiKey, onChange = { if (enabled) onChange(draft.copy(apiKey = it)) })
    Column(Modifier.fillMaxWidth().animateContentSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { advanced = !advanced }, enabled = enabled, modifier = providerActionModifier) {
            Text(stringResource(if (advanced) R.string.providers_hide_advanced else R.string.providers_show_advanced))
        }
        if (advanced) {
            OutlinedTextField(
                value = draft.name,
                onValueChange = { onChange(draft.copy(name = it)) },
                enabled = enabled,
                label = { Text(stringResource(R.string.providers_name)) },
                modifier = Modifier.fillMaxWidth(),
            )
            draft.provider.nativeModelListAuthLabel?.let { nativeLabel ->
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
    is SocketTimeoutException -> R.string.providers_fetch_timeout
    is UnknownHostException, is ConnectException, is NoRouteToHostException -> R.string.providers_fetch_offline
    is SSLException -> R.string.providers_fetch_tls
    else -> R.string.providers_fetch_failed
}
