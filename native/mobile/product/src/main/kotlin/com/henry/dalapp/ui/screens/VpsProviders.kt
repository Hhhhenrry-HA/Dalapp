package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

internal fun Vps.providers() {
    open(R.string.vps_providers, { intent("provider_catalog") }) { catalog ->
        SectionCard(stringResource(R.string.vps_add_provider)) {
            var name by remember { mutableStateOf("") }
            PlainField(stringResource(R.string.vps_name), name) { name = it }
            Action(R.string.vps_setup, name.isNotBlank()) { provider(name.trim()) }
        }
        catalog.jsonObject.rows("services").forEach { service ->
            val name = service.string("id")
            SectionCard(name, service.rows("models").joinToString { it.string("name") }) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.vps_replace) { provider(name) }
                    Action(R.string.ext_delete) {
                        confirm(R.string.ext_delete, if (windows) R.string.pc_remove_service else R.string.vps_provider_remove, name) {
                            change {
                                call("remove-service", buildJsonObject {
                                    put("service", name); put("revision", service.number("revision"))
                                })
                            }
                        }
                    }
                }
            }
        }
    }
}

private val protocols = mapOf("chat_completions" to R.string.vps_chat, "responses" to R.string.vps_responses,
    "messages" to R.string.vps_messages)

private fun Vps.provider(name: String) {
    open(R.string.vps_setup, { intent("service_definition") { put("service", name) } }) { result ->
        val previous = result.jsonObject["definition"] as? JsonObject
        var address by remember(result) { mutableStateOf("") }
        var token by remember(result) { mutableStateOf("") }
        var protocol by remember(result) { mutableStateOf(protocols.keys.first()) }
        var names by remember(result) {
            mutableStateOf(previous?.rows("models")?.joinToString("\n") { it.string("name") }.orEmpty())
        }
        var tools by remember(result) { mutableStateOf(true) }
        var window by remember(result) { mutableStateOf("65536") }
        var reserve by remember(result) { mutableStateOf("2048") }
        val ids = names.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val existing = previous?.rows("models").orEmpty().associateBy { it.string("name") }
        val newModels = ids.any { it !in existing }
        SectionCard(name, stringResource(if (previous == null) R.string.vps_provider_info else R.string.vps_replace_info)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                protocols.forEach { (key, label) ->
                    FilterChip(selected = protocol == key, onClick = { protocol = key },
                        label = { Text(stringResource(label)) })
                }
            }
            PlainField(stringResource(R.string.vps_address), address) { address = it }
            SecretField(stringResource(R.string.vps_key), token) { token = it }
            MultilineField(stringResource(R.string.vps_model_names), names) { names = it }
            if (newModels) {
                PlainField(stringResource(R.string.vps_window), window) { window = it }
                PlainField(stringResource(R.string.vps_reserve), reserve) { reserve = it }
                FilterChip(selected = tools, onClick = { tools = !tools }, label = { Text(stringResource(R.string.vps_tool_support)) })
            }
            Action(R.string.ext_save, address.isNotBlank() && ids.isNotEmpty() &&
                (!newModels || (window.toIntOrNull() ?: 0) > (reserve.toIntOrNull() ?: Int.MAX_VALUE))) {
                confirm(R.string.ext_save, if (windows) R.string.pc_edit_info else R.string.vps_edit_info, name) {
                    val data = buildJsonObject {
                        put("service", name)
                        put("revision", result.jsonObject.number("revision") + 1)
                        put("address", address.trim()); put("credential", token.trim())
                        put("protocol", protocol)
                        putJsonArray("models") {
                            ids.forEach { model ->
                                add(existing[model] ?: buildJsonObject {
                                    put("name", model); put("tools", tools); put("reasoning", false)
                                    put("token_budget", true)
                                    put("window", window.toInt()); put("reserve", reserve.toInt())
                                })
                            }
                        }
                    }
                    change(up = true) { call("configure-service", data) }
                }
            }
        }
    }
}
