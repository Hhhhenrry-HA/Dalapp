package com.henry.dalapp.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@Composable
internal fun drawingControls(
    resident: AndroidResident,
    profile: WireImageProfile,
    endpoint: String,
): WireDrawingControls? {
    var options by remember { mutableStateOf<WireDrawingControls?>(null) }
    var failed by remember { mutableStateOf(false) }
    val workflow = profile.workflow.orEmpty()
    LaunchedEffect(resident, profile.engine, profile.model, workflow, profile.nodes, endpoint) {
        failed = false
        if (workflow.isNotEmpty()) delay(150)
        try {
            options = resident.read {
                WireDrawingControls.read(tools(WireToolCommand.DrawingFields(profile, endpoint)))
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failed = true }
    }
    if (failed) Text(stringResource(R.string.ext_error), color = MaterialTheme.colorScheme.error)
    return options
}

@Composable
internal fun DrawingAddress(options: WireDrawingControls) {
    val hint = when (val address = options.address) {
        is WireAddressHint.Route -> stringResource(
            if (address.review) R.string.draw_address_check else R.string.draw_address_path,
            address.path, address.default,
        )
        WireAddressHint.Invalid -> stringResource(R.string.draw_address_invalid)
        WireAddressHint.Novel -> stringResource(R.string.draw_address_novel)
        WireAddressHint.Login -> stringResource(R.string.draw_address_login)
        null -> return
    }
    Text(hint, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun DrawingFields(
    resident: AndroidResident,
    profile: WireImageProfile,
    options: WireDrawingControls,
    draft: () -> WireDrawingDraft,
    assign: (String, String) -> Unit,
    change: (WireImageProfile) -> Unit,
) {
    @Composable
    fun pick(key: String, saved: String?, choices: List<String>, label: Int, custom: Boolean = false, set: (String) -> Unit) {
        val items = choices.map { it to optionLabel(it, key) }
        val value = when {
            saved.isNullOrEmpty() && "auto" in choices -> "auto"
            saved == "auto" && "" in choices -> ""
            else -> saved.orEmpty()
        }
        ChoiceField(stringResource(label), value, items, custom) { set(it) }
    }
    if (options.main_model) {
        PlainField(stringResource(R.string.ext_main), profile.main_model.orEmpty()) { change(profile.copy(main_model = it)) }
    }
    val models = options.model
    when {
        options.catalog -> DrawingModels(resident, profile.model, draft) { change(profile.copy(model = it)) }
        models != null -> pick("model", profile.model, models, R.string.ext_model, true) { change(profile.copy(model = it)) }
        options.workflow -> WorkflowPicker(profile, options.assignments, options.roles, assign, change)
    }
    if (options.bad_graph) Text(stringResource(R.string.draw_bad_graph), color = MaterialTheme.colorScheme.error)
    options.aspect?.let { pick("aspect", profile.aspect, it, R.string.ext_ratio) { change(profile.copy(aspect = it)) } }
    pick("size", profile.size, options.size, R.string.ext_size, options.custom_size) { change(profile.copy(size = it)) }
    options.scheduler?.let { scheduler ->
        val fixed = options.fixed
        if (fixed != null) Text(
            stringResource(R.string.draw_fixed, fixed.steps.toLong(), optionLabel(fixed.sampler)),
            style = MaterialTheme.typography.bodySmall,
        ) else PlainField(stringResource(R.string.ext_steps), profile.steps.orEmpty()) { change(profile.copy(steps = it)) }
        PlainField(stringResource(R.string.ext_cfg), profile.cfg.orEmpty()) { change(profile.copy(cfg = it)) }
        if (fixed == null) options.sampler?.let { pick("sampler", profile.sampler, it, R.string.ext_sampler, true) { change(profile.copy(sampler = it)) } }
        pick("scheduler", profile.scheduler, scheduler, R.string.ext_scheduler, true) { change(profile.copy(scheduler = it)) }
    }
    options.quality?.let { pick("quality", profile.quality, it, R.string.ext_quality) { change(profile.copy(quality = it)) } }
    options.background?.let { pick("background", profile.background, it, R.string.ext_bg) { change(profile.copy(background = it)) } }
    options.format?.let { pick("format", profile.format, it, R.string.ext_format) { change(profile.copy(format = it)) } }
}

@Composable
private fun DrawingModels(resident: AndroidResident, model: String, draft: () -> WireDrawingDraft, change: (String) -> Unit) {
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var models by remember { mutableStateOf<List<String>?>(null) }
    val scope = rememberCoroutineScope()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
        PlainField(stringResource(R.string.ext_model), model, Modifier.weight(1f), change)
        if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else TextButton(onClick = {
            failed = false
            loading = true
            val input = draft()
            scope.launch {
                try {
                    val result = resident.previewTool(WireToolPreview.Models(input))
                    if (draft() == input) models = WireDrawingModels.read(result.json()).models
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { if (draft() == input) failed = true }
                finally { loading = false }
            }
        }) { Text(stringResource(R.string.draw_pick)) }
    }
    if (failed) Text(stringResource(R.string.draw_model_error), color = MaterialTheme.colorScheme.error)
    models?.let { choices ->
        ModelPickerDialog(choices, model, { models = null }) { value ->
            change(value)
            models = null
        }
    }
}

@Composable
private fun ModelPickerDialog(models: List<String>, current: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val results = remember(models, query) { models.filter { it.contains(query.trim(), ignoreCase = true) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.draw_model_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Medium)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.draw_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (results.isEmpty()) Text(stringResource(R.string.draw_empty))
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(results, key = { it }) { id ->
                        Text(
                            id,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (id == current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth().clickable { onPick(id) }.padding(vertical = 12.dp),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChoiceField(
    label: String,
    value: String,
    options: List<Pair<String, String>>,
    custom: Boolean = false,
    placeholder: String = stringResource(R.string.draw_pick),
    isError: Boolean = false,
    onChoose: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val known = options.firstOrNull { it.first == value }
    var customMode by remember(options) { mutableStateOf(custom && known == null && value.isNotBlank()) }
    val shown = when {
        customMode -> stringResource(R.string.draw_other)
        known != null -> known.second
        else -> ""
    }
    Column(verticalArrangement = Arrangement.spacedBy(DalappSpacing.Small)) {
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
            OutlinedTextField(
                value = shown,
                onValueChange = {},
                readOnly = true,
                label = { Text(label) },
                placeholder = { Text(placeholder) },
                isError = isError,
                singleLine = true,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            )
            ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (v, text) ->
                    DropdownMenuItem(text = { Text(text) }, onClick = {
                        expanded = false
                        customMode = false
                        onChoose(v)
                    })
                }
                if (custom) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.draw_other)) }, onClick = {
                        expanded = false
                        customMode = true
                    })
                }
            }
        }
        if (customMode && custom) PlainField(label, value) { onChoose(it) }
    }
}

@Composable
private fun optionLabel(raw: String, field: String = ""): String = when (raw) {
    "", "auto" -> stringResource(if (field == "format") R.string.draw_service_format else R.string.draw_auto)
    "nai-diffusion-5-full" -> stringResource(R.string.draw_nai5)
    "nai-diffusion-5-full-medium" -> stringResource(R.string.draw_nai5m)
    "nai-diffusion-5-curated" -> stringResource(R.string.draw_nai5c)
    "nai-diffusion-4-5-full" -> stringResource(R.string.draw_nai45)
    "nai-diffusion-4-5-curated" -> stringResource(R.string.draw_nai45c)
    "nai-diffusion-4-full" -> stringResource(R.string.draw_nai4)
    "nai-diffusion-3" -> stringResource(R.string.draw_nai3)
    "nai-diffusion-furry-3" -> stringResource(R.string.draw_furry3)
    "k_euler_ancestral" -> stringResource(R.string.draw_euler_a)
    "k_euler" -> stringResource(R.string.draw_euler)
    "k_dpmpp_2m" -> stringResource(R.string.draw_dpm_2m)
    "k_dpmpp_2s_ancestral" -> stringResource(R.string.draw_dpm_2s)
    "k_dpmpp_sde" -> stringResource(R.string.draw_dpm_sde)
    "ddim" -> stringResource(R.string.draw_ddim)
    "native" -> stringResource(R.string.draw_native)
    "karras" -> stringResource(R.string.draw_karras)
    "exponential" -> stringResource(R.string.draw_expo)
    "polyexponential" -> stringResource(R.string.draw_poly)
    "png" -> stringResource(R.string.draw_png)
    "jpeg" -> stringResource(R.string.draw_jpeg)
    "webp" -> stringResource(R.string.draw_webp)
    "low" -> stringResource(R.string.draw_low)
    "medium" -> stringResource(R.string.draw_medium)
    "high" -> stringResource(R.string.draw_high)
    "xhigh" -> stringResource(R.string.draw_xhigh)
    "max" -> stringResource(R.string.draw_max)
    "opaque" -> stringResource(R.string.draw_opaque)
    "transparent" -> stringResource(R.string.draw_transparent)
    else -> {
        val width = raw.substringBefore('x', "").toIntOrNull()
        val height = raw.substringAfter('x', "").toIntOrNull()
        if (field == "size" && width != null && height != null) {
            val label = when {
                width == height -> R.string.draw_square
                width > height -> R.string.draw_landscape
                else -> R.string.draw_portrait
            }
            stringResource(label, width, height)
        } else raw
    }
}

@Composable
private fun WorkflowPicker(
    profile: WireImageProfile, selected: Map<String, String>?, roles: Map<String, List<WireWorkflowNode>>?,
    assign: (String, String) -> Unit, change: (WireImageProfile) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(profile)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val source = withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openInputStream(uri)).bufferedReader().use { input ->
                        val out = StringBuilder()
                        val buffer = CharArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            require(out.length + count <= 1_048_576)
                            out.append(buffer, 0, count)
                        }
                        out.toString()
                    }
                }
                change(latest.copy(workflow = source))
                failed = false
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failed = true }
        }
    }
    OutlinedButton(onClick = { launcher.launch(arrayOf("application/json", "text/plain")) }) {
        Text(stringResource(R.string.draw_import))
    }
    if (failed) Text(stringResource(R.string.draw_bad_graph), color = MaterialTheme.colorScheme.error)
    if (selected == null) Text(stringResource(R.string.draw_map_invalid), color = MaterialTheme.colorScheme.error)
    else roles?.let { roles ->
        for ((role, label) in listOf("positive" to R.string.draw_positive, "negative" to R.string.draw_negative,
            "width" to R.string.draw_width, "height" to R.string.draw_height, "seed" to R.string.draw_seed,
            "save_image" to R.string.draw_save)) {
            val skipLabel = stringResource(R.string.draw_skip)
            val items = buildList<Pair<String,String>> {
                if (role == "negative") add("" to skipLabel)
                roles.getValue(role).forEach { node -> add(node.id to ("#" + node.id + " " + node.title)) }
            }
            val value = selected[role].orEmpty()
            key(role) {
                ChoiceField(stringResource(label), value, items, isError = items.none { it.first == value }) { pick ->
                    assign(role, pick)
                }
            }
        }
    }
    MultilineField(stringResource(R.string.ext_graph), profile.workflow.orEmpty(), maxLines = 6) { change(profile.copy(workflow = it)) }
    MultilineField(stringResource(R.string.ext_nodes), profile.nodes.orEmpty(), maxLines = 4) { change(profile.copy(nodes = it)) }
}
