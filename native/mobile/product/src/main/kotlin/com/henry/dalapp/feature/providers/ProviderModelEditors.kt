package com.henry.dalapp.feature.providers

import com.henry.dalapp.R

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.henry.dalapp.agent.DEFAULT_MODEL_CONTEXT_LENGTH
import com.henry.dalapp.agent.DEFAULT_MODEL_MAX_OUTPUT_TOKENS
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.ui.components.DalappSwitchRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun Modifier.providersContentPadding() = padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 4.dp)

private class ModelAddition(private val scope: CoroutineScope) {
    private var pending by mutableStateOf<Job?>(null)
    val busy get() = pending != null
    var failed by mutableStateOf(false)
        private set

    fun submit(add: suspend () -> Unit) {
        if (busy) return
        failed = false
        pending = scope.launch(start = CoroutineStart.LAZY) {
            try {
                add()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                pending = null
            }
        }
        pending?.start()
    }

    fun cancel() { pending?.cancel() }
}

@Composable
private fun rememberAddition(): ModelAddition {
    val scope = rememberCoroutineScope()
    return remember(scope) { ModelAddition(scope) }
}

@Composable
internal fun RemoteModelPicker(models: List<String>, onBack: () -> Unit, onAdd: suspend (List<String>) -> Unit) {
    val focus = LocalFocusManager.current
    val addition = rememberAddition()
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val results = remember(models, query) {
        val term = query.trim()
        models.filter { it.contains(term, ignoreCase = true) }
    }
    val allSelected = results.isNotEmpty() && results.all(selected::contains)

    fun leave() { addition.cancel(); onBack() }
    BackHandler(onBack = ::leave)
    ProvidersPage(R.string.providers_pick_model, ::leave) { padding ->
        Column(Modifier.fillMaxSize().padding(padding), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                item {
                    Column(Modifier.fillMaxWidth().providersContentPadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = query,
                            enabled = !addition.busy,
                            onValueChange = { query = it },
                            label = { Text(stringResource(R.string.providers_search_models)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (results.isEmpty()) {
                            ProviderHint(R.string.providers_no_matches)
                        } else {
                            TextButton(
                                onClick = { selected = if (allSelected) selected - results.toSet() else selected + results },
                                enabled = !addition.busy,
                                modifier = providerActionModifier,
                            ) {
                                Text(stringResource(if (allSelected) R.string.providers_pick_none else R.string.providers_pick_all))
                            }
                        }
                    }
                }
                items(results, key = { it }) { name ->
                    val checked = name in selected
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        shape = MaterialTheme.shapes.medium,
                        color = if (checked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .sizeIn(minHeight = 48.dp)
                                .clip(MaterialTheme.shapes.medium)
                                .toggleable(checked, enabled = !addition.busy, role = Role.Checkbox) { select ->
                                    selected = if (select) selected + name else selected - name
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Checkbox(checked, onCheckedChange = null)
                            Text(name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
            if (addition.failed) ProviderStatus(R.string.providers_add_failed, error = true)
            if (selected.isNotEmpty()) {
                Button(
                    onClick = {
                        focus.clearFocus()
                        val ids = models.filter(selected::contains)
                        addition.submit { onAdd(ids) }
                    },
                    enabled = !addition.busy,
                    modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp).then(providerActionModifier),
                ) {
                    Text(stringResource(R.string.providers_add_picked, selected.size))
                }
            }
        }
    }
}

@Composable
internal fun ManualModelEditor(existingIds: Set<String>, onBack: () -> Unit, onAdd: suspend (String, String) -> Unit) {
    val addition = rememberAddition()
    var id by remember { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }
    val cleanId = id.trim()
    val duplicate = cleanId in existingIds

    ModelEditorPage(R.string.providers_add_manual, onBack, dirty = id.isNotBlank() || alias.isNotBlank(), onLeave = addition::cancel) {
        ModelIdentityFields(id, { id = it }, alias, { alias = it }, duplicate, enabled = !addition.busy)
        if (addition.failed) ProviderStatus(R.string.providers_add_failed, error = true)
        Button(
            onClick = { addition.submit { onAdd(cleanId, alias) } },
            enabled = !addition.busy && cleanId.isNotEmpty() && !duplicate,
            modifier = providerActionModifier,
        ) {
            Text(stringResource(R.string.providers_add_model))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelMetadataEditor(initial: ProviderModel, existingIds: Set<String>, onBack: () -> Unit, onSave: (ProviderModel) -> Unit) {
    var model by remember(initial.id) { mutableStateOf(initial) }
    var contextText by remember(initial.id) { mutableStateOf(initial.contextLength.toString()) }
    var outputText by remember(initial.id) { mutableStateOf(initial.maxOutputTokens.toString()) }
    var temperatureText by remember(initial.id) { mutableStateOf(initial.temperature?.toString().orEmpty()) }
    val cleanId = model.modelId.trim()
    val duplicate = cleanId in existingIds

    val dirty = model != initial || contextText != initial.contextLength.toString() ||
        outputText != initial.maxOutputTokens.toString() || temperatureText != initial.temperature?.toString().orEmpty()
    ModelEditorPage(R.string.providers_edit_model, onBack, dirty) {
        ModelIdentityFields(
            id = model.modelId,
            onIdChange = { model = model.copy(modelId = it) },
            alias = model.displayName,
            onAliasChange = { model = model.copy(displayName = it) },
            duplicate = duplicate,
        )
        ModelNumberField(R.string.providers_context, contextText, { contextText = it.filter(Char::isDigit) })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((label, value) in listOf("64K" to 64_000, "128K" to 128_000, "256K" to 256_000, "512K" to 512_000, "1M" to 1_000_000)) {
                FilterChip(
                    selected = contextText.toIntOrNull() == value,
                    onClick = { contextText = value.toString() },
                    label = { Text(label) },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                )
            }
        }
        ModelNumberField(R.string.providers_output, outputText, { outputText = it.filter(Char::isDigit) })
        ModelNumberField(R.string.providers_temperature, temperatureText, { temperatureText = it }, KeyboardType.Decimal)
        ProviderHint(R.string.providers_capabilities_inferred)
        ProviderPanel {
            CapabilityRow(R.string.providers_vision, R.string.providers_vision_help, model.supportsVision) {
                model = model.copy(supportsVision = it)
            }
            CapabilityRow(R.string.providers_reasoning, R.string.providers_reasoning_help, model.supportsReasoning) {
                model = model.copy(supportsReasoning = it)
            }
            CapabilityRow(R.string.providers_tools, R.string.providers_tools_help, model.supportsTools) {
                model = model.copy(supportsTools = it)
            }
        }
        if (model.supportsReasoning) {
            ProviderHint(R.string.providers_reasoning_level)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (level in ReasoningLevel.entries) {
                    FilterChip(
                        selected = model.reasoningLevel == level,
                        onClick = { model = model.copy(reasoningLevel = level) },
                        label = { Text(level.labelZh) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    )
                }
            }
        }
        Button(
            onClick = {
                onSave(model.copy(
                    modelId = cleanId,
                    contextLength = contextText.toIntOrNull()?.coerceAtLeast(4_096) ?: DEFAULT_MODEL_CONTEXT_LENGTH,
                    maxOutputTokens = outputText.toIntOrNull()?.coerceAtLeast(256) ?: DEFAULT_MODEL_MAX_OUTPUT_TOKENS,
                    temperature = temperatureText.trim().toDoubleOrNull(),
                    reasoningLevel = if (model.supportsReasoning) model.reasoningLevel else ReasoningLevel.OFF,
                ).withAlias(model.displayName))
            },
            enabled = cleanId.isNotEmpty() && !duplicate,
            modifier = providerActionModifier,
        ) { Text(stringResource(R.string.providers_confirm)) }
    }
}

@Composable
private fun ModelEditorPage(title: Int, onBack: () -> Unit, dirty: Boolean, onLeave: () -> Unit = {}, content: @Composable () -> Unit) {
    val focus = LocalFocusManager.current
    var confirm by remember { mutableStateOf(false) }
    fun leave() {
        onLeave()
        focus.clearFocus()
        if (dirty) confirm = true else onBack()
    }
    BackHandler(onBack = ::leave)
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.providers_discard_title)) },
            text = { Text(stringResource(R.string.providers_discard_model_body)) },
            confirmButton = {
                TextButton(onClick = { confirm = false }, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.providers_keep_editing))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false; onBack() }, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.providers_discard), color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }
    ProvidersPage(title, onBack = ::leave) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun ModelIdentityFields(
    id: String,
    onIdChange: (String) -> Unit,
    alias: String,
    onAliasChange: (String) -> Unit,
    duplicate: Boolean,
    enabled: Boolean = true,
) {
    OutlinedTextField(
        value = id,
        enabled = enabled,
        onValueChange = onIdChange,
        label = { Text(stringResource(R.string.providers_model_id)) },
        supportingText = { Text(stringResource(if (duplicate) R.string.providers_model_duplicate else R.string.providers_model_id_hint)) },
        isError = duplicate,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = alias,
        enabled = enabled,
        onValueChange = onAliasChange,
        label = { Text(stringResource(R.string.providers_model_alias)) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ModelNumberField(label: Int, value: String, onChange: (String) -> Unit, keyboard: KeyboardType = KeyboardType.Number) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun CapabilityRow(title: Int, help: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    DalappSwitchRow(title = stringResource(title), subtitle = stringResource(help), checked = checked, onCheckedChange = onChange)
}

internal fun ProviderModel.withAlias(alias: String) = copy(displayName = alias.trim().ifEmpty { modelId })
