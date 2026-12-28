package com.henry.dalapp.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal data class WorkStatus(val run: Long, val phase: String, val waiting: ReviewRef?,
    val recovery: Recovery? = null, val reconciled: Boolean = false, val overBudget: Boolean = false)

/** The owner confirms one specific dispatch, not the latest failure of this assistant. */
internal data class Recovery(val who: Contact, val run: Long, val operation: String,
    val question: String, val forwarded: Boolean, val kind: Kind) {
    enum class Kind { CONTINUE, MODEL_RECEIPT, TOOL_RECEIPT }

    suspend fun confirm(phone: Phone, window: AtomicBoolean, receipt: String) {
        if (!phone.page.focused(window) || who.home != phone.home) throw AccessExpired()
        if (kind == Kind.CONTINUE) {
            require(receipt.isEmpty())
            phone.request("resume", who) { put("run", run); put("step", operation) }
        } else {
            phone.request("reconcile", who) { put("run", run); put("operation", operation); put("receipt", receipt) }
        }
        phone.page.app.arrivals.changed()
    }
}

internal suspend fun Phone.latestPrivate(who: Contact): Long? {
    val latest = request("latest_private", who)
    return if (latest === JSONObject.NULL) null else (latest as Number).toLong()
}

internal suspend fun Phone.status(who: Contact, run: Long): WorkStatus {
    val view = request("run", who) { put("run", run) } as JSONObject
    check(view.getLong("run") == run)
    val phase = view.getString("phase")
    val waiting = if (view.isNull("review")) null else ReviewRef(who, run, view.getString("review"))
    fun action(id: String, kind: Recovery.Kind) = Recovery(who, run, id,
        view.getString("question"), view.getBoolean("forwarded"), kind)
    val recovery = when {
        !view.isNull("resume_step") -> action(view.getString("resume_step"), Recovery.Kind.CONTINUE)
        phase == "Unconfirmed" -> view.getJSONArray("operations").objects()
            .firstOrNull { it.getString("outcome") == "Unknown" }?.let {
                action(it.getString("id"), if (it.isNull("call")) Recovery.Kind.MODEL_RECEIPT else Recovery.Kind.TOOL_RECEIPT)
            }
        else -> null
    }
    val reconciled = phase == "Interrupted" && view.getJSONArray("operations").objects().any {
        it.getString("outcome") == "Reconciled"
    }
    return WorkStatus(run, phase, waiting, recovery, reconciled, view.getBoolean("over_budget"))
}

@Composable internal fun ColumnScope.RecoveryPanel(action: Recovery, busy: Boolean, back: () -> Unit,
    confirm: (String) -> Unit) {
    val continuing = action.kind == Recovery.Kind.CONTINUE
    var receipt by remember(action) { mutableStateOf("") }
    val valid = receipt.isNotBlank() && receipt.none { it.isISOControl() } && receipt.toByteArray().size <= 512
    BackHandler { if (!busy) back() }
    TextButton(enabled = !busy, onClick = back) { Text(stringResource(R.string.panel_work_return)) }
    LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text(action.who.name, style = MaterialTheme.typography.titleLarge) }
        if (action.forwarded) item { Text(stringResource(R.string.panel_forward_review)) }
        contents(action.question)
        item {
            HorizontalDivider()
            Text(stringResource(when (action.kind) {
                Recovery.Kind.CONTINUE -> R.string.panel_continue_details
                Recovery.Kind.MODEL_RECEIPT -> R.string.panel_model_unknown
                Recovery.Kind.TOOL_RECEIPT -> R.string.panel_tool_unknown
            }), Modifier.padding(vertical = 12.dp))
        }
        if (!continuing) item {
            Text(stringResource(R.string.panel_operation), style = MaterialTheme.typography.labelLarge)
            SelectionContainer { Text(action.operation) }
            Text(stringResource(R.string.panel_reconcile_details), Modifier.padding(vertical = 12.dp))
            OutlinedTextField(receipt, { receipt = it }, enabled = !busy, singleLine = true,
                isError = receipt.isNotEmpty() && !valid, modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.panel_receipt)) },
                supportingText = { if (receipt.isNotEmpty() && !valid) Text(stringResource(R.string.panel_receipt_invalid)) })
        }
        item {
            Button(enabled = !busy && (continuing || valid), modifier = Modifier.fillMaxWidth().action(PanelAction.CONFIRM_RECOVERY),
                onClick = { confirm(receipt) }) {
                Text(stringResource(if (continuing) R.string.panel_continue else R.string.panel_record_receipt))
            }
        }
    }
}
