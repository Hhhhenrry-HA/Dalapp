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
import kotlinx.serialization.json.*

internal fun Vps.skills() {
    open(R.string.vps_skills, { WireSkillLibrary.read(intent(Command.Skills())).entries }) { items ->
        Text(stringResource(R.string.vps_skills_info))
        Action(R.string.vps_add_skill) { skill() }
        if (items.isEmpty()) Text(stringResource(R.string.vps_empty))
        items.forEach { item ->
            val enabled = item.enabled
            val source = item.source
            SectionCard(item.name, item.description) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(if (enabled) R.string.vps_deactivate else R.string.vps_activate) {
                        change { intent(Command.EnableSkill(source, !enabled)) }
                    }
                    Action(R.string.vps_edit) { skill(source) }
                    Action(R.string.vps_delete) {
                        confirm(R.string.vps_delete, R.string.vps_delete_skill, item.name) {
                            change { intent(Command.DeleteSkill(source)) }
                        }
                    }
                }
            }
        }
    }
}

private fun Vps.skill(source: WireSkillSource? = null) {
    open(R.string.vps_skills, {
        source?.let { WireSkill.read(intent(Command.Skill(it))) }
    }) { old ->
        var slug by remember(old) { mutableStateOf(old?.id.orEmpty()) }
        var name by remember(old) { mutableStateOf(old?.name.orEmpty()) }
        var description by remember(old) { mutableStateOf(old?.description.orEmpty()) }
        var body by remember(old) { mutableStateOf(old?.body.orEmpty()) }
        var enabled by remember(old) { mutableStateOf(old?.enabled == true) }
        SectionCard(stringResource(if (source == null) R.string.vps_add_skill else R.string.vps_edit)) {
            PlainField(stringResource(R.string.vps_name), name) { name = it }
            PlainField(stringResource(R.string.vps_skill_id), slug) { slug = it }
            MultilineField(stringResource(R.string.vps_description), description) { description = it }
            MultilineField(stringResource(R.string.vps_skill_body), body, maxLines = 12) { body = it }
            FilterChip(selected = enabled, onClick = { enabled = !enabled },
                label = { Text(stringResource(R.string.vps_activate)) })
            Action(R.string.ext_save, slug.isNotBlank() && name.isNotBlank() && body.isNotBlank()) {
                val draft = WireSkillDraft(slug.trim(), name.trim(), description.trim(), body, enabled)
                change(up = true) { intent(Command.SaveSkill(source, draft)) }
            }
        }
    }
}
