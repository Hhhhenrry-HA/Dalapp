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
import com.henry.dalapp.contract.resident.WireShellHistoryDetails
import com.henry.dalapp.contract.resident.WireShellHistoryOutput
import com.henry.dalapp.contract.resident.WireShellHistoryState
import com.henry.dalapp.contract.resident.WireShellHistoryTermination
import com.henry.dalapp.contract.resident.WireShellOutputInfo
import com.henry.dalapp.contract.resident.WireShellReview

internal fun MutableList<Material>.presentShell(review: WireShellReview) {
    when (review) {
        is WireShellReview.Launch -> {
            add(Material.Label(R.string.tool_shell))
            add(Material.Label(R.string.ssh_command_account, review.account))
            add(Material.Label(R.string.ssh_command_rights))
            add(Material.Label(R.string.tool_detail_command))
            plain(review.command)
            review.timeout_ms?.let { add(Material.Label(R.string.tool_shell_timeout, it.toLong())) }
            review.wait_ms?.let {
                add(Material.Label(R.string.command_wait_label))
                plain(it.toString())
            }
        }
        is WireShellReview.Stop -> {
            add(Material.Label(R.string.command_stop))
            add(Material.Label(R.string.ssh_command_account, review.account))
            add(Material.Label(R.string.command_id))
            plain(review.command_id)
        }
    }
}

@Composable
private fun Field(label: Int, value: Any?) {
    if (value != null) Text(
        stringResource(R.string.ssh_command_field, stringResource(label), value.toString()),
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun Output(label: Int, text: String?, info: WireShellOutputInfo? = null) {
    if (text == null && info == null) return
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
    if (text != null) Text(if (text.isEmpty()) stringResource(R.string.tool_none) else text,
        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
    if (info != null) {
        Field(R.string.command_total, info.total_bytes)
        Field(R.string.command_stored, info.stored_bytes)
        Field(R.string.command_omitted, info.omitted_bytes)
    }
}

@Composable
private fun ShellResult(view: WireShellHistoryDetails) {
    val label = when (view.state) {
        WireShellHistoryState.Running -> R.string.command_running
        WireShellHistoryState.Exited -> R.string.command_exited
        WireShellHistoryState.Stopped -> R.string.tool_stopped
        WireShellHistoryState.TimedOut -> R.string.tool_shell_timed_out
        WireShellHistoryState.StartFailed -> R.string.command_start_failed
        WireShellHistoryState.Unconfirmed -> R.string.tool_shell_unconfirmed
        WireShellHistoryState.NotSent -> R.string.ssh_command_not_sent
        null -> null
    }
    if (label != null) Field(R.string.command_state, stringResource(label))
    Field(R.string.tool_shell_exit_code, view.exit_code)
    if (view.show_timeout) Text(stringResource(R.string.tool_shell_timed_out))
    when (view.termination) {
        WireShellHistoryTermination.Confirmed -> Text(stringResource(R.string.command_termination_confirmed))
        WireShellHistoryTermination.Unknown -> Text(stringResource(R.string.ssh_command_termination_unknown),
            color = MaterialTheme.colorScheme.error)
        null -> Unit
    }
    when (val output = view.output) {
        is WireShellHistoryOutput.Read -> {
            if (output.failed)
                Text(stringResource(R.string.ssh_command_read_failed), color = MaterialTheme.colorScheme.error)
            Field(R.string.command_stream, output.stream)
            Field(R.string.command_offset, output.offset)
            Field(R.string.command_next_offset, output.next_offset)
            Field(R.string.command_total, output.total_bytes)
            Field(R.string.command_skipped, output.skipped_bytes)
            Output(R.string.tool_detail_output, output.text)
        }
        is WireShellHistoryOutput.Streams -> {
            Output(R.string.ssh_command_stdout, output.stdout, output.stdout_info)
            Output(R.string.ssh_command_stderr, output.stderr, output.stderr_info)
        }
    }
}

@Composable
internal fun ShellDetails(call: ToolCall, receipt: AgentMessage, view: WireShellHistoryDetails) {
    var raw by remember(receipt.id) { mutableStateOf(false) }
    if (raw) RawToolData(call, receipt)
    else SelectionContainer {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            view.account?.let { Text(stringResource(R.string.ssh_command_account, it),
                style = MaterialTheme.typography.titleSmall) }
            Field(R.string.ssh_command_service, view.service)
            Field(R.string.command_id, view.command_id)
            view.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Field(R.string.tool_detail_error, view.error)
            if (view.show_arguments)
                Text(stringResource(R.string.tool_arguments), style = MaterialTheme.typography.labelMedium)
            Output(R.string.tool_detail_command, view.command)
            view.timeout_ms?.let { Text(stringResource(R.string.tool_shell_timeout, it)) }
            Field(R.string.command_stream, view.stream)
            Field(R.string.command_offset, view.offset)
            Field(R.string.command_limit, view.limit_bytes)
            Field(R.string.command_wait_label, view.wait_ms)
            Text(stringResource(R.string.tool_result), style = MaterialTheme.typography.labelMedium)
            ShellResult(view)
        }
    }
    TextButton(onClick = { raw = !raw }) {
        Text(stringResource(if (raw) R.string.tool_formatted else R.string.tool_raw))
    }
}
