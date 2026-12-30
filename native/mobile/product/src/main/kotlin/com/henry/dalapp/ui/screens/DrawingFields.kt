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
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@Composable
internal fun drawingControls(
    resident: AndroidResident,
    fields: Map<String, String>,
    endpoint: String,
): JsonObject? {
    var options by remember { mutableStateOf<JsonObject?>(null) }
    var failed by remember { mutableStateOf(false) }
    val workflow = fields["workflow"].orEmpty()
    LaunchedEffect(resident, fields["model"], workflow, endpoint) {
        failed = false
        if (workflow.isNotEmpty()) delay(150)
        try {
            val profile = JsonObject(fields.mapValues { JsonPrimitive(it.value.trim()) })
            options = resident.read {
                tools("drawing_fields") {
                    put("profile", profile)
                    put("endpoint", endpoint)
                }.jsonObject
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failed = true }
    }
    if (failed) Text(stringResource(R.string.ext_error), color = MaterialTheme.colorScheme.error)
    return options
}

@Composable
internal fun DrawingAddress(options: JsonObject) {
    val hint = when {
        "route" in options -> {
            val route = options["route"] as? JsonObject
            if (route == null) stringResource(R.string.draw_address_invalid)
            else stringResource(
                if (route.flag("review")) R.string.draw_address_check else R.string.draw_address_path,
                route.string("path"), route.string("default"),
            )
        }
        "scheduler" in options -> stringResource(R.string.draw_address_novel)
        "workflow" in options -> stringResource(R.string.draw_address_login)
        else -> return
    }
    Text(hint, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun DrawingFields(
    resident: AndroidResident,
    fields: Map<String, String>,
    options: JsonObject,
    draft: () -> JsonObject,
    change: (String, String) -> Unit,
) {
    @Composable
    fun pick(key: String, label: Int, custom: Boolean = false) {
        val choices = options[key]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
        val items = choices.map { it to optionLabel(it, key) }
        val value = fields[key].orEmpty().let { saved ->
            when {
                saved.isEmpty() && "auto" in choices -> "auto"
                saved == "auto" && "" in choices -> ""
                else -> saved
            }
        }
        ChoiceField(stringResource(label), value, items, custom) { change(key, it) }
    }
    if ("main_model" in options) {
        PlainField(stringResource(R.string.ext_main), fields["main_model"].orEmpty()) { change("main_model", it) }
    }
    when {
        options.flag("catalog") -> DrawingModels(resident, fields["model"].orEmpty(), draft) { change("model", it) }
        "model" in options -> pick("model", R.string.ext_model, true)
        "workflow" in options -> WorkflowPicker(fields, options, change)
    }
    if ("bad_graph" in options) Text(stringResource(R.string.draw_bad_graph), color = MaterialTheme.colorScheme.error)
    if ("aspect" in options) pick("aspect", R.string.ext_ratio)
    pick("size", R.string.ext_size, options.flag("custom_size"))
    if ("scheduler" in options) {
        val fixed = "fixed_sampler" in options
        if (fixed) Text(
            stringResource(R.string.draw_fixed, options.number("steps"), optionLabel(options.string("fixed_sampler"))),
            style = MaterialTheme.typography.bodySmall,
        ) else PlainField(stringResource(R.string.ext_steps), fields["steps"].orEmpty()) { change("steps", it) }
        PlainField(stringResource(R.string.ext_cfg), fields["cfg"].orEmpty()) { change("cfg", it) }
        if (!fixed) pick("sampler", R.string.ext_sampler, true)
        pick("scheduler", R.string.ext_scheduler, true)
    }
    if ("quality" in options) pick("quality", R.string.ext_quality)
    if ("background" in options) pick("background", R.string.ext_bg)
    if ("format" in options) pick("format", R.string.ext_format)
}

@Composable
private fun DrawingModels(resident: AndroidResident, model: String, draft: () -> JsonObject, change: (String) -> Unit) {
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
                    val result = resident.previewTool(JsonObject(input + ("models" to JsonPrimitive(true))))
                    if (draft() == input) models = result.json().jsonArray.map { it.jsonPrimitive.content }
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
    fields: Map<String, String>, options: JsonObject, change: (String, String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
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
                change("workflow", source)
                failed = false
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failed = true }
        }
    }
    OutlinedButton(onClick = { launcher.launch(arrayOf("application/json", "text/plain")) }) {
        Text(stringResource(R.string.draw_import))
    }
    if (failed) Text(stringResource(R.string.draw_bad_graph), color = MaterialTheme.colorScheme.error)
    val raw = fields["nodes"].orEmpty()
    val selected = remember(raw) {
        try { Json.parseToJsonElement(raw) as? JsonObject } catch (_: IllegalArgumentException) { null }
    }
    if (selected == null) Text(stringResource(R.string.draw_map_invalid), color = MaterialTheme.colorScheme.error)
    else (options["roles"] as? JsonObject)?.let { roles ->
        for ((role, label) in listOf("positive" to R.string.draw_positive, "negative" to R.string.draw_negative,
            "width" to R.string.draw_width, "height" to R.string.draw_height, "seed" to R.string.draw_seed,
            "save_image" to R.string.draw_save)) {
            val skipLabel = stringResource(R.string.draw_skip)
            val items = buildList<Pair<String,String>> {
                if (role == "negative") add("" to skipLabel)
                roles.getValue(role).jsonArray.forEach { node ->
                    val id = node.jsonObject.string("id")
                    add(id to ("#" + id + " " + node.jsonObject.string("title")))
                }
            }
            val value = when (val id = selected[role]) {
                is JsonObject -> id["node"]?.jsonPrimitive?.contentOrNull
                is JsonPrimitive -> id.contentOrNull
                else -> null
            }.orEmpty()
            key(role) {
                ChoiceField(stringResource(label), value, items, isError = items.none { it.first == value }) { pick ->
                    val map = if (pick.isEmpty()) selected - role else selected + (role to JsonPrimitive(pick))
                    change("nodes", JsonObject(map).toString())
                }
            }
        }
    }
    MultilineField(stringResource(R.string.ext_graph), fields["workflow"].orEmpty(), maxLines = 6) { change("workflow", it) }
    MultilineField(stringResource(R.string.ext_nodes), raw, maxLines = 4) { change("nodes", it) }
}
