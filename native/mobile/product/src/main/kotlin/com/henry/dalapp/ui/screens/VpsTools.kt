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

private enum class Tool(val label: Int, val kind: String, val type: String) {
    Page(R.string.vps_web, "web", "web_fetch"),
    Search(R.string.vps_search, "web", "web_search"),
    Mcp(R.string.vps_mcp, "mcp", "mcp"),
    Library(R.string.vps_retrieval, "retrieval", "retrieval"),
    Command(R.string.vps_command, "command", "command"),
}

internal fun Vps.tools(target: JsonObject) {
    open(R.string.vps_tools, { intent("profile") { put("target", target) } }) { profile ->
        SectionCard(profile.jsonObject.string("name"), stringResource(R.string.vps_tool_info)) {
            Tool.entries.filterNot { windows && it == Tool.Command }.forEach { tool ->
                Menu(tool.label) { toolList(target, tool) }
            }
        }
    }
}

private fun Vps.toolList(target: JsonObject, tool: Tool) {
    open(tool.label, {
        intent("resources") { put("target", target); put("kind", tool.kind); put("query", "") }
    }) { result ->
        Action(R.string.vps_add_tool) { toolEditor(target, tool) }
        val items = result.jsonArray.map { it.jsonObject }.filter {
            tool.kind != "web" || it.string("body").startsWith("host_" + tool.type)
        }
        if (items.isEmpty()) Text(stringResource(R.string.vps_empty))
        items.forEach { item ->
            SectionCard(item.string("name")) {
                if (item.text("owner") == target.string("assistant")) {
                    Action(R.string.vps_replace) { toolEditor(target, tool, item) }
                } else Text(stringResource(R.string.vps_shared_tool))
                Action(R.string.ext_delete) {
                    confirm(R.string.ext_delete, if (windows) R.string.pc_remove_tool else R.string.vps_remove_tool, item.string("name")) {
                        change {
                            call("remove-resource", buildJsonObject {
                                put("id", item.string("id")); put("revision", item.number("revision"))
                            })
                        }
                    }
                }
            }
        }
    }
}

private fun Vps.toolEditor(target: JsonObject, tool: Tool, old: JsonObject? = null) {
    open(tool.label, {
        if (tool == Tool.Command) intent("project_permissions") { put("target", target) } else JsonNull
    }) { result ->
        var name by remember { mutableStateOf(old?.string("name").orEmpty()) }
        var endpoint by remember { mutableStateOf("") }
        var token by remember { mutableStateOf("") }
        var document by remember { mutableStateOf("") }
        var project by remember(result) { mutableStateOf("") }
        var directory by remember { mutableStateOf("") }
        var args by remember { mutableStateOf("") }
        SectionCard(stringResource(if (old == null) R.string.vps_add_tool else R.string.vps_replace)) {
            PlainField(stringResource(R.string.vps_name), name) { name = it }
            when (tool) {
                Tool.Page -> Text(stringResource(R.string.vps_web_info))
                Tool.Library -> MultilineField(stringResource(R.string.vps_document), document, maxLines = 12) { document = it }
                Tool.Command -> {
                    Text(stringResource(R.string.vps_command_info))
                    PlainField(stringResource(R.string.vps_program), endpoint) { endpoint = it }
                    PlainField(stringResource(R.string.vps_directory), directory) { directory = it }
                    MultilineField(stringResource(R.string.vps_args), args) { args = it }
                    Text(stringResource(R.string.vps_spaces))
                    result.jsonArray.forEach { entry ->
                        val item = entry.jsonObject.obj("item")
                        FilterChip(selected = project == item.string("id"), onClick = { project = item.string("id") },
                            label = { Text(item.string("name")) })
                    }
                }
                Tool.Mcp, Tool.Search -> {
                    PlainField(stringResource(R.string.vps_endpoint), endpoint) { endpoint = it }
                    SecretField(stringResource(R.string.vps_key), token) { token = it }
                }
            }
            val complete = when (tool) {
                Tool.Page -> true
                Tool.Library -> document.isNotBlank()
                Tool.Command -> project.isNotEmpty() && directory.isNotBlank() && endpoint.isNotBlank()
                Tool.Mcp -> endpoint.isNotBlank()
                Tool.Search -> endpoint.isNotBlank() && token.isNotBlank()
            }
            Action(R.string.ext_save, name.isNotBlank() && complete) {
                confirm(R.string.ext_save, if (windows) R.string.pc_edit_info else R.string.vps_edit_info, name) {
                    val data = buildJsonObject {
                        if (old != null) {
                            put("id", old.string("id")); put("revision", old.number("revision"))
                        }
                        put("owner", target); putJsonArray("grant") { add(target) }
                        put("kind", tool.kind); put("name", name.trim())
                        putJsonObject("spec") {
                            put("type", tool.type)
                            when (tool) {
                                Tool.Page -> Unit
                                Tool.Library -> putJsonArray("documents") {
                                    addJsonObject { put("source", name.trim()); put("text", document) }
                                }
                                Tool.Command -> {
                                    put("project", project); put("program", endpoint.trim())
                                    put("cwd", directory.trim()); put("timeout_ms", 30000)
                                    putJsonArray("args") { args.lines().filter { it.isNotEmpty() }.forEach { add(it) } }
                                }
                                Tool.Search, Tool.Mcp -> {
                                    put("endpoint", endpoint.trim())
                                    if (token.isNotBlank()) put("credential", token.trim())
                                }
                            }
                        }
                    }
                    change(up = true) { call("configure-resource", data) }
                }
            }
        }
    }
}
