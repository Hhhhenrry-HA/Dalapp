package com.henry.dalapp.integration

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import com.henry.dalapp.*
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.screens.InboxRow
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.UUID

internal fun assistantDeviceUnlocked(context: Context): Boolean {
    val guard = context.getSystemService(KeyguardManager::class.java) ?: return false
    return context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        !guard.isDeviceLocked && !guard.isKeyguardLocked
}

class SystemAssistantActivity : AssistantPanel(true)
class FloatingAssistantActivity : AssistantPanel(false)

abstract class AssistantPanel(private val system: Boolean) : ComponentActivity() {
    private val app get() = application as DalappApplication
    private fun authorized() = !isFinishing && assistantDeviceUnlocked(this) &&
        (if (system) intent.action == Intent.ACTION_ASSIST else FloatingAssistantService.state.value == FloatingAssistantState.Running)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!authorized()) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { PhoneTheme(app.resident) { _, _ -> Panel(app.resident) } }
    }

    override fun onStart() {
        super.onStart()
        app.tasks.foreground(this, true)
        if (!authorized()) finish()
    }

    override fun onStop() {
        app.tasks.foreground(this, false)
        super.onStop()
        if (!isChangingConfigurations) finish()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Panel(resident: AndroidResident) {
        val scope = rememberCoroutineScope()
        var rows by remember { mutableStateOf<List<InboxRow>?>(null) }
        var destination by remember { mutableStateOf<InboxRow?>(null) }
        var picking by remember { mutableStateOf(false) }
        var draft by remember { mutableStateOf("") }
        var sending by remember { mutableStateOf(false) }
        var question by remember { mutableStateOf<Pair<String, Long>?>(null) }
        var reply by remember { mutableStateOf<String?>(null) }
        var issue by remember { mutableIntStateOf(0) }
        LaunchedEffect(resident) {
            try {
                if (system && !resident.read { command("phone_controls").jsonObject.flag("assistant") }) {
                    finish()
                    return@LaunchedEffect
                }
                rows = resident.recipients()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue = R.string.quick_assistant_load_failed }
        }
        val selected = destination
        val list = rows
        val sent = question
        val unresolved = issue == R.string.quick_assistant_send_uncertain
        val overlay by FloatingAssistantService.state.collectAsState()
        LaunchedEffect(overlay) {
            if (!system && !authorized()) finish()
        }
        LaunchedEffect(sent) {
            if (sent == null || selected == null) return@LaunchedEffect
            try {
                while (authorized()) {
                    val result = resident.read {
                        command("quick_answer") {
                            put("target", target(selected.key))
                            put("request", sent.first)
                            put("run", sent.second)
                        }.jsonObject
                    }
                    if (result.flag("review")) {
                        issue = R.string.generation_approval_body
                        break
                    }
                    if (!result.flag("waiting")) {
                        reply = result["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        if (reply == null) issue = R.string.quick_assistant_reply_unavailable
                        break
                    }
                    delay(650)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { issue = R.string.quick_assistant_reply_failed }
        }
        if (picking && list != null) PickDestination(list, { picking = false }) { choice, _ ->
            destination = choice
            picking = false
            issue = 0
        }
        ModalBottomSheet(onDismissRequest = ::finish,
            properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.quick_assistant_title), style = MaterialTheme.typography.titleLarge)
                if (list != null) {
                    OutlinedButton({ picking = true }, enabled = sent == null && !sending && !unresolved) {
                        Text(selected?.displayName(list) ?: stringResource(R.string.quick_assistant_choose))
                    }
                    if (sent == null) {
                        OutlinedTextField(draft, {
                            draft = it
                            if (issue == R.string.quick_assistant_not_sent) issue = 0
                        }, Modifier.fillMaxWidth(), enabled = !sending && !unresolved,
                            label = { Text(stringResource(R.string.quick_assistant_question)) }, maxLines = 5)
                        if (selected != null && !selected.group && issue == 0) Button(
                            enabled = !sending && draft.isNotBlank(), onClick = {
                                if (!authorized() || sending) return@Button
                                sending = true
                                val request = UUID.randomUUID().toString()
                                scope.launch {
                                    try {
                                        val run = resident.submitQuestion(selected.key, request, system, draft)
                                        draft = ""
                                        question = request to run
                                    } catch (e: CancellationException) { throw e }
                                    catch (e: Exception) {
                                        issue = if (e.bindingCode() in listOf("busy","denied","invalid","missing","budget","stale"))
                                            R.string.quick_assistant_not_sent else R.string.quick_assistant_send_uncertain
                                    } finally { sending = false }
                                }
                            }) { Text(stringResource(R.string.quick_assistant_send)) }
                    } else if (issue == 0) {
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(reply ?: stringResource(R.string.quick_assistant_waiting))
                        }
                    }
                    if (selected != null) TextButton(enabled = !sending, onClick = {
                        if (authorized()) try {
                            showInApp(PhoneEntry(target = selected.key, text = if (unresolved) "" else draft))
                            finish()
                        } catch (_: android.content.ActivityNotFoundException) {
                            android.widget.Toast.makeText(this@AssistantPanel,
                                R.string.quick_assistant_open_failed, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }) { Text(stringResource(if (draft.isBlank() || unresolved)
                        R.string.quick_assistant_continue else R.string.quick_assistant_handoff)) }
                    if (reply != null) TextButton({ question = null; reply = null; issue = 0 }) {
                        Text(stringResource(R.string.quick_assistant_new_question))
                    }
                }
                if (issue != 0) Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
