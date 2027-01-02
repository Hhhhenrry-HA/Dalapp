package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireHostAction
import com.henry.dalapp.contract.resident.WireHostTool
import com.henry.dalapp.contract.resident.WireHostToolKind as Tool
import com.henry.dalapp.contract.resident.WireHostToolRow
import com.henry.dalapp.contract.resident.WireProfile
import com.henry.dalapp.contract.resident.WireTarget
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.*
import kotlinx.serialization.json.*

private val Tool.label get() = when (this) {
    Tool.Page -> R.string.vps_web
    Tool.Search -> R.string.vps_search
    Tool.Mcp -> R.string.vps_mcp
    Tool.Library -> R.string.vps_retrieval
    Tool.Command -> R.string.vps_command
}

internal fun Vps.tools(target: WireTarget) {
    open(R.string.vps_tools, { WireProfile.read(intent(Command.Profile(target))) }) { profile ->
        SectionCard(profile.name, stringResource(R.string.vps_tool_info)) {
            availableTools.forEach { tool ->
                Menu(tool.label) { toolList(target, tool) }
            }
        }
    }
}

private fun Vps.toolList(target: WireTarget, tool: Tool) {
    open(tool.label, {
        call(WireHostAction.ListTools(target, tool)).jsonArray.map(WireHostToolRow::read)
    }) { items ->
        Action(R.string.vps_add_tool) { toolEditor(target, tool) }
        if (items.isEmpty()) Text(stringResource(R.string.vps_empty))
        items.forEach { item ->
            SectionCard(item.name) {
                if (item.replaceable) {
                    Action(R.string.vps_replace) { toolEditor(target, tool, item) }
                } else Text(stringResource(R.string.vps_shared_tool))
                Action(R.string.ext_delete) {
                    confirm(R.string.ext_delete, if (windows) R.string.pc_remove_tool else R.string.vps_remove_tool, item.name) {
                        change {
                            call(WireHostAction.RemoveResource(item.id, item.revision))
                        }
                    }
                }
            }
        }
    }
}

private fun Vps.toolEditor(target: WireTarget, tool: Tool, old: WireHostToolRow? = null) {
    open(tool.label, {
        if (tool == Tool.Command) projectPermissions(target, intent(Command.ProjectPermissions(target))) else emptyList()
    }) { result ->
        var name by remember { mutableStateOf(old?.name.orEmpty()) }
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
                    result.forEach { permission ->
                        val id = permission.space.project
                        FilterChip(selected = project == id, onClick = { project = id },
                            label = { Text(permission.name) })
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
                    val spec = when (tool) {
                        Tool.Page -> WireHostTool.Page
                        Tool.Library -> WireHostTool.Library(document)
                        Tool.Command -> WireHostTool.Command(project, endpoint, directory, args)
                        Tool.Search -> WireHostTool.Search(endpoint, token)
                        Tool.Mcp -> WireHostTool.Mcp(endpoint, token)
                    }
                    val edit = WireHostAction.ConfigureResource(target, old?.id,
                        old?.revision, name, spec)
                    change(up = true) { call(edit) }
                }
            }
        }
    }
}
