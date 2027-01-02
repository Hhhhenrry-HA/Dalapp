package com.henry.dalapp.ui.screens

import com.henry.dalapp.contract.resident.*

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.henry.dalapp.R
import com.henry.dalapp.mobile.*
import com.henry.dalapp.ui.components.SectionCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

private val WireRule.label get() = when (this) {
    WireRule.Follow -> R.string.friend_media_follow
    WireRule.Allow -> R.string.friend_media_allow
    WireRule.Ask -> R.string.friend_media_ask
    WireRule.Deny -> R.string.friend_media_deny
}

private enum class Medium(val label: Int, val rule: (WireMediaRules) -> WireRule, val with: (WireMediaRules, WireRule) -> WireMediaRules) {
    Image(R.string.friend_media_image, { it.image }, { r, v -> r.copy(image = v) }),
    Speech(R.string.friend_media_speech, { it.speech }, { r, v -> r.copy(speech = v) }),
}

internal fun Vps.mediaRules(contact: Peer) {
    val target = contact.target
    open(R.string.friend_media, {
        intent(Command.MediaRules(target))
    }) { result ->
        val current = WireMediaRulesView.read(result)
        val rules = current.rules
        Text(contact.name, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.media_permission_notice), style = MaterialTheme.typography.bodySmall)
        Medium.entries.forEach { medium ->
            SectionCard(stringResource(medium.label)) {
                WireRule.entries.forEach { choice ->
                    val chosen = medium.rule(rules) == choice
                    PeerChoice(stringResource(choice.label), chosen, ready && !chosen) {
                        change {
                            intent(Command.SetMediaRules(target, current.revision, medium.with(rules, choice)))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun FriendMedia(resident: AndroidResident, owner: String): Unit = key(owner) {
    val scope = rememberCoroutineScope()
    var revision by remember { mutableLongStateOf(0) }
    var saved by remember { mutableStateOf<WireMediaRules?>(null) }
    var edit by remember { mutableStateOf<Medium?>(null) }
    var writing by remember { mutableStateOf(false) }
    var issue by remember { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry) {
        issue = 0
        try {
            val row = WireMediaRulesView.read(resident.read { command(Command.MediaRules(recipient(owner))) })
            revision = row.revision
            saved = row.rules
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { issue = R.string.profile_read_failed }
    }
    Text(stringResource(R.string.friend_media), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.media_permission_notice), style = MaterialTheme.typography.bodySmall)
    val seen = saved
    if (seen != null) ProfileRows {
        Medium.entries.forEach { field ->
            ProfileRow(stringResource(field.label), stringResource(field.rule(seen).label),
                enabled = !writing) { edit = field }
        }
    }
    if (issue != 0) {
        Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
        TextButton({ retry++ }) { Text(stringResource(R.string.friend_reload)) }
    }
    val field = edit
    if (field != null && seen != null) {
        var choice by remember(field) { mutableStateOf(field.rule(seen)) }
        AlertDialog(
            onDismissRequest = { if (!writing) edit = null },
            title = { Text(stringResource(field.label)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    WireRule.entries.forEach { option ->
                        Row(Modifier.fillMaxWidth().selectable(choice == option, enabled = !writing,
                            role = Role.RadioButton, onClick = { choice = option }).heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(choice == option, null)
                            Text(stringResource(option.label), Modifier.padding(start = 10.dp))
                        }
                    }
                    Text(stringResource(R.string.media_permission_notice), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(enabled = !writing, onClick = {
                    val next = field.with(seen, choice)
                    writing = true
                    scope.launch {
                        try {
                            revision = resident.change {
                                command(Command.SetMediaRules(recipient(owner), revision, next)).jsonPrimitive.long
                            }
                            saved = next
                            issue = 0
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            saved = null
                            issue = if ((e as? HomeFailure)?.code == "stale") R.string.profile_conflict else R.string.profile_save_failed
                        } finally { writing = false; edit = null }
                    }
                }) { Text(stringResource(R.string.memory_save)) }
            },
            dismissButton = { TextButton(enabled = !writing, onClick = { edit = null }) { Text(stringResource(android.R.string.cancel)) } }
        )
    }
}
