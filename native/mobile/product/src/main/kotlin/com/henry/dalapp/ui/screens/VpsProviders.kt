package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*

internal fun Vps.providers() {
    open(R.string.vps_providers, { WireServiceCatalog.read(intent(Command.ProviderCatalog)) }) { catalog ->
        SectionCard(stringResource(R.string.vps_add_provider)) {
            var name by remember { mutableStateOf("") }
            PlainField(stringResource(R.string.vps_name), name) { name = it }
            Action(R.string.vps_setup, name.isNotBlank()) { provider(name.trim()) }
        }
        catalog.services.forEach { service ->
            val name = service.id
            SectionCard(name, service.models.joinToString { it.name }) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.vps_replace) { provider(name) }
                    Action(R.string.ext_delete) {
                        confirm(R.string.ext_delete, if (windows) R.string.pc_remove_service else R.string.vps_provider_remove, name) {
                            change {
                                call(WireHostAction.RemoveService(name, service.revision))
                            }
                        }
                    }
                }
            }
        }
    }
}

private val protocols = mapOf(WireProtocol.ChatCompletions to R.string.vps_chat, WireProtocol.Responses to R.string.vps_responses,
    WireProtocol.Messages to R.string.vps_messages)

private fun Vps.provider(name: String) {
    open(R.string.vps_setup, { WireServiceEntry.read(intent(Command.ServiceDefinition(name))) }) { result ->
        val previous = result.definition
        var address by remember(result) { mutableStateOf("") }
        var token by remember(result) { mutableStateOf("") }
        var protocol by remember(result) { mutableStateOf(protocols.keys.first()) }
        var names by remember(result) {
            mutableStateOf(previous?.models?.joinToString("\n") { it.name }.orEmpty())
        }
        var tools by remember(result) { mutableStateOf(true) }
        var window by remember(result) { mutableStateOf("65536") }
        var reserve by remember(result) { mutableStateOf("2048") }
        val ids = names.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val existing = previous?.models.orEmpty()
        val newModels = ids.any { name -> existing.none { it.name == name } }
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
                    val draft = WireServiceDraft(name, result.revision, protocol,
                        address, token, existing, ids, window.toIntOrNull(), reserve.toIntOrNull(), tools)
                    change(up = true) { call(WireHostAction.ConfigureService(draft)) }
                }
            }
        }
    }
}
