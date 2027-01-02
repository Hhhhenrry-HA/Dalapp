package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.contract.resident.WirePcAction
import com.henry.dalapp.contract.web.Approval
import com.henry.dalapp.contract.web.TaskAccess
import com.henry.dalapp.contract.web.ReviewField
import com.henry.dalapp.contract.web.ApprovalDetail
import com.henry.dalapp.contract.web.DecideInput
import com.henry.dalapp.contract.web.StopInput
import com.henry.dalapp.R
import com.henry.dalapp.ui.components.SectionCard
import kotlinx.serialization.json.*

internal fun Vps.computerApprovals(assistant: String? = null) {
    open(R.string.pc_approvals, {
        val contacts = people(true).associateBy { it.target.assistant }
        contacts to Json.decodeFromJsonElement<List<Approval>>(computer(WirePcAction.Approvals))
    }) { (contacts, approvals) ->
        val pending = approvals.filter { assistant == null || it.assistant == assistant }
        if (pending.isEmpty()) Text(stringResource(R.string.pc_no_approvals))
        pending.forEach { approval ->
            val name = contacts[approval.assistant]?.summary() ?: return@forEach
            SectionCard(name) {
                if (approval.detail.unavailable == true) Text(stringResource(R.string.pc_unavailable))
                else {
                    OperationDetails(approval.detail) { contacts[it]?.summary() }
                    if (!approval.inline) Text(stringResource(R.string.pc_details_desktop))
                }
                fun decide(allow: Boolean) = change {
                    computer(WirePcAction.Decide(DecideInput(approval.assistant, approval.run, approval.operation,
                        approval.kind, approval.proof, approval.ticket, allow)))
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.pc_reject) { decide(false) }
                    if (approval.inline) Action(R.string.pc_allow) {
                        confirm(R.string.pc_allow, R.string.pc_approve_note, name) { decide(true) }
                    }
                }
            }
        }
    }
}

private fun ReviewField.label() = when (this) {
    ReviewField.Project -> R.string.pc_fact_project
    ReviewField.Path -> R.string.pc_fact_path
    ReviewField.Source -> R.string.pc_fact_source
    ReviewField.Previous -> R.string.pc_fact_previous
    ReviewField.Target -> R.string.pc_fact_target
    ReviewField.Service -> R.string.pc_fact_service
    ReviewField.Format -> R.string.pc_fact_format
    ReviewField.Text -> R.string.pc_fact_text
    ReviewField.Prompt -> R.string.pc_fact_prompt
    ReviewField.Reference -> R.string.pc_fact_reference
    ReviewField.Account -> R.string.pc_fact_account
    ReviewField.Command -> R.string.pc_fact_command
    ReviewField.Stop -> R.string.pc_fact_stop
    ReviewField.Remote -> R.string.pc_fact_remote
    ReviewField.Device -> R.string.pc_fact_device
    ReviewField.Page -> R.string.pc_fact_page
    ReviewField.Url -> R.string.pc_fact_url
    ReviewField.Query -> R.string.pc_fact_query
    ReviewField.Options -> R.string.pc_fact_options
    ReviewField.PrivateNetwork -> R.string.pc_fact_private_network
    ReviewField.Interactive -> R.string.pc_fact_interactive
    ReviewField.Incognito -> R.string.pc_fact_incognito
    ReviewField.Portrait -> R.string.pc_fact_portrait
    ReviewField.Surcharge -> R.string.pc_fact_surcharge
    ReviewField.Upload -> R.string.pc_fact_upload
    ReviewField.Download -> R.string.pc_fact_download
    ReviewField.WriteDownload -> R.string.pc_fact_write_download
    ReviewField.Preview -> R.string.pc_fact_preview
}

// Whether the request may be approved here is Rust's `inline`; this only shows it.
@Composable
private fun OperationDetails(detail: ApprovalDetail, person: (String) -> String?) {
    val file = detail.file
    val command = detail.command
    val call = detail.call
    val delegate = detail.Delegate
    val task = detail.Execute
    val publish = detail.Publish
    SelectionContainer {
        Column {
            detail.recipient?.let { target ->
                when {
                    target.`private` == true -> Text(stringResource(R.string.peer_dialog))
                    target.group != null -> Text(stringResource(R.string.pc_group_target, target.group))
                    target.work != null -> Text(stringResource(R.string.pc_work_target, target.work))
                    target.scheduled != null -> Text(stringResource(R.string.pc_schedule_target, target.scheduled))
                    target.delegated != null -> Text(stringResource(R.string.pc_delegate_target, target.delegated))
                    else -> Text(stringResource(R.string.pc_unknown_target))
                }
            }
            when {
                file != null -> {
                    Text(stringResource(if (file.shared) R.string.resident_public_project else R.string.resident_project, file.project))
                    Text(file.path)
                    file.before?.let {
                        Text(stringResource(R.string.pc_before))
                        Text(it.text)
                    }
                    Text(stringResource(R.string.pc_after))
                    Text(file.after)
                }
                call != null -> {
                    Text(call.name)
                    command?.let {
                        Text(it.name)
                        Text(it.folder)
                        Text(it.script)
                    }
                    detail.resources.orEmpty().forEach {
                        Text(stringResource(if (it.shared) R.string.pc_shared_resource else R.string.pc_resource))
                        Text("${it.name} · r${it.revision} · ${it.id}")
                    }
                    call.facts.forEach {
                        Text(stringResource(it.field.label()))
                        if (it.value.isNotEmpty()) Text(it.value)
                    }
                    Text(stringResource(R.string.pc_arguments))
                    Text(call.arguments)
                }
                detail.large != null -> {
                    Text(stringResource(if (detail.large.shared) R.string.resident_public_project else R.string.resident_project, detail.large.project))
                    Text(detail.large.path)
                }
                detail.parts != null -> detail.parts.forEach { Text("${it.path ?: it.kind} · ${it.bytes} B") }
                detail.reply != null -> detail.reply.forEach { part ->
                    part.text?.let { Text(it) }
                    part.file?.let { Text("${it.path} · ${it.size} B") }
                }
                delegate != null -> {
                    Text(person(delegate.target) ?: delegate.target)
                    Text(delegate.instruction)
                    Text(stringResource(if (delegate.follow) R.string.assistant_delegate_resume else R.string.assistant_delegate_collect))
                }
                task != null -> {
                    Text(stringResource(R.string.pc_schedule_target, task.plan))
                    task.workspace?.let { space ->
                        Text(stringResource(if (space.shared) R.string.resident_public_project else R.string.resident_project, space.name))
                        val access = when (space.access) {
                            TaskAccess.None -> R.string.pc_space_none
                            TaskAccess.Read -> R.string.ws_read_only
                            TaskAccess.Write -> R.string.vps_writable
                        }
                        Text("${stringResource(access)} · r${space.revision} · ${space.id}")
                    }
                    Text(task.instruction)
                }
                publish != null -> {
                    Text(stringResource(R.string.pc_group_target, publish.room))
                    Text(stringResource(R.string.pc_group_from, person(publish.author) ?: publish.author, publish.reply_to))
                    if (publish.recovered) Text(stringResource(R.string.group_recover_media))
                    Text(publish.text)
                    publish.mentions.forEach { Text("@" + (person(it) ?: it)) }
                    publish.parts.forEach { part ->
                        part.text?.let { Text(it) }
                        part.file?.let { Text("${it.path} · r${it.revision} · ${it.size} B") }
                    }
                }
                else -> Text(stringResource(R.string.peer_output))
            }
        }
    }
}
@Composable
internal fun Vps.ComputerStop(assistant: String, name: String, run: Long, work: Long? = null) {
    Action(R.string.pc_stop) {
        confirm(R.string.pc_stop, R.string.pc_stop_note, name) {
            change {
                computer(WirePcAction.Stop(StopInput(assistant, work, run)))
            }
        }
    }
}
