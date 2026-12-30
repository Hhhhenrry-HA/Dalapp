package com.henry.dalapp.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.string
import com.henry.dalapp.ui.components.SectionCard
import kotlinx.serialization.json.*

internal fun Vps.computerApprovals(assistant: String? = null) {
    open(R.string.pc_approvals, {
        val contacts = people(true)
        val pending = call("review", buildJsonObject { put("op", "approvals") })
        buildJsonObject { put("contacts", contacts); put("pending", pending) }
    }) { result ->
        val contacts = result.jsonObject.rows("contacts").associateBy { it.obj("target").string("assistant") }
        val pending = result.jsonObject.rows("pending").filter { assistant == null || it.text("assistant") == assistant }
        if (pending.isEmpty()) Text(stringResource(R.string.pc_no_approvals))
        pending.forEach { item ->
            val name = contacts[item.text("assistant")]?.summary() ?: return@forEach
            SectionCard(name) {
                val full = OperationDetails(item.obj("detail"), contacts)
                if (!full) Text(stringResource(R.string.pc_details_desktop))
                fun decide(allow: Boolean) = change {
                    call("review", buildJsonObject {
                        item.filterKeys { it != "detail" }.forEach { (key, value) -> put(key, value) }
                        put("op", "decide")
                        put("allow", allow)
                    })
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(R.string.pc_reject) { decide(false) }
                    if (full) Action(R.string.pc_allow) {
                        confirm(R.string.pc_allow, R.string.pc_approve_note, name) { decide(true) }
                    }
                }
            }
        }
    }
}

// Never offer an affirmative choice over a summary of a binary attachment
// or a large write. The computer can open the exact version for review.
@Composable
private fun OperationDetails(detail: JsonObject, people: Map<String, JsonObject>): Boolean {
    val file = detail["file"] as? JsonObject
    val call = detail["call"] as? JsonObject
    val command = detail["command"] as? JsonObject
    val arguments = call?.get("arguments") as? JsonObject
    val unavailable = detail["unavailable"]?.jsonPrimitive?.booleanOrNull == true
    val delegate = detail["Delegate"] as? JsonObject
    val task = detail["Execute"] as? JsonObject
    val publish = detail["Publish"] as? JsonObject
    val target = delegate?.let { people[it.text("target")] }
    SelectionContainer {
        Column {
            when {
                file != null -> {
                    Text(file.text("project") + " / " + file.text("path"))
                    (file["before"] as? JsonObject)?.let {
                        Text(stringResource(R.string.pc_before))
                        Text(it.text("text"))
                    }
                    Text(stringResource(R.string.pc_after))
                    Text(file.text("after"))
                }
                command != null -> {
                    Text(command.string("name"))
                    Text(command.string("folder"))
                    Text(command.string("script"))
                }
                call != null -> {
                    Text(call.text("name"))
                    if (arguments != null) Text(arguments.toString())
                }
                target != null && delegate != null -> {
                    Text(target.summary())
                    Text(delegate.text("instruction"))
                }
                task != null -> {
                    (task["workspace"] as? JsonObject)?.let { Text(it.text("name")) }
                    Text(task.text("instruction"))
                }
                publish != null -> Text(publish.text("text"))
                else -> Text(stringResource(R.string.peer_output))
            }
        }
    }
    return !unavailable && (file?.get("after") is JsonPrimitive || command != null ||
        arguments != null || target != null || task != null)
}

@Composable
internal fun Vps.ComputerStop(assistant: String, name: String, run: JsonElement, work: JsonElement? = null) {
    Action(R.string.pc_stop) {
        confirm(R.string.pc_stop, R.string.pc_stop_note, name) {
            change {
                call("review", buildJsonObject {
                    put("op", "stop")
                    put("assistant", assistant)
                    put("run", run)
                    work?.let { put("id", it) }
                })
            }
        }
    }
}
