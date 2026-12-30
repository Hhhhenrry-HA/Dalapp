package com.henry.dalapp.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.designsystem.R as DesignR
import com.henry.dalapp.mobile.*
import com.henry.dalapp.storage.*
import com.henry.dalapp.ui.chat.*
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.markdown.CopyFeedback
import com.henry.dalapp.ui.markdown.MarkdownText
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

@Composable
internal fun ColumnScope.GroupActions(
    binding: GroupBinding,
    shown: GroupHeader,
    work: GroupActivity?,
    busy: Boolean,
    submit: (suspend () -> Unit) -> Unit
) {
    if (work == null) return
    val names = binding.names + shown.profile.members.associate { it.id to it.nameIn(shown.profile.members) }
    val replying = work.active.filter { it.flag("replying") }
    if (work.running) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            for (item in work.active.filter { it.flag("compacting") }) {
                Text(stringResource(R.string.group_context_compacting_by, names.getValue(item.string("assistant"))))
            }
            if (replying.isNotEmpty()) {
                val label = replying.joinToString("、") { names.getValue(it.string("assistant")) }
                Text(stringResource(R.string.resident_group_await, label))
            }
            if (work.waiting.isNotEmpty()) Text(stringResource(R.string.group_waiting, work.waiting.joinToString("、") { names.getValue(it) }))
        }
        TextButton({ submit { binding.act(shown, "stop_group") } }, enabled = !busy) {
            Text(stringResource(R.string.group_stop_all))
        }
    }
    for (item in work.active) {
        val assistant = item.string("assistant")
        val ref = TurnRef(assistant, item.number("run"))
        val tool = item["tool"] as? JsonObject
        val approval = item["review"] as? JsonObject
        val name = names.getValue(assistant)
        if (tool != null || approval != null) key(ref, tool, approval) {
            ScopeDecision(binding.resident, ref, name, tool, approval, names, busy, submit)
        }
        (item["receipt"] as? JsonObject)?.unresolved(ref)?.let { receipt ->
            key(ref) {
                ScopeReceipt(binding.resident, receipt, stringResource(R.string.resident_group_receipt, name), busy, submit)
            }
        }
    }
    for (item in work.recoverable) key(item.number("run")) {
        val ref = TurnRef(item.string("assistant"), item.number("run"))
        val name = names.getValue(ref.owner)
        val approval = item["review"] as? JsonObject
        if (approval == null) {
            TextButton({ submit { binding.prepareFiles(ref) } }, enabled = !busy) {
                Text(stringResource(R.string.group_approval, name, stringResource(R.string.group_review_media)))
            }
        } else {
            ScopeDecision(binding.resident, ref, name, null, approval, names, busy, submit, item.string("question"))
        }
    }
}

@Composable
internal fun ScopeDecision(
    resident: AndroidResident,
    ref: TurnRef,
    name: String,
    tool: JsonObject?,
    approval: JsonObject?,
    names: Map<String, String>,
    busy: Boolean,
    submit: (suspend () -> Unit) -> Unit,
    original: String? = null
) {
    var visible by remember(ref, tool, approval) { mutableStateOf(original != null) }
    val label = if (tool?.flag("delivery") == true) R.string.resident_review_parts else R.string.resident_review
    TextButton({ visible = true }, enabled = !busy) {
        Text(stringResource(R.string.group_approval, name, stringResource(label)))
    }
    if (!visible) return
    if (tool != null) {
        val review = remember(ref, tool) { ChatReview(ref, tool.string("operation"), null) }
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { visible = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(Modifier.fillMaxSize()) {
                InFocusedWindow { focused ->
                    DecisionPage(resident, review, names, busy, null, { visible = false }) { accepted ->
                        submit {
                            review.decide(resident, accepted, focused)
                            visible = false
                        }
                    }
                }
            }
        }
        return
    }
    val channel = checkNotNull(approval)
    androidx.compose.ui.window.Dialog(onDismissRequest = { visible = false }) {
        InFocusedWindow { focused ->
            val action = channel.getValue("action").jsonObject
            val publish = action.get("Publish") as? JsonObject
            val task = action.get("Execute") as? JsonObject
            fun decide(yes: Boolean) {
                submit {
                    ChatReview(ref, null, channel).decide(resident, if (yes) channel else null, focused)
                    visible = false
                }
            }
            Surface(shape = MaterialTheme.shapes.extraLarge) {
                Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(name, style = MaterialTheme.typography.titleLarge)
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            when {
                                publish != null -> {
                                    if (original != null) {
                                        Text(original)
                                        Text(stringResource(R.string.group_recover_media))
                                    } else Text(publish.string("text"))
                                    val ids = publish.getValue("mentions").jsonArray
                                    if (ids.isNotEmpty()) Text(ids.joinToString("  ") { "@" + names.getValue(it.jsonPrimitive.content) })
                                    for (part in publish.getValue("parts").jsonArray) {
                                        val file = part.jsonObject["file"] as? JsonObject
                                        if (file == null) Text(part.jsonObject.string("text"))
                                        else Text(stringResource(R.string.group_confirm_present, file.string("path").checkedLabel(), file.number("size")))
                                    }
                                }

                                task != null -> {
                                    (task["workspace"] as? JsonObject)?.let {
                                        Text(stringResource(R.string.task_space_selected, taskSpaceLabel(it)))
                                    }
                                    Text(task.string("instruction"))
                                }
                            }
                        }
                    }
                    Row {
                        TextButton({ decide(false) }, enabled = !busy) { Text(stringResource(R.string.resident_refuse)) }
                        Button({ decide(true) }, enabled = !busy && (publish != null || task != null)) {
                            Text(stringResource(if (publish != null) R.string.resident_group_publish else R.string.resident_allow))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ScopeReceipt(
    resident: AndroidResident,
    current: Unresolved,
    title: String,
    busy: Boolean,
    submit: (suspend () -> Unit) -> Unit
) {
    ReceiptDialog(current, title, busy, null) { text, focused ->
        submit { current.record(resident, text, focused) }
    }
}
