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

import androidx.compose.foundation.text.selection.SelectionContainer

private val scopes = mapOf(
    "memory" to R.string.peer_memory,
    "profile" to R.string.peer_profile,
    "skills" to R.string.vps_skills,
    "compression" to R.string.peer_compression,
)

internal fun Vps.syncSettings() {
    open(R.string.peer_sync, { peer("settings") }) { result ->
        val config = result.jsonObject
        SectionCard(stringResource(R.string.peer_auto), stringResource(R.string.peer_scope_tip)) {
            scopes.forEach { (kind, label) ->
                val included = JsonPrimitive(kind) in config.getValue("scope").jsonArray
                val title = stringResource(label)
                Row {
                    Switch(included, { next ->
                        confirm(if (next) R.string.peer_enable else R.string.peer_disable,
                            if (next) R.string.peer_scope_tip else R.string.peer_disable_tip, title) {
                            change { peer("scope") { put("kind", kind); put("enabled", next) } }
                        }
                    }, enabled = ready)
                    Text(title, Modifier.padding(12.dp))
                }
            }
        }
        Menu(R.string.peer_bindings) { sources() }
        Menu(R.string.peer_now) {
            open(R.string.peer_now, { peer("sync") }) { SyncResult(it.jsonObject) }
        }
    }
}

@Composable
internal fun Vps.SyncResult(state: JsonObject) {
    val count = state.number("changed")
    if (count > 0 || page.title == R.string.peer_now) Text(stringResource(R.string.peer_count, count))
    state.rows("conflicts").forEach { item ->
        val kind = item.string("kind")
        val title = if (kind in listOf("profile", "compression")) stringResource(scopes.getValue(kind)) else item.string("name")
        SectionCard(title, stringResource(R.string.peer_conflict)) {
            for (phone in listOf(true, false)) {
                val value = item.getValue(if (phone) "phone" else "server")
                Text(stringResource(if (phone) R.string.peer_phone else remoteLabel),
                    style = MaterialTheme.typography.labelLarge)
                val preview = when {
                    value is JsonNull -> stringResource(R.string.peer_absent)
                    kind == "compression" -> stringResource(R.string.peer_percent, value.jsonObject.number("percent"),
                        value.jsonObject.text("record"))
                    value is JsonObject -> listOf(value.text("description"), value.text("body")).joinToString("\n")
                    else -> value.jsonPrimitive.content
                }
                SelectionContainer { Text(preview) }
                if (phone || kind == "memory") {
                    val label = if (phone) R.string.peer_use_phone else R.string.peer_use_server
                    Action(label) {
                        confirm(label, if (value is JsonNull) R.string.peer_delete_tip else R.string.peer_resolve_tip, title) {
                            change {
                                peer("resolve") {
                                    put("kind", kind); put("version", item.string("version")); put("phone", phone)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun Vps.sources() {
    open(R.string.peer_bindings, {
        val state = peer("sources")
        val targets = people(true)
        buildJsonObject { put("state", state); put("targets", targets) }
    }) { result ->
        val state = result.jsonObject.obj("state")
        val published = state.obj("published")
        val targets = result.jsonObject.rows("targets")
        val publishTip = if (windows) R.string.pc_publish else R.string.peer_publish_tip
        Text(stringResource(publishTip))
        published.forEach { (key, value) ->
            val binding = value.jsonObject
            val name = binding.obj("source").string("name")
            val assistant = targets.find { it["target"] == binding["target"] }
            SectionCard(name, assistant?.summary() ?: stringResource(R.string.peer_published)) {
                Action(R.string.peer_recall) {
                    confirm(R.string.peer_recall, R.string.peer_recall_tip, name) {
                        change { peer("withdraw") { put("key", key); put("seen", binding) } }
                    }
                }
            }
        }
        state.obj("active").filterKeys { it !in published }.forEach { (key, value) ->
            val source = value.jsonObject
            val name = source.string("name")
            val model = source.on("model")
            var target by remember(key) { mutableStateOf<JsonObject?>(null) }
            SectionCard(name, stringResource(if (model) R.string.vps_providers else R.string.peer_pick)) {
                if (!model) targets.forEach { row ->
                    PeerChoice(row.summary(), target == row, ready) { target = row }
                }
                Action(R.string.peer_enable, model || target != null) {
                    confirm(R.string.peer_enable, publishTip, name) {
                        change {
                            peer("publish") {
                                put("key", key); put("seen", source)
                                target?.let { put("target", it.obj("target")) }
                            }
                        }
                    }
                }
            }
        }
    }
}
