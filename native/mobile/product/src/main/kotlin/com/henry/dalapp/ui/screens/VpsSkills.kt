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

internal fun Vps.skills() {
    open(R.string.vps_skills, { intent("skills") }) { result ->
        val items = result.jsonObject.rows("entries")
        Text(stringResource(R.string.vps_skills_info))
        Action(R.string.vps_add_skill) { skill() }
        if (items.isEmpty()) Text(stringResource(R.string.vps_empty))
        items.forEach { item ->
            val enabled = item.on("enabled")
            val source = item.obj("source")
            SectionCard(item.string("name"), item.string("description")) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(if (enabled) R.string.vps_deactivate else R.string.vps_activate) {
                        change { intent("enable_skill") { put("source", source); put("enabled", !enabled) } }
                    }
                    Action(R.string.vps_edit) { skill(source) }
                    Action(R.string.vps_delete) {
                        confirm(R.string.vps_delete, R.string.vps_delete_skill, item.string("name")) {
                            change { intent("delete_skill") { put("source", source) } }
                        }
                    }
                }
            }
        }
    }
}

private fun Vps.skill(source: JsonObject? = null) {
    open(R.string.vps_skills, {
        if (source == null) buildJsonObject {} else intent("skill") { put("source", source) }
    }) { result ->
        val old = result.jsonObject
        var slug by remember(old) { mutableStateOf(old.text("id")) }
        var name by remember(old) { mutableStateOf(old.text("name")) }
        var description by remember(old) { mutableStateOf(old.text("description")) }
        var body by remember(old) { mutableStateOf(old.text("body")) }
        var enabled by remember(old) { mutableStateOf(old.on("enabled")) }
        SectionCard(stringResource(if (source == null) R.string.vps_add_skill else R.string.vps_edit)) {
            PlainField(stringResource(R.string.vps_name), name) { name = it }
            PlainField(stringResource(R.string.vps_skill_id), slug) { slug = it }
            MultilineField(stringResource(R.string.vps_description), description) { description = it }
            MultilineField(stringResource(R.string.vps_skill_body), body, maxLines = 12) { body = it }
            FilterChip(selected = enabled, onClick = { enabled = !enabled },
                label = { Text(stringResource(R.string.vps_activate)) })
            Action(R.string.ext_save, slug.isNotBlank() && name.isNotBlank() && body.isNotBlank()) {
                val draft = buildJsonObject {
                    put("id", slug.trim()); put("name", name.trim()); put("description", description.trim())
                    put("body", body); put("enabled", enabled)
                }
                change(up = true) {
                    intent("save_skill") {
                        if (source != null) put("source", source)
                        put("draft", draft)
                    }
                }
            }
        }
    }
}
