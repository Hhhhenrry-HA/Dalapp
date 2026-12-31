package com.henry.dalapp.ui.screens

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

private enum class MediaChoice(val key: String, val label: Int) {
    Follow("follow", R.string.friend_media_follow),
    Allow("allow", R.string.friend_media_allow),
    Ask("ask", R.string.friend_media_ask),
    Deny("deny", R.string.friend_media_deny)
}

private enum class Medium(val key: String, val label: Int) {
    Image("image", R.string.friend_media_image), Speech("speech", R.string.friend_media_speech)
}

internal fun Vps.mediaRules(contact: JsonObject) {
    val target = contact.obj("target")
    open(R.string.friend_media, {
        requirePhoneActions()
        intent("media_rules") { put("target", target) }
    }) { result ->
        val current = result.jsonObject
        val rules = current.obj("rules")
        Text(contact.string("name"), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.media_permission_notice), style = MaterialTheme.typography.bodySmall)
        Medium.entries.forEach { medium ->
            SectionCard(stringResource(medium.label)) {
                MediaChoice.entries.forEach { choice ->
                    val chosen = rules.string(medium.key) == choice.key
                    PeerChoice(stringResource(choice.label), chosen, ready && !chosen) {
                        change {
                            intent("set_media_rules") {
                                put("target", target); put("revision", current.number("revision"))
                                put("rules", JsonObject(rules + (medium.key to JsonPrimitive(choice.key))))
                            }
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
    var saved by remember { mutableStateOf<Map<Medium, MediaChoice>?>(null) }
    var edit by remember { mutableStateOf<Medium?>(null) }
    var writing by remember { mutableStateOf(false) }
    var issue by remember { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry) {
        issue = 0
        try {
            val row = resident.read { command("media_rules") { put("target", target(owner)) }.jsonObject }
            revision = row.number("revision")
            val rules = row.getValue("rules").jsonObject
            saved = Medium.entries.associateWith { field ->
                MediaChoice.entries.single { it.key == rules.string(field.key) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { issue = R.string.profile_read_failed }
    }
    Text(stringResource(R.string.friend_media), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.media_permission_notice), style = MaterialTheme.typography.bodySmall)
    val seen = saved
    if (seen != null) ProfileRows {
        Medium.entries.forEach { field ->
            ProfileRow(stringResource(field.label), stringResource(seen.getValue(field).label),
                enabled = !writing) { edit = field }
        }
    }
    if (issue != 0) {
        Text(stringResource(issue), color = MaterialTheme.colorScheme.error)
        TextButton({ retry++ }) { Text(stringResource(R.string.friend_reload)) }
    }
    val field = edit
    if (field != null && seen != null) {
        var choice by remember(field) { mutableStateOf(seen.getValue(field)) }
        AlertDialog(
            onDismissRequest = { if (!writing) edit = null },
            title = { Text(stringResource(field.label)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    MediaChoice.entries.forEach { option ->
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
                    val next = seen + (field to choice)
                    writing = true
                    scope.launch {
                        try {
                            revision = resident.change {
                                command("set_media_rules") {
                                    put("target", target(owner)); put("revision", revision)
                                    putJsonObject("rules") {
                                        next.forEach { (kind, rule) -> put(kind.key, rule.key) }
                                    }
                                }.jsonPrimitive.long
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
