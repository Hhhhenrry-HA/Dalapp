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

private const val PAGE = 40

internal fun Vps.assistants(after: String? = null) {
    open(if (windows) R.string.pc_assistants else R.string.vps_assistants, {
        intent("contacts") { put("after", after); put("limit", PAGE) }
    }) { result ->
        val contacts = result.jsonArray.map { it.jsonObject }
        SectionCard(stringResource(R.string.vps_add_assistant)) {
            var name by remember(result) { mutableStateOf("") }
            PlainField(stringResource(R.string.vps_name), name) { name = it }
            Action(R.string.vps_create, name.isNotBlank()) {
                val entered = name.trim()
                change {
                    intent("create") { put("name", entered) }
                    name = ""
                }
            }
        }
        if (contacts.isEmpty()) Text(stringResource(R.string.vps_empty))
        contacts.forEach { contact ->
            val target = contact.obj("target")
            SectionCard(contact.string("name"), target.string("assistant").takeLast(8)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.peer_dialog) { dialog(true, contact) }
                    Action(R.string.vps_profile) { profile(contact) }
                    Action(R.string.friend_media) { mediaRules(contact) }
                    Action(R.string.vps_choose_model) { models(target) }
                    Action(R.string.vps_tools) { tools(target) }
                    Action(R.string.vps_spaces) { spaces(target) }
                }
            }
        }
        if (contacts.size == PAGE) Action(R.string.vps_next) {
            assistants(contacts.last().obj("target").string("assistant"))
        }
    }
}

internal fun Vps.profile(contact: JsonObject) {
    val target = contact.obj("target")
    open(R.string.vps_profile, { intent("profile") { put("target", target) } }) { result ->
        val old = result.jsonObject
        var name by remember(old) { mutableStateOf(old.string("name")) }
        var persona by remember(old) { mutableStateOf(old.string("persona")) }
        var style by remember(old) { mutableStateOf(old.string("style")) }
        SectionCard(old.string("name")) {
            PlainField(stringResource(R.string.vps_name), name) { name = it }
            MultilineField(stringResource(R.string.vps_persona), persona) { persona = it }
            MultilineField(stringResource(R.string.vps_style), style) { style = it }
            Action(R.string.ext_save, name.isNotBlank()) {
                val next = buildJsonObject {
                    old.forEach { (key, value) -> put(key, value) }
                    put("name", name.trim()); put("persona", persona); put("style", style)
                }
                change(up = true) {
                    intent("set_profile") { put("target", target); put("profile", next) }
                }
            }
        }
        TextButton(enabled = ready && contact.string("name") == old.string("name"), onClick = {
            confirm(R.string.vps_delete_assistant, R.string.vps_delete_assistant_info, old.string("name")) {
                change(up = true) {
                    intent("delete_contact") {
                        put("target", target); put("name", contact.string("name"))
                        put("history", contact.number("revision"))
                    }
                }
            }
        }) { Text(stringResource(R.string.vps_delete_assistant), color = MaterialTheme.colorScheme.error) }
    }
}

internal suspend fun Vps.chooseRemoteModel(target: JsonObject, view: JsonObject, service: JsonObject, name: String) {
    intent("choose_preset") {
        put("target", target); put("expected", view.number("revision"))
        put("service", service.string("id")); put("service_revision", service.number("revision"))
        put("model", name)
    }
}

private fun Vps.models(target: JsonObject) {
    open(R.string.vps_choose_model, { intent("models") { put("target", target) } }) { result ->
        val view = result.jsonObject
        val current = view["selected"] as? JsonObject
        val available = view.rows("available")
        if (available.isEmpty()) Text(stringResource(R.string.vps_no_models))
        view.rows("faults").forEach { fault ->
            Text(stringResource(R.string.vps_provider_failed, fault.string("service")), color = MaterialTheme.colorScheme.error)
        }
        available.forEach { service ->
            val provider = service.string("id")
            SectionCard(provider) {
                service.rows("models").forEach { model ->
                    val name = model.string("name")
                    val checked = current?.string("service") == provider && current.obj("model").string("name") == name
                    OutlinedButton(enabled = ready && !checked, onClick = {
                        change { chooseRemoteModel(target, view, service, name) }
                    }) { Text(if (checked) stringResource(R.string.vps_selected, name) else name) }
                }
            }
        }
        Menu(R.string.vps_providers) { providers() }
    }
}
