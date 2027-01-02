package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireModelChoices
import com.henry.dalapp.contract.resident.WireService
import com.henry.dalapp.contract.resident.WireProfile
import com.henry.dalapp.contract.resident.WireContactRow
import com.henry.dalapp.contract.resident.WireTarget
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

private const val PAGE = 40

internal fun Vps.assistants(after: String? = null) {
    open(if (windows) R.string.pc_assistants else R.string.vps_assistants, {
        intent(Command.Contacts(after, PAGE)).jsonArray.map { WireContactRow.read(it) }
    }) { contacts ->
        SectionCard(stringResource(R.string.vps_add_assistant)) {
            var name by remember(contacts) { mutableStateOf("") }
            PlainField(stringResource(R.string.vps_name), name) { name = it }
            Action(R.string.vps_create, name.isNotBlank()) {
                val entered = name.trim()
                change {
                    intent(Command.Create(entered))
                    name = ""
                }
            }
        }
        if (contacts.isEmpty()) Text(stringResource(R.string.vps_empty))
        contacts.forEach { contact ->
            val target = contact.target
            SectionCard(contact.name, contact.target.assistant.takeLast(8)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.peer_dialog) { dialog(true, contact.peer()) }
                    Action(R.string.vps_profile) { profile(contact.target, contact.name, contact.revision) }
                    Action(R.string.friend_media) { mediaRules(contact.peer()) }
                    Action(R.string.vps_choose_model) { models(target) }
                    Action(R.string.vps_tools) { tools(target) }
                    Action(R.string.vps_spaces) { spaces(target) }
                }
            }
        }
        if (contacts.size == PAGE) Action(R.string.vps_next) {
            assistants(contacts.last().target.assistant)
        }
    }
}

internal fun Vps.profile(target: WireTarget, shownName: String, history: Long) {
    open(R.string.vps_profile, { intent(Command.Profile(target)) }) { result ->
        val old = WireProfile.read(result)
        var name by remember(old) { mutableStateOf(old.name) }
        var persona by remember(old) { mutableStateOf(old.persona) }
        var style by remember(old) { mutableStateOf(old.style) }
        SectionCard(old.name) {
            PlainField(stringResource(R.string.vps_name), name) { name = it }
            MultilineField(stringResource(R.string.vps_persona), persona) { persona = it }
            MultilineField(stringResource(R.string.vps_style), style) { style = it }
            Action(R.string.ext_save, name.isNotBlank()) {
                val next = old.copy(name = name.trim(), persona = persona, style = style)
                change(up = true) {
                    intent(Command.SetProfile(target, next))
                }
            }
        }
        TextButton(enabled = ready && shownName == old.name, onClick = {
            confirm(R.string.vps_delete_assistant, R.string.vps_delete_assistant_info, old.name) {
                change(up = true) {
                    intent(Command.DeleteContact(target, shownName, history))
                }
            }
        }) { Text(stringResource(R.string.vps_delete_assistant), color = MaterialTheme.colorScheme.error) }
    }
}

internal suspend fun Vps.chooseRemoteModel(target: WireTarget, view: WireModelChoices, service: WireService, name: String) {
    intent(Command.ChoosePreset(
        target, view.revision, service.id, service.revision, name
    ))
}

private fun Vps.models(target: WireTarget) {
    open(R.string.vps_choose_model, { WireModelChoices.read(intent(Command.Models(target))) }) { view ->
        val current = view.selected
        val available = view.available
        if (available.isEmpty()) Text(stringResource(R.string.vps_no_models))
        view.faults.forEach { fault ->
            Text(stringResource(R.string.vps_provider_failed, fault.service), color = MaterialTheme.colorScheme.error)
        }
        available.forEach { service ->
            val provider = service.id
            SectionCard(provider) {
                service.models.forEach { model ->
                    val name = model.name
                    val checked = current?.service == provider && current.model.name == name
                    OutlinedButton(enabled = ready && !checked, onClick = {
                        change { chooseRemoteModel(target, view, service, name) }
                    }) { Text(if (checked) stringResource(R.string.vps_selected, name) else name) }
                }
            }
        }
        Menu(R.string.vps_providers) { providers() }
    }
}
