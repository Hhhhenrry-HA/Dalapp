package com.henry.dalapp.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.mobile.string
import com.henry.dalapp.storage.ShellState
import com.henry.dalapp.storage.ShellTool
import com.henry.dalapp.storage.shellState
import kotlinx.serialization.json.*

internal val ShellTool.title: Int get() = when (this) {
    ShellTool.RUN -> R.string.tool_shell
    ShellTool.READ -> R.string.command_read
    ShellTool.STOP -> R.string.command_stop
}

// Only Rust's reviewed resource may identify the account. Never consult
// today's account list or use a display name supplied by a tool argument.
internal fun MutableList<Material>.presentShell(tool: ShellTool, args: JsonObject, summary: JsonObject) {
    val service = args.getValue("service")
    val item = summary.getValue("resources").jsonArray.single {
        it.jsonObject["kind"] == JsonPrimitive("command") && it.jsonObject["id"] == service
    }.jsonObject
    val account = item.string("name").checkedLabel()
    require(account.isNotBlank())
    add(Material.Label(tool.title))
    add(Material.Label(R.string.ssh_command_account, account))
    if (tool == ShellTool.RUN) {
        add(Material.Label(R.string.ssh_command_rights))
        add(Material.Label(R.string.tool_detail_command))
        val command = args.getValue("command").jsonPrimitive
        require(command.isString && command.content.isNotBlank() && command.content.destinationLabel())
        plain(command.content)
        args.numberIfPresent("timeout_ms")?.let { add(Material.Label(R.string.tool_shell_timeout, it)) }
    } else {
        add(Material.Label(R.string.command_id))
        plain(args.string("command_id").checkedLabel())
    }
    for ((key, label) in options) args.field(key)?.let {
        add(Material.Label(label))
        plain(it.checkedLabel())
    }
}

private val options = mapOf(
    "stream" to R.string.command_stream,
    "offset" to R.string.command_offset,
    "limit_bytes" to R.string.command_limit,
    "wait_ms" to R.string.command_wait_label,
)

private fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.numberIfPresent(key: String) = (get(key) as? JsonPrimitive)?.longOrNull

@Composable
private fun Field(label: Int, value: String?) {
    if (value != null) Text(
        stringResource(R.string.ssh_command_field, stringResource(label), value),
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun Output(label: Int, text: String?, info: JsonObject? = null) {
    if (text == null && info == null) return
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
    if (text != null) Text(if (text.isEmpty()) stringResource(R.string.tool_none) else text,
        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
    if (info != null) {
        Field(R.string.command_total, info.field("totalBytes"))
        Field(R.string.command_stored, info.field("storedBytes"))
        Field(R.string.command_omitted, info.field("omittedBytes"))
    }
}

@Composable
private fun ShellResult(tool: ShellTool, result: JsonObject) {
    val state = result.shellState()
    val label = when (state) {
        ShellState.RUNNING -> R.string.command_running
        ShellState.EXITED -> R.string.command_exited
        ShellState.STOPPED -> R.string.tool_stopped
        ShellState.TIMED_OUT -> R.string.tool_shell_timed_out
        ShellState.START_FAILED -> R.string.command_start_failed
        ShellState.UNCONFIRMED -> R.string.tool_shell_unconfirmed
        ShellState.NOT_SENT -> R.string.ssh_command_not_sent
        null -> null
    }
    if (label != null) Field(R.string.command_state, stringResource(label))
    Field(R.string.tool_shell_exit_code, result.field("exitCode"))
    if (result["timedOut"] == JsonPrimitive(true) && state != ShellState.TIMED_OUT)
        Text(stringResource(R.string.tool_shell_timed_out))
    if (result["terminationConfirmed"] == JsonPrimitive(true))
        Text(stringResource(R.string.command_termination_confirmed))
    else if (result["terminationConfirmed"] == JsonPrimitive(false) && state == ShellState.STOPPED)
        Text(stringResource(R.string.ssh_command_termination_unknown), color = MaterialTheme.colorScheme.error)
    if (tool == ShellTool.READ || result["outputRead"] == JsonPrimitive(true)) {
        if (result["outputRead"] == JsonPrimitive(false))
            Text(stringResource(R.string.ssh_command_read_failed), color = MaterialTheme.colorScheme.error)
        Field(R.string.command_stream, result.field("stream"))
        Field(R.string.command_offset, result.field("offset"))
        Field(R.string.command_next_offset, result.field("nextOffset"))
        Field(R.string.command_total, result.field("totalBytes"))
        Field(R.string.command_skipped, result.field("skippedBytes"))
        Output(R.string.tool_detail_output, result.field("text"))
    } else {
        Output(R.string.ssh_command_stdout, result.field("stdout"), result["stdoutInfo"] as? JsonObject)
        Output(R.string.ssh_command_stderr, result.field("stderr"), result["stderrInfo"] as? JsonObject)
    }
}

@Composable
internal fun ShellDetails(tool: ShellTool, call: ToolCall, receipt: AgentMessage) {
    // These are the serialized Rust arguments and receipt, not user text.
    val args = remember(call) { Json.parseToJsonElement(call.argumentsJson) as? JsonObject }
    val result = remember(receipt) { Json.parseToJsonElement(receipt.content) as? JsonObject }
    if (args == null || result == null) {
        RawToolData(call, receipt)
        return
    }
    var raw by remember(receipt.id) { mutableStateOf(false) }
    if (raw) RawToolData(call, receipt)
    else SelectionContainer {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val account = result.field("account")
            if (account != null) Text(stringResource(R.string.ssh_command_account, account),
                style = MaterialTheme.typography.titleSmall)
            else Field(R.string.ssh_command_service, args.field("service"))
            Field(R.string.command_id, result.field("command_id") ?: args.field("command_id"))
            result.field("message")?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Field(R.string.tool_detail_error, result.field("error"))
            if (args.field("command") != null || options.keys.any { it in args })
                Text(stringResource(R.string.tool_arguments), style = MaterialTheme.typography.labelMedium)
            Output(R.string.tool_detail_command, args.field("command"))
            args.numberIfPresent("timeout_ms")?.let { Text(stringResource(R.string.tool_shell_timeout, it)) }
            for ((key, label) in options) Field(label, args.field(key))
            Text(stringResource(R.string.tool_result), style = MaterialTheme.typography.labelMedium)
            if (result.containsKey("shortened_at_ms")) Text(receipt.content)
            else ShellResult(tool, result)
        }
    }
    TextButton(onClick = { raw = !raw }) {
        Text(stringResource(if (raw) R.string.tool_formatted else R.string.tool_raw))
    }
}
